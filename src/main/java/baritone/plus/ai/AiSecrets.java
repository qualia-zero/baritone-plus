package baritone.plus.ai;

import baritone.plus.BaritonePlusClient;
import baritone.plus.config.BaritonePlusConfig;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Manages AI provider API keys securely outside of baritone-plus.json.
 * Lookup order:
 * 1. Environment variable (e.g. GEMINI_API_KEY, ANTHROPIC_API_KEY)
 * 2. OS Keyring (secret-tool on Linux / security on macOS, when available)
 * 3. AES-256-GCM encrypted local vault (config/baritone-plus-secrets.enc)
 *    with a separate 256-bit master keyfile (~/.baritone-plus/.master.key).
 * Automatically migrates and securely deletes legacy plaintext config/baritone-plus-secrets.txt.
 */
public class AiSecrets {

    private static final String SERVICE_NAME = "baritone-plus";
    private static final byte[] VAULT_MAGIC_V1 = "BPSEC1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] VAULT_MAGIC_V2 = "BPSEC2".getBytes(StandardCharsets.US_ASCII);
    private static final int SALT_LEN = 16;
    private static final int IV_LEN = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int PBKDF2_ITERATIONS = 210_000;
    private static final int MASTER_KEY_BYTES = 32;
    private static final long KEYRING_TIMEOUT_MS = 2000L;

    private static final Gson GSON = new Gson();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Object LOCK = new Object();

    private record CachedSecret(String key, String source) {}
    private static final CachedSecret MISSING = new CachedSecret(null, "Missing");
    private static final Map<AiProvider, CachedSecret> CACHE = new EnumMap<>(AiProvider.class);
    private static final Set<AiProvider> PREFETCHING = EnumSet.noneOf(AiProvider.class);

    private static volatile Boolean osKeyringAvailable = null;
    private static volatile boolean legacyMigrated = false;

    private enum OsType {
        LINUX, MACOS, OTHER
    }

    private static final OsType OS = detectOs();

    private static OsType detectOs() {
        String name = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (name.contains("mac") || name.contains("darwin")) return OsType.MACOS;
        if (name.contains("linux")) return OsType.LINUX;
        return OsType.OTHER;
    }

    private static Path getConfigDir() {
        return FabricLoader.getInstance().getConfigDir();
    }

    private static Path getVaultPath() {
        return getConfigDir().resolve("baritone-plus-secrets.enc");
    }

    private static Path getLegacySecretsPath() {
        return getConfigDir().resolve("baritone-plus-secrets.txt");
    }

    private static Path getMasterKeyPath() {
        String home = System.getProperty("user.home");
        if (home != null && !home.isBlank()) {
            Path homeDir = Path.of(home, ".baritone-plus");
            try {
                Files.createDirectories(homeDir);
                setPosixDirPermissions(homeDir);
                if (Files.isWritable(homeDir)) {
                    return homeDir.resolve(".master.key");
                }
            } catch (IOException ignored) {
                // Fall back to config dir
            }
        }
        return getConfigDir().resolve(".baritone-plus.key");
    }

    // --- Backwards-compatible overloads ---

    public static String getApiKey() {
        return getApiKey(BaritonePlusConfig.get().aiBridge.provider);
    }

    public static void saveApiKey(String key) {
        saveApiKey(BaritonePlusConfig.get().aiBridge.provider, key);
    }

    public static boolean hasApiKey() {
        return hasApiKey(BaritonePlusConfig.get().aiBridge.provider);
    }

    // --- Multi-provider API ---

    private static CachedSecret resolveCached(AiProvider provider) {
        if (provider == null) return MISSING;
        String envKey = System.getenv(provider.envVar());
        if (envKey != null && !envKey.isBlank()) {
            return new CachedSecret(envKey.trim(), "Env (" + provider.envVar() + ")");
        }
        synchronized (LOCK) {
            CachedSecret cached = CACHE.get(provider);
            if (cached != null) {
                return cached;
            }
            migrateLegacySecretsIfNeeded();
            if (isOsKeyringAvailable()) {
                String krKey = readFromOsKeyring(provider);
                if (krKey != null && !krKey.isBlank()) {
                    CachedSecret found = new CachedSecret(krKey.trim(), "OS Keyring");
                    CACHE.put(provider, found);
                    return found;
                }
            }
            JsonObject vault = readVault();
            for (AiProvider p : AiProvider.values()) {
                if (vault.has(p.id()) && !vault.get(p.id()).isJsonNull()) {
                    String vKey = vault.get(p.id()).getAsString().trim();
                    if (!vKey.isEmpty()) {
                        CACHE.putIfAbsent(p, new CachedSecret(vKey, "Encrypted Vault"));
                    }
                }
            }
            CachedSecret resolved = CACHE.get(provider);
            if (resolved == null) {
                CACHE.put(provider, MISSING);
                return MISSING;
            }
            return resolved;
        }
    }

    public static String getApiKey(AiProvider provider) {
        return resolveCached(provider).key();
    }

    public static String saveApiKey(AiProvider provider, String key) {
        if (provider == null) return "Missing";
        if (key == null || key.isBlank()) {
            clearApiKey(provider);
            return "Cleared";
        }
        String trimmed = key.trim();
        synchronized (LOCK) {
            migrateLegacySecretsIfNeeded();
            if (isOsKeyringAvailable() && writeToOsKeyring(provider, trimmed)) {
                removeFromVault(provider);
                CACHE.put(provider, new CachedSecret(trimmed, "OS Keyring"));
                return "OS Keyring";
            }
            JsonObject vault = readVault();
            vault.addProperty(provider.id(), trimmed);
            writeVault(vault);
            CACHE.put(provider, new CachedSecret(trimmed, "Encrypted Vault"));
            return "Encrypted Vault";
        }
    }

    public static void clearApiKey(AiProvider provider) {
        if (provider == null) return;
        synchronized (LOCK) {
            migrateLegacySecretsIfNeeded();
            if (isOsKeyringAvailable()) {
                clearFromOsKeyring(provider);
            }
            removeFromVault(provider);
            CACHE.put(provider, MISSING);
        }
    }

    public static boolean hasApiKey(AiProvider provider) {
        return resolveCached(provider).key() != null;
    }

    public static boolean isCacheLoaded(AiProvider provider) {
        if (provider == null) return true;
        String envKey = System.getenv(provider.envVar());
        if (envKey != null && !envKey.isBlank()) return true;
        synchronized (LOCK) {
            return CACHE.containsKey(provider);
        }
    }

    public static String peekKeySource(AiProvider provider) {
        if (provider == null) return "Missing";
        String envKey = System.getenv(provider.envVar());
        if (envKey != null && !envKey.isBlank()) {
            return "Env (" + provider.envVar() + ")";
        }
        synchronized (LOCK) {
            CachedSecret cached = CACHE.get(provider);
            return cached != null ? cached.source() : "Loading...";
        }
    }

    public static String peekMaskedKey(AiProvider provider) {
        if (provider == null) return "";
        String envKey = System.getenv(provider.envVar());
        if (envKey != null && !envKey.isBlank()) {
            return maskKey(envKey);
        }
        synchronized (LOCK) {
            CachedSecret cached = CACHE.get(provider);
            return cached != null ? maskKey(cached.key()) : "";
        }
    }

    public static void prefetchAsync(AiProvider provider, Runnable onLoaded) {
        if (provider == null || isCacheLoaded(provider)) {
            if (onLoaded != null) onLoaded.run();
            return;
        }
        synchronized (LOCK) {
            if (!PREFETCHING.add(provider)) {
                return;
            }
        }
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                resolveCached(provider);
            } finally {
                synchronized (LOCK) {
                    PREFETCHING.remove(provider);
                }
                if (onLoaded != null) {
                    onLoaded.run();
                }
            }
        });
    }

    public static String getKeySource(AiProvider provider) {
        return resolveCached(provider).source();
    }

    public static String getMaskedKey(AiProvider provider) {
        String key = getApiKey(provider);
        return maskKey(key);
    }

    static String maskKey(String key) {
        if (key == null || key.isBlank()) return "";
        String t = key.trim();
        if (t.length() < 12) return "****";
        return t.substring(0, 4) + "..." + t.substring(t.length() - 4);
    }

    // --- Legacy plaintext migration ---

    private static void migrateLegacySecretsIfNeeded() {
        if (legacyMigrated) return;
        legacyMigrated = true;
        Path legacy = getLegacySecretsPath();
        if (!Files.exists(legacy)) {
            return;
        }
        try {
            String raw = Files.readString(legacy, StandardCharsets.UTF_8).trim();
            if (!raw.isEmpty()) {
                boolean alreadyStored = (isOsKeyringAvailable() && readFromOsKeyring(AiProvider.GEMINI) != null);
                if (!alreadyStored) {
                    JsonObject vault = readVault();
                    if (!vault.has(AiProvider.GEMINI.id()) || vault.get(AiProvider.GEMINI.id()).getAsString().isBlank()) {
                        if (isOsKeyringAvailable() && writeToOsKeyring(AiProvider.GEMINI, raw)) {
                            alreadyStored = true;
                        } else {
                            vault.addProperty(AiProvider.GEMINI.id(), raw);
                            writeVault(vault);
                            alreadyStored = true;
                        }
                    }
                }
                if (alreadyStored) {
                    BaritonePlusClient.LOGGER.info("Migrated legacy Gemini API key to secure storage and removed plaintext file.");
                }
            }
            // Overwrite with zeros before deleting
            long size = Files.size(legacy);
            if (size > 0 && size < 65536) {
                Files.write(legacy, new byte[(int) size]);
            }
            Files.deleteIfExists(legacy);
        } catch (IOException e) {
            BaritonePlusClient.LOGGER.warn("Failed to migrate legacy baritone-plus-secrets.txt.", e);
        }
    }

    // --- OS Keyring (optional, cached probe) ---

    private static boolean isOsKeyringAvailable() {
        Boolean cached = osKeyringAvailable;
        if (cached != null) return cached;
        boolean available = probeOsKeyring();
        osKeyringAvailable = available;
        return available;
    }

    private static boolean probeOsKeyring() {
        if (OS == OsType.LINUX) {
            ProcessResult res = runProcess(null, "secret-tool", "--version");
            return res.exitCode == 0;
        }
        if (OS == OsType.MACOS) {
            ProcessResult res = runProcess(null, "security", "help");
            return res.exitCode == 0;
        }
        return false;
    }

    private static String readFromOsKeyring(AiProvider provider) {
        if (OS == OsType.LINUX) {
            ProcessResult res = runProcess(null,
                    "secret-tool", "lookup", "service", SERVICE_NAME, "provider", provider.id());
            if (res.exitCode == 0 && !res.stdout.isBlank()) {
                return res.stdout.trim();
            }
            return null;
        }
        if (OS == OsType.MACOS) {
            ProcessResult res = runProcess(null,
                    "security", "find-generic-password", "-a", provider.id(), "-s", SERVICE_NAME, "-w");
            if (res.exitCode == 0 && !res.stdout.isBlank()) {
                return res.stdout.trim();
            }
            return null;
        }
        return null;
    }

    private static boolean writeToOsKeyring(AiProvider provider, String secret) {
        if (OS == OsType.LINUX) {
            ProcessResult res = runProcess(secret,
                    "secret-tool", "store", "--label=Baritone+ " + provider.displayName() + " API Key",
                    "service", SERVICE_NAME, "provider", provider.id());
            return res.exitCode == 0;
        }
        if (OS == OsType.MACOS) {
            String escaped = secret.replace("\\", "\\\\").replace("\"", "\\\"");
            String cmd = "add-generic-password -U -a " + provider.id() + " -s " + SERVICE_NAME + " -w \"" + escaped + "\"\n";
            ProcessResult res = runProcess(cmd, "security", "-i");
            return res.exitCode == 0;
        }
        return false;
    }

    private static void clearFromOsKeyring(AiProvider provider) {
        if (OS == OsType.LINUX) {
            runProcess(null, "secret-tool", "clear", "service", SERVICE_NAME, "provider", provider.id());
        } else if (OS == OsType.MACOS) {
            runProcess(null, "security", "delete-generic-password", "-a", provider.id(), "-s", SERVICE_NAME);
        }
    }

    private record ProcessResult(int exitCode, String stdout) {}

    private static ProcessResult runProcess(String stdinData, String... command) {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(false);
            process = pb.start();
            if (stdinData != null) {
                try (OutputStream os = process.getOutputStream()) {
                    os.write(stdinData.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
            } else {
                process.getOutputStream().close();
            }
            boolean finished = process.waitFor(KEYRING_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                return new ProcessResult(-1, "");
            }
            String out;
            try (InputStream is = process.getInputStream()) {
                out = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }
            return new ProcessResult(process.exitValue(), out);
        } catch (Exception e) {
            if (process != null) {
                process.destroyForcibly();
            }
            return new ProcessResult(-1, "");
        }
    }

    // --- AES-256-GCM Encrypted Local Vault ---

    private static void removeFromVault(AiProvider provider) {
        Path vaultPath = getVaultPath();
        if (!Files.exists(vaultPath)) return;
        JsonObject vault = readVault();
        if (vault.has(provider.id())) {
            vault.remove(provider.id());
            if (vault.size() == 0) {
                try {
                    Files.deleteIfExists(vaultPath);
                } catch (IOException e) {
                    BaritonePlusClient.LOGGER.warn("Failed to delete empty secrets vault.", e);
                }
            } else {
                writeVault(vault);
            }
        }
    }

    private static JsonObject readVault() {
        Path vaultPath = getVaultPath();
        if (!Files.exists(vaultPath)) {
            return new JsonObject();
        }
        try {
            byte[] data = Files.readAllBytes(vaultPath);
            if (data.length < VAULT_MAGIC_V2.length + SALT_LEN + IV_LEN + 16) {
                return new JsonObject();
            }
            boolean isV2 = startsWith(data, VAULT_MAGIC_V2);
            boolean isV1 = !isV2 && startsWith(data, VAULT_MAGIC_V1);
            if (!isV2 && !isV1) {
                BaritonePlusClient.LOGGER.warn("Invalid secrets vault header.");
                return new JsonObject();
            }
            int offset = VAULT_MAGIC_V2.length;
            byte[] salt = Arrays.copyOfRange(data, offset, offset + SALT_LEN);
            offset += SALT_LEN;
            byte[] iv = Arrays.copyOfRange(data, offset, offset + IV_LEN);
            offset += IV_LEN;
            byte[] cipherText = Arrays.copyOfRange(data, offset, data.length);

            byte[] masterKey = loadMasterKey(false);
            if (masterKey == null) {
                BaritonePlusClient.LOGGER.warn("Secrets vault exists, but master key file is missing.");
                return new JsonObject();
            }
            byte[] aesKeyBytes = null;
            byte[] plainBytes = null;
            try {
                aesKeyBytes = isV2 ? deriveAesKeyV2(masterKey, salt) : deriveAesKeyV1(masterKey, salt);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aesKeyBytes, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
                plainBytes = cipher.doFinal(cipherText);
                String jsonStr = new String(plainBytes, StandardCharsets.UTF_8);
                return JsonParser.parseString(jsonStr).getAsJsonObject();
            } finally {
                zeroize(masterKey);
                zeroize(aesKeyBytes);
                zeroize(plainBytes);
            }
        } catch (Exception e) {
            BaritonePlusClient.LOGGER.warn("Failed to decrypt secrets vault (master key mismatch or moved profile). Existing vault was not overwritten until a new key is saved.", e);
            return new JsonObject();
        }
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) return false;
        }
        return true;
    }

    private static void writeVault(JsonObject vault) {
        Path vaultPath = getVaultPath();
        byte[] masterKey = null;
        byte[] aesKeyBytes = null;
        byte[] plainBytes = null;
        try {
            Files.createDirectories(vaultPath.getParent());
            masterKey = loadMasterKey(true);
            byte[] salt = new byte[SALT_LEN];
            byte[] iv = new byte[IV_LEN];
            RANDOM.nextBytes(salt);
            RANDOM.nextBytes(iv);

            aesKeyBytes = deriveAesKeyV2(masterKey, salt);
            plainBytes = GSON.toJson(vault).getBytes(StandardCharsets.UTF_8);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aesKeyBytes, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] cipherText = cipher.doFinal(plainBytes);

            ByteArrayOutputStream out = new ByteArrayOutputStream(
                    VAULT_MAGIC_V2.length + SALT_LEN + IV_LEN + cipherText.length);
            out.write(VAULT_MAGIC_V2);
            out.write(salt);
            out.write(iv);
            out.write(cipherText);

            writeAtomic0600(vaultPath, out.toByteArray());
        } catch (Exception e) {
            BaritonePlusClient.LOGGER.warn("Failed to write encrypted secrets vault.", e);
        } finally {
            zeroize(masterKey);
            zeroize(aesKeyBytes);
            zeroize(plainBytes);
        }
    }

    private static byte[] loadMasterKey(boolean createIfMissing) throws IOException {
        Path keyPath = getMasterKeyPath();
        if (Files.exists(keyPath)) {
            byte[] key = Files.readAllBytes(keyPath);
            if (key.length == MASTER_KEY_BYTES) {
                return key;
            }
            zeroize(key);
        }
        if (!createIfMissing) {
            return null;
        }
        Files.createDirectories(keyPath.getParent());
        byte[] key = new byte[MASTER_KEY_BYTES];
        RANDOM.nextBytes(key);
        writeAtomic0600(keyPath, key);
        return key;
    }

    private static byte[] deriveAesKeyV2(byte[] masterKey, byte[] salt) throws Exception {
        String b64 = Base64.getEncoder().encodeToString(masterKey);
        return runPbkdf2(b64, salt);
    }

    private static byte[] deriveAesKeyV1(byte[] masterKey, byte[] salt) throws Exception {
        String b64 = Base64.getEncoder().encodeToString(masterKey);
        String material = b64 + ":" + System.getProperty("user.name", "") + ":" + System.getProperty("os.name", "");
        return runPbkdf2(material, salt);
    }

    private static byte[] runPbkdf2(String material, byte[] salt) throws Exception {
        char[] chars = material.toCharArray();
        PBEKeySpec spec = new PBEKeySpec(chars, salt, PBKDF2_ITERATIONS, 256);
        try {
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return skf.generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
            Arrays.fill(chars, '\0');
        }
    }

    private static void writeAtomic0600(Path target, byte[] data) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        Files.write(tmp, data);
        setPosixFilePermissions(tmp);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ignored) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        setPosixFilePermissions(target);
    }

    private static void setPosixFilePermissions(Path path) {
        try {
            Set<PosixFilePermission> perms = EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE
            );
            Files.setPosixFilePermissions(path, perms);
        } catch (UnsupportedOperationException | IOException ignored) {
            // Non-POSIX filesystem (e.g. Windows)
        }
    }

    private static void setPosixDirPermissions(Path path) {
        try {
            Set<PosixFilePermission> perms = EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE
            );
            Files.setPosixFilePermissions(path, perms);
        } catch (UnsupportedOperationException | IOException ignored) {
            // Non-POSIX filesystem
        }
    }

    private static void zeroize(byte[] buf) {
        if (buf != null) {
            Arrays.fill(buf, (byte) 0);
        }
    }
}

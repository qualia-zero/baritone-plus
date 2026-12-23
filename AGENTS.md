### ⚙️ Project & Minecraft Compatibility
- Keep the project up to date with the latest Baritone version.
- Maintain backward compatibility for older versions whenever possible.
- Target the new version scheme (26.x+) and the natively deobfuscated Minecraft JARs.
- Keep the code clean and dependencies minimal.
- Name built mod artifacts as `<name>-<version>-<loader>-<mc_version>`.
- After every build or release, copy the new `baritone-plus-*.jar` (excluding `-dev` and `-sources`) into `/home/mark/.var/app/org.prismlauncher.PrismLauncher/data/PrismLauncher/instances/Fabric (Latest)/minecraft/mods/`. Replace any older `baritone-plus-*.jar` and add a matching `baritone-api-fabric-*.jar` if Baritone is missing.

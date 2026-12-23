### ⚙️ Project & Minecraft Compatibility
- Always keep the project up to date with the latest Baritone version.
- Maintain the best possible backward compatibility for older versions.
- Target the new version scheme (26.x+) and the natively deobfuscated Minecraft JARs.
- Keep the code clean and dependencies minimal.
- Name built mod artifacts as `<name>-<version>-<loader>-<mc_version>`.
- After every build or release, copy the new mod JAR (`baritone-plus-*.jar` without `-dev`/`-sources`) into the **Fabric (Latest)** instance mods folder (`/home/mark/.var/app/org.prismlauncher.PrismLauncher/data/PrismLauncher/instances/Fabric (Latest)/minecraft/mods/`), replacing any older `baritone-plus-*.jar` and adding a matching `baritone-api-fabric-*.jar` if Baritone is missing.
- At the end of a build or deployment, you may launch the PrismLauncher **Fabric (Latest)** instance directly into the **New World** save for quick testing: `flatpak run org.prismlauncher.PrismLauncher --launch "Fabric (Latest)" --world "New World"`.

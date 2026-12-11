# Baritone+

An advanced addon for [Baritone](https://github.com/cabaletta/baritone) adding autonomous crafting pipelines, task automation, and intelligent resource handling for Minecraft (Fabric).

---

## Features

- **Automated Crafting Pipelines:** Recursive crafting tree resolution with live inventory replanning and anti-cheat-safe container/crafting isolation (stops Baritone mining while GUIs are open).
- **Smelting Support:** Automated furnace interaction and fuel/ingredient management.
- **Task Scheduling & Management:** Tick-based action queues with graceful error recovery.
- **Typed JSON Configuration & Presets:** Central `config/baritone-plus.json` with `VANILLA` and `STRICT` anti-cheat profiles and automatic migration from legacy beta config.
- **Native Config & Control GUI + Unified `/bp` Commands:** Built-in client-side `/bp` commands with auto-completion and a lightweight native Vanilla screen (`Right Shift` or `/bp gui`) featuring a `Control` tab and a `Baritone` tab (common settings + live modified settings viewer/reset).
- **Built-in Combat & Self-Preservation (Independent of AI):** Standalone `AutoEatController` (food priority, threshold modes, blacklist, inventory search, Baritone pause/resume), independent `AutoShield`, and `CombatController` with `RotationManager` — always active on their own and toggleable via GUI, `/bp`, or AI.
- **Optional Embedded Multi-Provider AI Orchestrator (Gemini & Claude):** Disabled by default (`aiBridge.enabled = false`). Supports both Google Gemini (`v1/interactions`) and Anthropic Claude (`v1/messages` with adaptive thinking & tool use) directly inside the mod JAR as a pure atomic step-by-step orchestrator: plans and verifies every step from live game state using `get_game_state`, `baritone_command`, `craft_grid`, `place_block`, `equip_item`, `interact_nearby`, `click_gui_slot`, `close_gui`, `set_combat_defense`, `send_chat`, and `stop_all`.
- **Layered Secure API Key Storage:** Checks environment variables (`GEMINI_API_KEY`, `ANTHROPIC_API_KEY`), then the OS Keyring (`secret-tool` / `security` when available), and otherwise stores keys in an AES-256-GCM encrypted local vault (`config/baritone-plus-secrets.enc`) with a separate 256-bit master keyfile (`~/.baritone-plus/.master.key`). Keys can also be pasted directly in the `/bp gui` AI tab without entering chat history, and legacy plaintext `baritone-plus-secrets.txt` files are automatically migrated and deleted.

---

## Commands

Baritone+ registers all client-side commands under the unified `/bp` namespace with tab auto-completion:

| Command | Description |
| :--- | :--- |
| `/bp gui` | Opens the native Baritone+ Control & Settings screen (also bound to `Right Shift`). |
| `/bp craft <item>` | Starts autocrafting 1 of the specified item (e.g., `/bp craft iron_pickaxe`). |
| `/bp craft <amount> <item>` | Starts autocrafting the specified amount (1–64) of an item (e.g., `/bp craft 64 oak_planks`). |
| `/bp mine <blocks>` | Starts Baritone mining for the given block(s) (e.g., `/bp mine diamond_ore`). |
| `/bp goto <target>` | Navigates with Baritone to coordinates or a block/goal (e.g., `/bp goto 100 64 -200`). |
| `/bp follow <target>` | Follows players or a specific entity/player with Baritone. |
| `/bp explore` / `/bp farm` | Starts Baritone exploration or auto-farming. |
| `/bp pause` / `/bp resume` | Pauses or resumes active Baritone pathing. |
| `/bp run <command>` | Executes any raw Baritone command. |
| `/bp stop` | Cancels the current Baritone+ task queue and stops Baritone. |
| `/bp config <key> [value]` | Reads or updates any setting in `config/baritone-plus.json` live (e.g., `general.betaFeatures`). |
| `/bp profile <vanilla\|strict>` | Applies a preset anti-cheat profile (`VANILLA` or `STRICT`). |
| `/bp combat <on\|off>` | Toggles the combat attacker. |
| `/bp autoeat <on\|off>` | Toggles standalone Auto-Eat. |
| `/bp shield <on\|off>` | Toggles standalone offhand Auto-Shield. |
| `/bp ai <on\|off\|status>` | Toggles or inspects the optional embedded AI agent (provider, model, thinking, key source). |
| `/bp ai provider <gemini\|claude>` | Switches the active AI provider and resets conversation memory. |
| `/bp ai ask <prompt>` | Sends a task/prompt to the active AI agent with live game state and function calling. |
| `/bp ai key [provider] <apiKey>` | Saves an API key to the OS Keyring or AES-256-GCM encrypted vault (or use `/bp gui` / env vars). |
| `/bp ai key clear [provider]` | Removes the stored API key for the active or specified provider. |
| `/bp ai models` | Fetches and lists available models and supported thinking levels from the active provider API. |
| `/bp ai model <model>` | Sets the AI model from the dynamically fetched catalog. |
| `/bp ai thinking <level>` | Sets AI thinking/effort level (filtered dynamically to what the selected model supports). |
| `/bp ai reset` | Clears the current AI conversation memory. |

---

## Requirements

- **Minecraft:** `26.2+` (built against `26.3`)
- **Fabric Loader:** `>=0.16.0`
- **Fabric API**
- **Java:** `25+`
- **Baritone:** Required at runtime (Fabric `>=1.18.0`, built against `v1.20.0`).

---

## Building from Source

To build the mod jar:

```bash
./gradlew build
```

The resulting jar will be located in `build/libs/`.

---

## Disclaimer & Credits

> [!NOTE]
> **Baritone+ is an unofficial community addon.** It is not officially affiliated with or endorsed by the original Baritone development team or Mojang Studios.

- **Original Baritone:** Created by [cabaletta](https://github.com/cabaletta) and contributors ([Baritone GitHub Repository](https://github.com/cabaletta/baritone)), licensed under LGPL-3.0.
- **Minecraft:** Copyright Mojang AB / Microsoft.

---

## License

This project is licensed under the [GNU General Public License v3.0](LICENSE).

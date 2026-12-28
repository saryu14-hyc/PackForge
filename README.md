# PackForge

An open-source Paper plugin engine for **custom items, blocks, furniture, recipes, multi-layer resource pack merging, optimization, and cross-platform Java + Bedrock delivery** (Minecraft `1.20` – `26.4.1`).

PackForge is an independent **GPL-3.0** fork of [Xiao-MoMi/craft-engine](https://github.com/Xiao-MoMi/craft-engine) with commercial edition gates removed and replaced by Paper-native subsystems and an embedded multi-plugin resource pack merger.

## Key Features

- **Core Custom Content (from CraftEngine):** YAML-driven custom items, blocks, furniture, armor/trims, glyph fonts, emojis, loot tables, and recipes.
- **Built-in Multi-Layer Resource Pack Merger (`com.packforge.packmerger`):**
  - Automatically merges CraftEngine's generated pack (`generated/resource_pack.zip`), custom pack folders/ZIPs under `plugins/PackForge/packs/`, and external plugin packs (`ModelEngine`, `BetterHUD`, `MythicCrucible`, `QualityArmory`, `MTVehicles`).
  - Additive JSON merging (`lang`, `font`, `atlases`, `sounds.json`, `equipment`) and sorted non-destructive item override merging (`custom_model_data` + `damaged`/`damage` durability predicates).
  - Auto-generates `1.21.4+` `assets/minecraft/items/*.json` from legacy `models/item/*.json` overrides and auto-registers custom texture directories in `atlases/blocks.json`.
  - JSON minifier (`__comment` stripping), PNG optimizer with font-resolution protection (`skip-font-resize`), missing-texture auditor, and embedded HTTP `/pack.zip` self-hoster with ETag/304 support.
- **Legacy `1.20.4`+ Bedrock Exporter (`BedrockPackExporter`):**
  - Generates Geyser v2 `custom_mappings/packforge_items.json` and `PackForge-Bedrock-Custom.mcpack` on Minecraft `< 1.21.4` servers as well as modern servers.
- **Paper-Native Subsystems (`com.packforge.engine`):**
  - `ConditionalItemEnhancer`: per-player conditional item display names, lore (`PlaceholderAPI` + Vault/permission/world/job rules), glow, and interactive right-click/consume actions (`packforge_engine.yml`).
  - `CustomRecipeEnhancer`: conditional recipe gating, result preview customization, and post-craft actions via Paper inventory events.
  - `EntityVisibilityTask`: Paper `Player.hideEntity` / `showEntity` distance culling for Display, ArmorStand, and Interaction entities.

## Commands & Permissions

| Command | Description | Permission |
| --- | --- | --- |
| `/pf build` (`/packforge build`) | Merge all configured packs, optimize, and rebuild ZIP + Bedrock pack | `packforge.admin` |
| `/pf reload` | Reload `packforge_merger.yml` & `packforge_engine.yml` | `packforge.admin` |
| `/pf report` | Show layer count, size reduction, SHA-1, CMD conflicts & missing textures | `packforge.admin` |
| `/pf send [player\|all]` | Push merged resource pack to online player(s) | `packforge.admin` |
| `/pf bedrock` | Export Geyser v2 `packforge_items.json` & `.mcpack` | `packforge.admin` |
| `/ce <reload\|item\|workflow\|...>` | Underlying custom content & workflow commands | `ce.command.*` |

## Building from Source

Requires **JDK 21+** (Java 25 toolchain configured in Gradle).

```bash
./gradlew :bukkit:test :bukkit:paper-loader:shadowJar
```

The built plugin JAR is written to `target/PackForge-paper-plugin-<version>.jar`.

## License & Attribution

PackForge is licensed under the **GNU General Public License v3.0** ([LICENSE](LICENSE)).

- Upstream base project: [Xiao-MoMi/craft-engine](https://github.com/Xiao-MoMi/craft-engine) (GPL-3.0).
- Resource pack additive merger architecture inspired by open-source community tools (including Oraxen's GPL-3.0 `PackMerger` concepts) and reimplemented cleanly in `com.packforge.*`.

# Multi-Version Architecture & Porting Guide

PillowMC separates **version-independent core infrastructure** from **Minecraft-version-specific patches and NMS adapters** so supporting new releases (like Minecraft `26.4`) and backporting to older releases (like `1.21.x`) stays clean, auditable, and low-maintenance.

## Repository Layout

```text
PillowMC/
├── versions.json                    # Central registry of supported versions & defaultVersion
├── common/
│   └── src/main/java/               # Shared pure-Java & Bukkit-API classes (zero NMS coupling)
└── versions/
    └── 26.3/
        ├── version.json             # BuildTools rev, JDK version, JAR names, protocol version, overrides
        ├── coverage.json            # 100% file-to-verifier coverage map for this version
        ├── src/main/java/           # NMS/CraftBukkit classes specific to 26.3
        └── patches/
            ├── api/                 # Spigot-API unified patches
            ├── spigot/              # Spigot-Server unified patches
            └── vanilla/             # Mojang decompile patches + manifest.txt
```

### Shared Core Purity (`common/src/main/java/`)

Files under `common/src/main/java/` are copied into every supported Minecraft version before `versions/<ver>/src/main/java/` is overlaid. Both `scripts/audit-report.mjs --all --check` and `scripts/tests/versions.test.mjs` enforce that `common/` classes never import version-coupled `net.minecraft.*` classes outside `common/`.

If an older backport ever requires a version-specific variant of a `common/` file (for example, `javax.annotation.Nullable` instead of `org.jspecify.annotations.Nullable`), place the override in `versions/<ver>/src/main/java/<rel>` and declare `<rel>` in `versions/<ver>/version.json` under `"overrides"`.

## Building & Exporting a Specific Version

```powershell
# Apply patches & build the default version (26.3)
.\scripts\apply-patches.ps1 -BuildToolsDir .\buildtools

# Apply patches & build a specific version target
.\scripts\apply-patches.ps1 -BuildToolsDir .\buildtools-26.4 -Version 26.4

# Export updated patches & sync modified original classes (auto-routed to common/ or versions/<ver>/src/)
.\scripts\export-patches.ps1 -BuildToolsDir .\buildtools -Version 26.3
```

## Active Versions & Architectural Boundaries

| Version | Status | Java | Mappings | Worldgen Engine | Notes |
|---|---|---:|---|---|---|
| **`26.4`** | **Active** | 25 | Unobfuscated Mojang (`toolsVersion: 197`) | `DensityVolume` + `MaterialRule` + `ChunkTerrainBuilder` | Full port (`343` files: `108` Spigot, `213` Vanilla, `8` API, `8` common, `6` version). Bit-exact worldgen & lighting parity verified against Stock `26.4`. |
| **`26.3`** | **Active** (default) | 25 | Unobfuscated Mojang (`toolsVersion: 197`) | `DensityVolume` + `MaterialRule` | Primary baseline (`345` files), released as `v26.3-b2`. |
| **`26.2` / `26.1.2` / `1.21.11`** | **Boundary (Worldgen Rewrite)** | 25 (`1.21.11`: 21+) | Unobfuscated Mojang (`toolsVersion: 197`) | Legacy `DensityFunctions` + `SurfaceRules` / `SurfaceSystem` | Missing 47 `26.3+` worldgen classes (`densityfunction/*`, `material/*`, `GradientNoise`, `NoiseStack`, `SmearedPerlinNoise`, `FeaturePlacer`, etc.). Non-worldgen runtime optimizations (networking, RAM, hoppers, redstone, entity tracking, storage, events, Paper API) are largely portable without rewriting worldgen. |
| **`1.21.10` and older** | **Boundary (Mappings Rewrite)** | 21 | Spigot-obfuscated (`SpecialSource-2`, `toolsVersion: 181`) | Legacy `DensityFunctions` + `SurfaceRules` | NMS method/field names are Spigot-obfuscated; requires remapped patches or Mojang-mapped tooling. |

## Adding a Future Version (Forward Port, e.g. 26.5)

1. Scaffold `versions/26.4/` cloned from `26.3` (registered as `"status": "wip"` in `versions.json`):
   ```bash
   node scripts/scaffold-version.mjs 26.4 --from=26.3 --java=25 --protocol=778
   ```
2. Run Spigot BuildTools for `26.4` in a separate folder (e.g. `buildtools-26.4`), and tag `stock-base` in both `Spigot-Server` and `Spigot-API`.
3. Run a non-destructive compatibility dry-run to see which patches apply cleanly vs need rebasing:
   ```bash
   node scripts/scaffold-version.mjs --check-apply 26.4 --buildtools=buildtools-26.4
   ```
4. Rebase conflicting patches, export with `.\scripts\export-patches.ps1 -BuildToolsDir .\buildtools-26.4 -Version 26.4`, verify with `node scripts/audit-report.mjs --version=26.4 --check` and `node scripts/test.mjs --version=26.4`, then flip `"status": "active"` in `versions.json` and `versions/26.4/version.json`.

## Backporting to an Older Release (e.g. 1.21.4)

1. Scaffold a clean backport target without copying incompatible 26.3 patches:
   ```bash
   node scripts/scaffold-version.mjs 1.21.4 --java=21 --protocol=769
   ```
2. Cherry-pick/port the highest-impact optimization groups incrementally (`FastDeflater` / `NativeDeflater` / `IdleScratch` / `PillowConfig` are already shared from `common/`), updating `versions/1.21.4/coverage.json` as each file lands.
3. Trigger `.github/workflows/release.yml` with `version=1.21.4` and `tag=v1.21.4-b1` when ready to publish.

# Multi-Version Architecture & Porting Guide

PillowMC separates **version-independent core infrastructure** from **Minecraft-version-specific patches and NMS adapters** so supporting new releases (like Minecraft `26.4`) and backporting to older releases (like `1.21.x`) stays clean, auditable, and low-maintenance.

## Repository Layout

```text
PillowMC/
├── versions.json                    # Central registry of supported versions, shared groups & defaultVersion
├── common/
│   └── src/main/java/               # Tier 1: pure-Java & Bukkit-API classes (zero NMS imports, all versions)
├── common-mojang/
│   └── src/main/java/               # Tier 2: shared Mojang-mapped NMS utilities (all unobfuscated versions)
└── versions/
    ├── 1.21.11/                     # Legacy worldgen + Java 21 + SpecialSource-remapped runtime
    ├── 26.1.2/                      # Legacy worldgen family (DensityFunctions + SurfaceRules)
    ├── 26.2/                        # Legacy worldgen family (DensityFunctions + SurfaceRules)
    ├── 26.3/                        # Default baseline (DensityVolume + MaterialRule)
    └── 26.4/                        # Forward port (DensityVolume + MaterialRule + ChunkTerrainBuilder)
        ├── version.json             # BuildTools rev, JDK version, sharedGroups, skipVerifiers, overrides
        ├── coverage.json            # 100% file-to-verifier coverage map for this version
        ├── src/main/java/           # Truly version-specific classes (e.g. FastChunkDeserializer.java)
        └── patches/
            ├── api/                 # Spigot-API unified patches
            ├── spigot/              # Spigot-Server unified patches
            └── vanilla/             # Mojang decompile patches + manifest.txt
```

### 2-Tier Shared Core (`common/` + `common-mojang/`)

- **`common/src/main/java/`** (8 classes: `FastDeflater`, `NativeDeflater`, `IdleScratch`, `PacketDeflater`, `ChunkDeflater`, `Avx2NoiseVectorKernel`, `NoiseVectorOps`, `PillowConfig`) contains zero version-coupled `net.minecraft.*` imports and is applied to every version. Both `scripts/audit-report.mjs --all --check` and `scripts/tests/versions.test.mjs` enforce strict NMS purity here.
- **`common-mojang/src/main/java/`** (5 classes: `ChunkWorldgenLock`, `FlatBlockStateIndex`, `HopperBatch`, `ParallelChunkLighter`, `PillowCommand`) holds NMS utilities shared identically across all unobfuscated Mojang-mapped versions (`sharedGroups: ["mojang"]`).
- **`versions/<ver>/src/main/java/`** holds only truly version-specific original classes (currently just `FastChunkDeserializer.java` due to per-version Anvil NBT palette/schema differences).

If an older backport ever requires a version-specific variant of a shared file (for example, `javax.annotation.Nullable` instead of `org.jspecify.annotations.Nullable`), place the override in `versions/<ver>/src/main/java/<rel>` and declare `<rel>` in `versions/<ver>/version.json` under `"overrides"`.

## Building & Exporting a Specific Version

```powershell
# Apply patches & build the default version (26.3)
.\scripts\apply-patches.ps1 -BuildToolsDir .\buildtools

# Apply patches & build a specific version target
.\scripts\apply-patches.ps1 -BuildToolsDir .\buildtools-26.4 -Version 26.4
.\scripts\apply-patches.ps1 -BuildToolsDir .\buildtools-26.2 -Version 26.2
.\scripts\apply-patches.ps1 -BuildToolsDir .\buildtools-26.1.2 -Version 26.1.2
.\scripts\apply-patches.ps1 -BuildToolsDir .\buildtools-1.21.11 -Version 1.21.11

# Export updated patches & sync modified original classes (auto-routed to common/, common-mojang/, or versions/<ver>/src/)
.\scripts\export-patches.ps1 -BuildToolsDir .\buildtools -Version 26.3
```

## Active Versions & Architectural Boundaries

| Version | Status | Java | Mappings | Worldgen Engine | Notes |
|---|---|---:|---|---|---|
| **`26.4`** | **Active** | 25 | Unobfuscated Mojang (`toolsVersion: 197`) | `DensityVolume` + `MaterialRule` + `ChunkTerrainBuilder` | Full port (`343` files: `108` Spigot, `213` Vanilla, `8` API, `8` common, `5` shared, `1` version). Bit-exact worldgen & lighting parity verified against Stock `26.4`. |
| **`26.3`** | **Active** (default) | 25 | Unobfuscated Mojang (`toolsVersion: 197`) | `DensityVolume` + `MaterialRule` | Primary baseline (`345` files), released as `v26.3-b2`. |
| **`26.2`** | **Active** | 25 | Unobfuscated Mojang (`toolsVersion: 197`) | Optimized Legacy `DensityFunctions` + `SurfaceRules` | Full port (`302` files: `109` Spigot, `171` Vanilla, `8` API, `8` common, `5` shared, `1` version) including dedicated bit-exact legacy worldgen optimizations (`ImprovedNoise`, `PerlinNoise`, `NormalNoise`, `BlendedNoise`, `DensityFunctions`, lazy `NoiseInterpolator`, flat-section `doFill`, `SurfaceSystem`/`SurfaceRules`, `OreVeinifier`). `4.05×` Stock `26.2` worldgen (`165.2` vs `40.8 c/s`), `2.16×` runtime parity, `100%` bit-exact terrain/runtime/gameplay parity. |
| **`26.1.2`** | **Active** | 25 | Unobfuscated Mojang (`toolsVersion: 197`) | Optimized Legacy `DensityFunctions` + `SurfaceRules` | Full port (`301` files: `110` Spigot, `169` Vanilla, `8` API, `8` common, `5` shared, `1` version) with all legacy worldgen, runtime, RAM, hopper, redstone, and networking optimizations. `3.63×` faster cold boot, `2.92×`+ worldgen throughput, `100%` bit-exact terrain/runtime/gameplay parity. |
| **`1.21.11`** | **Active** | 21+ | Mojang compile / SpecialSource runtime (`1_21_R7`) | Optimized Legacy `DensityFunctions` + `SurfaceRules` | Full port (`300` files: `109` Spigot, `168` Vanilla, `8` API, `5` common, `1` shared, `9` version/override) with Java 21 FFM-free deflater overrides and `SerializedLambda` `MethodNameResolver` so all 47 reflected NMS override checks auto-remap cleanly under SpecialSource (`113/113` live remapped probe checks passed). `4.75×` faster cold boot (`3.26s` vs `15.46s`), `+35.7%` sync chunk gen, `100%` bit-exact terrain (`16.6M` blocks) & gameplay SHA-256 parity vs Stock `1.21.11`. |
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

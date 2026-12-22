# Multi-Version Architecture & Porting Guide

PillowMC separates **version-independent core infrastructure** from **Minecraft-version-specific patches and NMS adapters** so supporting new releases (like Minecraft `26.4.1`) and backporting to older releases (like `1.21.x`) stays clean, auditable, and low-maintenance.

## Repository Layout

```text
PillowMC/
├── versions.json                    # Central registry of supported versions (newest-first), shared groups & defaultVersion (26.4.1)
├── common-api/
│   └── src/main/java/               # Tier 0: pure Java-17 Bukkit/Spigot API & DX events (zero NMS/CraftBukkit)
├── common/
│   └── src/main/java/               # Tier 1: pure-Java & Bukkit-API server classes (zero NMS imports, all versions)
├── common-mojang/
│   └── src/main/java/               # Tier 2: shared Mojang-mapped NMS utilities (all unobfuscated 26.x versions)
└── versions/
    ├── 26.4.1/                      # Default baseline (DensityVolume + MaterialRule + ChunkTerrainBuilder)
    ├── 26.3/                        # Modern worldgen family (DensityVolume + MaterialRule)
    ├── 26.2/                        # Legacy worldgen family (DensityFunctions + SurfaceRules + native Y-slice SIMD)
    ├── 26.1.2/                      # Legacy worldgen family (DensityFunctions + SurfaceRules + native Y-slice SIMD)
    └── 1.21.11/                     # Legacy worldgen + Java 21 + SpecialSource-remapped runtime
        ├── version.json             # BuildTools rev, JDK version, sharedGroups, sharedApiGroups, apiFeatures, skipVerifiers, overrides
        ├── coverage.json            # 100% file-to-verifier coverage map for this version
        ├── src/main/java/           # Truly version-specific classes (e.g. FastChunkFormatBridge.java)
        └── patches/
            ├── api/                 # Spigot-API unified patches (13 patches across all 5 active versions)
            ├── spigot/              # Spigot-Server unified patches
            └── vanilla/             # Mojang decompile patches + manifest.txt
```

### 3-Tier Shared Core (`common-api/` + `common/` + `common-mojang/`)

- **`common-api/src/main/java/`** (5 classes: `PillowApi`, `ServerTickStartEvent`, `ServerTickEndEvent`, `PlayerPostRespawnEvent`, `PlayerPickupExperienceEvent`) targets Java 17 bytecode with zero `net.minecraft.*` or `org.bukkit.craftbukkit.*` imports and is applied to `Spigot-API` across all 5 active versions (`sharedApiGroups: ["common"]`).
- **`common/src/main/java/`** (10 classes: `FastDeflater`, `NativeDeflater`, `IdleScratch`, `PacketDeflater`, `ChunkDeflater`, `Avx2NoiseVectorKernel`, `NoiseVectorOps`, `PillowNativeSimd`, `PillowConfig`, `NativeIoCrypto`) contains zero version-coupled `net.minecraft.*` imports and is applied to every version (with JDK 21 overrides on `1.21.11`). Both `scripts/audit-report.mjs --all --check` and `scripts/tests/versions.test.mjs` enforce strict NMS purity here.
- **`common-mojang/src/main/java/`** (8 classes: `ChunkWorldgenLock`, `GenerationTaskQueue`, `FlatBlockStateIndex`, `HopperBatch`, `ParallelChunkLighter`, `PillowCommand`, `PillowMemoryGovernor`, `FastChunkDeserializer`) holds NMS utilities shared identically across all unobfuscated Mojang-mapped `26.x` versions (`sharedGroups: ["mojang"]`).
- **`versions/<ver>/src/main/java/`** holds only tiny version-specific adapters (e.g. `FastChunkFormatBridge.java` on `26.x`, and Java-21/SpecialSource overrides on `1.21.11`).

If an older backport ever requires a version-specific variant of a shared file (for example, `javax.annotation.Nullable` instead of `org.jspecify.annotations.Nullable`), place the override in `versions/<ver>/src/main/java/<rel>` and declare `<rel>` in `versions/<ver>/version.json` under `"overrides"`.

## Building & Exporting a Specific Version

```powershell
# Apply patches & build the default version (26.4.1)
.\scripts\apply-patches.ps1 -BuildToolsDir .\buildtools

# Apply patches & build a specific version target
.\scripts\apply-patches.ps1 -BuildToolsDir .\buildtools-26.3 -Version 26.3
.\scripts\apply-patches.ps1 -BuildToolsDir .\buildtools-26.2 -Version 26.2
.\scripts\apply-patches.ps1 -BuildToolsDir .\buildtools-26.1.2 -Version 26.1.2
.\scripts\apply-patches.ps1 -BuildToolsDir .\buildtools-1.21.11 -Version 1.21.11

# Export updated patches & sync modified original classes (auto-routed to common-api/, common/, common-mojang/, or versions/<ver>/src/)
.\scripts\export-patches.ps1 -BuildToolsDir .\buildtools -Version 26.4.1

# Install and verify distinct dev.pillowmc:pillowmc-api artifact (--release 17 API-only check)
.\scripts\install-api.ps1 -BuildToolsDir .\buildtools -Version 26.4.1 -VerifyApiOnly

# Run multi-version release safety gates (staticAudit, productionBootstrap, killSwitches, worldRoundTrip, crashRecovery)
node scripts/release-validate.mjs --version=26.4.1 --profile=quick
```

## Active Versions & Architectural Boundaries

| Version | Status | Java | Mappings | Worldgen Engine | Notes |
|---|---|---:|---|---|---|
| **`26.4.1`** | **Active** (default) | 25 | Unobfuscated Mojang (`toolsVersion: 197`) | `DensityVolume` + `MaterialRule` + `ChunkTerrainBuilder` | Default baseline (`408` audited files) with full SIMD terrain/surface/ore/biome acceleration, AutoRAM, Auto-AOT, Dev UX APIs/events, and full release safety gates. |
| **`26.3`** | **Active** | 25 | Unobfuscated Mojang (`toolsVersion: 197`) | `DensityVolume` + `MaterialRule` | Full port (`402` audited files) with SIMD masked noise, subsurface bulk prefill, `OreFeature` fast paths, AutoRAM, Auto-AOT, Dev UX APIs/events, and full 83-case verifier suite. |
| **`26.2`** | **Active** | 25 | Unobfuscated Mojang (`toolsVersion: 197`) | Legacy `DensityFunctions` + `SurfaceRules` + Native Y-Slice SIMD | Full port (`353` audited files) with native AVX2/AVX-512/NEON double-precision Y-slice noise kernels, interval cell pruning, subsurface bulk prefill, 16-column native 5D biome fill, AutoRAM, and Auto-AOT. |
| **`26.1.2`** | **Active** | 25 | Unobfuscated Mojang (`toolsVersion: 197`) | Legacy `DensityFunctions` + `SurfaceRules` + Native Y-Slice SIMD | Full port (`353` audited files) with full `26.2`-tier native Y-slice SIMD worldgen, interval pruning, subsurface bulk prefill, 16-column native 5D biome fill, AutoRAM, and Auto-AOT. |
| **`1.21.11`** | **Active** | 21+ | Mojang compile / SpecialSource runtime (`1_21_R7`) | Pure-Java X/Z-Hoisted Legacy `DensityFunctions` + `SurfaceRules` | Full port (`348` audited files) with Java 21-safe pure-Java hoisted Y-slice noise, interval cell pruning, subsurface bulk prefill, 16-column batched biome fill, AutoRAM, Dev UX APIs/events, and verified JDK 21 `release-validate` gates. |
| **`1.21.10` and older** | **Boundary (Mappings Rewrite)** | 21 | Spigot-obfuscated (`SpecialSource-2`, `toolsVersion: 181`) | Legacy `DensityFunctions` + `SurfaceRules` | NMS method/field names are Spigot-obfuscated; requires remapped patches or Mojang-mapped tooling. |

## Adding a Future Version (Forward Port, e.g. 26.5)

1. Scaffold `versions/26.5/` cloned from `26.4.1` (registered as `"status": "wip"` in `versions.json`):
   ```bash
   node scripts/scaffold-version.mjs 26.5 --from=26.4.1 --java=25 --protocol=780
   ```
2. Run Spigot BuildTools for `26.5` in a separate folder (e.g. `buildtools-26.5`), and tag `stock-base` in both `Spigot-Server` and `Spigot-API`. Set `buildToolsRev` in `version.json` to the build number BuildTools prints as `"name"`, because Spigot can move a version name to a newer release.
3. Run a non-destructive compatibility dry-run to see which patches apply cleanly vs need rebasing:
   ```bash
   node scripts/scaffold-version.mjs --check-apply 26.5 --buildtools=buildtools-26.5
   ```
4. Rebase conflicting patches, export with `.\scripts\export-patches.ps1 -BuildToolsDir .\buildtools-26.5 -Version 26.5`, verify with `node scripts/audit-report.mjs --version=26.5 --check` and `node scripts/test.mjs --version=26.5`, then flip `"status": "active"` in `versions.json` and `versions/26.5/version.json`.

## Backporting to an Older Release (e.g. 1.21.4)

1. Scaffold a clean backport target without copying incompatible 26.4.1 patches:
   ```bash
   node scripts/scaffold-version.mjs 1.21.4 --java=21 --protocol=769
   ```
2. Cherry-pick/port the highest-impact optimization groups incrementally (`FastDeflater` / `NativeDeflater` / `IdleScratch` / `PillowConfig` are already shared from `common/`), updating `versions/1.21.4/coverage.json` as each file lands.
3. Trigger `.github/workflows/release.yml` with `version=1.21.4` and `tag=v1.21.4-b1` when ready to publish.

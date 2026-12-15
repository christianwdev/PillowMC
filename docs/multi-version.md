# Multi-Version Architecture & Porting Guide

PillowMC separates **version-independent core infrastructure** from **Minecraft-version-specific patches and NMS adapters** so supporting new releases (like Minecraft `26.4`) and backporting to older releases (like `1.21.x`) stays clean, auditable, and low-maintenance.

## Repository Layout

```text
PillowMC/
├── versions.json                    # Central registry of supported versions, shared groups & defaultVersion
├── common-api/
│   └── src/main/java/               # Tier 0: pure Java-17 Bukkit/Spigot API & DX events (zero NMS/CraftBukkit)
├── common/
│   └── src/main/java/               # Tier 1: pure-Java & Bukkit-API server classes (zero NMS imports, all versions)
├── common-mojang/
│   └── src/main/java/               # Tier 2: shared Mojang-mapped NMS utilities (all unobfuscated versions)
└── versions/
    ├── 1.21.11/                     # Legacy worldgen + Java 21 + SpecialSource-remapped runtime
    ├── 26.1.2/                      # Legacy worldgen family (DensityFunctions + SurfaceRules)
    ├── 26.2/                        # Legacy worldgen family (DensityFunctions + SurfaceRules)
    ├── 26.3/                        # Default baseline (DensityVolume + MaterialRule)
    └── 26.4/                        # Forward port (DensityVolume + MaterialRule + ChunkTerrainBuilder)
        ├── version.json             # BuildTools rev, JDK version, sharedGroups, sharedApiGroups, apiFeatures, skipVerifiers, overrides
        ├── coverage.json            # 100% file-to-verifier coverage map for this version
        ├── src/main/java/           # Truly version-specific classes (e.g. FastChunkDeserializer.java, PillowMemoryGovernor.java)
        └── patches/
            ├── api/                 # Spigot-API unified patches (13 patches across all 5 active versions)
            ├── spigot/              # Spigot-Server unified patches
            └── vanilla/             # Mojang decompile patches + manifest.txt
```

### 3-Tier Shared Core (`common-api/` + `common/` + `common-mojang/`)

- **`common-api/src/main/java/`** (5 classes: `PillowApi`, `ServerTickStartEvent`, `ServerTickEndEvent`, `PlayerPostRespawnEvent`, `PlayerPickupExperienceEvent`) targets Java 17 bytecode with zero `net.minecraft.*` or `org.bukkit.craftbukkit.*` imports and is applied to `Spigot-API` across all 5 active versions (`sharedApiGroups: ["common"]`).
- **`common/src/main/java/`** (8 classes: `FastDeflater`, `NativeDeflater`, `IdleScratch`, `PacketDeflater`, `ChunkDeflater`, `Avx2NoiseVectorKernel`, `NoiseVectorOps`, `PillowConfig`) contains zero version-coupled `net.minecraft.*` imports and is applied to every version. Both `scripts/audit-report.mjs --all --check` and `scripts/tests/versions.test.mjs` enforce strict NMS purity here.
- **`common-mojang/src/main/java/`** (5 classes: `ChunkWorldgenLock`, `FlatBlockStateIndex`, `HopperBatch`, `ParallelChunkLighter`, `PillowCommand`) holds NMS utilities shared identically across all unobfuscated Mojang-mapped versions (`sharedGroups: ["mojang"]`).
- **`versions/<ver>/src/main/java/`** holds only truly version-specific original classes (e.g. `FastChunkDeserializer.java`, `PillowMemoryGovernor.java`, and Java-21/SpecialSource overrides on `1.21.11`).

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

# Export updated patches & sync modified original classes (auto-routed to common-api/, common/, common-mojang/, or versions/<ver>/src/)
.\scripts\export-patches.ps1 -BuildToolsDir .\buildtools -Version 26.3

# Install and verify distinct dev.pillowmc:pillowmc-api artifact (--release 17 API-only check)
.\scripts\install-api.ps1 -BuildToolsDir .\buildtools -Version 26.3 -VerifyApiOnly

# Run multi-version release safety gates (staticAudit, productionBootstrap, killSwitches, worldRoundTrip, crashRecovery)
node scripts/release-validate.mjs --version=26.3 --profile=quick
```

## Active Versions & Architectural Boundaries

| Version | Status | Java | Mappings | Worldgen Engine | Notes |
|---|---|---:|---|---|---|
| **`26.4`** | **Active** | 25 | Unobfuscated Mojang (`toolsVersion: 197`) | `DensityVolume` + `MaterialRule` + `ChunkTerrainBuilder` | Full port (`379` audited files: `118` Spigot, `228` Vanilla, `13` API, `5` commonApi, `8` common, `5` shared, `2` version) with Waves 4–6 startup/RAM/throughput optimizations, Dev UX APIs/events, and verified `release-validate` quick gates (`worldRoundTrip`, `crashRecovery`, `killSwitches`). |
| **`26.3`** | **Active** (default) | 25 | Unobfuscated Mojang (`toolsVersion: 197`) | `DensityVolume` + `MaterialRule` | Primary baseline (`382` audited files: `118` Spigot, `231` Vanilla, `13` API, `5` commonApi, `8` common, `5` shared, `2` version), Waves 4–6 + Dev UX + full 81-case verifier suite & release safety gates. |
| **`26.2`** | **Active** | 25 | Unobfuscated Mojang (`toolsVersion: 197`) | Optimized Legacy `DensityFunctions` + `SurfaceRules` | Full port (`340` audited files: `119` Spigot, `188` Vanilla, `13` API, `5` commonApi, `8` common, `5` shared, `2` version) with dedicated legacy worldgen optimizations (`4.05×` Stock), Waves 4–6, Dev UX APIs/events, and verified `release-validate` quick gates. |
| **`26.1.2`** | **Active** | 25 | Unobfuscated Mojang (`toolsVersion: 197`) | Optimized Legacy `DensityFunctions` + `SurfaceRules` | Full port (`340` audited files: `120` Spigot, `187` Vanilla, `13` API, `5` commonApi, `8` common, `5` shared, `2` version) with legacy worldgen, Waves 4–6 (pre-26.2 `SimpleCriterionTrigger` CoW advancements), Dev UX APIs/events, and verified `release-validate` quick gates. |
| **`1.21.11`** | **Active** | 21+ | Mojang compile / SpecialSource runtime (`1_21_R7`) | Optimized Legacy `DensityFunctions` + `SurfaceRules` | Full port (`339` audited files: `119` Spigot, `186` Vanilla, `13` API, `5` commonApi, `5` common, `1` shared, `10` version/override) with Java 21-safe guards, Waves 4–6, Dev UX APIs/events, `SerializedLambda` `MethodNameResolver`, and verified JDK 21 `release-validate` quick gates (`worldRoundTrip` Stock → PillowMC → Stock rollback + `crashRecovery`). |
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

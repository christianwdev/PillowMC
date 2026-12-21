# PillowMC Release Validation & RC Engineering Process

This document defines PillowMC's end-to-end release validation gates, channel promotion policy (`beta` -> `rc` -> `stable`), multi-version rollout workflow, and hardware testing etiquette.

---

## 1. Release Channels & Promotion Criteria

| Channel | Workflow | Tag Format (e.g. MC `26.4.1`) | GitHub Flag | Mandatory Validation Gates |
|---|---|---|---|---|
| **Beta** | `.github/workflows/release.yml` (`channel=beta`) | `v26.4.1-b1`, `v26.4.1-beta1` | `--prerelease` | Static audits + JS/Python unit tests + `quick` runtime gates on **Windows x64 & Linux x64** (`productionBootstrap`, `killSwitches`, `worldRoundTrip`, `crashRecovery`) |
| **Release Candidate (RC)** | `.github/workflows/release.yml` (`channel=rc`) | `v26.4.1-rc1`, `v26.4.1-rc2` | `--prerelease` | Everything in Beta + full regression suite (`Windows`: full `unit,server,parity,flight`; `Linux`: `unit,flight` + all safety gates) + bounded paranoid-Netty `soak` (>= 45s) on **Windows x64 & Linux x64** + independent peer review sign-off |
| **Stable** | `.github/workflows/promote-stable.yml` | `v26.4.1`, `v26.4.1.1` | Latest (non-prerelease) | **Zero rebuild:** downloads the exact verified RC JAR + Windows/Linux validation reports from an already-published RC release, verifies matching commit & SHA-256 & provenance, requires extended soak evidence (24–48h, zero Netty leaks / heap drift / errors), and promotes the **exact identical RC bytes** to Stable |

**Hard rules (fail-closed):**
1. **No untested publishes:** `.github/workflows/release.yml` builds once on Windows from an isolated pristine Stock cache, stages immutable binaries + SHA-256, runs `validate-windows` and `validate-linux` against the **exact same JAR SHA-256**, verifies both full provenance reports + re-hashes final binaries, and pins the tag to `--target "$FULL_SHA"`.
2. **Separate Stable promotion:** `release.yml` refuses `stable` channel dispatches; Stable releases can **only** be created by promoting an approved RC via `.github/workflows/promote-stable.yml`.
3. **Diagnostic vs Promotion-Eligible reports:** Local reduced runs (`--skip-audit`, `--skip-regression`, `quick` on `rc`, or dirty Git trees) are explicitly marked `promotionEligible: false` so they can never satisfy CI publication checks.
4. **Least-privilege workflows:** Only the final `publish` / `promote` job holds `contents: write`. All workflow inputs are passed through `env:` and validated before execution.

---

## 2. Running Release Validation Locally (Any Version)

Everything is version-driven via `versions.json` and `versions/<ver>/version.json`:

```bash
# Quick safety gate (~3 min): static audit + bootstrap + kill-switches + world round-trip + crash recovery
node scripts/release-validate.mjs --version=26.4.1 --profile=quick

# Full RC gate (local): adds full scripts/test.mjs matrix (validated via report.json) + paranoid-Netty soak
node scripts/release-validate.mjs --version=26.4.1 --profile=rc --channel=rc --tag=v26.4.1-rc1 --jobs=4

# Extended overnight soak (e.g. 24 hours, bounded streaming logs, Netty paranoid leak detection)
node scripts/release-validate.mjs --version=26.4.1 --profile=soak --soak-seconds=86400

# Supplemental gentle Raspberry Pi ARM64 smoke (automatically skips with skipped-busy if Pi is busy)
node scripts/release-validate.mjs --version=26.4.1 --profile=quick --pi-smoke

# Roll out to another version (auto-discovers .tools/buildtools-<ver>/)
node scripts/release-validate.mjs --version=26.3 --profile=rc --channel=rc --tag=v26.3-rc1 --jobs=4
```

Every run writes:
- `release-validation-report.json`: schema-versioned report bound to Git SHA, OS/arch/Java, candidate & stock JAR SHA-256s, `promotionEligible`, and every gate's status/metrics.
- `RELEASE_VALIDATION.md`: human-readable summary table.
- `logs/` (when `--output=<dir>` is provided): per-gate logs for failure diagnostics.

---

## 3. What Each Safety Gate Proves

1. **`staticAudit`**: Patch manifest integrity, 100% file-to-test coverage mapping (`scripts/test.mjs --audit` & `scripts/audit-report.mjs --check`), and JS unit tests (`harness`, `versions`, `release`).
2. **`productionBootstrap`**: Cold + warm server boot **without** harness-injected `--add-modules=jdk.incubator.vector`, verifying exact Minecraft version banner, `[PillowMC] Ready`, `/pillow doctor` (zero config warnings), and clean stop.
3. **`worldRoundTrip`** ([WorldRoundTripPlugin.java](../scripts/release/java/WorldRoundTripPlugin.java)):
   - Pure Bukkit API plugin compiled once against Stock Spigot's API JAR and run identically across all 3 boots (works across every version including SpecialSource-remapped `1.21.11`).
   - **Boot 1 (Stock)**: Seeds negative & positive Overworld fixtures + Nether fixtures (guaranteed single-section 5-bit block palette, snapshot-populated Chest/Barrel/Hopper/Furnace/BrewingStand/ShulkerBox verified immediately after `update()`, enchanted/PDC items, Signs, frozen Villager/Pig/ArmorStand/StorageMinecart, world/chunk/tile/entity PDC, force-loaded chunks), asserts all independent seeded postconditions, and emits a canonical SHA-256 digest.
   - **Boot 2 (PillowMC)**: Verifies Stock digest & seeded postconditions, mutates both dimensions, asserts all independent mutated postconditions, saves, and verifies digest changed.
   - **Boot 3 (Stock Rollback)**: Loads the PillowMC-saved world **back on Stock Spigot** and asserts exact post-mutation digest & every mutated postcondition — proving drop-in upgrade **and** rollback safety.
4. **`crashRecovery`** ([RegionIntegrityScanner.java](../scripts/release/java/RegionIntegrityScanner.java)):
   - Flushes all 25 Overworld baseline chunks (`-2..2 x -2..2`) and Nether spawn (`0,0`) via `save-all flush`, snapshots exact expected old/new `pillow.yml`, starts large async pregen + live `/pillow config set`, and fires an intentional `SIGKILL` ONLY after independently observing active `inFlight >= 1`.
   - **Before either reboot**, scans raw on-disk `.mca` files (`region`, `entities`, `poi` across Overworld & Nether) and `pillow.yml`: validates 8 KiB headers, effective sector allocations (including Spigot oversized `count == 255` records), sector non-overlap, EOF bounds, full-consumption decompression (GZIP/ZLIB/raw/LZ4/external `.mcc`), strict duplicate-key-free NBT structure (`xPos`/`zPos`/`Status`/`sections`, `Position`/`Entities`, `Sections`), all 26 required baseline chunks, and full semantic YAML equality to either the complete old or complete new `pillow.yml`.
   - Independently reboots the crashed world on **PillowMC** and **Stock Spigot**, asserting exact engine identity, acknowledged `save-all flush`, and zero worker/server errors.
5. **`killSwitches`**:
   - **Boot 1 (Pure Conservative)**: Disables all 9 major toggles in `pillow.yml` with zero JVM overrides, verifies every effective runtime value in order via `/pillow config get` + `/pillow status` + `/pillow doctor`, updates restart-only `serial-features`, and verifies a second distinct query confirms it remains latched live.
   - **Boot 2 (Restart Persistence + JVM Override)**: Reboots with `-Dpillowmc.fastDeflate=true`, verifying persisted `serial-features=false` took effect and `-Dpillowmc.fastDeflate` overrode `pillow.yml`.
   - **Boot 3 (Low-Heap `-Xms256M -Xmx512M`)**: Verifies active low-heap pools, pregen, `save-all flush` ack, and clean stop.
6. **`soak`**:
   - Runs PillowMC with `-Dio.netty.leakDetection.level=paranoid`, live protocol clients cycling full play sessions (chunks + movement + reconnects), periodic `save-all` and `/pillow memory` probes.
   - Fails closed on premature exit, missing heap/direct-buffer telemetry, Netty `LEAK:` lines, any thread `ERROR`/`FATAL`, or runaway heap/direct-buffer growth.
7. **`piArm64Smoke`** (supplemental, opt-in via `--pi-smoke`):
   - Holds a single remote `flock` across load (`<= 1.25`), available RAM (`>= 1200 MiB`), and `aarch64` checks AND server execution; uses `mktemp -d` + `trap` cleanup + `timeout` + full-log error scan. Exits immediately as `skipped-busy` when another agent is using the Pi.

---

## 4. Multi-Version Rollout Notes

- **`26.4.1` (Primary default target)**: Full Windows + Linux RC matrix ready out of the box on JDK 25.
- **`26.3`, `26.2`, `26.1.2` (JDK 25)**: Ready via `--version=<ver>` (auto-discovers `.tools/buildtools-<ver>/` or `buildtools/`).
- **`1.21.11` (JDK 21, SpecialSource-remapped)**: All Bukkit-API & protocol release gates (`productionBootstrap`, `killSwitches`, `worldRoundTrip`, `crashRecovery`, `soak`, `piArm64Smoke`) use conditional Java 25 flags (`-XX:+UseCompactObjectHeaders` omitted on JDK 21) and run directly on JDK 21. Full `scripts/test.mjs` NMS verifier execution on `1.21.11` requires staged Mojang-mapped unit JAR overrides (`PILLOW_UNIT_JAR` / `SPIGOT_UNIT_JAR`) and remains a separate per-version step before promoting `1.21.11` to Stable.

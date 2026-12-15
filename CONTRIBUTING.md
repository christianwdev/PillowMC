# Contributing to PillowMC

Thank you for helping improve PillowMC! This guide covers our engineering standards, multi-version architecture, patch workflow, and review expectations so every change stays readable, safe, and easy to port across Minecraft versions.

---

## 1. Repository Layout & Multi-Version Rules

PillowMC targets multiple Minecraft versions (`1.21.11`, `26.1.2`, `26.2`, `26.3`, `26.4`, ...). Always put code in the **most reusable tier possible**:

| Tier | Directory | Allowed Imports | Applied To |
| --- | --- | --- | --- |
| **Shared API** | `common-api/src/main/java/` | Java stdlib + Bukkit/Spigot API only (**zero** `net.minecraft.*` or `org.bukkit.craftbukkit.*`) | `Spigot-API` across all versions |
| **Shared Server Core** | `common/src/main/java/` | Java stdlib + Bukkit API + other `common/` classes (**zero** version-coupled `net.minecraft.*`) | `Spigot-Server` across all versions |
| **Shared Mojang NMS** | `common-mojang/src/main/java/` | Java stdlib + Bukkit API + Mojang-mapped NMS shared across unobfuscated versions (`sharedGroups: ["mojang"]`) | `Spigot-Server` on Mojang-mapped versions |
| **Version-Specific Sources** | `versions/<ver>/src/main/java/` | Version-specific classes or explicit overrides declared in `versions/<ver>/version.json` | Single version |
| **Surgical Patches** | `versions/<ver>/patches/{api,spigot,vanilla}/` | Minimal unified diffs against upstream `stock-base` / decompiled Vanilla | Single version |

### Patch Hygiene
- Wrap all edits inside upstream Spigot-API, Spigot-Server, and Vanilla files with clear markers:
  ```java
  // PillowMC start - short description
  ...
  // PillowMC end
  ```
- Keep patches small and localized to avoid merge conflicts when porting forward (`26.4+`) or backward (`1.21.x`). Extract substantial logic into `common-api/`, `common/`, or `common-mojang/`.
- Never leave stray formatting diffs, unused imports, or debug logging in exported patches.

---

## 2. API Design & Compatibility Standards

1. **Drop-in Spigot Compatibility**: Never break existing Bukkit/Spigot binary or behavioral contracts.
2. **No `PaperConfig` Spoofing**: Never add fake `com.destroystokyo.paper.PaperConfig` or `io.papermc.paper.*` marker classes.
3. **Vanilla Gameplay Parity**: Optimization and DX changes must preserve Stock Vanilla/Spigot gameplay semantics by default.
4. **Zero Overhead When Unused**: New events must check `getHandlerList().getRegisteredListeners().length > 0` before constructing event instances or Bukkit wrappers on hot paths (tick loop, entity tracking, pickups).
5. **Nullability & Defensive Copies**: Annotate public APIs with `@NotNull`/`@Nullable`, validate parameters via `Preconditions.checkArgument`, and defensively copy mutable arrays/locations.
6. **Javadoc & Thread-Safety**: Document every public method, including thread-safety guarantees (primary-thread-only vs thread-safe) and return semantics (`null` cases, exception cases).
7. **Gentle Deprecation**: Do not remove public PillowMC APIs within a Minecraft major line. Deprecate with `@Deprecated(since = "...")` and a clear replacement in Javadoc.

---

## 3. Standard Development Workflow (26.3 Baseline)

1. **Apply patches & build**:
   ```powershell
   .\scripts\apply-patches.ps1 -BuildToolsDir .\buildtools -Version 26.3
   ```
2. **Edit & iterate** inside `buildtools\Spigot\Spigot-API` and `buildtools\Spigot\Spigot-Server` (or directly in `common-api/`, `common/`, `common-mojang/`), then rebuild with Maven or `apply-patches.ps1`.
3. **Export patches & sync original classes**:
   ```powershell
   .\scripts\export-patches.ps1 -BuildToolsDir .\buildtools -Version 26.3
   ```
4. **Update coverage map** in `versions/26.3/coverage.json` for every added, moved, or renamed file.
5. **Add or extend Java verifiers** under `scripts/tools/Verify*.java` and register them in `scripts/tests/unit.mjs` or `scripts/tests/integration.mjs`.
6. **Run required checks before opening a PR**:
   ```powershell
   node scripts/audit-report.mjs --all --check
   node scripts/test.mjs --version=26.3 --audit
   node --test scripts/tests/harness.test.mjs scripts/tests/site.test.mjs scripts/tests/versions.test.mjs benchmarks/capacity/metrics.test.mjs
   node scripts/test.mjs PaperApi DeveloperApi EventDispatch SafetyHardening LifecycleResilience
   ```

---

## 4. Pull Request Checklist

- [ ] Code placed in the highest reusable tier (`common-api/`, `common/`, `common-mojang/`) whenever possible.
- [ ] All upstream diffs wrapped with `// PillowMC start` / `// PillowMC end` and exported cleanly via `export-patches.ps1`.
- [ ] Zero `PaperConfig` spoofing and zero default gameplay parity regressions.
- [ ] Every new API method/event has Javadocs, `@NotNull`/`@Nullable`, validation, and live/unit verifier assertions.
- [ ] `node scripts/audit-report.mjs --all --check` passes with 0 errors across all active versions.
- [ ] All JS tests and affected Java regression suites pass cleanly.

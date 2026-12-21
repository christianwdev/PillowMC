# PillowMC Developer Experience (DX) Research, Audit & Roadmap

This document compiles community research on Minecraft plugin and server-fork developer pain points across **Spigot**, **Paper**, **Purpur**, and **Folia**, cross-references every gap against the PillowMC codebase (anchored on **Minecraft 26.3** as the benchmark target), and defines PillowMC's developer-experience architecture, API stability standards, and multi-version execution roadmap.

---

## 1. Community Pain-Point Research (Spigot, Paper, Purpur & Folia)

### 1.1 What Developers Need & Repeatedly Ask For
1. **Eliminating Legacy Bukkit/Spigot Boilerplate**
   - `ItemStack` meta edits require a verbose 5-line `getItemMeta() -> null check -> mutate -> setItemMeta()` ritual where forgetting `setItemMeta()` silently drops edits (`editMeta`, `editPersistentDataContainer`, `asOne`, `asQuantity`, `add`, `subtract`, `isEmpty`).
   - Binary `ItemStack` and `PersistentDataContainer` serialization (`serializeAsBytes` / `deserializeBytes`, `serializeToBytes` / `readFromBytes`) instead of slow YAML/Base64 hacks.
   - `Event.callEvent()` convenience method instead of repeating `Bukkit.getPluginManager().callEvent(e); if (!e.isCancelled()) ...`.
   - First-class `Server.getCommandMap()` so plugins can register commands dynamically without brittle reflection into `CraftServer.commandMap` or rigid `plugin.yml` entries.
   - `Server.isStopping()` and `Server.getMinecraftVersion()` so plugins stop regex-parsing `Bukkit.getBukkitVersion()` or guessing shutdown state during `onDisable()`.
2. **Zero-Allocation / O(1) World & Server Introspection**
   - Stock Spigot forces `world.getEntities().size()` (copies every entity in the world into an `ArrayList`) and `world.getLoadedChunks().length` (allocates an array of every chunk) just to count loaded objects.
   - Missing `World.getEntity(UUID)` (forcing a scan across all worlds via `Bukkit.getEntity(UUID)`), runtime `setViewDistance` / `setSimulationDistance`, and `Player.getClientBrandName()` / `Player.sendActionBar(...)`.
   - Missing entity spawn provenance (`Entity.fromMobSpawner()`, `Entity.getEntitySpawnReason()`, `Entity.getOrigin()`) needed by economy, anti-farm, RPG, and protection plugins.
3. **High-Value Missing Events**
   - **Tick lifecycle (`ServerTickStartEvent`, `ServerTickEndEvent`)**: Needed for deterministic per-tick batching, profilers, and physics/animation sync without scheduler drift.
   - **Post-respawn (`PlayerPostRespawnEvent`)**: `PlayerRespawnEvent` fires *before* the player is placed in the destination world/location, forcing almost every plugin to wrap follow-up logic in `runTaskLater(..., 1L)`.
   - **Experience pickup (`PlayerPickupExperienceEvent`)**: `PlayerExpChangeEvent` hides which `ExperienceOrb` was touched and cannot cancel the orb pickup cleanly.
   - **Entity world membership (`EntityAddToWorldEvent`, `EntityRemoveFromWorldEvent`)**: `EntitySpawnEvent` does not fire when chunks load/unload existing entities, forcing brittle chunk-load sweeps.
   - **Equipment/armor changes (`PlayerArmorChangeEvent`)**: Without a server hook, plugins must listen to 6+ inventory/interact/dispenser/death/break events and still miss edge cases.
4. **Fast Local Feedback Loop, Publishing & Live Diagnostics**
   - Slow edit -> build -> copy JAR -> restart -> login loops; `/reload` causes memory leaks and duplicate listeners.
   - Difficulty inspecting which plugin owns leaked listeners, runaway scheduler tasks, or main-thread lag spikes without installing extra heavy agents.
   - Needing a clean Maven/Gradle API dependency (`sources` + `javadocs`) rather than forcing plugin developers to run BuildTools locally.

### 1.2 What Developers Dislike Across Existing Forks
| Ecosystem | Primary Developer Frustration | PillowMC Counter-Principle |
| --- | --- | --- |
| **Spigot** | Slow API evolution; missing modern ergonomics (`getCommandMap`, `editMeta`, `getChunkAtAsync`, O(1) counts); forced NMS/reflection hacks. | Ship high-value, zero-boilerplate APIs with strict nullability and zero allocation overhead when unused. |
| **Paper** | Aggressive `@ScheduledForRemoval` breaking cycles; hard removal of runtime remapper breaking legacy plugins; confusion between `plugin.yml` vs `paper-plugin.yml`; heavy API duplication. | **Predictable API stability**: no breaking removals within a Minecraft major line; preserve full Spigot `plugin.yml` compatibility; zero bloated duplicate APIs. |
| **Purpur** | Unbounded gameplay toggles that silently alter vanilla mechanics and cause "works on Paper, breaks on Purpur" plugin support fatigue. | **Strict Vanilla/Spigot parity by default**: PillowMC optimizes performance and DX without mutating gameplay rules behind plugins' backs. |
| **Forks that spoof `PaperConfig`** | Forks that expose stub `PaperConfig` classes trick plugins into taking full-Paper codepaths (Adventure, Paper internals) and crashing at runtime. | **Never spoof `PaperConfig`**: verified by `VerifyPaperApi`. Standard Paper-signature methods are added cleanly on Bukkit interfaces; PillowMC-native APIs live cleanly under `dev.pillowmc.api.*`. |
| **Multi-version fork maintenance** | Duplicating patches across 5+ Minecraft versions creates rebase pain and silent drift. | **3-tier shared source core**: `common-api/` (pure Bukkit API) + `common/` (pure server Java) + `common-mojang/` (shared Mojang-mapped NMS) + minimal surgical per-version patches. |

---

## 2. Cross-Reference Against the PillowMC 26.3 Codebase

### 2.1 Existing Strengths Already in PillowMC
- **Multi-version foundation**: `versions.json`, `common-api/src/main/java/` (5 pure-Bukkit API classes), `common/src/main/java/` (10 pure-Java classes), `common-mojang/src/main/java/` (7 shared Mojang-mapped classes including unified `PillowMemoryGovernor` and `FastChunkDeserializer`), `versions/{26.4.1,26.3,26.2,26.1.2,1.21.11}/`, `scripts/scaffold-version.mjs`, and `scripts/merge-version.mjs`.
- **Zero-drift verification**: `scripts/audit-report.mjs --all --check` and `scripts/tests/coverage.mjs` enforce 100% file-to-verifier mapping across **1,864 files across all 5 active versions** (`408` on `26.4.1`, `402` on `26.3`, `353` on `26.2`, `353` on `26.1.2`, `348` on `1.21.11`) and **58 Java verifiers** (`83` test cases).
- **Fast boot & runtime**: 2.2x–4.7x faster boot (with zero-config POSIX Auto-AOT), AutoRAM, and `LambdaMetafactory` direct `@EventHandler` dispatch (2.02x faster single-listener dispatch with exact Spigot cancellation/timings/exception parity).
- **Paper Tier 1 async & TPS APIs**: `World.getChunkAtAsync*`, `Entity.teleportAsync`, `Server`/`Bukkit.getTPS()`, `getTickTimes()`, `getAverageTickTime()`, `getCurrentTick()` — all verified live in `VerifyPaperApi`.
- **Operations command suite**: `/pillow status|worlds|memory|doctor|config|dump|reload|aot|compact|pregen` in `common-mojang/src/main/java/org/spigotmc/PillowCommand.java`.

### 2.2 Identified DX Gaps in PillowMC (Cross-Referenced to Codebase)
| Priority | Gap | Codebase Evidence | Target Solution |
| --- | --- | --- | --- |
| **P0** | No shared `Spigot-API` original-source tier | `scripts/apply-patches.ps1` & `export-patches.ps1` only sync `common/` -> `Spigot-Server`; `Spigot-API` only supports `.patch` files. | Add opt-in `sharedApiSourceDirs` (`"common": "common-api/src/main/java"`) + per-version `sharedApiGroups` and `apiFeatures` across `versions.json`, `versions.mjs`, `apply-patches.ps1`, `export-patches.ps1`, `audit-report.mjs`, `coverage.mjs`, `merge-version.mjs`, `scaffold-version.mjs`, `versions.test.mjs`. |
| **P0** | Missing core zero-boilerplate Bukkit APIs | Inspected `Spigot-API` 26.3: `Server` lacks `getCommandMap()` (even though `CraftServer.getCommandMap()` already exists at line 2123!), `isStopping()`, `getMinecraftVersion()`. `Event` lacks `callEvent()`. `ItemStack` lacks `editMeta`, `editPersistentDataContainer`, `asOne`, `asQuantity`, `add`, `subtract`, `isEmpty`, `serializeAsBytes`, `deserializeBytes`. `PersistentDataContainer` lacks `serializeToBytes`, `readFromBytes`. | Implement cleanly on `Spigot-API` + `CraftBukkit` with JetBrains `@NotNull`/`@Nullable`, bounded transactional NBT decoding (2 MiB / depth limit), `DirtyCraftPersistentDataContainer` parity, and `VerifyDeveloperApi` live coverage. |
| **P0** | Missing fast world lookups/counts, dynamic view/sim distance, `Player.getClientBrandName()`, `Player.sendActionBar()`, and runtime feature detection | `CraftWorld` only exposes read-only `getViewDistance()`/`getSimulationDistance()`; `ServerboundCustomPayloadPacket` delivers inbound `minecraft:brand` as `DiscardedPayload` (dropped by `ServerCommonPacketListenerImpl`); plugins have no clean feature-detection API. | Expose `World.getEntity(UUID)`, `getPlayerCount()`, `getEntityCount()` (deferring `getChunkCount`/`getTileEntityCount` until exact full-chunk/tile counters exist), primary-thread `setViewDistance`/`setSimulationDistance` (`[2, 32]`, syncing chunk source + `spigotConfig` + client packets per-world), `Player.getClientBrandName()` (capturing bounded `minecraft:brand` across Configuration -> Play while preserving plugin messaging), `Player.sendActionBar(String)`, and `dev.pillowmc.api.PillowApi` capability detection. |
| **P1** | Missing high-value zero-overhead DX events | `MinecraftServer.tickServer`, `PlayerList.respawn`, and `ExperienceOrb.playerTouch` have clean single-site hooks; `ServerLevel.EntityCallbacks` runs inside live section iteration and requires a deferred queue design. | Ship final synchronous event classes under `dev.pillowmc.api.event.*` in `common-api/src/main/java/` (`ServerTickStartEvent`, `ServerTickEndEvent`, `PlayerPostRespawnEvent` filtered to genuine respawns, `PlayerPickupExperienceEvent` with per-orb reentrancy protection) with zero steady-state allocation when unused (`getRegisteredListeners().length != 0`). Defer entity world membership events and persistent spawn provenance to dedicated follow-up milestones. |
| **P1** | No live plugin inspector in `/pillow` | `PillowCommand.java` covers TPS/memory/worlds/config/pregen/compact, but has no `/pillow plugins [name]` command to inspect per-plugin registered listeners, pending/active scheduler tasks, dependencies, or leak signals. | Add `/pillow plugins [plugin]` (permission `pillowmc.status`) in `common-mojang/.../PillowCommand.java` and mirror to `versions/1.21.11/.../PillowCommand.java` using pure Bukkit APIs. |
| **P1** | No distinct `dev.pillowmc:pillowmc-api` artifact & Javadoc workflow | `apply-patches.ps1` only installs `org.spigotmc:spigot-api`; installing modified API under stock Spigot coordinates risks accidental Pillow-only compilation in stock Spigot plugins. | Add `scripts/install-api.ps1` publishing distinct `dev.pillowmc:pillowmc-api:<ver>` coordinates plus `-sources.jar` and `-javadoc.jar`, and add an API-only compilation verification step. |
| **P2** | Missing contributor process & stale doc paths | `docs/development.md` still references pre-multi-version `../patches/spigot` paths; no `CONTRIBUTING.md` or API stability contract exists. | Add `CONTRIBUTING.md`, API stability policy, and update `docs/development.md` links. |

---

## 3. Architectural Standards & API Stability Policy

1. **Zero `PaperConfig` Spoofing**: Never add stub `com.destroystokyo.paper.PaperConfig` or `io.papermc.paper.*` marker classes. Binary-compatible methods on `org.bukkit.*` interfaces are safe because plugins either compile against PillowMC/Paper or feature-detect the method directly. New PillowMC-defined classes and events live under `dev.pillowmc.api.*` (or carefully vetted standard API extensions — reviewed per-RFC).
2. **Zero Overhead When Unused**: Every new server-fired event MUST short-circuit with `if (MyEvent.getHandlerList().getRegisteredListeners().length > 0)` before allocating the event object or Bukkit wrappers.
3. **Strict Nullability, Validation & Defensive Copies**:
   - Annotate all new public API parameters and return types with `@NotNull` / `@Nullable`.
   - Validate arguments upfront via `Preconditions.checkArgument(...)` with clear messages.
   - Return defensive copies of mutable arrays/locations (`getOrigin()`, `getTPS()`, `getTickTimes()`).
   - Never expose raw mutable NMS internals through public API types.
4. **Main-Thread & Concurrency Contracts**:
   - Explicitly document thread-safety on every new method (primary-thread-only vs thread-safe).
   - Async operations must complete callbacks on the primary server thread unless explicitly documented otherwise.
5. **Version Reuse First**:
   - Pure Bukkit/Spigot API classes go into `common-api/src/main/java/` (enforced zero `net.minecraft.*` and zero `org.bukkit.craftbukkit.*` imports by `audit-report.mjs`).
   - Pure-Java server helpers go into `common/src/main/java/`.
   - Shared Mojang-mapped NMS utilities (like `PillowCommand`) go into `common-mojang/src/main/java/`.
   - Per-version patches in `versions/<ver>/patches/` must be minimal, surgical, and annotated with `// PillowMC start - <reason>` / `// PillowMC end`.
6. **Semantic Stability & Gentle Deprecation**:
   - Never delete or break a public PillowMC API signature within a Minecraft release line.
   - Any deprecated API must carry `@Deprecated(since = "...")` with a clear Javadoc migration target for at least one full major release cycle.
7. **100% Verification & Coverage**:
   - Every new API surface must be exercised by a deterministic Java verifier (`scripts/tools/Verify*.java`) running against a real server or isolated unit harness and mapped in `versions/<ver>/coverage.json`.

---

## 4. Phased Delivery Plan (26.3 Benchmark First)

- **Wave 0 — Multi-Version Reuse & Repo Standards**:
  - Add opt-in `sharedApiSourceDirs` (`"common": "common-api/src/main/java"`) + per-version `sharedApiGroups` and `apiFeatures` across `versions.json`, `scripts/versions.mjs`, `scripts/apply-patches.ps1`, `scripts/export-patches.ps1` (atomic staged export + approved-namespace original API sync), `scripts/audit-report.mjs` (Java 17 / zero-NMS / zero-CraftBukkit purity & FQCN check + live hash sync), `scripts/tests/coverage.mjs` (`skipVerifiers`-aware), `scripts/scaffold-version.mjs`, `scripts/merge-version.mjs`, and `scripts/tests/versions.test.mjs`.
  - Add `CONTRIBUTING.md` and refresh `docs/development.md` paths.
- **Wave 1A — Core Zero-Boilerplate Bukkit/Spigot DX APIs (26.3)**:
  - `dev.pillowmc.api.PillowApi` (capability & feature-detection API in `common-api/src/main/java/`).
  - `Server` / `Bukkit`: `getCommandMap()` (returning `CommandMap`, preserving covariant `SimpleCommandMap` on `CraftServer`), `isStopping()` (`!console.isRunning() || console.hasStopped()`), `getMinecraftVersion()` (`console.getServerVersion()`).
  - `Event`: non-final `callEvent()`.
  - `ItemStack`: `isEmpty()`, `asOne()`, `asQuantity(int)`, `add()`, `add(int)`, `subtract()`, `subtract(int)`, `editMeta(Consumer)`, `editMeta(Class, Consumer)`, `editPersistentDataContainer(Consumer)`.
  - `World`: `getEntity(UUID)`, `getPlayerCount()`, `getEntityCount()`, primary-thread `setViewDistance(int)` / `setSimulationDistance(int)` (`[2, 32]`, syncing chunk source + `spigotConfig` + per-world client packets).
  - `Player`: `getClientBrandName()` (bounded `minecraft:brand` capture across Configuration -> Play while preserving plugin messaging), `sendActionBar(String)`.
- **Wave 1B — Bounded Transactional Binary Serialization (26.3)**:
  - `ItemStack`: `serializeAsBytes()`, `ItemStack.deserializeBytes(byte[])` (compressed NBT + `DataVersion` + DataFixer upgrade + strict 2 MiB / bounded `NbtAccounter` limits).
  - `PersistentDataContainer`: `serializeToBytes()`, `readFromBytes(byte[])`, `readFromBytes(byte[], boolean)` (uncompressed named NBT, transactional validation before mutation, trailing-byte rejection, `DirtyCraftPersistentDataContainer` dirty-flag preservation).
- **Wave 2A — High-Value Zero-Overhead DX Events (26.3 + `common-api/`)**:
  - `dev.pillowmc.api.event.server.ServerTickStartEvent`, `ServerTickEndEvent`
  - `dev.pillowmc.api.event.player.PlayerPostRespawnEvent` (filtered to genuine respawns, excluding cross-world teleports)
  - `dev.pillowmc.api.event.player.PlayerPickupExperienceEvent` (`Cancellable`, per-orb reentrancy guard + post-event revalidation)
  - *(All event classes authored once in Java-17-compatible `common-api/src/main/java/` with zero steady-state allocation when unused.)*
- **Wave 3 — Live Plugin Diagnostics & Distinct API Artifact Tooling (26.3 + `common-mojang/`)**:
  - `/pillow plugins [plugin]` live inspector (listeners, pending/active scheduler tasks, plugin state, version, authors, dependencies, classloader, timings summary) in `common-mojang/.../PillowCommand.java` (mirrored to `versions/1.21.11/.../PillowCommand.java`).
  - `scripts/install-api.ps1` publishing distinct `dev.pillowmc:pillowmc-api:<ver>` coordinates with `-sources.jar` and `-javadoc.jar`, plus API-only classpath compilation verification.
  - Updated developer documentation on the [PillowMC Wiki](https://pillowmc.net/wiki/developers) and [Commands Reference](https://pillowmc.net/wiki/commands).
- **Wave 4 — Multi-Version Rollout (Completed across `26.4.1`, `26.3`, `26.2`, `26.1.2`, `1.21.11`) & Dedicated Follow-Up Milestones**:
  - **Completed:** Ported and verified all Wave 0–3 DX APIs (`common-api`, 13 API patches, bounded binary serialization, DX events, `/pillow plugins`, `install-api.ps1 -VerifyApiOnly`, and `VerifyDeveloperApi`) across all 5 active versions (`26.4.1`, `26.3`, `26.2`, `26.1.2`, `1.21.11`).
  - Dedicated follow-up milestones: persistent entity spawn provenance (`fromMobSpawner`/`getEntitySpawnReason`/`getOrigin`), queued safe entity membership events (`EntityAddToWorldEvent`/`EntityRemoveFromWorldEvent`), exact full-chunk/tile counters, `PlayerArmorChangeEvent`, and headless plugin test SDK.

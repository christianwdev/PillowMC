# PillowMC Security, Concurrency & Parity Auditor Guide

This document is the technical entry point for external engineers auditing PillowMC before deploying it as a drop-in Spigot replacement across all active versions (`26.4.1` default, `26.3`, `26.2`, `26.1.2`, and `1.21.11`).

## 1. Patch Layout & Zero-Drift Verification

PillowMC maintains clean, reproducible diffs against upstream Spigot and decompiled Vanilla for every active version:

| Directory | Contents | Verification |
| --- | --- | --- |
| `versions/<ver>/patches/api/` | Spigot-API additions (Paper Tier 1 async APIs & DX extensions) | `scripts/audit-report.mjs --all --check` |
| `versions/<ver>/patches/spigot/` | Patches on Spigot-modified server classes (diffed against `stock-base`) | `node scripts/test.mjs --audit` |
| `versions/<ver>/patches/vanilla/` | Patches on Vanilla server classes + ordered `manifest.txt` | `scripts/export-patches.ps1` |
| `common/` & `common-mojang/` & `versions/<ver>/src/` | Original PillowMC classes (synced byte-for-byte into `Spigot-Server`) | SHA-256 sync check in `audit-report.mjs` |
| `versions/<ver>/coverage.json` | 100% file-to-test-suite mapping across 22 subsystem groups | Enforced in PR CI (`fast-checks`) |

Run the auditor inventory report at any time (no JDK build required):

```bash
node scripts/test.mjs --audit
node scripts/audit-report.mjs --all --check
```

## 2. Core Concurrency, Memory & Lifecycle Invariants

### 2.1 Network Pipeline & Outbound Batching (`Connection.java`, `Varint21LengthFieldPrepender.java`, `CompressionDecoder.java`)
- **Tick-batch leaf lock (`tickBatchLock`)**: Only protects the in-progress tick packet array (`TICK_BATCH_CAP = 64`). It is never held while invoking Netty `channel.write*()`, listeners, or `disconnect()`. `volatile hasTickBatch` is cleared *after* publishing the batch to `outboundQueue` and incrementing `outboundWriteGen`.
- **Stalled-peer DoS immunity**: Off-event-loop pipeline changes (`setupCompression`, `setEncryptionKey`, `setupInboundProtocol`, `setupOutboundProtocol`) never block the main server thread for 5 seconds behind a stalled zero-window TCP peer awaiting a flushed listener callback (`awaitingListenerBarrier`). `drainOutboundQueue()` releases waiting pipeline barriers immediately upon entering `awaitingListenerBarrier` while preserving exact FIFO order in `outboundQueue`; a Dekker store-load check prevents missed wakeups.
- **Event-loop FIFO & disconnect safety**: Event-loop pipeline changes recheck `awaitingListenerBarrier || !outboundQueue.isEmpty()` after draining. Event-loop `disconnect()` appends `CLOSE_SENTINEL` when a barrier or drain is pending instead of prematurely closing the channel. `abortOutbound()` drains `outboundQueue` synchronously before `channel.close()` so a deadlocked event loop can never run late actions after timeout.
- **ProtocolLib / ViaVersion ABI**: `Varint21LengthFieldPrepender` extends `MessageToByteEncoder<ByteBuf>`, retains `encode(ctx, msg, out)`, and falls back to `super.write()` for custom subclasses. `CompressionDecoder.handlerRemoved0()` deterministically calls `inflater.end()`.

### 2.2 Chunk I/O, Region Storage & Native Scratch (`IOWorker.java`, `RegionFileStorage.java`, `RegionFile.java`, `IdleScratch.java`, `ChunkDeflater.java`, `FastChunkDeserializer.java`)
- **Zero post-close FD leaks**: `RegionFileStorage` enforces a `volatile closed` guard under `cacheLock`. `hasRegionFile()` inspects `regionCache` or `Files.isRegularFile()` without opening a `FileChannel`. `IOWorker` tracks `createOldDataForRegion`, `loadAsync`, `loadChunkDirectAsync`, and `scanChunk` under `activeReads` (`Phaser`) with `shutdownRequested` admission checks, and `submitThrowingTask()` uses `consecutiveExecutor.trySchedule()` so `synchronize()` can never strand a future during shutdown.
- **Failed-write read resilience**: When `storePrecompressed()` fails its supplier with no prior pending view, concurrent `loadAsync()`, `loadChunkDirectAsync()`, and `scanChunk()` fall back cleanly to intact on-disk data.
- **Native memory lifecycle**: `ReadScratch` / `WriteScratch` retain buffers for 60 idle epochs (60 seconds) and use a lock-free 4-state `AtomicInteger` (`IDLE -> IN_USE -> EVICT_PENDING -> CLOSED`) so `IdleScratch.sweep()` never blocks the main thread and never closes an in-use `Deflater`/`Inflater`/`Arena.ofShared()`. `ChunkDeflater` and `ChunkInflater` also register a `Cleaner` fallback in case a worker thread terminates abruptly.
- **Hostile NBT DoS protection**: `FastChunkDeserializer` bounds every list pre-sizing (`sections`, `block_ticks`, `fluid_ticks`, `PostProcessing`, `block_entities`, `entities`) against remaining wire bytes and mirrors Vanilla `NbtAccounter` byte and depth accounting.
- **Crash-safe Anvil space reclamation (`RegionFile.truncateTrailingSectorsLocked`, `RegionFile.compactFile`, `/pillow compact`)**: Best-effort trailing-sector truncation runs inline only on `DSYNC` channels (`sync=true`) or after `file.force(true)` in `flush()`/`close()`, and is disabled whenever `corruptSlots` is non-empty or a header repair failed. Online `.mca` defragmentation validates every live slot's 5-byte record header (compression version, declared length, sector fit, EOF bounds, and sector overlap), writes to a collision-free sibling temp file, fsyncs, closes the source handle, and replaces strictly via `ATOMIC_MOVE` (failing closed if unsupported). `RegionFileStorage.compactRegion()` fences only the target region key so unrelated regions keep reading in parallel, and `IOWorker.compactRegions()` tail-schedules one region at a time at `Priority.BACKGROUND` with O(1) future retention so `storePendingChunk()` never starves.

### 2.3 Chunk Generation, Tickets & World Unload (`ChunkGenerationTask.java`, `ChunkWorldgenLock.java`, `ServerChunkCache.java`, `ChunkMap.java`, `PillowCommand.java`)
- **Exceptional generation cleanup**: `ChunkGenerationTask` catches exceptional sibling futures and defers `releaseClaim()` onto `CompletableFuture.allOf(pending)` so `generationRefCount` never underflows while workers are in flight.
- **Stack-safe lock rejection**: `ChunkWorldgenLock.dispatchChain()` processes ready and rejected tasks iteratively (eliminating `StackOverflowError` during executor shutdown cascades) and trims empty maps.
- **Off-thread chunk map safety**: `ChunkMap.IncrementalVisibleChunkMap` read-locks off-thread lookups (`get`, `getOrDefault`, `containsKey`, `containsValue`, `size`, `isEmpty`) and returns read-locked snapshot copies for off-thread `values()`, `keySet()`, `long2ObjectEntrySet()`, and `clone()`.
- **Async chunk & teleport lifecycle**: `ServerChunkCache.getChunkAtAsync` releases `urgent` priority *before* removing the entry from `inFlightAsyncLoads` and completing outward futures. `CraftEntity.teleportAsync` enforces `CraftLivingEntity` `health == 0` rejection, `instanceof CraftWorld`, `RejectedExecutionException` handling, and inline main-thread execution while `ASYNC_LOAD` tickets remain held.
- **Pregen shutdown & unload safety**: `MinecraftServer.stopServer()` calls `PillowCommand.cancelAllOnShutdown()` before `while (chunkMap.hasWork())`. `PregenJob` synchronizes `pump()`, `onTileComplete()`, `releaseTickets()`, and `completeAfterFlush()`, and awaits trailing writes asynchronously on live servers.

### 2.4 Plugin & Ecosystem Compatibility Guards
- **Zero strong chunk pinning & lock-free section capability cache**: `CraftBlock` validates its single-tick `BlockState` cache against `level.pillowBlockChangeCount` (bumped on block mutations, `clearCache()`, `LevelChunk.unloadCallback()`, and `setLoaded(false)`) and `PalettedContainer.pillowMainThreadModVersion` — holding zero strong `PalettedContainer` references. `LevelChunkSection` packs its 16-bit `tagEpoch`, 37-bit `volatile states.pillowModVersion`, and 11 capability/valid bits into a single `volatile long cachedStateMeta` updated via `VarHandle` CAS, saving 56 bytes per section while preventing cross-capability and tag-reload races under concurrent worldgen neighbor reads. `ChunkAccess.BlockEntityPosMap` starts empty/single-entry chunks on tiny backing arrays and promotes straight to stock `Object2ObjectOpenHashMap`'s initial 32-slot table before a second insert (clamping shrink requests at 32) to preserve bit-for-bit iteration order.
- **Virtual dispatch & profiler preservation**: `SimplePluginManager` / `RegisteredListener` verify exact `RegisteredListener.class`, live `this.useTimings`, and `executor == pillowDirectExecutor` so reflective profiler wrappers are never bypassed. Custom subclasses of `ServerLevel`, `FriendlyByteBuf`, `WalkNodeEvaluator`, `LivingEntity`, `BlockBehaviour`, `FlowingFluid`, and `Entity` automatically route through Vanilla virtual dispatch via exact-class or `ClassValue<Boolean>` guards.
- **Collection ABI**: `CraftScheduler.pending` (`TaskMinHeap`) extends `AbstractQueue<CraftTask>` (`Queue` + `Iterable`, `PriorityQueue`-equivalent `forgetMeNot` iterator removal, automatic shrink); `ClientboundLevelChunkPacketData` keeps mutable `ArrayList` instances.

## 3. Running the Verification Suites

```bash
# Fast static & JS audit (< 5 seconds, no JDK build required)
node scripts/test.mjs --audit
node scripts/audit-report.mjs --check
node --test scripts/tests/harness.test.mjs scripts/tests/site.test.mjs benchmarks/capacity/metrics.test.mjs

# Core safety, fuzzing, concurrency & lifecycle suites (~45 seconds)
node scripts/test.mjs SafetyHardening LifecycleResilience ChunkIoWorldgenAudit LightingConcurrencyAudit GameplayPhysicsAudit StreamingChunkNbt

# Full Stock vs PillowMC behavioral parity & live server checks
node scripts/test.mjs CapacityWaves PaperApi EventDispatch Tracking Pregen Reload Runtime
```

# Linux Docker Benchmark Harness (Calcite 26.3 vs. PillowMC vs. Stock Spigot)

Reproducible Ubuntu 24.04 + Temurin JDK 25 LTS container harness for head-to-head worldgen benchmarking across:
- **Calcite 26.3** (`nightly-26.3` Linux x64 binary, built-in `pregen` with `--stage-times`)
- **PillowMC** (`ChunkBenchPlugin` in-memory worldgen + optional `Chunky-Bukkit 1.5.3` disk-save pregen)
- **Stock Spigot 26.3** (`ChunkBenchPlugin` baseline)

## Quick Start (Windows + Docker Desktop / Linux)

1. Build PillowMC and `ChunkBenchPlugin`, and keep your Stock Spigot 26.3 jar handy.
2. Run the rotating 3-pass suite (automatically stages jars, fetches Calcite `nightly-26.3` Linux x64 and Chunky `1.5.3` into the gitignored `assets/` directory, builds `pillowmc-bench:26.3`, and runs with `--tmpfs /work`):
   ```powershell
   .\benchmarks\docker\run_suite.ps1 `
     -PillowJar "path\to\spigot-pillow.jar" `
     -StockJar "path\to\spigot-26.3.jar"
   ```

## Benchmarking Notes & Accuracy Best Practices

- **Always use `--tmpfs /work` (enabled by default in `run_suite.ps1`):** Writing `.mca` region files to Docker's `overlay2` layer (especially inside Docker Desktop's WSL2 VHDX) stalls multi-threaded pregen and causes up to 2× variance. With `--tmpfs /work`, run-to-run jitter drops to `±0.3%–2.3%`.
- **WSL2 Hyper-V VM tax:** On Windows hosts using Docker Desktop (WSL2), Hyper-V adds ~8–30% overhead compared to bare-metal (hitting large-heap JVM runs harder than native binaries). For true bare-metal Linux comparisons, run the exact same `Dockerfile` and `run.py` on native Linux.
- **Process-tree CPU accounting:** `run.py` sums `/proc/<pid>/stat` across the entire process tree (handling Calcite's supervisor → server child architecture) over the measured window only, excluding server boot and warm-up.

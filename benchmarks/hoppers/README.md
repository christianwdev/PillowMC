# Hopper ticking

[Raw samples and build hashes](../results/hoppers_ryzen_9900x.json) · [Generation benchmarks](../README.md) · [PillowMC](../../README.md)

This test measures synchronized item transfers on a dedicated Ryzen 9 9900X. It uses the [benchmark from Calcite PR #134](https://github.com/ellipog/calcite/pull/134). All numbers below come from this machine. The chart in the upstream PR used a different CPU.

## Mixed workload

**Median milliseconds per tick** after warmup, lower is better. Each hopper starts with 64 stone and points down into its own barrel. The same 49 forced chunks also contain 768 cooking blocks, 256 pigs, 256 coal drops and 32 chest minecarts. No players are connected.

| Server | 10,000 hoppers | 50,000 hoppers | 100,000 hoppers |
| :--- | ---: | ---: | ---: |
| **PillowMC 26.3** | 1.00 | 1.16 | 1.47 |
| PillowMC 26.3 with shared cooldowns only | 1.17 | 1.45 | 1.94 |
| PillowMC 26.3 before batching | 1.94 | 7.38 | 19.20 |
| PillowMC 26.3 before hopper optimizations | 7.23 | 36.24 | 72.33 |
| Stock Spigot 26.3 | 7.48 | 34.63 | 71.16 |
| Vanilla 26.3 | 2.14 | 7.73 | 20.57 |
| Calcite 26.4 | 1.67 | 1.66 | 1.68 |

Each process warmed up for 128 ticks and reported five 64-tick sprint averages. Each run takes the median of those averages. The table reports the median across five fresh worlds per server at 100,000 hoppers for the current PillowMC and Calcite builds, and three each at 10,000 and 50,000. Earlier PillowMC builds used three runs each at 100,000 except the original baseline. The [raw samples](../results/hoppers_ryzen_9900x.json) give the run count for every cell.

| 100,000 hoppers | Run 1 | Run 2 | Run 3 | Run 4 | Run 5 |
| :--- | ---: | ---: | ---: | ---: | ---: |
| PillowMC 26.3 | 1.54 | 1.47 | 1.34 | 1.40 | 1.54 |
| Calcite 26.4 | 1.73 | 1.67 | 1.68 | 1.70 | 1.68 |

The 100,000-hopper field moved **5,700,000 stone** on every server. Six sprint completion ticks bring the elapsed game time to 454 ticks. Every barrel had 57 stone and every hopper retained seven. The [results](../results/hoppers_ryzen_9900x.json) include wall times with command waits and warmup. A sprint average can hide large synchronized spikes. These numbers cannot establish sustained TPS with players.

### Synchronized spikes

The server's final tick query covers the last 100 ticks. These are the medians of the reported percentiles across five runs for the current servers and three for each intermediate build. The units are milliseconds. The final build reduced spikes in synchronized smelting. Calcite still had a lower P95 and P99.

| 100,000 hoppers | P50 | P95 | P99 |
| :--- | ---: | ---: | ---: |
| **PillowMC 26.3** | 1.0 | 3.2 | 5.1 |
| PillowMC before the furnace change | 1.0 | 3.9 | 15.6 |
| PillowMC with shared cooldowns only | 1.0 | 7.3 | 15.5 |
| PillowMC before batching | 11.8 | 69.0 | 76.5 |
| Calcite 26.4 | 1.6 | 1.8 | 4.7 |

### How the servers differ

- Stock Spigot and PillowMC both completed 1,536 smelts. CraftBukkit initializes cooking through its start-smelt event and these recipes took 200 ticks each. Vanilla and Calcite completed 3,328 smelts. Their setup with input and fuel but no timer tags produced a result on the first tick and used shorter cycles for the smokers and blast furnaces. Compare PillowMC against stock Spigot for the closest match.
- Both Spigot builds used the same [test configuration and verifier](prepare_spigot.py). It raises the block-entity and entity time limits to 60,000 ms so slow spikes cannot quietly skip work under the default 50 ms budgets. Zero animal and miscellaneous activation ranges keep those entities active without players. The server defaults are unchanged.
- CraftBukkit ages item drops using wall time. The Spigot verifier bounds each age by the measured setup and sprint timestamps, with eight wall ticks of command latency tolerance. The original verifier requires exactly 454 game ticks on Vanilla and Calcite. Both check item contents, entity counts, pig movement, furnace inventory and all cooking timers. Initial stock and PillowMC probes failed the original cooking check and are excluded.

### When grouping applies

Both [Calcite](https://github.com/ellipog/calcite/pull/134) and PillowMC benefit from this synchronized layout. [PillowMC's ticker](../../src/main/java/net/minecraft/world/level/block/entity/HopperBatch.java) shares a cooldown across consecutive runs of at least 40 enabled downward hoppers. Each eligible hopper transfers one item from its first slot into its own barrel. Empty hoppers can also share intake checks.

For stacks decoded from world data that have never been exposed, the group records a shared transfer count. Saves calculate the exact current quantity on each side. A live read or replacement applies the pending counts before returning a stack. A stack already held by a caller receives individual updates throughout. The shared count stops before the source empties or another destination slot is needed.

The ordinary Spigot path handles inventory search and move listeners, possible comparator updates, blocked intakes, nearby items or container entities, and transfers that need another slot. A failed check midway through a run leaves the completed prefix intact and resumes at the first unprocessed hopper. The benchmark uses no plugins. Small builds, unsynchronized farms and servers with inventory listeners can see very different results.

The [furnace patch](../../patches/spigot/0026-AbstractFurnaceBlockEntity.patch) avoids constructing Bukkit recipes and event objects when no one is listening. It keeps the recipe's Spigot cooking time and uses the original event path for listeners. Modified output components still go through Bukkit conversion. The intermediate build with shared counts and the original furnace code measured 1.57 ms/tick across three 100,000-hopper runs.

## Hopper-only control

The same harness first ticks an empty field, then replaces the hoppers and times the active field. This removes the cooking blocks, pigs, coal and minecarts. The original check for all 100,000 pairs runs on each server.

| Server | Empty, ms/tick | Active, ms/tick |
| :--- | ---: | ---: |
| **PillowMC 26.3** | 0.71 | 0.25 |
| PillowMC 26.3 repeat | 0.72 | 0.25 |
| PillowMC with shared cooldowns only | 0.68 | 0.84 |
| PillowMC with shared cooldowns only, repeat | 0.82 | 0.65 |
| PillowMC 26.3 before batching | 17.61 | 14.49 |
| PillowMC 26.3 before batching, repeat | 15.02 | 15.90 |
| PillowMC 26.3 before hopper optimizations | 18.23 | 67.33 |
| Stock Spigot 26.3 | 15.60 | 68.97 |
| Vanilla 26.3 | 16.95 | 14.27 |
| Calcite 26.4 | 0.07 | 0.07 |

The control isolates the cost of the field. Calcite retains a substantial lead here. PillowMC still checks for pickups and new inventories above idle hoppers each tick, and checks each active pair for changed inputs and loot tables on transfer ticks.

## Reproduce

The host ran Ubuntu 24.04.2 and Temurin 25.0.5.1+2. Each process had logical CPUs 0–6. The Java heap limit was 4 GiB. The server processes ran sequentially in fresh directories. Use a machine with at least seven available logical CPUs or adjust the CPU list.

Use [Calx 0.1.0-nightly.202612120234](https://github.com/ellipog/calx/releases/tag/v0.1.0-nightly.202612120234), Python 3 and JDK 25 on Linux. Start in the PillowMC repository with the paths below set to your own builds and an existing EULA file. The [Minecraft EULA](https://www.minecraft.net/eula) applies. Use a new work directory on every invocation.

```bash
set -euo pipefail
repo=$PWD
root=$(mktemp -d)
pillow=/absolute/path/to/pillow.jar
stock=/absolute/path/to/spigot-26.3.jar
vanilla=/absolute/path/to/vanilla-26.3.jar
eula=/absolute/path/to/eula.txt
git clone https://github.com/ellipog/calcite.git "$root/source"
cd "$root/source"
git checkout --detach da1908fd63015db7f8dbd1fdf29bfcf412639553
python3 "$repo/benchmarks/hoppers/prepare_spigot.py"
calx build --release src/calcite.calx -o "$root/calcite"
calx build --release bench/hoppers.calx -o "$root/hoppers"
calx build --release bench/spigot.calx -o "$root/spigot"

measure_field() {
  local driver=$1 server=$2 label=$3 layers=$4
  shift 4
  taskset -c 0-6 "$root/$driver" --server "$server" --dir "$root/$label" \
    --eula-file "$eula" --layers "$layers" "$@" | tee "$root/$label.log"
}
for layers in 1 5 10; do
  measure_field spigot "$stock" "stock-$layers" "$layers" --mixed
  measure_field spigot "$pillow" "pillow-$layers" "$layers" --mixed
  measure_field hoppers "$vanilla" "vanilla-$layers" "$layers" --mixed
  measure_field hoppers "$root/calcite" "calcite-$layers" "$layers" --mixed
done
for layers in 1 5 10; do
  for repeat in b c; do
    measure_field spigot "$pillow" "pillow-$layers-$repeat" "$layers" --mixed
    measure_field hoppers "$root/calcite" "calcite-$layers-$repeat" "$layers" --mixed
  done
done
for repeat in d e; do
  measure_field spigot "$pillow" "pillow-10-$repeat" 10 --mixed
  measure_field hoppers "$root/calcite" "calcite-10-$repeat" 10 --mixed
done
measure_field spigot "$pillow" pickups 1 --mixed --feed
measure_field spigot "$pillow" hopper-only 10
measure_field spigot "$pillow" hopper-only-repeat 10
```

Use the same function without `--mixed` for each server's hopper-only control. The built-in verifier reads saved worlds after shutdown. Only a successful exit with the final verified pair count qualifies. The additional 10,000-hopper run verified all 256 extra coal pickups and 570,000 stone transfers.

## Plugin checks

The [integration plugin](../../scripts/tools/VerifyHopperEvents.java) tests transfers before registration, cancellation, search redirection, item replacement, listener removal, cooldown, full and partially full destinations, and comparator updates within and across chunk boundaries. The [grouped hopper test](../../scripts/tools/VerifyHopperBatches.java) exercises 100 hoppers at a time. It checks saved cooldowns, changes to live stacks, slot and barrel replacements, late listener registration, redstone, newly placed inventories and dropped items. It also saves both inventories mid-run, tests retained references and full stacks, and verifies furnace cancellation, custom cooking times and output replacement. Both plugins change blocks and shut down the server. Use each alone in a fresh flat world with the default Spigot hopper settings.

Compile against a Spigot 26.3 server that has already extracted its bundled libraries. From the PillowMC root, supply the absolute path to its `bundler` directory.

```bash
bundle=/absolute/path/to/bundler
for plugin in VerifyHopperEvents VerifyHopperBatches; do
  classes=$(mktemp -d)
  javac -proc:none --release 25 -cp "$bundle/versions/*:$bundle/libraries/*" \
    -d "$classes" "scripts/tools/$plugin.java"
  printf '%s\n' 'name: VerifyHoppers' "main: dev.pillowmc.test.$plugin" \
    'version: 1.0' "api-version: '26.1'" > "$classes/plugin.yml"
  jar cf "$classes.jar" -C "$classes" .
  echo "$plugin $classes.jar"
done
```

Run each plugin separately on both stock Spigot and PillowMC. For the grouped test on PillowMC, add `-Dpillow.test.expectBatch=true` before `-jar` to require proof that the optimized path ran. The success markers are `HOPPER_CHECK_OK` and `BATCH_CHECK_OK 5235`. Both servers passed both checks.

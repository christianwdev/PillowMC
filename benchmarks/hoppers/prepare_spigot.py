#!/usr/bin/env python3
"""Generate the Spigot verifier alongside Calcite's pinned benchmark source.

Run from an upstream checkout at da1908fd63015db7f8dbd1fdf29bfcf412639553.
Only the test configuration and post-run expectations differ. The upstream MIT
license and notice remain in the checkout. See README.md for the stock controls.
"""
import hashlib
from pathlib import Path

path = Path("bench/hoppers.calx")
if hashlib.sha256(path.read_bytes()).hexdigest() != "fd4539700d1bec463812d1fec60aac6907d1521ac60ffd4bd6782cbc90efb0e6":
    raise SystemExit("Unexpected upstream harness. Check the pinned Calcite revision.")
s = path.read_text()


def edit(before, after):
    global s
    if s.count(before) != 1:
        raise ValueError(before)
    s = s.replace(before, after)


# Keep the two Spigot implementations ticking the whole field, even without players.
edit('    let cmd = if is_jar {', r'''    write_file(path.join(dir.copy(), "spigot.yml"), String("config-version: 12\nworld-settings:\n  default:\n    max-tick-time:\n      tile: 60000\n      entity: 60000\n    entity-activation-range:\n      animals: 0\n      misc: 0\n"))
    let cmd = if is_jar {''')

# CraftBukkit's start event sets 200 ticks on all three recipes. Burn times still
# use the furnace-specific duration. Check the complete inventory and all timers.
edit('let made = 1 + (elapsed_ticks - 1) / duration', 'let made = elapsed_ticks / 200')
edit('i64((elapsed_ticks - 1) % duration)', 'i64(elapsed_ticks % 200)')
edit('let want_total = i64(duration)', 'let want_total = 200i64')

# ItemEntity ages by wall time in CraftBukkit. Bound possible spawn times by
# setup and phase start, with eight wall ticks for command/reporting latency.
edit('fn verify_entities(dir: String, elapsed: i64)', 'fn verify_entities(dir: String, earliest: i64, latest: i64)')
edit('if entity.get("Age")!.as_int()! != elapsed or', '''let age = entity.get("Age")!.as_int()!
                if age < earliest or age > latest or''')
edit('expected one coal aged {elapsed} ticks', 'expected one coal aged {earliest}..{latest} wall ticks, got {age}')
edit('coal aged {elapsed} ticks', 'coal with verified wall-clock ages')
edit('    var active_elapsed: i64 = 0', '''    var active_elapsed: i64 = 0
    var setup_ms = now_ms()
    var begin_ms = now_ms()
    var end_ms = now_ms()''')
edit('            setup_mixed(mut s,', '''            setup_ms = now_ms()
            setup_mixed(mut s,''')
edit('        let res = run_phase(', '''        begin_ms = now_ms()
        let res = run_phase(''')
edit('            active_elapsed = res.elapsed_ticks', '''            active_elapsed = res.elapsed_ticks
            end_ms = now_ms()''')
edit('verify_entities(dir, active_elapsed)', 'verify_entities(dir, (end_ms - begin_ms) / 50 - 8, (end_ms - setup_ms) / 50 + 8)')

out = Path("bench/spigot.calx")
with out.open("x") as f:
    f.write(s.replace("module bench.hoppers", "module bench.spigot"))

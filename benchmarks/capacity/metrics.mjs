import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

export const limits = {tps:19.8, p95ms:50, min100tps:19};
export const plugins = ['WorldEdit','WorldGuard','GriefPrevention','Multiverse-Core','PlaceholderAPI','LuckPerms','CoreProtect'];

export function stackPlugins(stack = 'core') {
  if (stack === 'core') return plugins;
  assert.equal(stack, 'full', 'Choose --stack=core or --stack=full');
  const extra = JSON.parse(readFileSync(new URL('./full.lock.json',import.meta.url),'utf8'));
  return [...plugins,...Object.keys(extra)];
}

export function checkShutdown(output) {
  // A plugin can request a save during startup. Only the final shutdown counts.
  const completed = output.lastIndexOf('CAPACITY_OK ');
  const stopped = output.lastIndexOf('Stopping server');
  assert.ok(completed >= 0 && stopped > completed, 'Missing shutdown after measurement');
  assert.match(output.slice(stopped), /Saving chunks for level .*minecraft:overworld/);
}

export function workload(mode, players) {
  assert.ok(['smoke','calibration','capacity'].includes(mode), 'Unknown trial mode');
  assert.ok(Number.isInteger(players) && players >= 4 && players <= 256 && players % 4 === 0,
    'Use groups of four players, 4 through 256');
  if (mode === 'smoke') return {players, warmup:100, ticks:100};
  return {players, warmup:300, ticks:mode === 'calibration' ? 300 : 1200};
}

export function validateCircuits(profiles, circuits) {
  if (profiles.includes('stress')) {
    assert.ok(Number.isInteger(circuits) && circuits >= 1 && circuits <= 160, 'Use 1 to 160 circuits per station');
  } else assert.equal(circuits, undefined, 'Circuits require the stress profile');
}

// A concentration warning is diagnostic. Faster future builds can shift the
// distribution without changing the fixed workload or its acceptance criteria.
export function sampleMix(samples) {
  const groups = ['chunksAndNetwork','edits','entities','hoppers','other','pluginCalls','redstone','scans','scheduler'];
  const entries = Object.entries(samples);
  assert.ok(entries.every(([key,n]) => groups.includes(key) && Number.isSafeInteger(n) && n>0));
  const total = entries.reduce((sum,[,n])=>sum+n,0);
  assert.ok(total>0,'Empty profile');
  const shares = Object.fromEntries(entries.map(([k,n])=>[k,n/total]));
  const largest = Math.max(...Object.values(shares));
  const substantial = entries.filter(([k])=>k!=='other' && shares[k]>=.1).length;
  return {total,shares,largest,substantial,distributed:total>=1000 && largest<=.4 && substantial>=4};
}

export function validateFeeders(players, ticks, stations, transferred) {
  assert.ok(Array.isArray(stations) && stations.length===players/4, 'Missing farm stations');
  let total=0;
  for (const bins of stations) {
    assert.ok(Array.isArray(bins) && bins.length===513, 'Missing hopper counts');
    for (const items of bins) {
      assert.ok(Number.isSafeInteger(items) && items>=ticks/10, 'Individual hopper below 80% of nominal');
      total+=items;
    }
  }
  assert.equal(total,transferred,'Hopper totals disagree');
}

export function validateWork({players, ticks, warmup, profile, circuits, stack}, work, moves, clients) {
  assert.ok(['mixed','heavy','stress','balanced'].includes(profile));
  validateCircuits([profile], circuits);
  const groups = players / 4;
  const heavy = profile !== 'mixed';
  const balanced = profile === 'balanced';
  const jobs = groups * ticks / (circuits || balanced ? 1 : heavy ? 5 : 100);
  const edges = groups * ticks * (balanced ? 2 : circuits ?? 0);
  assert.equal(work.scans, balanced ? players*ticks : undefined, 'Farm scans');
  assert.equal(work.hoppers, balanced ? groups*513 : undefined, 'Hopper count');
  const full = stack === 'full';
  const actions = players*ticks/20;
  for (const [key, value] of Object.entries({payments:actions, skillXp:actions, questChecks:actions,
    tabUpdates:actions, holograms:groups*ticks/20, menus:players*ticks/100})) {
    assert.equal(work[key], full ? value : undefined, 'Unexpected '+key+' count');
  }
  if (balanced || circuits || work.edges !== undefined) assert.equal(work.edges, edges, 'Circuit transitions');
  if (balanced || circuits || work.pigs !== undefined) assert.equal(work.pigs, groups * (balanced ? 128 : circuits ? 48 : 6), 'Farm mobs');
  for (const [key, value] of Object.entries({players, ticks, hits:groups*ticks/20, pulses:groups*ticks/20,
    queries:players*ticks/(heavy ? 1 : 20) + (balanced ? 0 : edges), edits:jobs*(balanced ? 512 : 64), logs:jobs*2})) {
    assert.equal(work[key], value, 'Unexpected ' + key + ' count, got ' + work[key] + ' expected ' + value);
  }
  for (const key of ['transferred','generated','bytes']) assert.ok(Number.isSafeInteger(work[key]) && work[key] > 0, key);
  if (work.threadCpuNs !== undefined || work.processCpuNs !== undefined) {
    for (const key of ['threadCpuNs','processCpuNs']) assert.ok(Number.isSafeInteger(work[key]) && work[key] > 0, key);
  }
  assert.ok(work.transferred >= (work.hoppers ?? groups) * Math.floor(ticks / 10), 'Farm throughput fell below 80% of nominal');
  assert.equal(moves.length, players);
  assert.equal(clients.length, players);
  for (let i = 0; i < players; i++) {
    const client = clients[i];
    assert.equal(client.sent, ticks + warmup, 'Missing input pulse for player ' + i);
    assert.ok(Number.isInteger(moves[i]) && moves[i] >= ticks * 0.9, 'Insufficient movement for player ' + i);
    assert.ok([client.chunks, client.batches, client.streamed].every(Number.isSafeInteger));
    assert.ok(client.chunks >= client.batches && client.batches > 0 && client.streamed >= 0 && client.streamed <= client.chunks,
      'Inconsistent chunk traffic for player ' + i);
    if (i % 4 === 0) assert.ok(client.streamed > 0, 'No exploration packets for player ' + i);
  }
}

export function summarize(rows, ticks) {
  assert.equal(rows.length, ticks);
  assert.ok(ticks >= 100 && ticks % 100 === 0);
  let elapsed = 0, window = 0, worst = 0;
  const times = rows.map((row, i) => {
    assert.equal(row.length, 2);
    for (const value of row) assert.ok(Number.isSafeInteger(value) && value > 0, 'Invalid tick ' + i);
    elapsed += row[1];
    window += row[1];
    if (i >= 100) window -= rows[i - 100][1];
    if (i >= 99) worst = Math.max(worst, window);
    return row[0] / 1e6;
  }).sort((a,b) => a-b);
  const pct = p => times[Math.ceil(ticks * p) - 1];
  const tps = Math.min(20, ticks * 1e9 / elapsed);
  const min100tps = Math.min(20, 100 * 1e9 / worst);
  const p95ms = pct(0.95);
  return {elapsedNs:elapsed, tps, min100tps, p50ms:pct(0.5), p95ms, p99ms:pct(0.99), maxMs:times.at(-1),
    over50ms:times.filter(x => x > 50).length,
    pass:tps >= limits.tps && p95ms <= limits.p95ms && min100tps >= limits.min100tps};
}

// Never extrapolate beyond tested steps or skip a failed rung.
export function capacity(levels, trials, repeats) {
  assert.ok(repeats >= 3 && levels.length > 0);
  assert.equal(trials.length, levels.length * repeats);
  let sustainedThrough = null, firstMiss = null;
  for (const players of levels) {
    const batch = trials.filter(t => t.players === players);
    assert.deepEqual(batch.map(t => t.round).sort((a,b) => a-b), Array.from({length:repeats}, (_,i) => i+1));
    for (const t of batch) {
      assert.equal(t.ticks, 1200);
      assert.equal(t.warmup, 300);
      assert.equal(typeof t.metrics.pass, 'boolean');
    }
    if (!batch.every(t => t.metrics.pass)) firstMiss ??= players;
    if (!firstMiss) sustainedThrough = players;
  }
  return {sustainedThrough, firstMiss};
}

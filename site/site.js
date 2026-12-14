const byId = id => document.getElementById(id);
const results = JSON.parse(byId('results').textContent);
const number = (value, digits = 0) => value.toLocaleString('en-US', {
  minimumFractionDigits: digits, maximumFractionDigits: digits
});

function chart(target, values, labels, digits) {
  const max = Math.max(...Object.keys(labels).map(key => values[key]));
  const rows = Object.entries(labels).map(([key, label]) => {
    const row = document.createElement('div');
    row.className = 'row ' + key;
    const title = document.createElement('span');
    title.textContent = label;
    const bar = document.createElement('span');
    bar.className = 'bar';
    bar.style.width = (100 * values[key] / max) + '%';
    const value = document.createElement('strong');
    value.textContent = number(values[key], digits);
    row.append(title, bar, value);
    return row;
  });
  byId(target).replaceChildren(...rows);
}

function selected(key) {
  return document.querySelector('[data-' + key + '][aria-pressed="true"]').dataset[key];
}

function setMetric(id, label, hintText) {
  const hint = document.createElement('span');
  hint.textContent = hintText;
  byId(id).replaceChildren(label, hint);
}

// --- Downloads & Launch Command Builder ---
const catalog = JSON.parse(byId('catalog').textContent);
let version = catalog.versions[0];
let releases;

function updateLaunch() {
  const platform = selected('platform');
  const native = byId('native').checked;
  const {launch, setup} = launchCommands({platform, native, jar:version.jar,
    heap:selected('heap'), profile:selected('profile')});
  byId('jar-name').textContent = version.jar;
  byId('launch-command').textContent = launch;
  byId('setup-command').textContent = setup;
  byId('setup').hidden = !setup;
  byId('library-note').hidden = !native;
  byId('chmod').hidden = platform === 'windows';
  byId('helper').href = catalog.helpers[platform];
  byId('helper').textContent = catalog.helpers[platform].split('/').at(-1);
}

function copyButton(button, target) {
  const label = button.textContent;
  let timer;
  button.onclick = async () => {
    clearTimeout(timer);
    try {
      await navigator.clipboard.writeText(target.textContent);
      button.textContent = 'Copied!';
    } catch {
      target.hidden = false;
      window.getSelection()?.selectAllChildren(target);
      button.textContent = 'Copy manually';
    }
    timer = setTimeout(() => button.textContent = label, 1800);
  };
}

function link(href, text) {
  const anchor = document.createElement('a');
  anchor.href = href;
  anchor.textContent = text;
  return anchor;
}

function updateBuilds() {
  const builds = publishedBuilds(releases || [], catalog.repo, version);
  const {latest, minecraft, java} = version;
  byId('release-status').textContent = 'Java ' + java + ' · ' + (builds.length ? 'Published builds'
    : releases === undefined ? 'Checking releases…' : releases === null ? 'Release list unavailable' : 'No matching JARs in recent releases');
  byId('fallback').hidden = builds.length > 0;
  byId('release-table').hidden = !builds.length;
  byId('source-build').replaceChildren(latest.branch + ' · ',
    link('https://github.com/' + catalog.repo + '/commit/' + latest.commit, latest.commit), ' · ' + latest.date);
  byId('instructions').textContent = latest.instructions;
  byId('source-link').href = latest.source;
  byId('release-link').href = catalog.releases;
  byId('workflow').href = catalog.workflow;
  const body = byId('release-rows');
  body.replaceChildren();
  for (const build of builds) {
    const row = body.insertRow();
    row.insertCell().textContent = build.tag + (build.prerelease ? ' (pre-release)' : '');
    row.insertCell().textContent = build.date;
    row.insertCell().textContent = minecraft;
    row.insertCell().append(link(build.history, build.commit?.slice(0,7) || 'View tag'));
    const checksum = row.insertCell();
    if (build.sha) {
      const button = document.createElement('button');
      button.textContent = 'Copy SHA-256';
      const hash = document.createElement('code');
      hash.hidden = true;
      hash.textContent = build.sha;
      copyButton(button, hash);
      checksum.append(button, hash);
    } else if (build.checksum) checksum.append(link(build.checksum, 'Checksum'));
    else checksum.textContent = 'Unavailable';
    row.insertCell().append(link(build.changelog, 'Changelog'));
    const download = link(build.download, 'Download .jar');
    download.className = 'button primary';
    row.insertCell().append(download);
  }
}

async function loadReleases() {
  try {
    const response = await fetch('https://api.github.com/repos/' + catalog.repo + '/releases?per_page=8',
      {signal:AbortSignal.timeout(8000)});
    if (!response.ok) throw new Error('Releases unavailable');
    const payload = await response.json();
    releases = Array.isArray(payload) ? payload : null;
  } catch {
    releases = null;
  }
  updateBuilds();
}

for (const item of catalog.versions) {
  const button = document.createElement('button');
  button.dataset.version = item.minecraft;
  button.setAttribute('aria-pressed', String(item === version));
  button.textContent = 'Minecraft ' + item.minecraft;
  byId('versions').append(button);
}
for (const button of document.querySelectorAll('[data-copy]')) copyButton(button, byId(button.dataset.copy));
byId('native').onchange = updateLaunch;
updateLaunch();
byId('launch').hidden = false;
updateBuilds();
loadReleases();

// --- Raspberry Pi 4 ARM64 Showcase ---
function updatePi() {
  const mode = selected('pi');
  const isGen = mode === 'gen';
  byId('pi-phases').hidden = isGen;
  if (isGen) {
    setMetric('pi-metric', 'Saved chunks per second', '↑ Higher is better');
    chart('pi-chart', results.pi4.genCps, {
      pillow: 'PillowMC (Vector)',
      scalar: 'PillowMC (Scalar)',
      stock: 'Stock Spigot 26.3'
    }, 2);
    byId('pi-note').textContent = '625 chunks on Raspberry Pi 4 (4× Cortex-A72, -Xmx1G) · PillowMC finished in 36.37 s vs Stock Spigot 147.86 s (4.07× faster); Scalar mode peaks at 1,042.4 MiB RSS vs 1,340.6 MiB Stock.';
    byId('pi4-poster').href = 'pillowmc-pi4.svg';
  } else {
    const phase = selected('piphase');
    const stageNames = { idle: 'Idle after startup', 1024: '1,024 chunks loaded', released: 'After unloading chunks', peak: 'Peak RSS across full run' };
    setMetric('pi-metric', 'Process RSS in MiB', '↓ Lower is better');
    chart('pi-chart', results.pi4[mode][phase], {
      pillow: 'PillowMC Wave V',
      stock: 'Stock Spigot 26.3'
    }, 1);
    const profileLabel = mode === 'ram1g' ? '-Xmx1G G1GC + CompactObjectHeaders' : '-Xms96M -Xmx512M SerialGC + CompactObjectHeaders';
    byId('pi-note').textContent = stageNames[phase] + ' · Raspberry Pi 4 ARM64 · ' + profileLabel + ' · 0.0 MiB swap used.';
    byId('pi4-poster').href = 'pillowmc-pi4-memory.svg';
  }
}

// --- World Generation (Paper + C2ME baselines) ---
function updateWorld() {
  const cpu = selected('cpu');
  const phase = selected('phase');
  chart('world-chart', results.world[cpu][phase], {
    pillow: 'PillowMC',
    paper: 'Paper + Chunky',
    c2me: 'Fabric + C2ME + Chunky'
  }, 1);
  const area = {
    first: 'First area after spawn warmup',
    sustained: 'Three sustained areas after warmup',
    all: 'All four measured areas in each pass'
  };
  byId('world-note').textContent = area[phase] + ' · Two passes · ' +
    (cpu === 'one' ? '32' : '64') + '-chunk radius · Save flush included · Ryzen 9 9900X';
}

// --- Server Memory (Vanilla, Stock Spigot, Paper) ---
function updateMemory() {
  const mode = selected('study');
  const live = mode === 'live';
  const standard = mode === 'memory';
  const phases = standard ? results.memory : results.budget[mode];
  const partial = document.querySelector('[data-memory="256"]');
  partial.hidden = live;
  if (live && selected('memory') === '256') {
    partial.setAttribute('aria-pressed', 'false');
    document.querySelector('[data-memory="1024"]').setAttribute('aria-pressed', 'true');
  }
  const phase = selected('memory');
  const jvms = { pillow: 'PillowMC', vanilla: 'Vanilla 26.3', spigot: 'Stock Spigot' };
  const labels = standard ? { ...jvms, paper: 'Paper' } : jvms;
  chart('memory-chart', phases[phase], labels, 2);
  const stage = { idle: 'Idle after startup', 256: '256 targets', 1024: '1,024 targets', released: 'After release' };
  const cpu = mode === 'small' ? '2 logical CPUs' : '24 logical CPUs';
  byId('memory-note').textContent = stage[phase] + ' · ' + cpu + ' · Median of three starts · Same saved Vanilla world';
  byId('memory-metric').textContent = live ? 'Live Java heap in MiB' : 'Process tree PSS in MiB';
  byId('memory-method').textContent = live
    ? 'Measured right after a full GC—counts only reachable Java objects. All three servers released every target chunk and retained zero chunk sections.'
    : (standard ? 'Each JVM ran with -Xms512M -Xmx4G on the same saved Vanilla world with no forced collections.'
      : mode === 'elastic' ? 'All three JVMs used the same 96 MiB initial heap, 4 GiB limit, periodic G1 collections, and four glibc arenas.'
      : 'All three JVMs used the same Linux 96 MiB initial heap, 512 MiB limit, and periodic G1 collections on two logical CPUs.');
  byId('memory-poster').href = 'pillowmc-' + mode + '.svg';
  byId('memory-data').href = 'https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/' + mode + '_ryzen_9900x.json';
}

// --- Hoppers (PillowMC vs Vanilla vs Stock Spigot) ---
function updateHoppers() {
  const count = Number(selected('count'));
  chart('hopper-chart', results.hopper[count], {
    pillow: 'PillowMC 26.3',
    vanilla: 'Vanilla 26.3',
    stock: 'Stock Spigot 26.3'
  }, 2);
  byId('hopper-note').textContent = number(count) + ' active hoppers · ' +
    number(count * 57) + ' items moved · 768 cooking blocks & 544 entities across 49 chunks · Ryzen 9 9900X';
}

// --- Unified Subsystem Explorer ---
const subState = {
  sub: 'tracking',
  viewers: '12', load: 'tick50',
  mobs: 'tick50',
  events: 'listeners', wires: 'time',
  dispatch: 'multi',
  packets: '1',
  compression: 'rate',
  startup: 'many', stage: 'ready'
};

function makeSeg(label, options, stateKey) {
  const group = document.createElement('div');
  group.className = 'segments';
  group.setAttribute('role', 'group');
  group.setAttribute('aria-label', label);
  for (const [val, text] of options) {
    const btn = document.createElement('button');
    btn.textContent = text;
    btn.setAttribute('aria-pressed', String(subState[stateKey] === val));
    btn.onclick = () => {
      subState[stateKey] = val;
      updateSubsystem();
    };
    group.append(btn);
  }
  return group;
}

const repoResults = 'https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/';

function updateSubsystem() {
  const s = subState.sub;
  const controls = byId('sub-controls');
  controls.replaceChildren();
  byId('sub-poster').href = 'pillowmc-' + s + '.svg';

  if (s === 'tracking') {
    controls.append(
      makeSeg('Clients', [['12', '12 clients'], ['48', '48 clients']], 'viewers'),
      makeSeg('Metric', [['tick50', 'Median'], ['tick95', 'P95'], ['tracking', 'Tracking'], ['queries', 'Queries']], 'load')
    );
    const c = subState.viewers, m = subState.load;
    const labels = { tick50: 'Median ms per tick', tick95: 'P95 ms per tick', tracking: 'µs per tracking pass', queries: 'µs per ' + c + ' queries' };
    setMetric('sub-metric', labels[m], '↓ Lower is better');
    chart('sub-chart', results.tracking[c][m], { pillow: 'PillowMC', stock: 'Stock Spigot' }, 2);
    byId('sub-note').textContent = c + ' clients · 1,024 armor stands · Median of four starts · Six logical CPUs · Ryzen 9 9900X';
    byId('sub-desc').textContent = 'Measures entity tracking and nearby-entity plugin queries every tick. On Wave V (i5-12600K), 48-player tracking reached 15.86× faster than Stock Spigot with 99.994% less allocation.';
    byId('sub-data').href = repoResults + (c === '48' ? 'tracking_48_ryzen_9900x.json' : 'tracking_ryzen_9900x.json');
    byId('sub-wiki').href = 'wiki/benchmarks.html#subsystems';
  } else if (s === 'mobs') {
    controls.append(makeSeg('Metric', [['tick50', 'Median'], ['tick95', 'P95'], ['allocation', 'Allocation']], 'mobs'));
    const m = subState.mobs;
    const labels = { tick50: 'Median ms per tick', tick95: 'P95 ms per tick', allocation: 'MiB allocated per tick' };
    setMetric('sub-metric', labels[m], '↓ Lower is better');
    chart('sub-chart', results.mobs[m], { pillow: 'PillowMC', stock: 'Stock Spigot' }, 2);
    byId('sub-note').textContent = '640 active pigs · 64,000 plugin callbacks · Median of four starts · Six logical CPUs';
    byId('sub-desc').textContent = '640 AI-enabled pigs colliding and ticking across 36 force-loaded chunks with a test plugin listening to air updates.';
    byId('sub-data').href = repoResults + 'mob_contacts_ryzen_9900x.json';
    byId('sub-wiki').href = 'wiki/benchmarks.html#subsystems';
  } else if (s === 'wires') {
    controls.append(
      makeSeg('Listeners', [['plain', 'No listeners'], ['listeners', 'With listeners']], 'events'),
      makeSeg('Metric', [['time', 'Time'], ['allocation', 'Allocation']], 'wires')
    );
    const m = subState.wires, ev = subState.events;
    setMetric('sub-metric', m === 'time' ? 'µs per pulse' : 'KiB allocated per pulse', '↓ Lower is better');
    chart('sub-chart', results.wires[ev][m], { pillow: 'PillowMC', stock: 'Stock Spigot' }, 2);
    byId('sub-note').textContent = '12-block wire across chunk boundary · 2,048 pulses · Exact trace parity verified';
    byId('sub-desc').textContent = 'Toggles a 12-block redstone wire 2,048 times while verifying every output level and delivering 6.37M physics + 147k redstone events when listeners are on.';
    byId('sub-data').href = repoResults + 'wires_ryzen_9900x.json';
    byId('sub-wiki').href = 'wiki/benchmarks.html#subsystems';
  } else if (s === 'events') {
    controls.append(makeSeg('Listeners', [['single', 'Single listener'], ['multi', '8 listeners']], 'dispatch'));
    const d = subState.dispatch;
    setMetric('sub-metric', 'Median milliseconds', '↓ Lower is better');
    chart('sub-chart', results.events[d], { pillow: 'PillowMC', stock: 'Stock Spigot' }, 2);
    byId('sub-note').textContent = number(results.events[d].calls) + ' PluginManager.callEvent() calls · Matching checksum c97dee11';
    byId('sub-desc').textContent = 'PillowMC compiles Bukkit @EventHandler methods with Java LambdaMetafactory instead of reflection while preserving Stock Spigot exception and cancellation semantics.';
    byId('sub-data').href = repoResults + 'events_ryzen_9900x.json';
    byId('sub-wiki').href = 'wiki/developers.html#event-dispatch';
  } else if (s === 'packets') {
    controls.append(makeSeg('CPUs', [['1', '1 CPU'], ['6', '6 CPUs']], 'packets'));
    const c = subState.packets;
    setMetric('sub-metric', 'Packets per second', '↑ Higher is better');
    chart('sub-chart', results.packets[c], { pillow: 'PillowMC', stock: 'Stock Spigot' }, 0);
    byId('sub-note').textContent = c + (c === '1' ? ' logical CPU' : ' logical CPUs') + ' · 540,000 chunk + light packets per run · Java 25';
    byId('sub-desc').textContent = 'Encodes chunk and light packets from 225 loaded chunks on the server thread with zero extra allocations.';
    byId('sub-data').href = repoResults + 'packets_ryzen_9900x.json';
    byId('sub-wiki').href = 'wiki/storage.html';
  } else if (s === 'compression') {
    controls.append(makeSeg('Metric', [['rate', 'Speed'], ['heap', 'Heap alloc'], ['bytes', 'Wire bytes']], 'compression'));
    const m = subState.compression;
    const units = { rate: 'Packets per second', heap: 'Heap bytes per packet', bytes: 'Compressed bytes per packet' };
    setMetric('sub-metric', units[m], m === 'rate' ? '↑ Higher is better' : '↓ Lower is better');
    chart('sub-chart', results.compression[m], {
      pillow: 'PillowMC FastDeflater',
      native: 'PillowMC + libdeflate',
      jdk: 'PillowMC JDK fallback',
      stock: 'Stock Spigot'
    }, m === 'rate' ? 0 : 1);
    byId('sub-note').textContent = 'Intel Core i5-12600K · 1 logical CPU · 13,500 timed chunk packets · Pure-Java default needs no native library';
    byId('sub-desc').textContent = 'PillowMC’s default pure-Java FastDeflater (HT4 matchfinder) compresses 3.79× faster than Stock Spigot with 99.97% less heap allocation (11.8 vs 42,410 B/pkt)—even beating optional native libdeflate in speed.';
    byId('sub-data').href = repoResults + 'compression_i5_12600k.json';
    byId('sub-wiki').href = 'wiki/storage.html#compression';
  } else if (s === 'aot') {
    controls.append(makeSeg('Host', [['many', '24 CPUs'], ['one', '1 CPU'], ['small', '512 MiB (2 CPUs)']], 'startup'));
    const cpu = subState.startup;
    const small = cpu === 'small';
    if (!small) controls.append(makeSeg('Stage', [['ready', 'Ready'], ['save', 'Through spawn save']], 'stage'));
    const stage = small ? 'ready' : subState.stage;
    const labels = { standard: 'Standard JAR', 'bundled-aot': 'JAR with AOT' };
    if (!small) labels.classpath = 'Direct classpath';
    labels['classpath-aot'] = 'Direct + AOT';
    if (!small) labels.vector = 'JAR + Vector API';
    setMetric('sub-metric', 'Elapsed seconds', '↓ Lower is better');
    chart('sub-chart', results.aot[cpu][stage], labels, 2);
    const cache = results.aot.cache;
    byId('sub-note').textContent = (small ? 'Median of 3 saved-world starts' : 'Mean of 2 fresh worlds') +
      ' · JAR cache stored ' + number(cache.classes) + ' linked classes and ' + number(cache.profiles) +
      ' profiles (' + number(cache.mib, 1) + ' MiB).';
    byId('sub-desc').textContent = 'Java 25 AOT caches let PillowMC reach "Done" 31% faster on 24 CPUs. Keep -XX:AOTCache and --add-modules=jdk.incubator.vector as separate launch choices on JDK 25.';
    byId('sub-data').href = repoResults + (small ? 'aot_small_ryzen_9900x.json' : 'aot_ryzen_9900x.json');
    byId('sub-wiki').href = 'wiki/tuning.html#aot';
  }
}

for (const group of document.querySelectorAll('.segments, .sub-tabs')) {
  const buttons = group.querySelectorAll('button');
  for (const button of buttons) {
    button.onclick = () => {
      for (const other of buttons) other.setAttribute('aria-pressed', String(other === button));
      if (button.dataset.version) {
        version = catalog.versions.find(item => item.minecraft === button.dataset.version);
        updateBuilds();
        updateLaunch();
      }
      else if (button.dataset.platform || button.dataset.profile || button.dataset.heap) updateLaunch();
      else if (button.dataset.pi || button.dataset.piphase) updatePi();
      else if (button.dataset.count) updateHoppers();
      else if (button.dataset.memory || button.dataset.study) updateMemory();
      else if (button.dataset.sub) { subState.sub = button.dataset.sub; updateSubsystem(); }
      else if (button.dataset.cpu || button.dataset.phase) updateWorld();
    };
  }
}

updatePi();
updateWorld();
updateMemory();
updateHoppers();
updateSubsystem();

// --- Pregeneration Calculator ---
function duration(seconds) {
  if (seconds < 1) return '< 1s';
  const total = Math.round(seconds);
  const hours = Math.floor(total / 3600);
  const minutes = Math.floor(total / 60) % 60;
  return (hours ? hours + 'h ' : '') + (minutes ? minutes + 'm ' : '') + total % 60 + 's';
}

const radius = byId('radius');
const copy = byId('copy');
const command = byId('command');
function estimate() {
  const valid = radius.validity.valid;
  byId('error').hidden = valid;
  copy.disabled = !valid;
  copy.textContent = 'Copy command';
  const r = radius.valueAsNumber;
  // PillowCommand includes both boundary chunks, even across negative coordinates.
  const chunks = (Math.floor(r / 16) - Math.floor(-r / 16) + 1) ** 2;
  byId('chunks').textContent = valid ? number(chunks) : '—';
  byId('pi4-eta').textContent = valid ? duration(chunks / results.pi4.genCps.pillow) : '—';
  for (const cpu of ['one', 'many']) {
    const rate = results.world[cpu].sustained.pillow;
    byId(cpu).textContent = valid ? duration(chunks / rate) : '—';
  }
  command.textContent = valid ? '/pillow pregen 0 0 ' + r + ' world' : '';
}
radius.oninput = estimate;
estimate();
copyButton(copy, command);

// --- Accessible Header Menu ---
const menu = byId('menu');
const nav = byId('nav');
const directory = byId('directory');
const benchmarks = byId('benchmarks');
const compact = matchMedia('(max-width: 1160px)');
const trigger = () => compact.matches ? menu : benchmarks;
function setMenu(open) {
  trigger().setAttribute('aria-expanded', String(open));
}
function layoutMenu() {
  const popup = compact.matches ? nav : directory;
  if (popup.contains(document.activeElement)) trigger().focus();
  setMenu(false);
  nav.classList.toggle('popup', compact.matches);
  directory.classList.toggle('popup', !compact.matches);
}
layoutMenu();
compact.addEventListener('change', layoutMenu);
menu.onclick = benchmarks.onclick = () => setMenu(trigger().getAttribute('aria-expanded') !== 'true');
document.addEventListener('click', event => {
  if (!trigger().contains(event.target) && (!nav.contains(event.target) || event.target.closest('a'))) setMenu(false);
});
document.addEventListener('focusin', event => {
  if (event.target !== trigger() && !(compact.matches ? nav : directory).contains(event.target)) setMenu(false);
});
document.addEventListener('keydown', event => {
  if (event.key === 'Escape' && trigger().getAttribute('aria-expanded') === 'true') {
    setMenu(false);
    trigger().focus();
  }
});

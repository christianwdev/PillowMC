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

function updateStartup() {
  const cpu = selected('startup');
  const small = cpu === 'small';
  byId('stages').hidden = small;
  const stage = small ? 'ready' : selected('stage');
  const labels = {standard:'Standard JAR', 'bundled-aot':'JAR with AOT'};
  if (!small) labels.classpath = 'Direct classpath';
  labels['classpath-aot'] = 'Direct classpath + AOT';
  if (!small) labels.vector = 'JAR with Vector API';
  chart('aot-chart', results.aot[cpu][stage], labels, 2);
  const cache = results.aot.cache;
  const description = small ? 'Median of three saved-world starts · Ready only'
    : 'Mean of two fresh worlds · ' + (cpu === 'many' ? '6' : '3') + ' GiB heap · ' +
      (stage === 'ready' ? 'Time to Done' : 'Includes 32-chunk spawn radius and flush');
  byId('aot-note').textContent = description + ' · Training excluded. JAR cache had ' +
    number(cache.classes) + ' linked classes and ' + number(cache.profiles) + ' method profiles in ' +
    number(cache.mib, 1) + ' MiB.';
}

function updateDispatch() {
  const mode = selected('dispatch');
  const values = results.events[mode];
  chart('event-chart', values, {pillow:'PillowMC', stock:'Stock Spigot'}, 2);
  byId('event-note').textContent = number(values.calls) + ' calls per run · ' +
    (mode === 'single' ? 'One listener' : 'Eight distinct listeners') + ' · Four alternating rounds';
}

function updateWorld() {
  const cpu = selected('cpu');
  const phase = selected('phase');
  chart('world-chart', results.world[cpu][phase], {
    pillow: 'PillowMC', calcite: 'Calcite', paper: 'Paper + Chunky', c2me: 'Fabric + C2ME + Chunky'
  }, 1);
  const area = {
    first: 'First area after spawn warmup',
    sustained: 'Three areas after the first in each pass',
    all: 'All four measured areas in each pass'
  };
  byId('world-note').textContent = area[phase] + ' · Two passes · ' +
    (cpu === 'one' ? '32' : '64') + '-chunk radius · Save flush included';
}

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
  const jvms = {pillow:'PillowMC', vanilla:'Vanilla', spigot:'Stock Spigot'};
  const labels = standard ? {calcite:'Calcite', ...jvms, paper:'Paper'}
    : mode === 'small' ? {calcite:'Calcite', ...jvms} : jvms;
  chart('memory-chart', phases[phase], labels, 2);
  const stage = {idle: 'Idle after startup', 256: '256 targets', 1024: '1,024 targets', released: 'After release'};
  const cpu = mode === 'small' ? '2 logical CPUs' : '24 logical CPUs';
  byId('memory-note').textContent = stage[phase] + ' · ' + cpu + ' · Median of three starts · No players or plugins';
  byId('memory-metric').textContent = live ? 'Live Java heap in MiB' : 'Process tree PSS in MiB';
  byId('memory-method').textContent = live
    ? 'Each reading follows a full garbage collection. These values count reachable Java objects. They exclude unused heap space and native memory. All three servers released every target chunk and retained zero chunk sections.'
    : (standard ? 'Each JVM used a 512 MiB initial heap and a 4 GiB limit. Calcite ran with its native defaults.'
      : mode === 'elastic' ? 'All three JVMs used the same 96 MiB initial heap, 4 GiB limit, periodic G1 collections and four glibc allocation arenas. These settings can increase collection frequency and slow heavy generation.'
      : 'All three JVMs used the same Linux settings with a 96 MiB initial heap, a 512 MiB limit and periodic G1 collections. Calcite ran separately with native defaults on the same two CPUs.')
      + ' Each server opened the same saved Vanilla world. Proportional set size (PSS) includes private memory and a share of common pages. The harness requested no garbage collections.';
  byId('memory-poster').href = 'pillowmc-' + mode + '.svg';
  byId('memory-data').href = 'https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/' + mode + '_ryzen_9900x.json';
  byId('small-native-data').hidden = mode !== 'small';
}

function updatePackets() {
  const cpus = selected('packets');
  chart('packet-chart', results.packets[cpus], {
    pillow: 'PillowMC', stock: 'Stock Spigot'
  }, 0);
  byId('packet-note').textContent = cpus + (cpus === '1' ? ' logical CPU' : ' logical CPUs') +
    ' · Median of three starts · 540,000 packets per run · Minecraft 26.3';
}

function updateLoad() {
  const metric = selected('load'), clients = selected('viewers');
  const labels = {tick50:'Median ms per tick', tick95:'95th percentile ms per tick',
    tracking:'µs per tracking pass', queries:'µs per ' + clients + ' queries'};
  const hint = document.createElement('span');
  hint.textContent = '↓ Lower is better';
  byId('load-metric').replaceChildren(labels[metric], hint);
  chart('load-chart', results.tracking[clients][metric], {pillow:'PillowMC', stock:'Stock Spigot'}, 2);
}

function updateWires() {
  const metric = selected('wires'), mode = selected('events');
  const hint = document.createElement('span');
  hint.textContent = '↓ Lower is better';
  byId('wires-metric').replaceChildren(metric === 'time' ? 'µs per pulse' : 'KiB allocated per pulse', hint);
  chart('wires-chart', results.wires[mode][metric], {pillow:'PillowMC', stock:'Stock Spigot'}, 2);
}

function updateMobs() {
  const metric = selected('mobs');
  const labels = {tick50:'Median ms per tick', tick95:'P95 ms per tick', allocation:'MiB allocated per tick'};
  const hint = document.createElement('span');
  hint.textContent = '↓ Lower is better';
  byId('mobs-metric').replaceChildren(labels[metric], hint);
  chart('mobs-chart', results.mobs[metric], {pillow:'PillowMC', stock:'Stock Spigot'}, 2);
}

function updateCompression() {
  const metric = selected('compression');
  const units = {rate:'Packets per second', heap:'Heap bytes per packet', bytes:'Compressed bytes per packet'};
  const hint = document.createElement('span');
  hint.textContent = metric === 'rate' ? '↑ Higher is better' : '↓ Lower is better';
  byId('compression-metric').replaceChildren(units[metric], hint);
  chart('compression-chart', results.compression[metric], {
    pillow:'PillowMC default (FastDeflater)',
    native:'PillowMC + libdeflate',
    jdk:'PillowMC JDK fallback',
    stock:'Stock Spigot'
  }, metric === 'rate' ? 0 : 1);
}

function updateHoppers() {
  const count = Number(selected('count'));
  const labels = { pillow: 'PillowMC 26.3', calcite: 'Calcite 26.4' };
  if (byId('baselines').checked) {
    labels.vanilla = 'Vanilla 26.3';
    labels.stock = 'Stock Spigot 26.3';
  }
  chart('hopper-chart', results.hopper[count], labels, 2);
  byId('hopper-note').textContent = number(count) + ' active hoppers · ' +
    number(count * 57) + ' items moved · ' + (count === 100000 ? 'Five' : 'Three') +
    ' worlds each for PillowMC and Calcite' + (labels.stock ? ' · One each for Vanilla and Spigot' : '');
}

for (const [cpu, label] of [['one', '1 CPU'], ['many', '24 CPUs']]) {
  for (const [engine, name] of [['pillow', 'PillowMC'], ['calcite', 'Calcite']]) {
    const row = byId('pair-rows').insertRow();
    const title = document.createElement('th');
    title.scope = 'row';
    const cpuLabel = document.createElement('span');
    cpuLabel.textContent = label;
    title.append(name, cpuLabel);
    row.append(title);
    for (const phase of ['first','sustained','all'])
      row.insertCell().textContent = number(results.pair[cpu][engine][phase], 2);
  }
}

for (const [key, name] of [['pillow', 'PillowMC'], ['calcite', 'Calcite']]) {
  const row = byId('tails').insertRow();
  const title = document.createElement('th');
  title.textContent = name;
  row.append(title);
  for (const value of results.spikes[key]) row.insertCell().textContent = number(value, 1);
  row.insertCell().textContent = number(results.control[key], 2);
}

for (const group of document.querySelectorAll('.segments')) {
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
      else if (button.dataset.startup || button.dataset.stage) updateStartup();
      else if (button.dataset.dispatch) updateDispatch();
      else if (button.dataset.count) updateHoppers();
      else if (button.dataset.memory || button.dataset.study) updateMemory();
      else if (button.dataset.packets) updatePackets();
      else if (button.dataset.compression) updateCompression();
      else if (button.dataset.load || button.dataset.viewers) updateLoad();
      else if (button.dataset.events || button.dataset.wires) updateWires();
      else if (button.dataset.mobs) updateMobs();
      else updateWorld();
    };
  }
}
byId('baselines').onchange = updateHoppers;
updateStartup();
updateDispatch();
updateWorld();
updateHoppers();
updateMemory();
updatePackets();
updateCompression();
updateLoad();
updateMobs();
updateWires();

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
  for (const cpu of ['one', 'many']) {
    const rate = results.world[cpu].sustained.pillow;
    byId(cpu).textContent = valid ? duration(chunks / rate) : '—';
  }
  command.textContent = valid ? '/pillow pregen 0 0 ' + r + ' world' : '';
}
radius.oninput = estimate;
estimate();
copyButton(copy, command);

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

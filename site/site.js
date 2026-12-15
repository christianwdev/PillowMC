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

function setMetric(id, label, hintText) {
  const strong = document.createElement('strong');
  strong.textContent = label;
  const hint = document.createElement('span');
  hint.textContent = hintText;
  byId(id).replaceChildren(strong, hint);
}

// --- Downloads & Launch Command Builder ---
const catalog = JSON.parse(byId('catalog').textContent);
let version = catalog.versions[0];
let releases;

function updateLaunch() {
  const platform = byId('opt-platform').value;
  const heap = byId('opt-heap').value;
  const profileEl = byId('opt-profile');
  const aotOpt = profileEl.querySelector('option[value="aot"]');
  const java25 = !String(version.java || '25+').startsWith('21');
  if (aotOpt) {
    aotOpt.disabled = !java25;
    if (!java25 && profileEl.value === 'aot') profileEl.value = 'standard';
  }
  const profile = profileEl.value;
  const native = byId('native').checked;
  const {launch, setup} = launchCommands({platform, native, jar: version.jar, heap, profile, java: version.java});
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
    const response = await fetch('https://api.github.com/repos/' + catalog.repo + '/releases?per_page=30',
      {signal: AbortSignal.timeout(8000)});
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
  button.onclick = () => {
    for (const b of byId('versions').querySelectorAll('button')) b.setAttribute('aria-pressed', String(b === button));
    version = item;
    updateBuilds();
    updateLaunch();
  };
  byId('versions').append(button);
}
for (const button of document.querySelectorAll('[data-copy]')) copyButton(button, byId(button.dataset.copy));
for (const id of ['opt-platform', 'opt-heap', 'opt-profile', 'native']) byId(id).onchange = updateLaunch;
updateLaunch();
byId('launch').hidden = false;
updateBuilds();
loadReleases();

// --- Benchmark Card 1: World Generation ---
function updateWorld() {
  const host = byId('world-host').value;
  if (host === 'pi4') {
    chart('world-chart', { pillow: results.pi4.genCps.pillow, stock: results.pi4.genCps.stock }, {
      pillow: 'PillowMC',
      stock: 'Stock Spigot'
    }, 2);
    byId('world-note').textContent = 'Raspberry Pi 4 · 625 chunks generated and saved to disk · PillowMC finished in 36.4 s vs Stock Spigot 147.9 s (4.07× faster).';
    byId('world-poster').href = 'pillowmc-pi4.svg';
  } else {
    chart('world-chart', results.world[host].sustained, {
      pillow: 'PillowMC',
      paper: 'Paper + Chunky',
      c2me: 'Fabric + C2ME'
    }, 1);
    byId('world-note').textContent = (host === 'many' ? '24 CPUs (Ryzen 9 9900X)' : '1 CPU (Ryzen 9 9900X)') +
      ' · Sustained world generation on the same Minecraft 26.3 seed, save flush included.';
    byId('world-poster').href = 'pillowmc-world-generation.svg';
  }
}

// --- Benchmark Card 2: Memory Usage ---
function updateMemory() {
  const env = byId('mem-host').value;
  if (env === 'desktop') {
    byId('memory-metric').textContent = 'Total RAM used with 1,024 chunks loaded (MiB)';
    chart('memory-chart', results.memory['1024'], {
      pillow: 'PillowMC',
      vanilla: 'Vanilla',
      spigot: 'Stock Spigot',
      paper: 'Paper'
    }, 1);
    byId('memory-note').textContent = 'Ryzen 9 9900X · 4 GB Java heap limit · Same saved Vanilla world, median of three starts.';
    byId('memory-poster').href = 'pillowmc-memory.svg';
  } else if (env === 'pi4-1g') {
    byId('memory-metric').textContent = 'Peak RAM across 1,024 chunks (MiB)';
    chart('memory-chart', results.pi4.ram1g.peak, {
      pillow: 'PillowMC',
      stock: 'Stock Spigot'
    }, 1);
    byId('memory-note').textContent = 'Raspberry Pi 4 · 1 GB Java heap limit · 37% lower peak RAM than Stock Spigot with zero swap.';
    byId('memory-poster').href = 'pillowmc-pi4-memory.svg';
  } else if (env === 'pi4-512m') {
    byId('memory-metric').textContent = 'Peak RAM across 1,024 chunks (MiB)';
    chart('memory-chart', results.pi4.ram512.peak, {
      pillow: 'PillowMC',
      stock: 'Stock Spigot'
    }, 1);
    byId('memory-note').textContent = 'Raspberry Pi 4 · 512 MB Java heap limit · 30% lower peak RAM than Stock Spigot with zero swap.';
    byId('memory-poster').href = 'pillowmc-pi4-memory.svg';
  } else {
    byId('memory-metric').textContent = 'Total RAM used with 1,024 chunks loaded (MiB)';
    chart('memory-chart', results.budget.small['1024'], {
      pillow: 'PillowMC',
      vanilla: 'Vanilla',
      spigot: 'Stock Spigot'
    }, 1);
    byId('memory-note').textContent = 'Small 2-CPU Linux server · 512 MB Java heap limit · Same saved Vanilla world.';
    byId('memory-poster').href = 'pillowmc-small.svg';
  }
}

// --- Benchmark Card 3: Gameplay, Plugins & Network ---
function updatePlay() {
  const test = byId('play-test').value;
  if (test === 'hoppers') {
    setMetric('play-metric', 'Median milliseconds per tick', '↓ Lower is better');
    chart('play-chart', results.hopper[100000], {
      pillow: 'PillowMC',
      vanilla: 'Vanilla',
      stock: 'Stock Spigot'
    }, 2);
    byId('play-note').textContent = '100,000 active hoppers moving 5.7 million items alongside furnaces and entities (Ryzen 9 9900X).';
    byId('play-poster').href = 'pillowmc-hoppers.svg';
  } else if (test === 'tracking') {
    setMetric('play-metric', 'Median milliseconds per tick', '↓ Lower is better');
    chart('play-chart', results.tracking[48].tick50, {
      pillow: 'PillowMC',
      stock: 'Stock Spigot'
    }, 2);
    byId('play-note').textContent = '48 connected players + 1,024 entities with nearby-entity plugin queries every tick (Ryzen 9 9900X).';
    byId('play-poster').href = 'pillowmc-tracking.svg';
  } else if (test === 'mobs') {
    setMetric('play-metric', 'Median milliseconds per tick', '↓ Lower is better');
    chart('play-chart', results.mobs.tick50, {
      pillow: 'PillowMC',
      stock: 'Stock Spigot'
    }, 2);
    byId('play-note').textContent = '640 active mobs with AI and plugin event listeners running every tick (Ryzen 9 9900X).';
    byId('play-poster').href = 'pillowmc-mobs.svg';
  } else if (test === 'wires') {
    setMetric('play-metric', 'Microseconds per redstone pulse', '↓ Lower is better');
    chart('play-chart', results.wires.listeners.time, {
      pillow: 'PillowMC',
      stock: 'Stock Spigot'
    }, 2);
    byId('play-note').textContent = '2,048 redstone pulses across a chunk boundary with physics and redstone plugin listeners enabled (Ryzen 9 9900X).';
    byId('play-poster').href = 'pillowmc-wires.svg';
  } else if (test === 'events') {
    setMetric('play-metric', 'Milliseconds per 500,000 plugin events', '↓ Lower is better');
    chart('play-chart', results.events.multi, {
      pillow: 'PillowMC',
      stock: 'Stock Spigot'
    }, 2);
    byId('play-note').textContent = 'Eight plugin listeners across all six Bukkit priorities with identical event checksums (Ryzen 9 9900X).';
    byId('play-poster').href = 'pillowmc-events.svg';
  } else if (test === 'compression') {
    setMetric('play-metric', 'Compressed chunk packets per second', '↑ Higher is better');
    chart('play-chart', { pillow: results.compression.rate.pillow, stock: results.compression.rate.stock }, {
      pillow: 'PillowMC (built-in)',
      stock: 'Stock Spigot'
    }, 0);
    byId('play-note').textContent = 'Built-in pure-Java packet compression on Ryzen 9 9900X (no native setup required) — 3.22× faster with 99.94% less temporary memory.';
    byId('play-poster').href = 'pillowmc-compression.svg';
  } else if (test === 'aot') {
    setMetric('play-metric', 'Seconds until server ready', '↓ Lower is better');
    chart('play-chart', {
      'bundled-aot': results.aot.many.ready['bundled-aot'],
      standard: results.aot.many.ready.standard
    }, {
      'bundled-aot': 'PillowMC + Java 25 AOT',
      standard: 'PillowMC (standard)'
    }, 2);
    byId('play-note').textContent = 'Java 25 AOT cache cuts server startup time by 31% on desktop hardware.';
    byId('play-poster').href = 'pillowmc-aot.svg';
  }
}

byId('world-host').onchange = updateWorld;
byId('mem-host').onchange = updateMemory;
byId('play-test').onchange = updatePlay;
updateWorld();
updateMemory();
updatePlay();

// --- Pregeneration Calculator ---
function duration(seconds) {
  if (seconds < 1) return '< 1s';
  const total = Math.round(seconds);
  const hours = Math.floor(total / 3600);
  const minutes = Math.floor(total / 60) % 60;
  return (hours ? hours + 'h ' : '') + (minutes ? minutes + 'm ' : '') + total % 60 + 's';
}

const radius = byId('radius');
const estHost = byId('est-host');
const copy = byId('copy');
const command = byId('command');
function estimate() {
  const valid = radius.validity.valid;
  byId('error').hidden = valid;
  copy.disabled = !valid;
  copy.textContent = 'Copy command';
  const r = radius.valueAsNumber;
  const chunks = (Math.floor(r / 16) - Math.floor(-r / 16) + 1) ** 2;
  byId('chunks').textContent = valid ? number(chunks) : '—';
  const host = estHost.value;
  const rate = host === 'pi4' ? results.pi4.genCps.pillow : results.world[host].sustained.pillow;
  byId('est-time').textContent = valid ? duration(chunks / rate) : '—';
  command.textContent = valid ? '/pillow pregen 0 0 ' + r + ' world' : '';
}
radius.oninput = estimate;
estHost.onchange = estimate;
estimate();
copyButton(copy, command);

// --- Mobile Navigation Menu ---
const menu = byId('menu');
const nav = byId('nav');
const mobileNav = matchMedia('(max-width: 820px)');
function setMenu(open) {
  menu.setAttribute('aria-expanded', String(open));
}
mobileNav.addEventListener('change', () => setMenu(false));
menu.onclick = () => setMenu(menu.getAttribute('aria-expanded') !== 'true');
document.addEventListener('click', event => {
  if (mobileNav.matches && !menu.contains(event.target) && (!nav.contains(event.target) || event.target.closest('a'))) {
    setMenu(false);
  }
});
document.addEventListener('keydown', event => {
  if (event.key === 'Escape' && menu.getAttribute('aria-expanded') === 'true') {
    setMenu(false);
    menu.focus();
  }
});

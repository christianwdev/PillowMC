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
const snapshotReleases = Array.isArray(catalog.published) && catalog.published.length ? catalog.published : null;
let releases = snapshotReleases || undefined;

function selectVersion(target) {
  version = target;
  for (const b of byId('versions').querySelectorAll('button')) {
    b.setAttribute('aria-pressed', String(b.dataset.version === version.minecraft));
  }
  updateBuilds();
  updateLaunch();
}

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

function link(href, text) {
  const anchor = document.createElement('a');
  anchor.href = href;
  anchor.textContent = text;
  return anchor;
}

function renderLatestStrip() {
  const strip = byId('latest-strip');
  if (!strip) return;
  const latestMap = latestBuildsByVersion(releases || [], catalog.repo, catalog.versions);
  const cards = [];
  for (const item of catalog.versions) {
    const build = latestMap[item.minecraft];
    const card = document.createElement('div');
    card.className = 'latest-card';
    card.dataset.active = String(item.minecraft === version.minecraft);

    const head = document.createElement('div');
    head.className = 'latest-card-head';
    const ver = document.createElement('span');
    ver.className = 'latest-card-ver';
    ver.textContent = 'MC ' + item.minecraft;
    const badge = document.createElement('span');
    if (build) {
      const channel = releaseChannel(build);
      badge.className = channel === 'Stable' ? 'pill' : 'pill warn';
      badge.textContent = channel;
    } else {
      badge.className = 'pill';
      badge.textContent = 'Source';
    }
    head.append(ver, badge);

    const meta = document.createElement('div');
    meta.className = 'latest-card-meta';
    if (build) {
      const tagLink = link(build.changelog, build.tag);
      tagLink.className = 'latest-card-tag';
      const info = document.createElement('span');
      info.textContent = build.date + ' · Java ' + item.java;
      meta.append(tagLink, info);
    } else {
      const info = document.createElement('span');
      info.textContent = 'Java ' + item.java + ' · ' + item.latest.commit;
      meta.append(info);
    }

    const actions = document.createElement('div');
    actions.className = 'latest-card-actions';
    if (build) {
      const dl = link(build.download, 'Download .jar');
      dl.className = 'button primary';
      dl.setAttribute('aria-label', 'Download PillowMC ' + item.minecraft + ' (' + build.tag + ')');
      actions.append(dl);
    } else {
      const src = link(item.latest.source, 'Build from source');
      src.className = 'button';
      actions.append(src);
    }

    card.addEventListener('click', event => {
      if (event.target.closest('a')) return;
      selectVersion(item);
    });
    card.append(head, meta, actions);
    cards.push(card);
  }
  strip.replaceChildren(...cards);

  for (const button of byId('versions').querySelectorAll('button')) {
    const mc = button.dataset.version;
    const build = latestMap[mc];
    const badge = button.querySelector('span');
    if (badge) badge.textContent = build ? build.tag : (mc === catalog.versions[0].minecraft ? 'Default' : '');
  }
}

function updateBuilds() {
  renderLatestStrip();
  const builds = publishedBuilds(releases || [], catalog.repo, version);
  const {latest, minecraft, java} = version;
  byId('release-status').textContent = 'Java ' + java + ' · ' + (builds.length
    ? 'Latest ' + builds[0].tag + ' (' + builds.length + (builds.length === 1 ? ' build' : ' builds') + ')'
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
    const name = row.insertCell();
    const badge = document.createElement('span');
    const channel = releaseChannel(build);
    badge.className = channel === 'Stable' ? 'pill' : 'pill warn';
    badge.textContent = channel;
    name.append(build.tag, ' ', badge);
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
    for (const cell of row.cells) {
      cell.dataset.label = body.parentElement.tHead.rows[0].cells[cell.cellIndex].textContent;
    }
  }
}

async function loadReleases() {
  try {
    const response = await fetch('https://api.github.com/repos/' + catalog.repo + '/releases?per_page=30',
      {signal: AbortSignal.timeout(8000)});
    if (!response.ok) throw new Error('Releases unavailable');
    const payload = await response.json();
    if (Array.isArray(payload) && payload.length) releases = payload;
    else if (!snapshotReleases) releases = Array.isArray(payload) ? payload : null;
  } catch {
    if (!snapshotReleases) releases = null;
  }
  updateBuilds();
}

for (const item of catalog.versions) {
  const button = document.createElement('button');
  button.dataset.version = item.minecraft;
  button.setAttribute('aria-pressed', String(item === version));
  button.textContent = item.minecraft;
  button.setAttribute('aria-label', 'Minecraft ' + item.minecraft);
  const label = document.createElement('span');
  label.textContent = item === catalog.versions[0] ? 'Default' : '';
  button.append(label);
  button.onclick = () => selectVersion(item);
  byId('versions').append(button);
}
for (const button of document.querySelectorAll('[data-copy]')) copyButton(button, byId(button.dataset.copy));
for (const id of ['opt-platform', 'opt-heap', 'opt-profile', 'native']) byId(id).onchange = updateLaunch;
updateLaunch();
byId('launch').hidden = false;
updateBuilds();
loadReleases();

// --- Benchmark Card: Memory by Server Size ---
function updateMemory() {
  const env = byId('mem-host').value;
  if (env === 'desktop264') {
    byId('memory-metric').textContent = 'RAM used with 1,024 chunks loaded (MB)';
    chart('memory-chart', { pillow: 972, stock: 4324 }, {
      pillow: 'PillowMC 26.4',
      stock: 'Stock Spigot 26.4'
    }, 0);
    byId('memory-note').textContent = 'Desktop 4 GB server (Ryzen 9 9900X) · 78% less RAM while chunks are loaded, and drops to 816 MB after chunks unload vs 4,785 MB on Stock Spigot.';
    byId('memory-poster').href = 'pillowmc-memory.svg';
  } else if (env === 'desktop') {
    byId('memory-metric').textContent = 'RAM used with 1,024 chunks loaded (MB)';
    chart('memory-chart', results.memory['1024'], {
      pillow: 'PillowMC',
      vanilla: 'Vanilla',
      spigot: 'Stock Spigot',
      paper: 'Paper'
    }, 0);
    byId('memory-note').textContent = 'Desktop 4 GB server (MC 26.3 saved world, median of 3 runs) comparing PillowMC against Vanilla, Stock Spigot, and Paper.';
    byId('memory-poster').href = 'pillowmc-memory.svg';
  } else if (env === 'pi4-1g') {
    byId('memory-metric').textContent = 'Peak RAM across 1,024 chunks (MB)';
    chart('memory-chart', results.pi4.ram1g.peak, {
      pillow: 'PillowMC',
      stock: 'Stock Spigot'
    }, 0);
    byId('memory-note').textContent = 'Raspberry Pi 4 · 1 GB server limit · 56% lower peak RAM than Stock Spigot with zero swap.';
    byId('memory-poster').href = 'pillowmc-pi4-memory.svg';
  } else if (env === 'pi4-512m') {
    byId('memory-metric').textContent = 'Peak RAM across 1,024 chunks (MB)';
    chart('memory-chart', results.pi4.ram512.peak, {
      pillow: 'PillowMC',
      stock: 'Stock Spigot'
    }, 0);
    byId('memory-note').textContent = 'Raspberry Pi 4 · 512 MB server limit · 30% lower peak RAM than Stock Spigot with zero swap.';
    byId('memory-poster').href = 'pillowmc-pi4-memory.svg';
  } else {
    byId('memory-metric').textContent = 'RAM used with 1,024 chunks loaded (MB)';
    chart('memory-chart', results.budget.small['1024'], {
      pillow: 'PillowMC',
      vanilla: 'Vanilla',
      spigot: 'Stock Spigot'
    }, 0);
    byId('memory-note').textContent = 'Small 2-core Linux server · 512 MB server limit · Same saved survival world.';
    byId('memory-poster').href = 'pillowmc-small.svg';
  }
}

// --- Benchmark Card: Gameplay & Server Load ---
function updatePlay() {
  const test = byId('play-test').value;
  if (test === 'hoppers') {
    setMetric('play-metric', 'Tick time in milliseconds (lower = less lag)', '↓ Lower is better · 50 ms budget');
    chart('play-chart', results.hopper[100000], {
      pillow: 'PillowMC',
      vanilla: 'Vanilla',
      stock: 'Stock Spigot'
    }, 2);
    byId('play-note').textContent = '100,000 active hoppers moving 5.7 million items alongside furnaces and mobs — up to 48× faster than Stock Spigot.';
    byId('play-poster').href = 'pillowmc-hoppers.svg';
  } else if (test === 'tracking') {
    setMetric('play-metric', 'Tick time in milliseconds (lower = less lag)', '↓ Lower is better · 50 ms budget');
    chart('play-chart', results.tracking[48].tick50, {
      pillow: 'PillowMC',
      stock: 'Stock Spigot'
    }, 2);
    byId('play-note').textContent = '48 players and 1,024 mobs with active plugins checking nearby players and entities every tick.';
    byId('play-poster').href = 'pillowmc-tracking.svg';
  } else if (test === 'mobs') {
    setMetric('play-metric', 'Tick time in milliseconds (lower = less lag)', '↓ Lower is better · 50 ms budget');
    chart('play-chart', results.mobs.tick50, {
      pillow: 'PillowMC',
      stock: 'Stock Spigot'
    }, 2);
    byId('play-note').textContent = '640 active mobs with full AI, pathfinding, and plugin listeners running every tick.';
    byId('play-poster').href = 'pillowmc-mobs.svg';
  } else if (test === 'wires') {
    setMetric('play-metric', 'Microseconds per redstone pulse', '↓ Lower is better');
    chart('play-chart', results.wires.listeners.time, {
      pillow: 'PillowMC',
      stock: 'Stock Spigot'
    }, 2);
    byId('play-note').textContent = '2,048 redstone pulses crossing chunk borders with protection and redstone plugins listening.';
    byId('play-poster').href = 'pillowmc-wires.svg';
  } else if (test === 'events') {
    setMetric('play-metric', 'Milliseconds per 500,000 plugin events', '↓ Lower is better');
    chart('play-chart', results.events.multi, {
      pillow: 'PillowMC',
      stock: 'Stock Spigot'
    }, 2);
    byId('play-note').textContent = 'Eight plugin listeners across all Bukkit priority levels with identical event order.';
    byId('play-poster').href = 'pillowmc-events.svg';
  } else if (test === 'compression') {
    setMetric('play-metric', 'Chunk packets compressed per second', '↑ Higher is better');
    chart('play-chart', { pillow: results.compression.rate.pillow, stock: results.compression.rate.stock }, {
      pillow: 'PillowMC (built-in)',
      stock: 'Stock Spigot'
    }, 0);
    byId('play-note').textContent = '3.2× faster chunk packet compression out of the box with almost zero garbage collection, plus native compression bundled automatically.';
    byId('play-poster').href = 'pillowmc-compression.svg';
  } else if (test === 'aot') {
    setMetric('play-metric', 'Seconds until players can join', '↓ Lower is better');
    chart('play-chart', { pillow: 0.73, stock: 1.61 }, {
      pillow: 'PillowMC 26.4',
      stock: 'Stock Spigot 26.4'
    }, 2);
    byId('play-note').textContent = 'Built-in automatic startup caching boots MC 26.4 in 0.73 s on desktop and 0.90 s on a Raspberry Pi 4 — no startup scripts needed.';
    byId('play-poster').href = 'pillowmc-aot.svg';
  }
}

byId('mem-host').onchange = updateMemory;
byId('play-test').onchange = updatePlay;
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
  const pregen264 = { many: 2254, one: 188.6 };
  const rate = host === 'pi4' ? results.pi4.genCps.pillow : pregen264[host];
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

// Decorative isometric cutaway, independent of the measured benchmark data.
function drawTerrain() {
  const size = 26;
  const tiles = [];
  const random = (x, z) => Math.abs(Math.sin(x * 78.23 + z * 91.57) * 3287) % 1;
  function height(x, z) {
    if (x >= size || z >= size) return -4;
    const river = Math.abs(x - 14 - 3 * Math.sin(z * .32));
    const peak = (a, b, h) => h - Math.hypot(x - a, z - b) * 1.36;
    return Math.max(0, Math.round(Math.min((river - 1.35) * 1.8,
      Math.max(1, peak(6, 9, 13), peak(11, 6, 9), peak(21, 4, 9),
        peak(4, 18, 6), peak(22, 15, 6), peak(16, 22, 4)) + random(x, z) * 1.65)));
  }
  function face(d, color) {
    tiles.push('<path d="' + d + '" fill="' + color + '" stroke="' + color + '" stroke-width=".45"/>');
  }
  function cap(x, y, w, color) {
    face(`M${x} ${y}l${w} ${w * .45} -${w} ${w * .45} -${w} -${w * .45}Z`, color);
  }
  function wall(x, y, w, h, color) {
    face(`M${x} ${y}l${w} ${Math.abs(w) * .45}v${h}l${-w} ${-Math.abs(w) * .45}Z`, color);
  }
  for (let i = 0; i < size; i++) {
    for (let j = 0; j < size; j++) {
      const level = height(i, j);
      const x = 280 + (i - j) * 7;
      const y = Math.round(68 + (i + j) * 3.15) - level * 7;
      const snow = level > 8, stone = level > 5, water = level === 0;
      const tint = Math.floor(random(i + 6, j) * 4);
      const top = water ? ['#2fa9cf','#52c9e6','#398ac4','#64d8ee']
        : snow ? ['#edfffd','#c0f8ee','#d9ffff','#edfaff']
        : stone ? ['#679f98','#83b6ab','#89c7b9','#97cfbc']
        : ['#37bd90','#4dd4a3','#40ce95','#70e1aa'];
      cap(x, y, 7, top[tint]);
      for (const side of [-1, 1]) {
        const edge = height(i + (side > 0), j + (side < 0));
        for (let k = level; k > edge; k--) {
          const colors = k < 0 || (k === 0 && !water) ? ['#163047','#112337','#23435c','#132e40']
            : water ? ['#217fab','#135a9c','#2884ae','#14628f']
            : snow ? ['#8fc6c9','#517a94','#6ab0b4','#568e9f']
            : stone || k < level ? ['#37646b','#24455a','#3d7072','#2c5261']
            : ['#228c72','#126055','#1c9875','#196858'];
          wall(x - side * 7, y + 3.15 + (level - k) * 7, side * 7, 7,
            colors[Number(side === -1) + 2 * Number(random(i + k, j) > .58)]);
        }
      }
      if (!water && !stone && random(j + 7, i + 2) > .925) {
        const trunk = y - 4;
        for (const [w, offset] of [[1.5, 0], [6, 7], [4, 12], [2, 17]]) {
          const topY = trunk - offset;
          wall(x - w, topY + w * .45, w, 6, '#176457');
          wall(x + w, topY + w * .45, -w, 6, '#0a413e');
          cap(x, topY, w, '#36a682');
        }
      }
    }
  }
  byId('terrain').innerHTML = `<defs>
    <pattern id="lattice" width="42" height="18.9" patternUnits="userSpaceOnUse">
      <path d="M0 0l42 18.9M42 0 0 18.9" stroke="#71eacb" opacity=".14" stroke-width=".65"/>
    </pattern>
    <radialGradient id="fade"><stop stop-color="white"/><stop offset="1" stop-color="white" stop-opacity="0"/></radialGradient>
    <mask id="edges"><ellipse cx="280" cy="157" rx="365" ry="164" fill="url(#fade)"/></mask>
  </defs>
  <path fill="url(#lattice)" mask="url(#edges)" d="M0 0h560v276H0z"/>
  <g stroke="#64e9c4" stroke-width=".8" opacity=".55" fill="none">
    <path stroke-dasharray="3 4" d="M76 150 280 58 484 150 280 242zM98 150V65m364 85V46M280 236v40M155 127V40m252 71V29"/>
    <path d="M72 150h8m-4-4v8M480 150h8m-4-4v8M94 65h8m-4-4v8M458 46h8m-4-4v8"/>
  </g>${tiles.join('')}`;
}
drawTerrain();

const summaries = [
  ['MC 26.3 / 26.4', 'Sustained world gen', ['World gen', '2,340', 'ch/s'], ['Startup', '0.73', 's'], ['vs Spigot', '8.9', '×']],
  ['Fast flight', 'Riptide 100 stress', ['Server speed', '20.0', 'TPS'], ['Peak RAM', '1,069', 'MB'], ['Max stutter', '8', 'ms']],
  ['Raspberry Pi 4', 'Saved survival world', ['Startup', '0.90', 's'], ['Playtest', '20.0', 'TPS'], ['Less RAM', '56', '%']]
];

function switches(id, update) {
  const buttons = byId(id).querySelectorAll('button');
  buttons.forEach((button, index) => {
    button.onclick = () => {
      buttons.forEach(item => item.setAttribute('aria-pressed', String(item === button)));
      update(index);
    };
  });
  update(0);
}

switches('console-switch', index => {
  const [context, detail, ...readings] = summaries[index];
  byId('plot-context').textContent = context;
  byId('plot-detail').textContent = detail;
  byId('readings').innerHTML = readings.map(([label, value, unit]) =>
    `<div><span>${label}</span><strong>${value}<small>${unit}</small></strong></div>`).join('');
});

// Plain-English headline benchmarks (latest MC 26.4 measurements on Ryzen 9 9900X & Raspberry Pi 4).
const comparisons = [
  {
    title: 'World generation', detail: 'Desktop (Ryzen 9 9900X) · Sustained pregen & 4,096-chunk peak RAM · Default settings',
    labels: ['PillowMC 26.3', 'PillowMC 26.4', 'Paper + Chunky', 'Fabric + C2ME', 'Stock Spigot'],
    charts: [
      ['Chunks per second ↑', 'ch/s', [2340, 2254, 925, 812, 262]],
      ['Peak RAM (4,096 chunks) ↓', 'MB', [1149, 3020, 4043], null, ['PillowMC 26.4', 'Vanilla 26.4', 'Stock Spigot 26.4']]
    ],
    note: 'Measured side-by-side with default settings: 2,340 ch/s sustained on MC 26.3 (2,452 ch/s peak) and 2,254 ch/s sustained on MC 26.4 (2,434 ch/s peak; 1,692 ch/s on short bursts, 1,131 ch/s on first run) — up to 8.9× faster than Stock Spigot with 72% less RAM and 100% vanilla terrain and biomes.',
    anchor: 'wave15-264'
  },
  {
    title: 'Memory usage', detail: 'MC 26.4 · 1,024 loaded chunks · 4 GB server · Default settings',
    labels: ['PillowMC', 'Stock Spigot'],
    charts: [
      ['RAM with 1,024 chunks loaded ↓', 'MB', [972, 4324]],
      ['RAM after chunks unload ↓', 'MB', [816, 4785]]
    ],
    note: 'Uses 78% less RAM while chunks are loaded and automatically gives memory back to your system when players leave — while Stock Spigot holds onto 4.7 GB.',
    anchor: 'memory'
  },
  {
    title: 'Fast flight stress test', detail: 'Riptide 100 rapid flight · Loading and saving hundreds of chunks per second',
    labels: ['PillowMC', 'Stock Spigot'],
    charts: [
      ['Server speed (20 = smooth) ↑', 'TPS', [20, 2.06], ['20.0', '2.06']],
      ['PillowMC RAM used ↓', 'MB', [1069, 718], null, ['During flight', 'After landing']]
    ],
    note: 'Stays locked at a smooth 20 TPS with under 8 ms max stutter during extreme chunk loading, then shrinks back to 718 MB and saves cleanly in 3.9 seconds on stop.',
    anchor: 'riptide'
  },
  {
    title: 'Raspberry Pi 4', detail: '4 GB Pi 4 · Saved MC 26.4 survival world · Default settings',
    labels: ['PillowMC', 'Stock Spigot'],
    charts: [
      ['Server startup time ↓', 's', [0.90, 51.50], ['0.90', '51.50']],
      ['Peak RAM (1 GB server) ↓', 'MB', [465, 1046]]
    ],
    note: 'Boots a saved survival world in under a second (57× faster than Stock Spigot), stays at 20 TPS during live play with zero swap, and generates worlds 4× faster.',
    anchor: 'raspberry-pi'
  }
];

switches('bench-switch', index => {
  const data = comparisons[index];
  const graphs = data.charts.map(([title, unit, values, formatted, labels = data.labels]) => {
    const max = Math.max(...values);
    const rows = values.map((value, i) => {
      const highlight = index === 0 ? (labels === data.labels ? i < 2 : i === 0) : (labels !== data.labels || i === 0);
      return `<div class="row ${highlight ? 'pillow' : ''}">
        <span>${labels[i]}</span>
        <svg viewBox="0 0 100 8" preserveAspectRatio="none" aria-hidden="true">
          <rect width="${100 * value / max}" height="8"/>
        </svg>
        <strong>${formatted?.[i] ?? value.toLocaleString('en-US')} ${unit}</strong>
      </div>`;
    }).join('');
    return `<div><h4>${title}</h4>${rows}</div>`;
  }).join('');
  byId('comparison').innerHTML = `<h3>${data.title}</h3><p>${data.detail}</p>
    <div class="graphs">${graphs}</div>
    <div class="note">${data.note} <a href="wiki/benchmarks.html#${data.anchor}">Full details →</a></div>`;
});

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
      ' · Sustained /pillow pregen on MC 26.3 (same seed, save flush included). See top 26.4 card for full 4,096-chunk forceload parity.';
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
    byId('memory-note').textContent = 'Ryzen 9 9900X · MC 26.3 saved-world baseline (4 GB heap, median of 3 starts). See top 26.4 card for Wave 15 AutoRAM (−64% peak RSS).';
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
    byId('play-note').textContent = 'MC 26.3 pure-Java FastDeflater on Ryzen 9 9900X (3.22× faster, 99.94% less temporary heap). Current builds also bundle native libdeflate v1.27 automatically.';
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
    byId('play-note').textContent = 'MC 26.3 manual AOT cache (−31% vs standard). Current built-in zero-flag Auto-AOT boots MC 26.4 in 0.78 s on desktop and 0.97 s on Raspberry Pi 4.';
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
  ['MC 26.4', '4,096 chunks', ['AOT boot', '0.78', 's'], ['Worldgen', '1,450', 'ch/s'], ['vs Vanilla', '5.0', '×']],
  ['Riptide 100', 'Async I/O', ['Tick rate', '20.0', 'TPS'], ['Peak RAM', '1,069', 'MB'], ['Max GC pause', '8', 'ms']],
  ['5 versions', 'Audit coverage', ['Files audited', '1,837', ''], ['Java verifiers', '58', ''], ['JS tests', '87', '']]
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

// Each comparison has its own scale and units. Warm RSS used twice the generation workload.
const comparisons = [
  {
    title: 'World generation', detail: 'Ryzen 9 9900X · 64 × 64 chunks · 8 GB heap · No tuning flags',
    labels: ['PillowMC · warm', 'Cold Auto-AOT', 'Cold JVM', 'Stock Spigot', 'Vanilla'],
    charts: [
      ['Throughput ↑', 'ch/s', [1450, 1022, 818, 279, 290]],
      ['Peak RSS ↓', 'MB', [1451, 1103, 1072, 2953, 3020]]
    ],
    note: 'Warm generation finished in 2.82 s with 100.00% biome parity across 6,291,456 cells. Warm peak RSS was measured at 8,192 chunks.',
    anchor: 'wave15-264'
  },
  {
    title: 'Sustained flight', detail: 'Riptide 100 · Async RegionFile I/O · All five versions',
    labels: ['PillowMC', 'Stock Spigot'],
    charts: [
      ['Tick rate ↑', 'TPS', [20, 2.06], ['20.0', '2.06']],
      ['PillowMC RSS ↓', 'MB', [1069, 718], null, ['Flight peak', 'After cooldown']]
    ],
    note: 'The longest GC pause was 8 ms, with zero old collections. Shutdown took 3.9 s after writing 1.7 GB across 580+ regions with sync-chunk-writes=true.',
    anchor: 'riptide'
  },
  {
    title: 'All five active versions', detail: '1,837/1,837 audited files · 58 Java verifiers · 87 JS tests',
    labels: ['26.4', '26.3 · default', '26.2', '26.1.2', '1.21.11'],
    charts: [['Audited files', '', [397,394,350,350,346], ['397/397','394/394','350/350','350/350','346/346']]],
    note: 'Use JDK 25+ for the 26.x line and JDK 21+ for 1.21.11. Legacy versions peaked at about 1.17–1.34 GB RSS and improved world generation by 27–46%.',
    anchor: 'versions'
  },
  {
    title: 'Raspberry Pi 4', detail: 'ARM64 · Zero-flag Auto-AOT · Linux nice +10 chunk workers · Zero swap',
    labels: ['PillowMC', 'Stock Spigot'],
    charts: [
      ['Warm saved-world boot ↓', 's', [0.97, 51.50], ['0.97', '51.50']],
      ['Peak RSS (1,024 ch, 1G) ↓', 'MiB', [465.3, 1046.2]]
    ],
    note: 'Wave 18 warm ARM64 Auto-AOT booted a saved MC 26.4 world in 0.97 s (fresh world 11.85 s) at 83–159 MiB live heap and 20.0 TPS with Server thread at NI=0 vs NI=10 workers. 1,024-chunk peak RSS fell 55.5% (zero swap) and 625-chunk gen hit 17.19 ch/s (4.07× faster than Stock Spigot).',
    anchor: 'raspberry-pi'
  }
];

switches('bench-switch', index => {
  const data = comparisons[index];
  const graphs = data.charts.map(([title, unit, values, formatted, labels = data.labels]) => {
    const max = Math.max(...values);
    const rows = values.map((value, i) => {
      const highlight = index === 2 || labels !== data.labels || i < (index === 0 ? 3 : 1);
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
    <div class="note">${data.note} <a href="wiki/benchmarks.html#${data.anchor}">Methodology →</a></div>`;
});

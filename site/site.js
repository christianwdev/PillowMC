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
      if (button.dataset.count) updateHoppers();
      else updateWorld();
    };
  }
}
byId('baselines').onchange = updateHoppers;
updateWorld();
updateHoppers();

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
copy.onclick = async () => {
  try {
    await navigator.clipboard.writeText(command.textContent);
    copy.textContent = 'Copied!';
  } catch {
    window.getSelection().selectAllChildren(command);
    copy.textContent = 'Select and copy manually';
  }
};

const menu = byId('menu');
const nav = byId('nav');
function setMenu(open) {
  menu.setAttribute('aria-expanded', String(open));
  nav.classList.toggle('open', open);
}
menu.onclick = () => setMenu(menu.getAttribute('aria-expanded') !== 'true');
nav.onclick = () => setMenu(false);

const root = document.documentElement;
const themeButton = byId('theme');
const themeColor = byId('theme-color');
const darkQuery = matchMedia('(prefers-color-scheme: dark)');
const isDark = () => root.dataset.theme === 'dark' || (!root.dataset.theme && darkQuery.matches);
function syncTheme() {
  const dark = isDark();
  const label = dark ? 'Switch to light mode' : 'Switch to dark mode';
  themeButton.setAttribute('aria-label', label);
  themeButton.title = label;
  if (themeColor) themeColor.content = dark ? '#130f22' : '#e1c2ff';
}
themeButton.onclick = () => {
  const next = isDark() ? 'light' : 'dark';
  root.dataset.theme = next;
  try { localStorage.setItem('theme', next); } catch {}
  syncTheme();
};
darkQuery.addEventListener('change', syncTheme);
syncTheme();

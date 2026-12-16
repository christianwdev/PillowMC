const article = document.querySelector('.wiki-article');
const headings = [...article.querySelectorAll('h2[id]')];
const outline = document.createElement('details');
outline.className = 'outline';
outline.innerHTML = '<summary>On this page</summary>';
const links = headings.map(heading => {
  const link = document.createElement('a');
  link.href = '#' + heading.id;
  link.textContent = heading.dataset.short || heading.textContent;
  link.onclick = () => { if (compact.matches) outline.open = false; };
  outline.append(link);
  return link;
});

const compact = matchMedia('(max-width: 1120px)');
function positionOutline() {
  outline.open = !compact.matches;
  if (compact.matches) article.querySelector('.lead').after(outline);
  else article.after(outline);
}
compact.addEventListener('change', positionOutline);
positionOutline();

let active;
function highlightHeading() {
  const current = headings.filter(h => h.getBoundingClientRect().top <= 112).at(-1) || headings[0];
  if (current === active) return;
  active = current;
  links.forEach((link, i) => {
    if (headings[i] === current) link.setAttribute('aria-current', 'location');
    else link.removeAttribute('aria-current');
  });
}
document.addEventListener('scroll', highlightHeading, {passive: true});
highlightHeading();

for (const pre of article.querySelectorAll('pre')) {
  const frame = document.createElement('div');
  frame.className = 'snippet';
  const button = document.createElement('button');
  button.textContent = 'Copy';
  button.setAttribute('aria-live', 'polite');
  pre.before(frame);
  frame.append(button, pre);
  copyButton(button, pre.querySelector('code') || pre);
}

const paths = {
  index: 'M3 5q5-2 9 1 4-3 9-1v14q-5-2-9 1-4-3-9-1zM12 6v14',
  configuration: 'M3 7h4m4 0h10M3 17h10m4 0h4M7 4h4v6H7zm6 10h4v6h-4z',
  commands: 'm4 5 7 7-7 7m9-1h7',
  tuning: 'M3 17a10 10 0 1 1 18 0M12 14l5-5M5 20h14',
  storage: 'M3 6c0-5 18-5 18 0s-18 5-18 0v12c0 5 18 5 18 0V6M3 12c0 5 18 5 18 0',
  benchmarks: 'M4 20V10m8 10V4m8 16v-7',
  developers: 'm7 6-5 6 5 6m10-12 5 6-5 6M14 3l-4 18'
};
for (const link of document.querySelectorAll('.wiki-sidebar a')) {
  const page = link.getAttribute('href').split('.')[0];
  link.insertAdjacentHTML('afterbegin',
    `<svg aria-hidden="true" class="icon" viewBox="0 0 24 24"><path d="${paths[page]}"/></svg>`);
}

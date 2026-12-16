(() => {
  const root = document.documentElement;
  function apply(mode) {
    root.dataset.theme = mode;
    const dark = mode === 'dark';
    document.querySelector('#theme-color').content = dark ? '#090b10' : '#f8fafc';
    const toggle = document.querySelector('#theme');
    if (toggle) {
      toggle.title = dark ? 'Switch to light mode' : 'Switch to dark mode';
      toggle.setAttribute('aria-label', toggle.title);
    }
  }

  let mode = 'dark';
  try {
    if (localStorage.getItem('theme') === 'light') mode = 'light';
  } catch {}
  apply(mode);
  document.addEventListener('DOMContentLoaded', () => {
    apply(mode);
    document.querySelector('#theme').onclick = () => {
      mode = mode === 'dark' ? 'light' : 'dark';
      apply(mode);
      try { localStorage.setItem('theme', mode); } catch {}
    };
  });
})();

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

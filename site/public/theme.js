try {
  const theme = localStorage.getItem('pillow-theme');
  if (theme === 'dark' || theme === 'light') document.documentElement.dataset.theme = theme;
} catch { /* Keep the default theme when storage is unavailable. */ }

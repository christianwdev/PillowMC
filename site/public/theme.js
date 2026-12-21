try {
  const theme = localStorage.getItem('pillow-theme');
  if (theme === 'dark' || theme === 'light') document.documentElement.dataset.theme = theme;
} catch { /* CSS follows the system preference when storage is unavailable. */ }

// While jobs run, ask for their state and reload once they are done. A page on which someone has started to
// type is left alone and offers the reload as a link instead.
const banner = document.querySelector('[data-busy]');

if (banner) {
  const text = banner.querySelector('[data-busy-text]');
  let edited = false;
  document.addEventListener('input', () => { edited = true; });

  const check = async () => {
    try {
      const response = await fetch('/status', { headers: { Accept: 'application/json' } });
      if (!response.ok || response.redirected) {
        return;
      }
      const status = await response.json();
      if (status.busy) {
        text.textContent = status.message + '…';
        setTimeout(check, 1000);
      } else if (edited) {
        text.textContent = 'New results are ready.';
      } else {
        location.reload();
      }
    } catch {
      setTimeout(check, 5000);
    }
  };
  setTimeout(check, 700);
}

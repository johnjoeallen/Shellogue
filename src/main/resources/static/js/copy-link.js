// Copy buttons on the Users page: a button with data-link puts that link on the clipboard.
// The content security policy forbids inline scripts, so this is a file of its own.
async function copy(text) {
  try {
    await navigator.clipboard.writeText(text);
    return true;
  } catch {
    const area = document.createElement('textarea');
    area.value = text;
    area.setAttribute('readonly', '');
    area.style.cssText = 'position:fixed;left:-1000px;top:0';
    document.body.append(area);
    area.select();
    let ok = false;
    try { ok = document.execCommand('copy'); } catch { /* no clipboard access */ }
    area.remove();
    return ok;
  }
}

document.addEventListener('click', async (e) => {
  const button = e.target.closest('button[data-link]');
  if (!button) return;
  const title = button.title;
  const ok = await copy(button.dataset.link);
  if (!ok) window.prompt('Copy this link', button.dataset.link); // the browser refused: let the person copy it by hand
  if (ok) { button.classList.add('done'); button.title = 'Copied'; }
  setTimeout(() => { button.classList.remove('done'); button.title = title; }, 1500);
});

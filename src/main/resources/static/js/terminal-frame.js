// The terminal page: xterm.js drawing a real pseudo-terminal on the server, over /ws/terminal. It runs in a frame inside
// the app and talks to the app only through postMessage, same origin. The app says which conversation to open; this
// page tells the app when the terminal is ready and when it has ended.
(() => {
  'use strict';
  const ORIGIN = location.origin;
  const app = window.parent;
  const MAX_INPUT = 16 * 1024; // characters per message, well under what the server accepts

  const term = new Terminal({
    cursorBlink: true,
    fontFamily: 'ui-monospace, SFMono-Regular, Menlo, Consolas, "Liberation Mono", monospace',
    fontSize: 14,
    scrollback: 5000,
    macOptionIsMeta: true,
    theme: { background: '#05080d', foreground: '#dbe4ef', cursor: '#6a9be8', selectionBackground: '#31507c' },
  });
  const fit = new FitAddon.FitAddon();
  term.loadAddon(fit);
  term.open(document.getElementById('term'));
  fit.fit();

  let ws = null;
  let ended = false;
  const tell = (m) => app.postMessage(m, ORIGIN);
  const send = (m) => { if (ws && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(m)); };
  const note = (text, colour = '2') => term.write(`\r\n\x1b[${colour}m[${text}]\x1b[0m\r\n`);

  function end(reason, failed) {
    if (ended) return;
    ended = true;
    term.options.disableStdin = true;
    note(reason, failed ? '31' : '2');
    tell({ t: 'terminal-closed', reason, failed: !!failed });
  }

  function open(conv, command) {
    ws = new WebSocket(`${location.protocol === 'https:' ? 'wss' : 'ws'}://${location.host}/ws/terminal`);
    ws.onopen = () => send({ t: 'open', conv, cols: term.cols, rows: term.rows, command });
    ws.onmessage = (e) => {
      let m;
      try { m = JSON.parse(e.data); } catch { return; }
      if (m.t === 'out') term.write(Uint8Array.from(atob(m.data), (c) => c.charCodeAt(0)));
      else if (m.t === 'opened') { tell({ t: 'terminal-opened' }); term.focus(); }
      else if (m.t === 'closed') end(m.reason || 'The terminal was closed.', false);
      else if (m.t === 'error') end(m.message || 'The terminal could not be opened.', true);
    };
    ws.onerror = () => end('Could not reach the Shellogue server.', true);
    ws.onclose = () => end('The connection to Shellogue was lost.', true);
  }

  term.onData((data) => {
    for (let i = 0; i < data.length; ) {
      let j = Math.min(data.length, i + MAX_INPUT);
      // Do not cut a character in half.
      if (j < data.length && data.charCodeAt(j - 1) >= 0xd800 && data.charCodeAt(j - 1) <= 0xdbff) j--;
      send({ t: 'in', data: data.slice(i, j) });
      i = j;
    }
  });
  term.onResize(({ cols, rows }) => send({ t: 'resize', cols, rows }));
  new ResizeObserver(() => { try { fit.fit(); } catch { /* not laid out yet */ } }).observe(document.getElementById('term'));
  window.addEventListener('focus', () => term.focus());

  window.addEventListener('message', (e) => {
    if (e.origin !== ORIGIN || e.source !== app) return; // only the app that framed this page
    const m = e.data;
    if (m && m.t === 'terminal-open' && typeof m.conv === 'string' && !ws) open(m.conv, typeof m.command === 'string' ? m.command : '');
  });
  tell({ t: 'terminal-ready' });
})();

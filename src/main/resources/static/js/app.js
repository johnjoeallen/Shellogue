import { h, s, clear } from './dom.js';
import { formatDuration, formatTime, sanitizeOutput } from './format.js';
import { visualise, toCsv } from './parse.js';
import { hopTarget } from './hop.js';
import { HOSTS, execute, newShell, samplePoints } from './mock.js';
import { COMMANDS, findCommand, matchCommands } from './commands.js';
import { mountHelp, openHelp, closeHelp, parseMan, parseInfo, problem } from './help-panel.js';
import { renderDocument } from './document.js';
import { renderRaw, renderNative, nativeIsChart, renderTable, renderBarChart, renderLines } from './render.js';

const USER = 'jallen';
let nextId = 1;

const state = {
  view: 'conversation', // conversation | dashboard | keys | demo
  hosts: HOSTS.map((x) => ({ ...x })),
  conversations: [],
  activeId: null,
  pins: [],
  // AI: aiOn lets ? send questions at all. aiShell is the context level: false is "chat only" (your earlier ? questions and its
  // replies), true is "chat + shell" (also your recent commands and their output). Both are kept per user on the server (and copied in this browser).
  aiOn: localStorage.getItem('shellogue.ai.on') !== 'off',
  aiShell: localStorage.getItem('shellogue.ai.shell') === 'on',
  aiShellChosen: localStorage.getItem('shellogue.ai.shell') !== null,
  visualDefault: false, // whether a new conversation starts with visualisation on: the user's own choice, kept on the server
  ai: null, // what /api/ai says: {available, endpoint, model, remaining?}
  aiPanel: false, // the AI panel beside the chat is open
  wrap: true,
  timestamps: true,
  selected: null, // selected output block
  paletteIndex: 0,
  me: null,
  demoImages: [], // the demo machines a demo user may start: { key, label, host }
  demoBusy: null, // key of the sandbox being started
  demoError: '',
  demoWait: null, // { position, message } while waiting for a free machine
  imagesAuto: false, // /images on: fetch the remote images of every document (until the page is reloaded)
  visualPrefs: {}, // recipe id -> 'table' | 'chart', this user's last choice, loaded after sign-in
  live: false, // true when the user has real hosts; otherwise the simulated demo is shown
};

function conversation(title, hostName) {
  const c = { id: nextId++, title, host: hostName, shell: newShell(hostName), blocks: [], visual: !!state.visualDefault, terminal: false, watches: [], live: false, serverId: null, status: 'new' };
  state.conversations.push(c);
  return c;
}

const active = () => state.conversations.find((c) => c.id === state.activeId);
const hostOf = (name) => state.hosts.find((x) => x.name === name);

// ---------- block model ----------
function addBlock(conv, block) {
  block.id = nextId++;
  conv.blocks.push(block);
  if (conv === active() && state.view === 'conversation') mountBlock(block);
  return block;
}

function note(conv, title, body, tone) {
  return addBlock(conv, { type: 'note', title, body, tone });
}

// ---------- shell execution ----------
/** {@code plain}: the command was typed with a leading backslash, so its output is shown as the text it is, never as a document, table or tree. */
function runShell(conv, text, plain = false, fromAi = false) {
  if (conv.live) return runLive(conv, text, false, plain, fromAi);
  addBlock(conv, { type: 'cmd', text, ...(fromAi ? { fromAi: true } : {}) });
  const host = hostOf(conv.host);
  if (!host || host.state !== 'connected') {
    note(conv, `Not connected to ${conv.host}`, 'The command was not sent. Conversation history is kept; reconnect with /connect ' + conv.host + '.', 'error');
    return;
  }
  const started = new Date();
  const t0 = performance.now();
  const block = addBlock(conv, { type: 'out', cmd: text, host: conv.host, raw: '', exit: null, started, running: true, dataset: null, view: 'raw', plain });
  const { lines, exit } = execute(conv.shell, text);
  let i = 0;
  const timer = setInterval(() => {
    if (i < lines.length) {
      block.raw += (block.raw ? '\n' : '') + lines[i++];
      refreshBlock(block);
      return;
    }
    clearInterval(timer);
    block.running = false;
    block.exit = exit;
    block.durationMs = performance.now() - t0;
    refreshBlock(block);
    updateHeader();
    scrollToEnd();
    // The simulated shell has no server behind it, so ask for the dataset; a real shell's arrives with the end message.
    if (plain) return;
    visualise(csrfHeaders(), text, block.raw).then((ds) => {
      if (!ds) return;
      block.dataset = ds;
      block.view = conv.visual ? initialView(ds) : 'raw'; // fixed at run time; toggling never rewrites old blocks
      refreshBlock(block);
    });
  }, 35);
}

// ---------- AI assistant ----------
// Advice only: a question goes to the provider the server is set up with, with or without the recent commands and their
// output, and comes back as a document plus commands you may put in the command box. Nothing here runs anything.
const AI_HISTORY = 8;

function remember(key, value) {
  try { localStorage.setItem(key, value); } catch { /* private mode: it just is not remembered */ }
}

/**
 * The user's switches (visualisation, AI on, AI context) are kept on the server, so they are the same after an update, a
 * new browser or a new sign-in. This browser's own copy (localStorage) is what the page starts with, until the server answers.
 */
function savePreferences(changes) {
  if (!state.me) return;
  fetch('/api/preferences', { method: 'PUT', headers: csrfHeaders(), body: JSON.stringify(changes) }).catch(() => {});
}

/** What the server has for this user. A switch it has never been told about is filled in from this browser's copy (once), so nothing chosen before is lost. */
function applyPreferences(p) {
  const up = {};
  if (typeof p.aiOn === 'boolean') { state.aiOn = p.aiOn; remember('shellogue.ai.on', p.aiOn ? 'on' : 'off'); }
  else if (localStorage.getItem('shellogue.ai.on') !== null) up.aiOn = state.aiOn;
  if (typeof p.aiShell === 'boolean') { state.aiShell = p.aiShell; state.aiShellChosen = true; remember('shellogue.ai.shell', p.aiShell ? 'on' : 'off'); }
  else if (state.aiShellChosen) up.aiShell = state.aiShell;
  if (typeof p.visual === 'boolean') {
    state.visualDefault = p.visual;
    for (const c of state.conversations) if (!c.visualTouched) c.visual = p.visual; // conversations made before the answer came
  }
  if (Object.keys(up).length) savePreferences(up);
}

function setAiOn(on) { state.aiOn = on; remember('shellogue.ai.on', on ? 'on' : 'off'); savePreferences({ aiOn: on }); }

function setAiShell(on) { state.aiShell = on; state.aiShellChosen = true; remember('shellogue.ai.shell', on ? 'on' : 'off'); savePreferences({ aiShell: on }); }

/** Earlier ? questions of this conversation and the replies, oldest first. Only these go with a question in "chat only". */
function aiChat(conv) {
  return aiThread(conv).filter((e) => e.status === 'done' && e.answer?.text).slice(-6).map((e) => ({ question: e.question, answer: e.answer.text }));
}

/** The recent finished commands of this conversation with what they printed, newest last. */
function aiHistory(conv) {
  return conv.blocks.filter((b) => b.type === 'out' && !b.running && typeof b.raw === 'string').slice(-AI_HISTORY)
    .map((b) => ({ command: b.cmd, output: b.raw.length > 20000 ? b.raw.slice(-20000) : b.raw, exit: typeof b.exit === 'number' ? b.exit : null }));
}

function aiWhere() {
  const a = state.ai;
  return a?.endpoint ? `${a.endpoint}${a.model ? ' (' + a.model + ')' : ''}` : 'the AI provider';
}

/** This conversation's exchanges with the assistant, oldest first. They live in the AI panel, not in the chat. */
function aiThread(conv) { return (conv.aiThread ||= []); }

async function runAi(conv, question) {
  if (!state.ai?.available) {
    addBlock(conv, { type: 'cmd', text: '? ' + question, ai: true });
    return note(conv, 'The AI assistant is not set up', (state.ai?.reason || 'This server has no AI provider key.') + ' There is nothing to ask until it is set up. Everything else works as usual.', 'error');
  }
  if (!question) return note(conv, 'Ask a question', 'Type a question after the ?, for example ? why is the disk almost full.', 'error');
  if (!state.aiOn) {
    addBlock(conv, { type: 'cmd', text: '? ' + question, ai: true });
    return note(conv, 'AI is off', 'Nothing was sent. Turn it on with the AI button under the command box or /ai on, then ask again.', 'error');
  }
  // The question and its answer go in the AI panel beside the chat, so the chat keeps only commands and their output.
  const entry = { question, status: 'thinking' };
  const earlier = aiChat(conv); // taken before this question is added to the thread
  aiThread(conv).push(entry);
  state.aiPanel = true;
  renderAiPanel();
  try {
    const r = await fetch('/api/ai', { method: 'POST', headers: csrfHeaders(), body: JSON.stringify({ question, shell: state.aiShell, host: conv.host, chat: earlier, history: state.aiShell ? aiHistory(conv) : [], conversation: conv.live ? conv.serverId : undefined }) });
    if (!r.ok) { // refused before anything was asked: a plain JSON error
      const body = await r.json().catch(() => ({}));
      entry.status = 'error';
      entry.message = body.message || `The request failed (${r.status}).`;
    } else {
      await readAnswer(r, entry);
    }
  } catch (e) {
    // The connection to Shellogue itself failed: say how far it got, and keep what had already arrived.
    console.warn('AI request failed', e);
    entry.status = 'error';
    entry.message = entry.partial
      ? `The connection to Shellogue dropped after ${entry.partial.length} characters of the answer.`
      : 'Could not reach the Shellogue server.';
  }
  renderAiPanel();
}

/** Redraw the AI panel at most once a frame, however many pieces of an answer arrive. */
let aiRedraw = 0;
function scheduleAiRender() {
  if (aiRedraw) return;
  aiRedraw = requestAnimationFrame(() => { aiRedraw = 0; renderAiPanel(); });
}

/**
 * Read an answer as it is written: server-sent events (start, delta, done, error). The text so far is shown as plain text
 * while it arrives and drawn as a document when it is complete, so nothing a model writes is ever treated as markup.
 */
async function readAnswer(response, entry) {
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  const handle = (name, data) => {
    if (name === 'start') {
      entry.status = 'writing';
      entry.sent = data.sent;
      entry.provider = data.provider;
    } else if (name === 'delta') {
      entry.partial = (entry.partial || '') + data.text;
      scheduleAiRender();
    } else if (name === 'done') {
      entry.status = 'done';
      entry.answer = data;
      if (typeof data.remaining === 'number' && state.ai) state.ai.remaining = data.remaining;
    } else if (name === 'error') {
      entry.status = 'error';
      entry.message = data.message || 'The AI service could not answer.';
    }
  };
  for (;;) {
    const { value, done } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    let cut;
    while ((cut = buffer.indexOf('\n\n')) >= 0) {
      const block = buffer.slice(0, cut);
      buffer = buffer.slice(cut + 2);
      let name = null;
      let data = null;
      for (const line of block.split('\n')) {
        if (line.startsWith('event: ')) name = line.slice(7);
        else if (line.startsWith('data: ')) data = line.slice(6);
      }
      if (name && data) {
        try { handle(name, JSON.parse(data)); } catch (e) { console.warn('AI event unreadable', name, e); }
      }
    }
  }
  if (entry.status === 'thinking' || entry.status === 'writing') { // the stream ended without a verdict
    entry.status = 'error';
    entry.message = entry.partial
      ? `The answer stopped after ${entry.partial.length} characters: the connection ended early.`
      : 'The connection ended before any answer arrived.';
  }
}

/** Put a suggested command in the command box. It is not run: the person reads it and presses Enter. */
function useCommand(text) {
  const input = document.getElementById('input');
  if (!input) return;
  input.value = text;
  input.dispatchEvent(new Event('input', { bubbles: true }));
  input.focus();
  input.setSelectionRange(text.length, text.length);
}

async function copyText(text) {
  try {
    await navigator.clipboard.writeText(text);
    return true;
  } catch {
    const area = h('textarea', { style: 'position:fixed;left:-1000px;top:0', 'aria-hidden': 'true' });
    area.value = text;
    document.body.append(area);
    area.select();
    let ok = false;
    try { ok = document.execCommand('copy'); } catch { /* no clipboard access */ }
    area.remove();
    return ok;
  }
}

/** Run a command the assistant suggested, in the conversation it was asked in, exactly as if it had been typed there. */
function runSuggested(conv, command) {
  if (!state.conversations.includes(conv)) return;
  if (conv !== active() || state.view !== 'conversation') openConversation(conv.id);
  rememberCommand(command); // a command run from a suggestion is recalled with the up arrow like one that was typed
  runShell(conv, command, false, true);
}

/** One suggested command: the command itself and Copy, Paste and Run. A plain click on Run asks first; Ctrl or Cmd+click does not. */
function suggestedCommand(conv, command) {
  const row = h('div', { class: 'ai-cmd' });
  let stopWatching = null;
  const draw = (mode) => {
    if (stopWatching) { stopWatching(); stopWatching = null; }
    const actions = h('div', { class: 'ai-cmd-actions' });
    if (mode === 'confirm') {
      const confirm = h('button', { class: 'chip primary', text: 'Confirm', onclick: () => { draw('idle'); runSuggested(conv, command); } });
      const cancel = h('button', { class: 'chip', text: 'Cancel', onclick: () => draw('idle') });
      actions.append(h('span', { class: 'ai-ask', text: `Run on ${conv.host}?` }), confirm, cancel);
      const away = (e) => { if (!row.contains(e.target)) draw('idle'); };
      const key = (e) => { if (e.key === 'Escape') draw('idle'); };
      document.addEventListener('mousedown', away, true);
      document.addEventListener('keydown', key, true);
      stopWatching = () => { document.removeEventListener('mousedown', away, true); document.removeEventListener('keydown', key, true); };
      queueMicrotask(() => confirm.focus());
    } else {
      const copy = h('button', { class: 'chip', text: 'Copy', title: 'Copy the command', onclick: async (e) => {
        const ok = await copyText(command);
        e.target.textContent = ok ? 'Copied' : 'Could not copy';
        setTimeout(() => { e.target.textContent = 'Copy'; }, 1500);
      } });
      const paste = h('button', { class: 'chip', text: 'Paste', title: 'Put it in the command box, to read and run yourself', onclick: () => useCommand(command) });
      const run = h('button', { class: 'chip primary', text: `Run on ${conv.host}`, title: 'Run it here. Ctrl+click (Cmd+click on a Mac) runs it without asking.', onclick: (e) => {
        if (e.ctrlKey || e.metaKey) runSuggested(conv, command); else draw('confirm');
      } });
      actions.append(copy, paste, run);
    }
    row.replaceChildren(h('code', { class: 'ai-cmd-text', text: command }), actions);
  };
  draw('idle');
  return row;
}

/** One exchange in the AI panel: the question, then the answer (or that it is on its way, or why there is none). */
function aiEntry(conv, e) {
  const a = state.ai;
  const wrap = h('div', { class: 'ai-entry' }, h('div', { class: 'ai-q' }, h('code', { text: '? ' + e.question })));
  const card = h('div', { class: 'card ai' });
  wrap.append(card);
  if (e.status === 'thinking') {
    card.append(h('p', { class: 'muted', text: 'Thinking…' }));
    return wrap;
  }
  if (e.status === 'writing') {
    card.append(e.partial ? h('pre', { class: 'raw ai-partial', text: e.partial }) : h('p', { class: 'muted', text: 'Thinking…' }));
    if (e.partial) card.append(h('p', { class: 'muted', text: 'Writing…' }));
    return wrap;
  }
  if (e.status === 'error') {
    card.classList.add('card-error');
    if (e.partial) card.append(h('pre', { class: 'raw ai-partial', text: e.partial }));
    card.append(h('p', { text: e.message }));
    return wrap;
  }
  const ans = e.answer;
  card.append(ans.dataset ? renderDocument(ans.dataset, null) : h('pre', { class: 'raw', text: ans.text }));
  if (ans.commands?.length) {
    card.append(h('div', { class: 'ai-commands' },
      h('div', { class: 'muted', text: 'Suggested commands. Nothing runs until you confirm.' }),
      ...ans.commands.map((c) => suggestedCommand(conv, c))));
  }
  const s = ans.sent || {};
  const earlier = s.exchanges ? `${s.exchanges} earlier ${s.exchanges === 1 ? 'exchange' : 'exchanges'}` : '';
  const shell = s.shell ? `your last ${s.commands} command${s.commands === 1 ? '' : 's'} and their output (${Math.max(1, Math.round(s.bytes / 1024))} KB, secrets removed)` : '';
  const help = s.help?.length ? `Shellogue's own help pages (${s.help.map((p) => '/help ' + p).join(', ')})` : '';
  const parts = [earlier, shell, help].filter(Boolean);
  const sent = ans.restored ? 'From an earlier session. What was sent with this question is not kept.' : parts.length
    ? `Sent with your question: ${parts.join(' and ')}${s.shell ? '' : ', and no shell commands or output'} to ${aiWhere()}.`
    : `Only your question was sent to ${aiWhere()}.`;
  card.append(h('div', { class: 'ai-foot muted' },
    h('span', { text: sent }),
    h('span', { text: ' AI can be wrong: check a command before you run it.' }),
    typeof ans.remaining === 'number' ? h('span', { text: ` ${ans.remaining} of ${a?.demoLimit ?? 50} questions left on this demo account.` }) : null));
  return wrap;
}

/** The AI panel, right of the chat and before the manual panel: this conversation's exchanges with the assistant, kept out of the chat's flow. */
function renderAiPanel() {
  const panel = document.getElementById('ai');
  const app = document.getElementById('app');
  if (!panel || !app) return;
  const conv = active();
  const show = !!(state.aiPanel && state.view === 'conversation' && conv && state.ai?.available);
  panel.hidden = !show;
  app.classList.toggle('has-ai', show);
  if (!show) { panel.replaceChildren(); return; }
  const thread = aiThread(conv);
  const level = !state.aiOn ? 'off' : state.aiShell ? 'chat + shell' : 'chat only';
  const before = panel.querySelector('.ai-body');
  const stick = !before || before.scrollHeight - before.scrollTop - before.clientHeight < 60; // follow the answer unless the person scrolled up
  const keep = before ? before.scrollTop : 0;
  const body = h('div', { class: 'ai-body', tabindex: '0' });
  if (!thread.length) {
    body.append(h('p', { class: 'muted', text: 'Ask with a ? in the command box, for example ? why is the disk almost full. The answers appear here, beside the chat, so the chat keeps only your commands and their output.' }));
  } else {
    thread.forEach((e) => body.append(aiEntry(conv, e)));
  }
  panel.replaceChildren(
    h('div', { class: 'ai-head' },
      h('div', { class: 'help-title' }, h('strong', { text: 'AI assistant' }), h('span', { class: 'help-sub', text: `${aiWhere()} · context: ${level}` })),
      h('button', { class: 'help-nav', text: 'Clear', title: 'Forget this conversation with the assistant', disabled: !thread.length, onclick: () => { conv.aiThread = []; renderAiPanel(); } }),
      h('button', { class: 'help-nav help-close', text: '×', title: 'Close the panel (/ai panel opens it again)', 'aria-label': 'Close the AI panel', onclick: () => { state.aiPanel = false; renderAiPanel(); } })),
    body);
  body.scrollTop = stick ? body.scrollHeight : keep;
}

// ---------- slash commands ----------
let helpConv = null; // server id of the conversation the manual panel is showing
function manual(conv, request, usage) {
  if (!request) return note(conv, 'Manual', usage, 'error');
  const bad = problem(request);
  if (bad) return note(conv, 'Manual', bad, 'error');
  if (!conv.live) return note(conv, 'Live hosts only', `/${request.kind} reads the manual from the host, so it works on a live conversation. This one is simulated.`);
  helpConv = conv.serverId;
  openHelp(request);
}

const handlers = {
  help: (c, args) => {
    const topic = (args[0] || 'index').toLowerCase().replace(/^\//, '') || 'index';
    openHelp({ kind: 'help', topic });
  },
  hosts: (c) => note(c, 'Authorised hosts', () => h('div', { class: 'help' }, state.hosts.map((x) => h('div', { class: 'help-row' },
    h('code', { text: x.name }), h('span', { text: `${x.hostname} · ${x.live ? 'as ' + x.accounts.join(', ') : x.state}` }))))),
  connect: (c, args) => {
    const host = hostOf(args[0] || '');
    if (host && host.live) { openHost(host.name, args[1]); return; }
    if (!host) return note(c, 'Unknown host', args[0] ? `"${args[0]}" is not in the host inventory. Use /hosts to list authorised hosts.` : 'Usage: /connect <host>', 'error');
    host.state = 'connected';
    let target = state.conversations.find((x) => x.host === host.name);
    if (!target) target = conversation('Chat 1', host.name);
    openConversation(target.id);
    note(target, `Connected to ${host.name}`, 'Simulated connection. In the real product the host key is verified against the pinned fingerprint first.');
  },
  disconnect: (c) => { if (c.live) return note(c, 'Not available yet', 'Live shells end when idle or when an administrator removes your access.'); hostOf(c.host).state = 'disconnected'; note(c, `Disconnected from ${c.host}`, 'Shell state on the host may be lost. History here is kept.'); renderNav(); updateHeader(); },
  sessions: (c) => note(c, 'Conversations', () => h('div', { class: 'help' }, state.conversations.map((x) => h('div', { class: 'help-row' },
    h('code', { text: x.title }), h('span', { text: `${x.host} · ${hostOf(x.host).state} · ${x.blocks.filter((b) => b.type === 'out').length} outputs` }))))),
  visual: (c, args = []) => { // the button on the page calls this with no arguments
    if ((args[0] || '').toLowerCase() === 'reset') return resetViewChoices(c);
    c.visual = !c.visual; c.visualTouched = true; state.visualDefault = c.visual; savePreferences({ visual: c.visual }); renderComposer(); note(c, `Visualisation ${c.visual ? 'ON' : 'OFF'}`, c.visual ? 'Subsequent output is shown graphically when a parser recognises it. Raw output is always kept.' : 'Subsequent output is shown as raw text. Earlier blocks are unchanged.'); 
  },
  man: (c, args) => manual(c, parseMan(args), 'Usage: /man [section] <topic>, for example /man ls or /man 5 passwd'),
  info: (c, args) => manual(c, parseInfo(args), 'Usage: /info <topic> or /info <manual> <node>, for example /info coreutils "ls invocation"'),
  terminal: (c) => (c.live ? openTerminal(c) : (c.terminal = !c.terminal, render())),
  chat: (c, args) => newChat(c, args.join(' ').trim()),
  title: (c, args) => setTitle(c, args),
  chart: (c, args) => retro(c, 'chart', args),
  table: (c) => retro(c, 'table'),
  tree: (c) => retro(c, 'tree'),
  render: (c, args) => renderAs(c, (args[0] || '').toLowerCase()),
  images: (c, args) => images(c, args),
  watch: (c, args) => (c.live ? note(c, 'Not available yet', '/watch is not implemented for live hosts yet.') : startWatch(c, args)),
  stop: (c) => {
    if (c.live) {
      const running = [...c.blocks].reverse().find((b) => b.type === 'out' && b.running);
      if (!running) return note(c, 'Nothing to stop', 'No command is running in this conversation.');
      return interrupt(c);
    }
    const w = [...c.watches].reverse().find((x) => x.running);
    if (!w) return note(c, 'Nothing to stop', 'There is no running watch in this conversation.');
    stopWatch(w);
  },
  pin: (c) => { const b = target(c); if (!b) return; pin(b); },
  export: (c, args) => {
    const b = target(c);
    if (!b) return;
    if (args[0] !== 'csv') return note(c, 'Export', 'Usage: /export csv', 'error');
    exportCsv(b);
  },
  history: (c, args) => {
    const q = args.join(' ').toLowerCase();
    // Every command that was sent to a shell, with the output it produced (the next 'out' block for the same command).
    const hits = [];
    for (const x of state.conversations) {
      x.blocks.forEach((b, i) => {
        if (b.type !== 'cmd' || b.app || b.ai || !b.text.toLowerCase().includes(q)) return;
        const out = x.blocks.slice(i + 1).find((o) => o.type === 'out' || o.type === 'cmd');
        hits.push({ conv: x, cmd: b.text, out: out && out.type === 'out' && out.cmd === b.text ? out : null });
      });
    }
    const shown = hits.slice(-20);
    note(c, `History${q ? ` matching "${q}"` : ''}`, shown.length
      ? () => h('div', { class: 'history' }, shown.map((e) => historyRow(c, e)))
      : 'No matches.');
  },
  forget: async (c) => {
    if (c.live) {
      const r = await fetch(`/api/conversations/${encodeURIComponent(c.serverId)}/transcript`, { method: 'DELETE', headers: csrfHeaders() }).catch(() => null);
      if (!r || !r.ok) return note(c, 'Not forgotten', 'The saved history could not be deleted. Try again.', 'error');
    }
    c.blocks = []; c.aiThread = []; c.watches.forEach(stopWatch); state.selected = null; render(); renderAiPanel();
    note(c, 'History deleted', 'This chat was cleared and its saved history deleted. The audit log is not affected.');
  },
  clear: (c) => { c.blocks = []; c.watches.forEach(stopWatch); state.selected = null; render(); },
  keys: () => { state.view = 'keys'; render(); },
  ai: (c, args = []) => {
    if (!state.ai?.available) return note(c, 'The AI assistant is not set up', (state.ai?.reason || 'This server has no AI provider key.') + ' There is nothing to turn on until it is set up.', 'error');
    const word = (args[0] || '').toLowerCase();
    if (word === 'on') setAiOn(true);
    else if (word === 'off') setAiOn(false);
    else if (word === 'chat') setAiShell(false);
    else if (word === 'shell') setAiShell(true);
    else if (word === 'panel') { state.aiPanel = !state.aiPanel; renderAiPanel(); return; }
    else if (!word) setAiOn(!state.aiOn);
    else return note(c, 'AI', 'Usage: /ai [on|off|chat|shell|panel]. on and off turn the assistant on or off; chat and shell choose what goes with a question; panel shows or hides the AI panel.', 'error');
    renderComposer();
    renderAiPanel();
    const where = aiWhere();
    const level = state.aiShell
      ? `Chat + shell: with a question go your earlier ? questions and its replies, and your last few commands and their output from this conversation (about 8 KB at most, with passwords, keys and tokens taken out).`
      : `Chat only: with a question go your earlier ? questions and its replies. No shell commands or output are sent.`;
    note(c, state.aiOn ? 'AI on' : 'AI off', state.aiOn ? `A question that starts with ? goes to ${where}. ${level} Nothing is sent until you ask.` : 'A question that starts with ? sends nothing.');
  },
  wrap: (c) => { state.wrap = !state.wrap; document.body.classList.toggle('nowrap', !state.wrap); note(c, `Line wrapping ${state.wrap ? 'on' : 'off'}`, ''); },
  timestamps: (c) => { state.timestamps = !state.timestamps; document.body.classList.toggle('no-ts', !state.timestamps); note(c, `Timestamps ${state.timestamps ? 'on' : 'off'}`, ''); },
};

function route(conv, raw) {
  const text = raw.trim();
  if (!text) return;
  if (text.startsWith('\\')) return runShell(conv, text.slice(1), true); // literal-shell escape: also no rendering of the output
  if (text.startsWith('?')) return runAi(conv, text.slice(1).trim());
  if (text.startsWith('/')) {
    const [word, ...args] = text.slice(1).split(/\s+/);
    if (findCommand(word) && handlers[word]) { addBlock(conv, { type: 'cmd', text, app: true }); return handlers[word](conv, args); }
  }
  runShell(conv, text);
}

// ---------- /history ----------
const HISTORY_PREVIEW_LINES = 40;

/**
 * One command from the history. When it has output, an arrow opens that output nested under it, and "Show again" puts
 * a copy of it back at the end of this conversation. Nothing is run again.
 */
function historyRow(current, e) {
  const where = e.conv === current ? '' : e.conv.host; // other conversations are told apart by host, never by their title
  const head = [h('code', { text: e.cmd }), where ? h('span', { class: 'muted', text: ` · ${where}` }) : null];
  if (!e.out) return h('div', { class: 'history-row' }, h('span', { class: 'bar-arrow-spacer' }), ...head, h('span', { class: 'muted', text: ' · no output' }));

  const lines = e.out.raw.split('\n');
  const long = lines.length > HISTORY_PREVIEW_LINES;
  const body = h('div', { class: 'history-out', hidden: true },
    renderRaw(long ? lines.slice(0, HISTORY_PREVIEW_LINES).join('\n') : e.out.raw),
    long ? h('div', { class: 'muted', text: `… ${lines.length - HISTORY_PREVIEW_LINES} more lines` }) : null,
    h('button', { class: 'link', type: 'button', text: 'Show again', title: 'Put this output back at the end of the conversation (the command is not run again)', onclick: () => bringBack(current, e.out) }));
  const arrow = h('button', { class: 'bar-arrow', type: 'button', 'aria-expanded': 'false', 'aria-label': `Show the output of ${e.cmd}`, onclick: () => {
    const open = arrow.getAttribute('aria-expanded') !== 'true';
    arrow.setAttribute('aria-expanded', String(open));
    body.hidden = !open;
  } });
  return h('div', { class: 'history-item' }, h('div', { class: 'history-row' }, arrow, ...head), body);
}

/** A finished copy of an earlier output, appended to the conversation. */
function bringBack(conv, out) {
  addBlock(conv, { type: 'out', cmd: out.cmd, host: out.host, raw: out.raw, exit: out.exit, started: out.started, durationMs: out.durationMs,
    running: false, dataset: out.dataset, view: 'raw', replay: true });
}

// ---------- retrospective visualisation ----------
function visualOff(conv, what) {
  if (conv.visual) return false;
  note(conv, 'Visualisation is off', `${what} needs visualisation. Turn it on with /visual, then run the command again.`, 'error');
  return true;
}

function target(conv) {
  const eligible = (b) => b.type === 'out' && b.dataset && !b.running;
  const b = state.selected && conv.blocks.includes(state.selected) && eligible(state.selected) ? state.selected : [...conv.blocks].reverse().find(eligible);
  if (!b) note(conv, 'No eligible output', 'None of the output blocks in this conversation can be structured. Try df -h, free -m, lsblk -J or ps.', 'error');
  return b;
}

function retro(conv, view, args = []) {
  if (visualOff(conv, `/${view}`)) return;
  const b = target(conv);
  if (!b) return;
  if (!setView(b, view)) note(conv, `Cannot render as ${view}`, `This output is a ${b.dataset.kind}; ${view} does not apply. Raw output is unchanged.`, 'error');
}

/** The output /render works on: the one selected, or else the latest finished one that has text. */
function outputTarget(conv) {
  const eligible = (b) => b.type === 'out' && !b.running && b.raw;
  return state.selected && conv.blocks.includes(state.selected) && eligible(state.selected) ? state.selected : [...conv.blocks].reverse().find(eligible);
}

/**
 * /render shows output the way its content suggests. With no name it shows the structured view the command already earned
 * (a file read with cat, bat or head is recognised by its extension); with a name (md, json, csv, tsv) the server is asked to
 * read the output as that, whatever command made it. Nothing is re-run, and the raw output is always kept.
 */
async function renderAs(conv, as) {
  if (visualOff(conv, '/render')) return;
  const b = outputTarget(conv);
  if (!b) return note(conv, 'Nothing to render', 'Run a command first, for example cat README.md.', 'error');
  if (b.truncated) return note(conv, 'Cannot render this', 'The output was cut off at the size limit, so it would not be the whole file. Raw output is unchanged.', 'error');
  if (!as) {
    if (!b.dataset) return note(conv, 'Nothing to render', 'No recipe recognises this output. Say what it is: /render md, /render json, /render csv or /render tsv.', 'error');
    setView(b, nativeChip(b.dataset));
    return;
  }
  const ds = await visualise(csrfHeaders(), b.cmd, b.raw, as);
  if (ds === 'unknown') return note(conv, 'Unknown format', `"${as}" is not a format I can render. Use md (or markdown), json, csv or tsv.`, 'error');
  if (!ds) return note(conv, `Cannot render as ${as}`, `This output does not read as ${as}. Raw output is unchanged.`, 'error');
  b.dataset = ds;
  setView(b, nativeChip(ds));
}

/** Which toolbar button the native view corresponds to. */
function nativeChip(ds) {
  if (!ds) return null;
  return ds.kind === 'tree' ? 'tree' : ds.kind === 'document' ? 'document' : nativeIsChart(ds) ? 'chart' : 'table';
}

function viewsFor(b) {
  if (!b.dataset) return [];
  const ds = b.dataset;
  if (ds.kind === 'tree') return ['tree'];
  if (ds.kind === 'document') return ['document'];
  return nativeIsChart(ds) || (ds.labelColumn && ds.valueColumn) ? ['table', 'chart'] : ['table'];
}

/**
 * The view a new output opens with: what this user chose last time for this recipe's output, else what the recipe says
 * (its "default"), else the recipe's own drawing ('native'). A choice that no longer fits the output is ignored.
 */
function initialView(ds) {
  const fits = (v) => v && viewsFor({ dataset: ds }).includes(v);
  const chosen = state.visualPrefs[ds.adapter];
  if (fits(chosen)) return chosen;
  return fits(ds.defaultView) ? ds.defaultView : 'native';
}

/** Remembers a Table or Chart click for this recipe's future output. Raw is never remembered, and a failure to save is harmless. */
function rememberView(b, view) {
  const recipe = b.dataset?.adapter;
  if (!recipe || (view !== 'table' && view !== 'chart')) return;
  if (state.visualPrefs[recipe] === view) return;
  state.visualPrefs[recipe] = view;
  fetch(`/api/preferences/visual/${encodeURIComponent(recipe)}`, { method: 'PUT', headers: csrfHeaders(), body: JSON.stringify({ view }) }).catch(() => {});
}

/** /visual reset: forget the Table/Chart choices, so each recipe's own default applies again. */
function resetViewChoices(c) {
  state.visualPrefs = {};
  fetch('/api/preferences/visual', { method: 'DELETE', headers: csrfHeaders() }).catch(() => {});
  note(c, 'View choices forgotten', 'Output opens with each recipe\'s own default again. Earlier blocks are unchanged.');
}

function setView(b, view) {
  if (view === 'raw') b.view = 'raw';
  else if (!viewsFor(b).includes(view)) return false;
  else b.view = view;
  refreshBlock(b);
  return true;
}

function renderView(b) {
  if (b.view === 'raw' || !b.dataset) return renderRaw(b.raw);
  const ds = b.dataset;
  b.ui ??= {};
  if (b.view === 'table') return renderTable(ds, b.ui);
  if (b.view === 'chart') return nativeIsChart(ds) ? renderNative(ds) : renderBarChart(ds);
  return renderNative(ds, imageLoading(b), b.ui); // native and tree
}

// ---------- remote images in documents ----------
// A remote image is only ever fetched by the server, and only when asked: a click on its Load button, /images for the last
// document, or /images on for all of them. The page's policy never allows a remote image directly; what comes back is
// drawn from a blob address made here. Turning images on lasts until the page is reloaded.
const imageCache = new Map(); // address -> Promise<blob address>, so a redraw does not fetch again
const IMAGE_CACHE_MAX = 100;

function loadRemoteImage(url) {
  if (imageCache.has(url)) return imageCache.get(url);
  const p = fetch('/api/image', { method: 'POST', headers: csrfHeaders(), body: JSON.stringify({ url }) })
    .then(async (r) => {
      if (!r.ok) {
        const why = await r.json().catch(() => null);
        throw new Error(why && why.message ? why.message : `The image could not be loaded (${r.status}).`);
      }
      const blob = await r.blob();
      if (!/^image\/(png|jpeg|gif|webp)$/.test(blob.type)) throw new Error('That is not an image Shellogue can show.');
      return URL.createObjectURL(blob);
    })
    .catch((e) => { imageCache.delete(url); throw e; });
  imageCache.set(url, p);
  while (imageCache.size > IMAGE_CACHE_MAX) {
    const oldest = imageCache.keys().next().value;
    imageCache.get(oldest).then((src) => URL.revokeObjectURL(src)).catch(() => {});
    imageCache.delete(oldest);
  }
  return p;
}

function imageLoading(b) {
  return { enabled: !!state.me?.remoteImages, auto: state.imagesAuto || !!b.imagesOn, load: loadRemoteImage };
}

/** Every https image address in a document's data, in order and without repeats. */
function remoteImagesIn(ds) {
  const found = [];
  const walk = (x) => {
    if (Array.isArray(x)) x.forEach(walk);
    else if (x && typeof x === 'object') {
      if (x.t === 'img' && typeof x.url === 'string' && x.url.startsWith('https:') && !found.includes(x.url)) found.push(x.url);
      Object.values(x).forEach(walk);
    }
  };
  walk(ds);
  return found;
}

const imageHost = (url) => { try { return new URL(url).host; } catch { return ''; } };

function images(c, args) {
  if (!state.me?.remoteImages) return note(c, 'Remote images are off', 'This server is not set up to fetch remote images. Images in a document show by name, with a link you can open yourself.', 'error');
  const a = (args[0] || '').toLowerCase();
  if (a === 'on' || a === 'off') {
    state.imagesAuto = a === 'on';
    for (const x of state.conversations) for (const b of x.blocks) if (b.type === 'out' && b.dataset?.view?.type === 'document') refreshBlock(b);
    return note(c, a === 'on' ? 'Remote images are on' : 'Remote images are off', a === 'on'
      ? 'Every document you show now has its remote images fetched by the server as it is drawn, up to 20 a document. Type /images off to stop; reloading the page also turns it off.'
      : 'Remote images show by name again, with a Load button for each.');
  }
  if (a) return note(c, 'Usage', '/images loads the images in the last document. /images on or /images off does it for every document.', 'error');
  const doc = [...c.blocks].reverse().find((b) => b.type === 'out' && b.dataset?.view?.type === 'document');
  if (!doc) return note(c, 'No document to load images for', 'Show a markdown file first, for example cat README.md.', 'error');
  if (doc.view === 'raw') return note(c, 'The document is shown as text', 'Turn on /visual, or use /render md, and then /images.', 'error');
  const urls = remoteImagesIn(doc.dataset);
  if (!urls.length) return note(c, 'No remote images', 'The last document has no images that can be loaded from the web.');
  doc.imagesOn = true;
  refreshBlock(doc);
  const hosts = [...new Set(urls.map(imageHost))].filter(Boolean);
  const shown = Math.min(urls.length, 20);
  return note(c, `Loading ${shown} image${shown === 1 ? '' : 's'}`, `The server is fetching them from ${hosts.join(', ')}.${urls.length > shown ? ` The other ${urls.length - shown} wait for their own Load buttons.` : ''}`);
}

function pin(b) {
  const title = b.dataset?.title || b.cmd;
  const i = state.pins.findIndex((p) => p.block === b);
  if (i >= 0) { state.pins.splice(i, 1); pinMounted.delete(b.id); refreshBlock(b); if (state.view === 'dashboard') renderDashboard(); return; }
  if (b.dataset && b.view === 'raw') b.view = b.lastVisual || initialView(b.dataset);
  state.pins.push({ title, host: b.host, block: b });
  refreshBlock(b);
}

function exportCsv(b) {
  const csv = b.dataset && toCsv(b.dataset);
  if (!csv) return note(active(), 'Export', 'Only tabular output can be exported as CSV.', 'error');
  const a = h('a', { href: URL.createObjectURL(new Blob([csv], { type: 'text/csv' })), download: `${b.dataset.adapter}.csv` });
  a.click();
  URL.revokeObjectURL(a.href);
}

// ---------- watch ----------
function startWatch(conv, args) {
  const m = /^(\d+)(s|m)?$/.exec(args[0] || '');
  const cmd = args.slice(1).join(' ');
  if (!m || !cmd) return note(conv, 'Usage', '/watch <interval> <command>, for example /watch 5s uptime', 'error');
  const ms = Number(m[1]) * (m[2] === 'm' ? 60000 : 1000);
  if (ms < 1000) return note(conv, 'Interval too short', 'The minimum interval is 1s.', 'error');
  const w = { type: 'watch', cmd, interval: args[0], values: samplePoints(20, 30, 20), running: true, collected: 0 };
  addBlock(conv, w);
  conv.watches.push(w);
  w.timer = setInterval(() => {
    w.values.push(samplePoints(1, w.values[w.values.length - 1], 30)[0]);
    w.values = w.values.slice(-30);
    w.collected++;
    refreshBlock(w);
  }, Math.min(ms, 2000)); // demo: never slower than 2s
}

function stopWatch(w) {
  clearInterval(w.timer);
  w.running = false;
  if (w.el) refreshBlock(w);
}

// ---------- block rendering ----------
const mounted = new Map(); // block id -> element
const pinMounted = new Map(); // block id -> its element on the Dashboard, so a refresh redraws a pinned panel as well

function blockBody(b) {
  switch (b.type) {
    case 'cmd': return h('div', { class: 'msg msg-user' }, h('div', { class: 'bubble ' + (b.ai ? 'bubble-ai' : ''), }, h('code', { text: b.text }), b.fromAi ? h('span', { class: 'tag-ai', title: 'Suggested by the AI assistant and run by you', text: 'from AI' }) : null));
    case 'note': {
      const body = typeof b.body === 'function' ? b.body() : b.body ? h('p', { text: b.body }) : null;
      return h('div', { class: 'msg' }, h('div', { class: 'card ' + (b.tone === 'error' ? 'card-error' : '') }, h('h3', { text: b.title }), body));
    }
    case 'out': return outputCard(b);
    case 'watch': return watchCard(b);
    default: return h('div');
  }
}

/** A small icon-only button for the corner of a panel. `paths` are SVG path data strings. */
function iconButton(label, paths, { onclick, on = false, pressed, fill = false, className = '', disabled = false } = {}) {
  const icon = s('svg', { viewBox: '0 0 24 24', width: 16, height: 16, 'aria-hidden': 'true', fill: fill ? 'currentColor' : 'none', stroke: 'currentColor', 'stroke-width': 2, 'stroke-linecap': 'round', 'stroke-linejoin': 'round' },
    ...paths.map((d) => s('path', { d })));
  return h('button', {
    class: ('icon-btn ' + className + (on ? ' on' : '') + (disabled ? ' disabled' : '')).trim(), type: 'button', title: label, 'aria-label': label,
    ...(pressed === undefined ? {} : { 'aria-pressed': pressed ? 'true' : 'false' }),
    ...(disabled ? { 'aria-disabled': 'true' } : {}),
    onclick: (e) => { e.stopPropagation(); if (!disabled && onclick) onclick(e); },
  }, icon);
}

/**
 * Switch one panel between its visual form and the raw text, whatever /visual is set to (that setting only decides how
 * new output opens). Back on, it returns to the view the panel last showed, else the one a new output would open with.
 */
function visualToggle(b) {
  const visual = b.view !== 'raw';
  return iconButton(visual ? 'Show raw output' : 'Show as visual', ['M5 20V11', 'M12 20V4', 'M19 20v-6'], {
    className: 'visual-btn', on: visual, pressed: visual,
    onclick: () => {
      if (visual) { b.lastVisual = b.view; b.view = 'raw'; }
      else b.view = b.lastVisual || initialView(b.dataset);
      refreshBlock(b);
    },
  });
}

function pinButton(b) {
  const on = state.pins.some((p) => p.block === b);
  const label = on ? 'Unpin from dashboard' : 'Pin to dashboard';
  return iconButton(label, ['M9 3h6l-1 6 3 3v2H7v-2l3-3-1-6z', 'M12 14v7'], { className: 'pin-btn', on, pressed: on, fill: on, onclick: () => pin(b) });
}

function copyButton(b) {
  return iconButton('Copy output', ['M9 9h11v11H9z', 'M5 15V4h11'], {
    className: 'copy-btn',
    onclick: (e) => {
      navigator.clipboard?.writeText(b.raw);
      const btn = e.currentTarget;
      btn.classList.add('done');
      btn.title = 'Copied';
      setTimeout(() => { btn.classList.remove('done'); btn.title = 'Copy output'; }, 1200);
    },
  });
}

/** Fold an output panel down to its heading, or open it again. The output is kept either way. */
function collapseButton(b) {
  return iconButton(b.collapsed ? 'Expand output (Ctrl+click on the panel)' : 'Collapse output (Ctrl+click on the panel)', b.collapsed ? ['M6 9l6 6 6-6'] : ['M6 15l6-6 6 6'], {
    className: 'collapse-btn', pressed: !!b.collapsed,
    onclick: () => { b.collapsed = !b.collapsed; refreshBlock(b); },
  });
}

/**
 * Ctrl+click (Cmd+click on a Mac) anywhere in an output panel folds or unfolds it, so a long panel can be put away without
 * scrolling back to its chevron. With Shift, every output panel in the chat goes to the state this one is going to.
 */
function foldFromClick(b, all) {
  const fold = !b.collapsed;
  const owner = state.conversations.find((c) => c.blocks.includes(b));
  for (const x of all && owner ? owner.blocks.filter((k) => k.type === 'out') : [b]) {
    if (!!x.collapsed === fold) continue;
    x.collapsed = fold;
    refreshBlock(x);
  }
  window.getSelection()?.removeAllRanges();
}

/** Take an output panel away. The command above it stays; only the output goes, and it is not offered while the command is still running. */
function closeButton(b) {
  return iconButton('Close output', ['M6 6l12 12', 'M18 6L6 18'], { className: 'close-btn', onclick: () => closeOutput(b) });
}

function closeOutput(b) {
  if (b.running) return;
  if (b.liveOn || b.livePending) stopLive(b, true);
  const owner = state.conversations.find((c) => c.blocks.includes(b));
  if (!owner) return;
  const pi = state.pins.findIndex((x) => x.block === b);
  if (pi >= 0) { state.pins.splice(pi, 1); pinMounted.delete(b.id); if (state.view === 'dashboard') renderDashboard(); }
  owner.blocks.splice(owner.blocks.indexOf(b), 1);
  if (state.selected === b) state.selected = null;
  const el = mounted.get(b.id);
  if (el) el.remove();
  mounted.delete(b.id);
}

function exportButton(b) {
  return iconButton('Export as CSV', ['M12 4v11', 'M8 11l4 4 4-4', 'M5 20h14'], { className: 'export-btn', onclick: () => exportCsv(b) });
}

/**
 * Make a panel live: the server runs the same command again every few seconds, in the folder it first ran in, and the panel
 * is redrawn in place with the new output. Only commands that ran on a real shell can be (the server repeats what it
 * recorded, never text from the page). It stops by itself when the panel is closed, after ten minutes, or when the page goes.
 */
function liveButton(b) {
  const can = canGoLive(b);
  const label = b.liveOn ? 'Stop live updates'
    : can ? 'Make this panel live: run the command again every 5 seconds'
    : 'Not live: this output is from before the page was loaded, and the server only repeats commands it ran for this page. Run the command again to make it live.';
  return iconButton(label, ['M20 12a8 8 0 1 1-2.6-5.9', 'M20 4v5h-5'], {
    className: 'live-btn' + (b.liveOn ? ' running' : ''), on: !!b.liveOn, pressed: !!b.liveOn, disabled: !can && !b.liveOn,
    onclick: () => (b.liveOn || b.livePending ? stopLive(b) : startLive(b)),
  });
}

/** Whether a panel can be made live right now: it ran on a real shell in this page, not replayed from history. */
const canGoLive = (b) => !!b.live && !b.running && !b.replay && b.exit !== null && b.exit !== undefined;
/** Whether the panel came from a real shell at all (a replayed one did too): the live button is shown, and off when it cannot be used. */
const fromRealShell = (b) => !!b.live || !!ownerOf(b)?.live;
const ownerOf = (b) => state.conversations.find((c) => c.blocks.includes(b));

function startLive(b) {
  const conv = ownerOf(b);
  if (!conv || b.liveOn || b.livePending) return;
  b.livePending = true;
  sendMessage({ t: 'live-start', conv: conv.serverId, id: String(b.id) }).catch(() => { b.livePending = false; note(conv, 'Not connected', 'Could not reach the Shellogue server.', 'error'); });
}

/** Stop a panel's live updates (the panel is closed, or the button was pressed). The server is told; it does not matter if it cannot be. */
function stopLive(b, quiet = false) {
  clearTimeout(b.liveTimer);
  clearTimeout(b.liveWait);
  const conv = ownerOf(b);
  const was = b.liveOn || b.livePending;
  b.liveOn = false; b.livePending = false;
  if (conv && was) sendMessage({ t: 'live-stop', conv: conv.serverId, id: String(b.id) }).catch(() => {});
  if (!quiet) refreshBlock(b);
}

function scheduleLive(b) {
  clearTimeout(b.liveTimer);
  if (b.liveOn) b.liveTimer = setTimeout(() => tickLive(b), b.liveMs || 5000);
}

/** A round of a live panel: ask for a refresh, unless nobody is looking at it or the shell is busy; then try again later. */
function tickLive(b) {
  const conv = ownerOf(b);
  if (!b.liveOn || !conv) return;
  const pinned = state.pins.some((p) => p.block === b);
  const inChat = state.view === 'conversation' && state.activeId === conv.id;
  const visible = (inChat || (pinned && state.view === 'dashboard')) && !document.hidden && !b.collapsed;
  if (!visible || conv.blocks.some((x) => x.type === 'out' && x.running)) return scheduleLive(b);
  clearTimeout(b.liveWait);
  b.liveWait = setTimeout(() => scheduleLive(b), 30000); // no answer: the next round is still tried
  sendMessage({ t: 'refresh', conv: conv.serverId, id: String(b.id), ...(pinned ? { pinned: true } : {}) }).catch(() => scheduleLive(b));
}

/** New output for a live panel: replace what it shows, keep how it is shown (view, sort order, open branches). */
function applyRefresh(b, m) {
  clearTimeout(b.liveWait);
  b.raw = sanitizeOutput(m.data || '').slice(0, MAX_DISPLAY);
  b.truncated = !!m.truncated;
  b.exit = m.exit;
  b.durationMs = m.ms;
  b.dataset = m.dataset || null;
  b.refreshedAt = new Date(m.at || Date.now());
  refreshBlock(b);
}

function outputCard(b) {
  const status = b.running ? 'running…' : `exit ${b.exit}`;
  const ts = state.timestamps && b.started ? [` · ${b.host} · `, h('span', { class: 'ts', text: formatTime(b.started) })] : [` · ${b.host}`];
  const dur = b.durationMs !== undefined ? ` · ${formatDuration(b.durationMs)}` : '';
  // Visualisation controls are offered only while /visual is on, or on a block that was rendered visually.
  const owner = state.conversations.find((c) => c.blocks.includes(b));
  const offerVisual = !!b.dataset && (owner?.visual || b.view !== 'raw');
  const views = offerVisual ? ['raw', ...viewsFor(b)] : [];
  const label = { raw: 'Raw', table: 'Table', chart: 'Chart', tree: 'Tree', document: 'Document' };
  const showTitle = b.view !== 'raw' && b.dataset;
  const failed = !b.running && b.exit !== 0;
  const folded = !!b.collapsed;
  return h('div', { class: 'msg' }, h('div', {
    class: 'card output' + (state.selected === b ? ' selected' : '') + (failed ? ' card-error' : '') + (folded ? ' collapsed' : ''),
    onclick: (e) => {
      if (e.ctrlKey || e.metaKey) { if (!e.target.closest('button, a, input, textarea, select')) foldFromClick(b, e.shiftKey); return; }
      if (!b.running) { state.selected = b; mounted.forEach((el, id) => el.querySelector('.output')?.classList.toggle('selected', id === b.id)); }
    },
  },
  h('div', { class: 'panel-actions' },
    ...(!b.running && !folded ? [b.dataset ? visualToggle(b) : null, fromRealShell(b) ? liveButton(b) : null, copyButton(b), b.dataset?.kind === 'table' ? exportButton(b) : null, b.dataset ? pinButton(b) : null] : []),
    collapseButton(b), b.running ? null : closeButton(b)),
  h('div', { class: 'meta' }, 'Shell output · ', h('span', { class: failed ? 'bad' : '', text: status }), ...ts, dur, b.liveOn ? [' · ', h('span', { class: 'live-note', text: `live, updated ${formatTime(b.refreshedAt || b.started)}` })] : [], folded ? ` · ${lineCount(b)}` : ''),
  showTitle && !folded ? h('h3', { text: b.dataset.title }) : null,
  folded ? null : h('div', { class: 'out-body' }, !b.running && !b.raw ? h('div', { class: 'muted', text: '(no output)' }) : renderView(b)),
  b.running ? (b.live ? h('div', { class: 'toolbar' }, h('button', { class: 'chip danger', text: 'Stop', title: 'Interrupt: the shell is restarted and its state is reset', onclick: (e) => { e.stopPropagation(); interrupt(state.conversations.find((c) => c.blocks.includes(b))); } })) : null) : !offerVisual ? null : h('div', { class: 'toolbar', role: 'toolbar', 'aria-label': 'Output actions' },
    ...(folded ? [] : views).map((v) => h('button', { class: 'chip' + (b.view === v || (b.view === 'native' && v === nativeChip(b.dataset)) ? ' on' : ''), text: label[v], onclick: (e) => { e.stopPropagation(); if (setView(b, v)) rememberView(b, v); } })),
    offerVisual && !folded ? h('span', { class: 'toolbar-note', text: 'Structured · raw output kept' }) : null),
  ));
}

/** "12 lines" or "no output": what a folded panel says about what it holds. */
function lineCount(b) {
  const n = b.raw ? b.raw.replace(/\n$/, '').split('\n').length : 0;
  return n ? `${n} ${n === 1 ? 'line' : 'lines'}` : 'no output';
}

function watchCard(w) {
  const last = w.values[w.values.length - 1];
  return h('div', { class: 'msg' }, h('div', { class: 'card' },
    h('div', { class: 'meta' }, `Watch · ${w.cmd} · every ${w.interval} · `, h('span', { class: w.running ? 'ok' : '', text: w.running ? 'running' : 'stopped' })),
    h('h3', { text: 'Load (simulated)' }),
    renderLines([{ values: w.values, colour: 'var(--teal)' }], { labels: ['older', `now ${last}%`] }),
    w.running ? h('div', { class: 'toolbar' }, h('button', { class: 'chip', text: 'Stop', onclick: () => stopWatch(w) })) : null));
}

function mountBlock(b) {
  const list = document.getElementById('blocks');
  if (!list) return;
  const el = h('div', { class: 'block' }, blockBody(b));
  b.el = el;
  mounted.set(b.id, el);
  list.append(el);
  scrollToEnd();
}

function refreshBlock(b) {
  const pe = pinMounted.get(b.id);
  if (pe) {
    const p = state.pins.find((x) => x.block === b);
    if (pe.isConnected && p) pe.replaceChildren(pinnedBody(p)); else pinMounted.delete(b.id);
  }
  const el = mounted.get(b.id);
  if (!el || !el.isConnected) return;
  el.replaceChildren(blockBody(b));
  if (b.type === 'out' && b.running) scrollToEnd();
}

// ---------- Ctrl+Up / Ctrl+Down: hop between output panels ----------
// Ctrl+Up brings the top of the panel above into view (or the top of this one, if it starts above the screen). Ctrl+Down brings the
// bottom of the panel into view if it runs below the screen, and then the top of the next panel. The same on the Dashboard.
function hopPanel(direction) {
  const view = document.getElementById('view');
  if (!view) return false;
  const t = hopTarget(direction, view, [...view.querySelectorAll('.card.output')]);
  if (!t) return false;
  view.scrollBy({ top: t.by, behavior: 'auto' });
  const hit = [...mounted, ...pinMounted].find(([, el]) => el.contains(t.el)); // the panel's block, so /pin and the like act on it
  const b = hit && state.conversations.flatMap((c) => c.blocks).find((x) => x.id === hit[0]);
  if (b) { state.selected = b; mounted.forEach((el, id) => el.querySelector('.output')?.classList.toggle('selected', id === b.id)); }
  return true;
}

document.addEventListener('keydown', (e) => {
  if (e.defaultPrevented || !e.ctrlKey || e.shiftKey || e.altKey || e.metaKey || (e.key !== 'ArrowUp' && e.key !== 'ArrowDown')) return;
  const t = e.target;
  // Not while typing in some other field, a menu or a terminal; the command box is fine (its own Up and Down need no Ctrl).
  if (t.closest?.('.xterm, select, [contenteditable="true"]') || (t.matches?.('input, textarea') && t.id !== 'input')) return;
  if (hopPanel(e.key === 'ArrowUp' ? -1 : 1)) e.preventDefault();
});

function scrollToEnd() {
  const v = document.getElementById('view');
  if (v) v.scrollTop = v.scrollHeight;
}

// ---------- views ----------
function renderConversation() {
  const c = active();
  const view = document.getElementById('view');
  mounted.clear();
  if (!c.live && c.terminal) return renderTerminal(c, view); // the simulated demo's terminal
  clear(view).append(h('div', { id: 'blocks', class: 'blocks' }));
  if (!c.blocks.length) note(c, c.title, 'Type a command to run it in the shell. Type / for application commands and ? for the optional AI assistant.');
  else c.blocks.forEach(mountBlock);
}

// ---------- tabs: the chats and terminals of one host account ----------
// A live host account is a workspace: one or more chats (each a conversation with its own shell and history) and any
// number of real terminals (xterm.js in a frame, a pseudo-terminal on the host behind it). Terminals belong to the
// workspace, not to the chat they were opened from, so closing that chat leaves them alone. Switching tabs hides things,
// never ends them; a tab's x closes that one and nothing else. The last chat cannot be closed, and nor can the last
// terminal tab (its place stays, ready to start a fresh terminal). A terminal keeps running when the page goes away, and
// a reloaded page lists it again and reattaches.
const isTerminalId = (s) => typeof s === 'string' && /^[0-9a-f-]{36}$/.test(s);
let terminalKeys = 0;
const workspaces = new Map(); // "host|account" -> { host, account, terminals, dismissed, tab, last, seeded }

function workspaceFor(c) {
  const key = `${c.host}|${c.account}`;
  let ws = workspaces.get(key);
  if (!ws) { ws = { host: c.host, account: c.account, terminals: [], dismissed: [], tab: 'chat', last: null, seeded: false }; workspaces.set(key, ws); }
  return ws;
}
const chatsOf = (ws) => state.conversations.filter((x) => x.live && x.host === ws.host && x.account === ws.account);
/** A chat of the user's on this host account that still exists: terminals are opened, found and closed through one. */
const chatFor = (ws, preferred) => (preferred && state.conversations.includes(preferred) ? preferred : chatsOf(ws)[0]);

/** state: idle (running on the server, not shown here yet), connecting, open, closed (it ended), lost (our connection dropped; it may still run), moved (another window took it) */
function newTerminal({ id = null, n = null, name = '', state = 'connecting', command = '', autoExit = false, from = null } = {}) {
  return { key: `t${++terminalKeys}`, id, n, name, state, command, autoExit, from, frame: null };
}

const terminalOf = (c) => {
  if (!c || !c.live) return null;
  const ws = workspaceFor(c);
  return ws.terminals.find((x) => x.key === ws.tab) || null;
};
const allTerminals = () => [...workspaces.values()].flatMap((ws) => [...ws.terminals, ...ws.dismissed].map((x) => ({ ws, t: x })));

const terminalUrl = (ws, t) => {
  const chat = chatFor(ws, t.from);
  return chat && t.id ? `/api/conversations/${encodeURIComponent(chat.serverId)}/terminals/${encodeURIComponent(t.id)}` : null;
};

/**
 * Opens another terminal on the chat's host account, started in the chat's directory. With autoExit (a terminal opened
 * for one program, such as vim) it closes itself when the program ends well; one that fails stays open to be read.
 */
function openTerminal(c, command = '', autoExit = false) {
  if (!c.live) { c.terminal = true; render(); return; }
  const ws = workspaceFor(c);
  const t = newTerminal({ command, autoExit, from: c });
  ws.terminals.push(t);
  ws.tab = t.key;
  state.activeId = c.id;
  render();
}

function selectTab(c, key) {
  const ws = workspaceFor(c);
  ws.tab = key;
  const t = terminalOf(c);
  // The only terminal has ended: its tab is a place to start a fresh one.
  if (t && t.state === 'closed' && ws.terminals.length === 1) {
    t.frame?.remove();
    ws.terminals = [];
    return openTerminal(c);
  }
  // Coming back to a terminal whose connection dropped, or that another window took: attach again.
  if (t && (t.state === 'lost' || t.state === 'moved')) { t.frame?.remove(); t.frame = null; t.state = 'idle'; }
  render();
  if (!t) document.getElementById('input')?.focus();
}

function selectChat(c) {
  state.view = 'conversation';
  openLive(c);
}

/** Ends one terminal (and the program in it) and removes its tab. The others, and the chats, are untouched. */
function closeTerminalTab(ws, t) {
  const shown = ws.tab === t.key;
  if (t.id) {
    const url = terminalUrl(ws, t);
    if (url) fetch(url, { method: 'DELETE', headers: csrfHeaders() }).catch(() => {});
    t.frame?.remove();
  } else if (t.frame && t.state === 'connecting') {
    // Not yet told its id, so it cannot be closed by name. Keep the frame to hear it, and close it then.
    t.dismissed = true;
    ws.dismissed.push(t);
    t.frame.hidden = true;
    t.frame.contentWindow?.postMessage({ t: 'terminal-close' }, location.origin);
  } else {
    t.frame?.remove();
  }
  ws.terminals = ws.terminals.filter((x) => x !== t);
  if (shown) ws.tab = 'chat';
  render();
  if (shown) document.getElementById('input')?.focus();
}

/** A terminal that was opened for one program and whose program ended well: its tab goes, back to the chat it came from. */
function autoClose(ws, t) {
  const shown = ws.tab === t.key;
  t.frame?.remove();
  ws.terminals = ws.terminals.filter((x) => x !== t);
  if (shown) {
    ws.tab = 'chat';
    const from = chatFor(ws, t.from);
    const here = active();
    if (from && here && here.live && workspaceFor(here) === ws) state.activeId = from.id;
  }
  render();
  if (shown) document.getElementById('input')?.focus();
}

function ensureFrame(c, t) {
  if (t.frame) return;
  t.frame = h('iframe', { class: 'terminal-frame', src: '/terminal.html', title: `Terminal ${t.n ?? ''} on ${c.host}`.replace('  ', ' ') });
  t.frame.hidden = true;
  t.state = 'connecting';
  document.getElementById('terminal-layer').append(t.frame);
}

// ----- chats: another one, a name, closing -----

/** Opens another chat on this host account. A blank name gets the next "Chat N". */
async function newChat(c, title = '') {
  if (!c.live) return note(c, 'Not available', 'The simulated demo has one conversation per host.', 'error');
  try {
    openLive(await createLive(c.host, c.account, title));
  } catch (e) {
    note(c, 'Could not open another chat', e.message, 'error');
  }
}

async function renameChat(c, name) {
  const r = await fetch(`/api/conversations/${encodeURIComponent(c.serverId)}`, { method: 'PATCH', headers: csrfHeaders(), body: JSON.stringify({ title: name }) }).catch(() => null);
  if (r && r.ok) c.title = name;
  else note(c, 'The name was not changed', 'A name is one line of plain text, up to 80 characters.', 'error');
}

const TITLE_USAGE = 'Usage: /title <name> names this chat. /title terminal <number> <name> names one of the terminals, for example /title terminal 2 logs.';

/** /title: names this chat, or a terminal on the same host account by its number. A blank name is refused. */
async function setTitle(c, args) {
  const terminal = (args[0] || '').toLowerCase() === 'terminal';
  const name = (terminal ? args.slice(2) : args).join(' ').trim();
  if (!name || (terminal && !/^\d+$/.test(args[1] || ''))) return note(c, 'Name what?', TITLE_USAGE, 'error');
  if (!terminal) {
    if (name.length > 80) return note(c, 'That name is too long', 'A name is at most 80 characters.', 'error');
    if (!c.live) { c.title = name; return render(); }
    await renameChat(c, name);
    return render();
  }
  const ws = workspaceFor(c);
  const t = ws.terminals.find((x) => x.n === Number(args[1]));
  if (!t || !t.id) return note(c, 'No such terminal', `There is no running terminal ${args[1]} on this host. The tabs show the numbers.`, 'error');
  if (name.length > 40) return note(c, 'That name is too long', 'A terminal name is at most 40 characters.', 'error');
  await renameTerminal(ws, t, name);
  render();
}

/** Closes a chat: its shell ends and it is deleted. Terminals on the same host account are not touched. */
async function closeChat(c) {
  const chats = chatsOf(workspaceFor(c));
  if (chats.length <= 1) return;
  if (c.blocks.some((b) => b.running) && !confirm(`A command is still running in "${c.title}". Close this chat anyway?`)) return;
  const r = await fetch(`/api/conversations/${encodeURIComponent(c.serverId)}`, { method: 'DELETE', headers: csrfHeaders() }).catch(() => null);
  if (!r || !r.ok) {
    const j = r ? await r.json().catch(() => ({})) : {};
    return note(active() || c, 'The chat was not closed', j.message || 'Try again in a moment.', 'error');
  }
  const i = chats.indexOf(c);
  const next = chats[i + 1] || chats[i - 1];
  (c.watches || []).forEach((w) => stopWatch(w));
  state.conversations = state.conversations.filter((x) => x !== c);
  if (state.activeId === c.id) openLive(next);
  else render();
}

async function renameTerminal(ws, t, name) {
  const url = terminalUrl(ws, t);
  const r = url ? await fetch(url, { method: 'PATCH', headers: csrfHeaders(), body: JSON.stringify({ name }) }).catch(() => null) : null;
  if (r && r.ok) t.name = name;
}

// ----- the tab bar -----
let editing = false; // a tab's name is being edited: do not rebuild the bar under it

/** Double-click a tab's name to change it: Enter keeps it, Escape leaves it as it was. */
function editLabel(label, current, save, maxLength) {
  editing = true;
  const input = h('input', { class: 'tab-edit', value: current, maxlength: String(maxLength), 'aria-label': 'Name', size: String(Math.max(8, Math.min(24, current.length + 2))) });
  label.replaceWith(input);
  input.focus();
  input.select();
  let done = false;
  const finish = async (keep) => {
    if (done) return;
    done = true;
    const name = input.value.trim();
    if (keep && name !== current.trim()) await save(name);
    editing = false;
    render();
  };
  input.addEventListener('keydown', (e) => {
    e.stopPropagation();
    if (e.key === 'Enter') { e.preventDefault(); finish(true); } else if (e.key === 'Escape') finish(false);
  });
  input.addEventListener('blur', () => finish(true));
}

function tabItem({ on, text, note, title, closeLabel, onSelect, onClose, onRename }) {
  const label = h('button', { class: 'tab in-wrap', role: 'tab', 'aria-selected': String(on), title, onclick: onSelect }, text, note ? h('span', { class: 'tab-note', text: ` · ${note}` }) : '');
  if (onRename) label.addEventListener('dblclick', (e) => { e.preventDefault(); onRename(label); });
  return h('span', { class: 'tab-wrap' + (on ? ' on' : '') }, label,
    onClose ? h('button', { class: 'tab-x', title: closeLabel, 'aria-label': closeLabel, onclick: onClose }, '×') : '');
}

const terminalName = (t) => t.name || (t.n === null ? 'New terminal' : `Terminal ${t.n}`);
const terminalNote = (t) => ({ closed: 'ended', lost: 'disconnected', moved: 'moved' }[t.state] || '');

function renderTabs(c) {
  if (editing) return;
  const ws = workspaceFor(c);
  const bar = clear(document.getElementById('tabs'));
  const chats = chatsOf(ws);
  const terminals = ws.terminals;
  const chatShown = !terminalOf(c);
  const terminalsAllowed = hostOf(c.host)?.terminals !== false; // restricted mode has no terminals
  const lastTerminal = terminals.length <= 1;

  const chatTabs = chats.map((x) => tabItem({
    on: chatShown && x === c, text: x.title, title: 'Double-click to rename',
    closeLabel: `Close ${x.title}`, onSelect: () => selectChat(x), onClose: chats.length > 1 ? () => closeChat(x) : null,
    onRename: (label) => editLabel(label, x.title, (name) => (name ? renameChat(x, name) : null), 80),
  }));
  const terminalTabs = terminals.length ? terminals.map((t) => tabItem({
    on: ws.tab === t.key, text: terminalName(t), note: terminalNote(t) + (terminalNote(t) && lastTerminal && t.state === 'closed' ? ', click to restart' : ''),
    title: 'Double-click to rename', closeLabel: `Close ${terminalName(t)}`,
    onSelect: () => selectTab(c, t.key), onClose: lastTerminal ? null : () => closeTerminalTab(ws, t),
    onRename: t.id ? (label) => editLabel(label, terminalName(t), (name) => renameTerminal(ws, t, name), 40) : null,
  })) : [tabItem({ on: false, text: 'Terminal', title: 'Open a terminal on this host', onSelect: () => openTerminal(c) })];

  bar.append(h('div', { class: 'tablist', role: 'tablist' },
    h('div', { class: 'tab-group', role: 'group', 'aria-label': 'Chats' }, ...chatTabs,
      h('button', { class: 'tab add', title: 'Open another chat on this host', onclick: () => newChat(c) }, '+ Chat')),
    ...(terminalsAllowed ? [h('span', { class: 'tab-sep', 'aria-hidden': 'true' }),
      h('div', { class: 'tab-group', role: 'group', 'aria-label': 'Terminals' }, ...terminalTabs,
        h('button', { class: 'tab add', title: 'Open another terminal on this host', onclick: () => openTerminal(c) }, '+ Terminal'))] : [])));
}

let shownTerminal = null;

/** Shows the chat or the picked terminal, and the tab bar. Frames are only ever shown and hidden, never moved. */
function applyTabs() {
  const c = state.view === 'conversation' ? active() : null;
  const live = !!c && c.live;
  const t = live ? terminalOf(c) : null;
  document.getElementById('tabs').hidden = !live;
  document.getElementById('view').hidden = !!t;
  document.getElementById('terminal-layer').hidden = !t;
  if (t) ensureFrame(c, t);
  for (const { t: x } of allTerminals()) if (x.frame && !x.dismissed) x.frame.hidden = x !== t;
  if (live) renderTabs(c);
  if (t !== shownTerminal) { shownTerminal = t; if (t) setTimeout(() => t.frame?.contentWindow?.focus(), 0); }
}

/** Redraws the tab bar if it is the one belonging to this workspace. */
function refreshTabs(ws) {
  const c = state.view === 'conversation' ? active() : null;
  if (c && c.live && workspaceFor(c) === ws) { renderTabs(c); updateHeader(); } // the status follows the terminal on show
}

window.addEventListener('message', (e) => {
  if (e.origin !== location.origin) return;
  const hit = allTerminals().find((x) => x.t.frame && x.t.frame.contentWindow === e.source); // only our own terminal frames
  if (!hit) return;
  const { ws, t } = hit;
  const m = e.data;
  if (!m || typeof m.t !== 'string') return;
  if (m.t === 'terminal-ready') {
    const chat = chatFor(ws, t.from);
    if (!chat) return;
    e.source.postMessage({ t: 'terminal-open', conv: chat.serverId, command: t.command || '', id: t.id || '', autoExit: !!t.autoExit }, location.origin);
    t.command = '';
  } else if (m.t === 'terminal-opened') {
    if (isTerminalId(m.id)) t.id = m.id;
    if (Number.isInteger(m.n)) t.n = m.n;
    if (t.dismissed) { // closed while it was still opening: now it can be closed by name
      const url = terminalUrl(ws, t);
      if (url) fetch(url, { method: 'DELETE', headers: csrfHeaders() }).catch(() => {});
      t.frame.remove();
      ws.dismissed = ws.dismissed.filter((x) => x !== t);
      return;
    }
    t.state = 'open';
    refreshTabs(ws);
  } else if (m.t === 'terminal-closed') {
    if (t.dismissed) { t.frame.remove(); ws.dismissed = ws.dismissed.filter((x) => x !== t); return; }
    if (t.autoExit && m.exited === true && m.why === 'closed') return autoClose(ws, t);
    t.state = m.why === 'lost' || m.why === 'moved' ? m.why : 'closed';
    refreshTabs(ws);
  }
});

function renderTerminal(c, view) {
  const screen = h('pre', { class: 'terminal-screen' });
  const prompt = () => `${USER}@${c.host}:${c.shell.cwd}$ `;
  const text = c.blocks.filter((b) => b.type === 'out').map((b) => `${prompt()}${b.cmd}\n${b.raw}`).join('\n');
  screen.textContent = (text ? text + '\n' : '') + prompt();
  clear(view).append(h('div', { class: 'terminal' },
    h('div', { class: 'terminal-note', text: 'Terminal view of the same shell session. State is preserved; /terminal returns to the conversation. (Simulated: the real view is an xterm.js terminal.)' }), screen));
}

/** A pinned panel is the panel itself, not a copy of its output: the same buttons (view, live, copy, export, fold, unpin) and the same refreshes. */
function pinnedBody(p) {
  return h('div', {}, h('div', { class: 'pinned-label', text: `Pinned · ${p.host}` }), outputCard(p.block));
}

function renderDashboard() {
  pinMounted.clear();
  const view = document.getElementById('view');
  clear(view).append(h('div', { class: 'blocks' },
    ...state.pins.map((p) => { const el = h('div', { class: 'block pinned' }, pinnedBody(p)); pinMounted.set(p.block.id, el); return el; }),
    state.pins.length ? null : h('p', { class: 'muted', text: 'Pin output with the pin icon on a panel or /pin to build a dashboard.' })));
}

function renderKeys() {
  const field = (label, value) => h('label', { class: 'field' }, h('span', { text: label }), h('input', { value, readonly: true }));
  clear(document.getElementById('view')).append(h('div', { class: 'blocks' }, h('div', { class: 'card' },
    h('h3', { text: 'SSH host configuration' }),
    field('Name', 'fury'), field('Hostname', 'fury.dublinux.lan'), field('Port', '22'), field('SSH username', USER),
    field('Identity', 'Shellogue-managed · Ed25519 (server-side, never exported)'), field('Host key', 'Pinned by an administrator · SHA256:… (simulated)'),
    h('p', { class: 'muted', text: 'Hosts are registered by administrators and users request access to an account on a host; users do not type arbitrary hostnames or upload keys.' }))));
}

/** Shown to a demo user who has no conversation open yet: one button per demo machine. */
function renderDemoMachines() {
  clear(document.getElementById('view')).append(h('div', { class: 'blocks' }, h('div', { class: 'card' },
    h('h3', { text: 'Demo machines' }),
    h('p', { text: 'Pick a machine to start. It is created for you in a few seconds, you can do anything you like on it, and it is thrown away after it has sat idle for a while.' }),
    state.demoWait ? h('div', { class: 'alert warn', role: 'status' },
      h('strong', { text: 'We are at capacity. ' }), 'Please wait: we will connect you as soon as a machine is free. ',
      h('span', { text: `You are number ${state.demoWait.position} in the queue.` }), ' ',
      h('button', { class: 'link', type: 'button', text: 'Cancel', onclick: cancelWaiting })) : null,
    ...state.demoImages.map((i) => h('p', {}, h('button', { class: 'nav-item host', disabled: !!state.demoBusy, onclick: () => startSandbox(i.key) },
      state.demoBusy === i.key ? (state.demoWait ? 'Waiting for a free machine…' : 'Starting your sandbox…') : i.label))),
    state.demoError ? h('p', { class: 'error', role: 'alert', text: state.demoError }) : '',
    h('p', { class: 'muted', text: 'Demo machines have no internet access and nothing on them is kept.' }))));
}

function render() {
  // The manual panel shows a page from one conversation's host: another conversation or screen closes it.
  if (helpConv !== null && !(state.view === 'conversation' && active() && active().serverId === helpConv)) { closeHelp(); helpConv = null; }
  renderNav();
  updateHeader();
  if (state.view === 'dashboard') renderDashboard();
  else if (state.view === 'keys') renderKeys();
  else if (state.view === 'demo') renderDemoMachines();
  else renderConversation();
  applyTabs();
  renderComposer();
  renderAiPanel();
}

function updateHeader() {
  const c = active();
  const title = document.getElementById('title');
  const sub = document.getElementById('subtitle');
  const status = document.getElementById('status');
  if (state.view === 'dashboard') { title.textContent = 'Pinned dashboard'; sub.textContent = `${USER}`; status.replaceChildren(); return; }
  if (state.view === 'demo') { title.textContent = 'Demo machines'; sub.textContent = 'Temporary machines for trying Shellogue'; status.replaceChildren(); document.getElementById('badge').textContent = ''; return; }
  if (state.view === 'keys') { title.textContent = 'SSH identities'; sub.textContent = `${USER}`; status.replaceChildren(); return; }
  title.textContent = (c.live && terminalOf(c) ? terminalName(terminalOf(c)) : c.title); // what is on show: the terminal's name, or the chat's
  const badge = document.getElementById('badge');
  badge.textContent = c.live ? 'Live' : 'Demo · simulated data';
  badge.classList.toggle('live', c.live);
  if (c.live) {
    sub.textContent = `${c.account || hostOf(c.host)?.account || ''}@${c.host}:${c.shell.cwd}`;
    const term = terminalOf(c);
    if (term) { // a terminal is on show: its own connection is what the status is about
      const ended = term.state === 'closed', lost = term.state === 'lost';
      status.replaceChildren(h('span', { class: 'dot ' + (ended || lost ? 'down' : 'up') }), ended ? 'Terminal ended' : lost ? 'Disconnected' : 'Terminal connected');
      return;
    }
    const label = { connected: 'SSH connected', connecting: 'Connecting…', new: 'Not connected yet', disconnected: 'Disconnected' }[c.status] || c.status;
    status.replaceChildren(h('span', { class: 'dot ' + (c.status === 'connected' ? 'up' : 'down') }), label);
    return;
  }
  sub.textContent = `${USER}@${c.host}:${c.shell.cwd}`;
  const up = hostOf(c.host).state === 'connected';
  status.replaceChildren(h('span', { class: 'dot ' + (up ? 'up' : 'down') }), up ? 'SSH connected' : 'Disconnected');
}

function openConversation(id) {
  state.activeId = id;
  const opened = state.conversations.find((x) => x.id === id);
  if (opened && opened.live) { const ws = workspaceFor(opened); ws.tab = 'chat'; ws.last = id; } // a chat, not a terminal
  state.view = 'conversation';
  state.selected = null;
  render();
  document.getElementById('input')?.focus();
}

function renderNav() {
  const nav = clear(document.getElementById('nav'));
  nav.append(
    h('div', { class: 'nav-title', text: 'Hosts' }),
    // A live host appears once per account the user may connect as; demo hosts have no accounts.
    ...state.hosts.flatMap((x) => (x.live ? x.accounts : [null]).map((acct) => h('button', {
      class: 'nav-item host' + (state.view === 'conversation' && active().host === x.name && (acct === null || active().account === acct) ? ' current' : ''),
      title: acct ? `Connect to ${x.name} as ${acct}` : undefined,
      onclick: () => (x.live ? openHost(x.name, acct) : openConversation((state.conversations.find((k) => k.host === x.name) || conversation('Chat 1', x.name)).id)),
    }, h('span', { class: 'dot ' + (x.live || x.state === 'connected' ? 'up' : 'down') }), acct ? `${acct}@${x.name}` : x.name))),
    ...(state.live ? [] : [h('div', { class: 'hint', text: 'Demo hosts. Ask an administrator for access to a real host.' })]),
    ...(state.demoImages.length ? [
      h('div', { class: 'nav-title', text: 'Demo machines' }),
      ...state.demoImages.map((i) => h('button', {
        class: 'nav-item host', disabled: !!state.demoBusy, title: i.host ? 'Open your sandbox' : 'Create a temporary sandbox',
        onclick: () => startSandbox(i.key),
      }, h('span', { class: 'dot ' + (i.host ? 'up' : 'down') }), state.demoBusy === i.key ? (state.demoWait ? 'Waiting for a free machine…' : 'Starting your sandbox…') : i.label)),
      ...(state.demoWait ? [
        h('div', { class: 'hint', text: `At capacity: you are number ${state.demoWait.position} in the queue.` }),
        h('button', { class: 'nav-item conv', onclick: cancelWaiting, text: 'Cancel waiting' }),
      ] : []),
      h('div', { class: 'hint', text: 'Temporary. Removed after a while idle.' }),
      ...state.demoImages.filter((i) => i.host).map((i) => h('button', {
        class: 'nav-item conv', disabled: !!state.demoBusy, title: 'Throw this sandbox away and start a fresh one',
        onclick: () => startSandbox(i.key, true),
      }, `Reset ${i.label}`)),
    ] : []),
    // Live chats are tabs on their host account, so only the simulated demo's conversations are listed here.
    ...(state.conversations.some((c) => !c.live) ? [
      h('div', { class: 'nav-title', text: 'Conversations' }),
      ...state.conversations.filter((c) => !c.live).map((c) => h('button', {
        class: 'nav-item conv' + (state.view === 'conversation' && state.activeId === c.id ? ' current' : ''), onclick: () => openConversation(c.id),
      }, c.title)),
    ] : []),
    h('div', { class: 'nav-title', text: 'Workspace' }),
    h('button', { class: 'nav-item conv' + (state.view === 'dashboard' ? ' current' : ''), onclick: () => { state.view = 'dashboard'; render(); }, text: 'Dashboard' }),
    ...(state.me?.admin ? [h('a', { class: 'nav-item conv', href: '/admin/hosts', text: 'Manage hosts' }), h('a', { class: 'nav-item conv', href: '/admin/users', text: 'Manage users' }), h('a', { class: 'nav-item conv', href: '/admin/audit', text: 'Audit log' })] : []),
  );
}

// ---------- composer and palette ----------
function renderComposer() {
  const root = clear(document.getElementById('composer'));
  if (state.view !== 'conversation') return;
  const c = active();
  if (c.live && terminalOf(c)) return; // keys go to the terminal
  const palette = h('div', { id: 'palette', class: 'palette', role: 'listbox', hidden: true });
  const input = h('textarea', { id: 'input', rows: 1, placeholder: 'Enter command · / controls · ? AI', spellcheck: 'false', autocomplete: 'off', 'aria-label': 'Command input' });
  const send = h('button', { class: 'send', title: 'Send', 'aria-label': 'Send', onclick: () => submit() }, s('svg', { viewBox: '0 0 24 24', width: 18, height: 18 }, s('path', { d: 'M12 19V6m0 0l-6 6m6-6l6 6', fill: 'none', stroke: 'currentColor', 'stroke-width': 2.5, 'stroke-linecap': 'round', 'stroke-linejoin': 'round' })));
  const visual = h('button', { class: 'visual-toggle' + (c.visual ? ' on' : ''), title: 'Turn visualisation on or off (/visual)', 'aria-pressed': String(!!c.visual), onclick: () => { handlers.visual(c); }, text: `Visualisation ${c.visual ? 'ON' : 'OFF'}` });
  const available = !!state.ai?.available;
  const ai = h('button', { class: 'visual-toggle ai-toggle' + (available && state.aiOn ? ' on' : ''), title: available ? 'Turn the AI assistant on or off (/ai)' : 'The AI assistant is not set up on this server', 'aria-pressed': String(available && state.aiOn), onclick: () => { handlers.ai(c); }, text: `AI ${available && state.aiOn ? 'on' : 'off'}` });
  const context = available && state.aiOn
    ? h('button', { class: 'visual-toggle ai-context' + (state.aiShell ? ' on' : ''), title: state.aiShell ? 'Chat + shell: a ? question also sends your recent commands and their output. Click for chat only (/ai chat)' : 'Chat only: a ? question sends your earlier questions and its replies, no shell output. Click to add your recent commands and output (/ai shell)', onclick: () => { handlers.ai(c, [state.aiShell ? 'chat' : 'shell']); }, text: `Context: ${state.aiShell ? 'chat + shell' : 'chat only'}` })
    : null;
  root.append(palette, h('div', { class: 'composer-box' }, input, send), h('div', { class: 'composer-foot' }, visual, ai, context));

  const items = () => {
    const m = /^\/(\S*)$/.exec(input.value);
    if (!m) return [];
    // A command typed out in full needs no suggestions: the palette would only get in the way of Enter and the arrow keys.
    if (m[1] && findCommand(m[1].toLowerCase())) return [];
    return matchCommands(m[1]);
  };
  const drawPalette = () => {
    const list = items();
    palette.hidden = !list.length;
    state.paletteIndex = Math.min(state.paletteIndex, Math.max(list.length - 1, 0));
    clear(palette).append(...list.map((x, i) => h('div', {
      class: 'palette-item' + (i === state.paletteIndex ? ' on' : ''), role: 'option',
      onmousedown: (e) => { e.preventDefault(); input.value = '/' + x.name + (x.args ? ' ' : ''); drawPalette(); input.focus(); },
    }, h('code', { text: '/' + x.name }), h('span', { text: x.summary }), h('small', { text: x.args }))));
  };
  // Up/Down walk the commands sent in this browser tab (like a shell); your unsent text is kept as the draft.
  let cursor = commandHistory().length; // "one past the newest" means the draft you are typing
  let draft = '';
  let known = cursor; // how long the history was when the cursor last moved
  const recall = (delta) => {
    const history = commandHistory();
    // A command run from an AI suggestion is added without Enter being pressed here: if the cursor was at the end, keep it there.
    if (history.length !== known) { if (cursor === known) cursor = history.length; known = history.length; }
    if (cursor === history.length) draft = input.value;
    cursor = Math.min(Math.max(cursor + delta, 0), history.length);
    input.value = cursor === history.length ? draft : history[cursor];
    input.setSelectionRange(input.value.length, input.value.length);
    drawPalette();
  };
  const submit = () => {
    const text = input.value;
    if (text.trim()) rememberCommand(text);
    cursor = commandHistory().length;
    known = cursor;
    draft = '';
    input.value = '';
    drawPalette();
    if (text.trim()) route(active(), text);
    input.focus();
  };
  input.addEventListener('input', () => { state.paletteIndex = 0; drawPalette(); });
  input.addEventListener('keydown', (e) => {
    const list = items();
    if (list.length && (e.key === 'ArrowDown' || e.key === 'ArrowUp')) {
      e.preventDefault();
      state.paletteIndex = (state.paletteIndex + (e.key === 'ArrowDown' ? 1 : list.length - 1)) % list.length;
      drawPalette();
    } else if (list.length && e.key === 'Tab') {
      e.preventDefault();
      const x = list[state.paletteIndex];
      input.value = '/' + x.name + (x.args ? ' ' : '');
      drawPalette();
    } else if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      const x = list[state.paletteIndex];
      if (list.length && input.value !== '/' + x.name) { input.value = '/' + x.name + (x.args ? ' ' : ''); drawPalette(); if (x.args) return; }
      submit();
    } else if (e.key === 'ArrowUp' && cursor > 0 && !e.shiftKey && !e.altKey && !e.ctrlKey && !e.metaKey
        && !input.value.slice(0, input.selectionStart).includes('\n')) {
      e.preventDefault();
      recall(-1);
    } else if (e.key === 'ArrowDown' && cursor < commandHistory().length && !e.shiftKey && !e.altKey && !e.ctrlKey && !e.metaKey
        && !input.value.slice(input.selectionEnd).includes('\n')) {
      e.preventDefault();
      recall(1);
    } else if (e.key === 'Escape') { palette.hidden = true; }
  });
  input.focus();
}

// ---------- command history (this tab only; never stored on the server) ----------
const HISTORY_KEY = 'shellogue.history';
const HISTORY_MAX = 200;
function commandHistory() {
  try { const v = JSON.parse(sessionStorage.getItem(HISTORY_KEY) || '[]'); return Array.isArray(v) ? v.filter((x) => typeof x === 'string') : []; } catch { return []; }
}
function rememberCommand(text) {
  const list = commandHistory();
  if (list[list.length - 1] !== text) list.push(text);
  try { sessionStorage.setItem(HISTORY_KEY, JSON.stringify(list.slice(-HISTORY_MAX))); } catch { /* storage unavailable: history is just not kept */ }
}

// ---------- live hosts: real shells over a WebSocket ----------
let socket = null;
let socketReady = null;
const MAX_DISPLAY = 1024 * 1024; // the page keeps at most 1 MiB of a command's output (nothing is stored on the server yet)

const csrfHeaders = () => (state.me ? { [state.me.csrf.header]: state.me.csrf.token, 'Content-Type': 'application/json' } : {});

function connectSocket() {
  if (socket && socket.readyState === WebSocket.OPEN) return Promise.resolve(socket);
  if (socketReady) return socketReady;
  socketReady = new Promise((resolve, reject) => {
    const ws = new WebSocket(`${location.protocol === 'https:' ? 'wss' : 'ws'}://${location.host}/ws/shell`);
    ws.onopen = () => { socket = ws; socketReady = null; resolve(ws); };
    ws.onmessage = (e) => { try { onServerMessage(JSON.parse(e.data)); } catch { /* ignore malformed frames */ } };
    ws.onerror = () => { socketReady = null; reject(new Error('connection failed')); };
    ws.onclose = () => {
      socket = null;
      socketReady = null;
      for (const c of state.conversations.filter((x) => x.live)) {
        c.status = 'disconnected';
        for (const b of c.blocks) if (b.type === 'out' && b.running) failBlock(b, 'The connection to Shellogue was lost.');
      }
      updateHeader();
    };
  });
  return socketReady;
}

function sendMessage(msg) {
  return connectSocket().then((ws) => ws.send(JSON.stringify(msg)));
}

const liveConv = (serverId) => state.conversations.find((c) => c.serverId === serverId);

function attach(conv) {
  conv.status = 'connecting';
  updateHeader();
  sendMessage({ t: 'attach', conv: conv.serverId }).catch(() => { conv.status = 'disconnected'; updateHeader(); note(conv, 'Not connected', 'Could not reach the Shellogue server.', 'error'); });
}

function runLive(conv, text, force = false, plain = false, fromAi = false) {
  if (!force) addBlock(conv, { type: 'cmd', text, ...(fromAi ? { fromAi: true } : {}) });
  if ([...conv.blocks].some((b) => b.type === 'out' && b.running)) {
    return note(conv, 'A command is already running', 'Wait for it to finish, or type /stop to interrupt it.', 'error');
  }
  const block = addBlock(conv, { type: 'out', cmd: text, host: conv.host, raw: '', exit: null, started: new Date(), running: true, dataset: null, view: 'raw', live: true, truncated: false, plain });
  armQuiet(conv, block);
  if (conv.status === 'disconnected') attach(conv); // the socket dropped and came back: say so to the server and refresh the status
  sendMessage({ t: 'run', conv: conv.serverId, id: String(block.id), cmd: text, ...(force ? { force: true } : {}) }).catch(() => failBlock(block, 'Could not reach the Shellogue server.'));
}

// A program that waits for input prints nothing and never ends. If a command has been silent for a while, say what might be going on.
const QUIET_MS = 8000;
function armQuiet(conv, block) {
  clearTimeout(block.quietTimer);
  if (!block.running || block.hinted) return;
  block.quietTimer = setTimeout(() => {
    if (!block.running || block.hinted) return;
    block.hinted = true;
    note(conv, 'Still running, nothing printed for a while', () => h('div', {},
      h('p', { text: 'If it is waiting for you to type something, it needs a terminal: the conversation cannot send keys to a running program. Otherwise it is just slow.' }),
      h('div', { class: 'toolbar' },
        h('button', { class: 'chip primary', text: 'Open a terminal', onclick: () => openTerminal(conv) }),
        h('button', { class: 'chip', text: 'Stop it', onclick: () => interrupt(conv) }))));
  }, QUIET_MS);
}

/** This program needs a terminal (or has before). Offer it instead of running it here. */
function offerTerminal(conv, program, command, learned) {
  note(conv, `${program} needs a terminal`, () => h('div', {},
    h('p', { text: learned
      ? `${program} has failed here before for want of a terminal, so it was not run. Open it in a terminal, or run it here anyway.`
      : `${program} is an interactive or full-screen program. The conversation has no terminal, so it would fail or wait for keys that never come.` }),
    h('div', { class: 'toolbar' },
      h('button', { class: 'chip primary', text: 'Open in terminal', onclick: () => openTerminal(conv, command, true) }),
      h('button', { class: 'chip', text: 'Run here anyway', onclick: () => runLive(conv, command, true) }))));
}

/** It ran and failed in a way that says it needed a terminal. */
function offerTerminalAfterFailure(conv, info, command) {
  note(conv, `${info.program} needed a terminal`, () => h('div', {},
    h('p', {}, 'It failed with: ', h('code', { text: info.evidence })),
    h('p', { text: info.learned ? 'Shellogue will offer the terminal first next time on this host.' : 'This kind of program does not always need one, so Shellogue will not assume it next time.' }),
    h('div', { class: 'toolbar' }, h('button', { class: 'chip primary', text: 'Run in terminal', onclick: () => openTerminal(conv, command, true) }))), 'error');
}

function interrupt(conv) {
  sendMessage({ t: 'interrupt', conv: conv.serverId }).catch(() => {});
}

let pendingRefresh = new Set();
function scheduleRefresh(block) {
  if (pendingRefresh.has(block)) return;
  pendingRefresh.add(block);
  requestAnimationFrame(() => { pendingRefresh.delete(block); refreshBlock(block); scrollToEnd(); });
}

function failBlock(block, message) {
  clearTimeout(block.quietTimer);
  block.running = false;
  block.exit = -1;
  block.durationMs = performance.now() - block.t0 || 0;
  refreshBlock(block);
  const conv = state.conversations.find((c) => c.blocks.includes(block));
  if (conv) note(conv, 'Command did not complete', message, 'error');
}

function onServerMessage(m) {
  const conv = liveConv(m.conv);
  // The server runs commands without a fresh attach after the socket reconnects, so output from the shell is proof it is up.
  if (conv && conv.status !== 'connected' && (m.t === 'out' || m.t === 'end')) { conv.status = 'connected'; updateHeader(); }
  switch (m.t) {
    case 'attached':
      if (!conv) return;
      conv.status = 'connected';
      if (m.cwd) conv.shell.cwd = m.cwd;
      if (m.fresh && conv.blocks.some((b) => b.type === 'out')) note(conv, 'New shell started', 'The previous shell is gone, so its working directory and environment were reset. Earlier output below is history only.');
      updateHeader();
      renderNav();
      break;
    case 'out': {
      const block = conv?.blocks.find((b) => String(b.id) === m.id);
      if (!block) return;
      if (block.raw.length < MAX_DISPLAY) {
        block.raw += sanitizeOutput(m.data);
        if (block.raw.length >= MAX_DISPLAY) { block.raw = block.raw.slice(0, MAX_DISPLAY); block.truncated = true; }
      } else block.truncated = true;
      scheduleRefresh(block);
      armQuiet(conv, block);
      break;
    }
    case 'live-started': {
      const b = conv?.blocks.find((x) => String(x.id) === m.id);
      if (!b) return;
      b.livePending = false; b.liveOn = true; b.liveMs = m.interval || 5000;
      refreshBlock(b);
      scheduleLive(b);
      break;
    }
    case 'refreshed': {
      const b = conv?.blocks.find((x) => String(x.id) === m.id);
      if (!b || !b.liveOn) return;
      applyRefresh(b, m);
      scheduleLive(b);
      break;
    }
    case 'refresh-skipped': {
      const b = conv?.blocks.find((x) => String(x.id) === m.id);
      if (b && b.liveOn) { clearTimeout(b.liveWait); scheduleLive(b); }
      break;
    }
    case 'live-ended': {
      const b = conv?.blocks.find((x) => String(x.id) === m.id);
      if (!b) return;
      const wasOn = b.liveOn;
      clearTimeout(b.liveTimer); clearTimeout(b.liveWait);
      b.liveOn = false; b.livePending = false;
      refreshBlock(b);
      if (wasOn && m.reason === 'time limit') note(conv, 'Live updates stopped', 'A live panel stops by itself after ten minutes. Press the live button on it to start it again.');
      break;
    }
    case 'needs-terminal': {
      const block = conv?.blocks.find((b) => String(b.id) === m.id);
      if (!block) return;
      clearTimeout(block.quietTimer);
      conv.blocks.splice(conv.blocks.indexOf(block), 1); // it never ran: no output block
      mounted.get(block.id)?.remove();
      mounted.delete(block.id);
      offerTerminal(conv, m.program, block.cmd, !!m.learned);
      break;
    }
    case 'end': {
      const block = conv?.blocks.find((b) => String(b.id) === m.id);
      if (!block) return;
      clearTimeout(block.quietTimer);
      block.running = false;
      block.exit = m.exit;
      block.durationMs = m.ms;
      if (m.cwd) conv.shell.cwd = m.cwd;
      block.dataset = block.truncated || block.plain ? null : (m.dataset || null); // made on the server by a recipe, from the same output; none for a \\command
      block.view = conv.visual && block.dataset ? initialView(block.dataset) : 'raw';
      refreshBlock(block);
      if (block.truncated) note(conv, 'Output truncated in the page', 'Only the first 1 MiB is shown, and it is not stored anywhere else yet.');
      if (m.note) note(conv, m.exit === 130 ? 'Interrupted' : 'Shell note', m.note, m.exit === 130 ? undefined : 'error');
      if (m.needsTerminal) offerTerminalAfterFailure(conv, m.needsTerminal, block.cmd);
      updateHeader();
      scrollToEnd();
      break;
    }
    case 'error': {
      if (conv) {
        const pending = conv.blocks.find((b) => String(b.id) === m.id && b.livePending);
        if (pending) { pending.livePending = false; refreshBlock(pending); }
        const running = conv.blocks.find((b) => String(b.id) === m.id && b.running);
        if (running) { running.running = false; running.exit = -1; refreshBlock(running); }
        if (['AUTH_FAILED', 'HOST_KEY_CHANGED', 'UNREACHABLE', 'REFUSED', 'NO_ACCESS'].includes(m.kind)) conv.status = 'disconnected';
        updateHeader();
        note(conv, m.kind === 'HOST_KEY_CHANGED' ? 'Host key changed: connection blocked' : 'Error', m.message, 'error');
      }
      break;
    }
    default:
  }
}

/** What demo machines this user may start (404 when demo sandboxes are not enabled, 403 for everyone else). */
async function loadDemoImages() {
  const r = await fetch('/api/demo', { cache: 'no-store' }).catch(() => null);
  state.demoImages = r && r.ok ? (await r.json()).images || [] : [];
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

/**
 * Creates (or reuses, or with reset replaces) the user's sandbox, then opens a shell on it. When every machine is in
 * use the server answers 202 with a place in the queue; this asks again every few seconds and connects as soon as it is
 * this user's turn and a machine is free.
 */
async function startSandbox(key, reset = false) {
  if (state.demoBusy) return;
  state.demoBusy = key;
  state.demoError = '';
  state.demoWait = null;
  render();
  try {
    let first = true;
    for (;;) {
      const r = await fetch(`/api/demo/${encodeURIComponent(key)}/${reset && first ? 'reset' : 'start'}`, { method: 'POST', headers: csrfHeaders() });
      first = false;
      if (state.demoBusy !== key) return; // cancelled while the request was in flight
      if (r.status === 202) {
        state.demoWait = await r.json();
        render();
        await sleep(4000);
        if (state.demoBusy !== key) return;
        continue;
      }
      if (!r.ok) {
        const j = await r.json().catch(() => ({}));
        throw new Error(j.message || 'The sandbox could not be started. Please try again in a moment.');
      }
      const j = await r.json();
      await loadDemoImages();
      const hosts = await fetch('/api/hosts', { cache: 'no-store' }).then((x) => (x.ok ? x.json() : []));
      for (const x of hosts) {
        if (!state.hosts.some((k) => k.live && k.name === x.name)) state.hosts.push({ name: x.name, hostname: x.hostname, accounts: x.accounts || [], account: (x.accounts || [])[0] || '', state: 'connected', live: true });
      }
      if (reset) {
        // A new container has a new shell: forget the old conversation's attachment so it reconnects.
        for (const c of state.conversations) if (c.live && c.host === j.host) c.status = 'disconnected';
        for (const ws of workspaces.values()) {
          if (ws.host !== j.host) continue;
          [...ws.terminals, ...ws.dismissed].forEach((x) => x.frame?.remove());
          ws.terminals = [];
          ws.dismissed = [];
          ws.tab = 'chat';
        }
      }
      state.demoBusy = null;
      state.demoWait = null;
      state.view = 'conversation';
      openHost(j.host, j.account);
      return;
    }
  } catch (e) {
    state.demoBusy = null;
    state.demoWait = null;
    state.demoError = e.message;
    if (!state.conversations.length) state.view = 'demo';
    render();
  }
}

/** Leaves the queue. */
function cancelWaiting() {
  state.demoBusy = null;
  state.demoWait = null;
  fetch('/api/demo/cancel', { method: 'POST', headers: csrfHeaders() }).catch(() => {});
  render();
}

/** Creates a conversation on a live host (server side), or throws. */
async function createLive(name, account, title = '') {
  const r = await fetch('/api/conversations', { method: 'POST', headers: csrfHeaders(), body: JSON.stringify({ host: name, account, ...(title ? { title } : {}) }) });
  if (!r.ok) {
    const j = await r.json().catch(() => ({}));
    throw new Error(j.message || `The server refused it (${r.status}).`);
  }
  return addLive(await r.json());
}

/** Opens the conversation for a live host, creating the first one if needed. */
function openHost(name, account) {
  const acct = account || hostOf(name)?.accounts?.[0];
  const here = state.conversations.filter((c) => c.live && c.host === name && c.account === acct);
  const existing = here.find((c) => c.id === workspaces.get(`${name}|${acct}`)?.last) || here[0];
  if (existing) return openLive(existing);
  createLive(name, acct).then(openLive).catch(() => note(active(), 'Could not open a conversation', `You may not have access to ${acct}@${name}.`, 'error'));
}

function addLive(j) {
  const c = conversation(j.title, j.host);
  c.live = true;
  c.account = j.account;
  c.serverId = j.id;
  c.shell.cwd = '';
  // Terminals still running on this host account (this page may be a reload): listed as tabs, shown (and attached) when picked.
  const ws = workspaceFor(c);
  if (!ws.seeded) {
    ws.seeded = true;
    ws.terminals = (j.terminals || []).filter((x) => isTerminalId(x.id) && Number.isInteger(x.n))
      .map((x) => newTerminal({ id: x.id, n: x.n, name: typeof x.name === 'string' ? x.name : '', state: 'idle', from: c }));
  }
  return c;
}

function openLive(c) {
  openConversation(c.id);
  if (c.status === 'new' || c.status === 'disconnected') attach(c);
}

/**
 * Shows what was done in a chat before (a restart of the server, a new sign-in, a reload) above a line saying what is and is not
 * back. Only text returns: the shell is a new process, so its working directory and variables are not restored. A failure to
 * fetch it is not a failure to open the chat.
 */
async function restoreTranscript(c, attached) {
  let t;
  try {
    const r = await fetch(`/api/conversations/${encodeURIComponent(c.serverId)}/transcript`, { cache: 'no-store' });
    if (!r.ok) return;
    t = await r.json();
  } catch (e) { return; }
  if (!t.entries?.length) return;
  for (const e of t.entries) {
    if (e.kind === 'ai') {
      aiThread(c).push({ question: e.question, status: 'done', answer: { text: e.text, dataset: e.dataset, commands: e.commands || [], restored: true } });
    } else {
      addBlock(c, { type: 'cmd', text: e.cmd });
      addBlock(c, { type: 'out', cmd: e.cmd, host: c.host, raw: e.raw, exit: e.exit, started: new Date(e.at), durationMs: e.ms ?? 0, running: false,
        dataset: e.dataset || null, view: 'raw', replay: true, truncated: !!e.truncated });
    }
  }
  const commands = t.entries.filter((e) => e.kind === 'command').length;
  if (commands || aiThread(c).length) {
    note(c, attached ? 'Earlier in this chat' : 'The shell was restarted',
      attached
        ? `The commands above ran before this page was loaded. The shell is the same one, so its working directory and variables are still in place.`
        : `The commands above ran in an earlier shell, which has ended. They are shown for reference: the working directory, variables and anything that was running were not restored. History is kept for ${t.retentionDays} days.`);
  }
}

async function loadLive() {
  const [hosts, convs] = await Promise.all([
    fetch('/api/hosts', { cache: 'no-store' }).then((r) => (r.ok ? r.json() : [])),
    fetch('/api/conversations', { cache: 'no-store' }).then((r) => (r.ok ? r.json() : [])),
  ]);
  // A demo user starts with no machines: the demo machine buttons are the whole point, so stay live.
  if (!hosts.length && !state.me?.demo) return false;
  state.live = true;
  state.hosts = hosts.map((x) => ({ name: x.name, hostname: x.hostname, accounts: x.accounts || [], account: (x.accounts || [])[0] || '', state: 'connected', live: true, terminals: x.terminals !== false }));
  state.conversations = [];
  workspaces.clear();
  for (const c of convs) addLive(c);
  await Promise.all(convs.map((j) => restoreTranscript(state.conversations.find((x) => x.serverId === j.id), j.attached)));
  return true;
}

// ---------- build version and refresh check ----------
// The first answer is the build this page came from; a later, different one means a deploy happened.
let pageVersion = null;

function gotVersion(v) {
  if (pageVersion === null) {
    pageVersion = v;
    document.getElementById('ver').textContent = 'Version ' + v.replace(/^v(?=\d)/, '');
  }
  document.getElementById('upd').hidden = pageVersion === v;
}

function checkVersion() {
  fetch('/api/version', { cache: 'no-store' })
    .then((r) => (r.ok ? r.json() : null))
    .then((j) => { if (j && typeof j.v === 'string') gotVersion(j.v); })
    .catch(() => {}); // offline or restarting: try again next time
}

document.getElementById('updGo').addEventListener('click', () => {
  const busy = state.conversations.some((c) => c.blocks.some((b) => (b.type === 'out' && b.running) || (b.type === 'watch' && b.running)));
  if (busy && !confirm('Commands or watches are still running in this demo. Refreshing discards them. Refresh anyway?')) return;
  location.reload();
});
checkVersion();
setInterval(() => { if (!document.hidden) checkVersion(); }, 30000);

mountHelp({ csrf: () => csrfHeaders(), conv: () => helpConv });

// One request only: two parallel ones can each create a CSRF token and the loser's token is then refused.
const meReady = fetch('/api/me', { cache: 'no-store', headers: { Accept: 'application/json' } })
  .then((r) => (r.ok ? r.json() : null))
  .then((me) => { state.me = me; return me; })
  .catch(() => null);

// ---------- who is signed in ----------
meReady.then((me) => {
    if (!me) return;
    // After /api/me, not beside it: that call is the one that creates the CSRF token. A failure just means the recipes' own defaults apply.
    fetch('/api/preferences/visual', { cache: 'no-store', headers: { Accept: 'application/json' } }).then((r) => (r.ok ? r.json() : {})).then((p) => { state.visualPrefs = p || {}; }).catch(() => {});
    // The user's own switches first, then whether the AI assistant exists on this server: a demo account has nothing to protect,
    // so its context starts on unless it chose, and "chose" has to include what the server remembers.
    fetch('/api/preferences', { cache: 'no-store', headers: { Accept: 'application/json' } }).then((r) => (r.ok ? r.json() : {})).catch(() => ({})).then((p) => {
      applyPreferences(p || {});
      return fetch('/api/ai', { cache: 'no-store', headers: { Accept: 'application/json' } }).then((r) => (r.ok ? r.json() : null)).then((a) => {
        state.ai = a;
        if (a?.available && me.demo && !state.aiShellChosen) state.aiShell = true;
        if (active()) renderComposer();
      });
    }).catch(() => {});
    const who = document.getElementById('who');
    who.append(h('span', { class: 'muted', text: `Signed in as ${me.username}` }));
    if (me.expiresAt) {
      // A self-service demo account ends at a fixed time; say how long is left, and keep it current.
      const left = h('span', { class: 'muted' });
      const tick = () => {
        const ms = new Date(me.expiresAt) - Date.now();
        const mins = Math.max(0, Math.round(ms / 60000));
        left.textContent = ms <= 0 ? 'Demo ended' : `Demo ends in ${mins >= 60 ? Math.floor(mins / 60) + 'h ' + (mins % 60) + 'm' : mins + 'm'}`;
      };
      tick();
      setInterval(tick, 30000);
      who.append(left);
    }
    who.append(h('button', { type: 'button', text: 'Sign out', onclick: () => {
      fetch('/logout', { method: 'POST', headers: { [me.csrf.header]: me.csrf.token } }).finally(() => { location.href = '/login?out'; });
    } }));
    document.getElementById('notice').hidden = !me.warnings.includes('single-admin');
  })
  .catch(() => {});
document.addEventListener('visibilitychange', () => { if (!document.hidden) checkVersion(); });

// ---------- boot ----------
function startDemo() {
  state.live = false;
  state.hosts = HOSTS.map((x) => ({ ...x }));
  state.conversations = [];
  const first = conversation('General administration', 'iris');
  conversation('Backup checks', 'fury');
  conversation('Diagnostics', 'iris');
  state.activeId = first.id;
  render();
}

(async () => {
  await meReady;
  let live = false;
  try { live = await loadLive(); } catch { /* fall back to the demo */ }
  if (!live) return startDemo();
  if (state.me?.demo) await loadDemoImages();
  let first = state.conversations[0];
  if (!first && !state.hosts.length) {
    // A demo user with no sandbox yet: show the demo machines instead of an empty shell.
    state.hosts = [];
    state.view = 'demo';
    return render();
  }
  if (!first) {
    try { first = await createLive(state.hosts[0].name, state.hosts[0].account); } catch { return startDemo(); }
  }
  state.activeId = first.id;
  render();
  openLive(first);
})();

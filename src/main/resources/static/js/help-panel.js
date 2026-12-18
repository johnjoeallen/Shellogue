// The help panel beside the conversation: /man and /info show a page from the host in a column on the right, with
// cross-references as links, and /help shows Shellogue's own help, which is markdown drawn like any other document.
// Text from the host is only ever put in the page as text nodes.
import { h, clear } from './dom.js';
import { renderDocument } from './document.js';

const BACK = [];      // pages visited before the current one
const FORWARD = [];   // pages stepped back from
let current = null;   // { request, page }
let panel = null;
let ctx = null;       // { csrf: () => headers, conv: () => serverId, onClose }

const cache = new Map();
const CACHE_MAX = 40;

/** Called once by the page: where to get request headers and the current live conversation's server id. */
export function mountHelp(options) {
  ctx = options;
  panel = document.getElementById('help');
  document.addEventListener('shellogue:help', (e) => { if (typeof e.detail === 'string') openHelp({ kind: 'help', topic: e.detail }); });
  document.addEventListener('keydown', (e) => { if (e.key === 'Escape' && isOpen() && !e.defaultPrevented && !e.target.closest?.('input, textarea')) closeHelp(); });
}

export const isOpen = () => !!panel && !panel.hidden;

export function closeHelp() {
  if (!panel) return;
  panel.hidden = true;
  document.getElementById('app').classList.remove('has-help');
  clear(panel);
}

const key = (r) => JSON.stringify([r.kind === 'help' ? '' : ctx.conv(), r.kind, r.topic || '', r.section || '', r.manual || '', r.node || '']);

/** Show a page. {kind:'man', topic, section?} or {kind:'info', topic} or {kind:'info', manual, node} or {kind:'help', topic}. */
export async function openHelp(request, { fromHistory = false } = {}) {
  if (!panel || !ctx) return;
  const conv = ctx.conv();
  if (!conv && request.kind !== 'help') return; // a manual comes from the host; Shellogue's own help needs none
  if (!fromHistory && current) { BACK.push(current); FORWARD.length = 0; }
  open();
  show(request, null, 'Loading…');
  let page = cache.get(key(request));
  if (!page && request.kind === 'help') {
    try {
      const r = await fetch(`/api/help/topics/${encodeURIComponent(request.topic)}`, { headers: { Accept: 'application/json' } });
      const body = await r.json().catch(() => ({}));
      if (r.ok) {
        page = { found: true, kind: 'help', title: body.title, dataset: body.dataset };
        cache.set(key(request), page);
        if (cache.size > CACHE_MAX) cache.delete(cache.keys().next().value);
      } else {
        page = { found: false, kind: 'help', note: body.message || `The request failed (${r.status}).`, topics: Array.isArray(body.topics) ? body.topics : [] };
      }
    } catch {
      page = { found: false, kind: 'help', note: 'Could not reach the Shellogue server.', topics: [] };
    }
  }
  if (!page) {
    try {
      const cols = Math.max(40, Math.min(160, Math.floor((panel.clientWidth - 40) / 7.6)));
      const r = await fetch('/api/help', { method: 'POST', headers: ctx.csrf(), body: JSON.stringify({ conv, ...request, cols }) });
      const body = await r.json().catch(() => ({}));
      page = r.ok ? body : { found: false, note: body.message || `The request failed (${r.status}).`, text: '', links: [], nav: {}, kind: request.kind };
      if (r.ok && page.found) { cache.set(key(request), page); if (cache.size > CACHE_MAX) cache.delete(cache.keys().next().value); }
    } catch {
      page = { found: false, note: 'Could not reach the Shellogue server.', text: '', links: [], nav: {}, kind: request.kind };
    }
  }
  current = { request, page };
  show(request, page);
}

function open() {
  panel.hidden = false;
  document.getElementById('app').classList.add('has-help');
}

function step(from, to) {
  if (!from.length || !current) return;
  to.push(current);
  const next = from.pop();
  current = next;
  show(next.request, next.page); // already fetched: no need to ask the host again
  return next;
}

const toRequest = (to) => {
  if (to.kind === 'help') return { kind: 'help', topic: to.topic };
  if (to.kind === 'man') return { kind: 'man', topic: to.topic, ...(to.section ? { section: to.section } : {}) };
  return { kind: 'info', manual: to.manual, node: to.node };
};

function navButton(label, title, to) {
  const b = h('button', { type: 'button', class: 'help-nav', title, text: label });
  b.addEventListener('click', () => openHelp(toRequest(to)));
  return b;
}

/** The text of the page with each link range wrapped; ranges are checked so a bad one can never break the page. */
export function linked(text, links, onFollow, headings = false) {
  const out = document.createDocumentFragment();
  let pos = 0;
  const sorted = [...links].sort((a, b) => a.s - b.s);
  const plain = (from, to) => out.append(headings ? withHeadings(text, from, to) : text.slice(from, to));
  for (const l of sorted) {
    if (!(l.s >= pos && l.e > l.s && l.e <= text.length)) continue;
    if (l.s > pos) plain(pos, l.s);
    out.append(link(text.slice(l.s, l.e), l.to, onFollow));
    pos = l.e;
  }
  if (pos < text.length) plain(pos, text.length);
  return out;
}

/** A manual page's section headings (NAME, SYNOPSIS, SEE ALSO) are whole lines of capitals at the left edge: make them bold. */
const HEADING = /^[A-Z][A-Z0-9 ,&/()_.-]{1,60}$/;
function withHeadings(text, from, to) {
  const frag = document.createDocumentFragment();
  let i = from;
  while (i < to) {
    let nl = text.indexOf('\n', i);
    if (nl === -1 || nl > to) nl = to;
    const startsLine = i === 0 || text[i - 1] === '\n';
    const line = text.slice(i, nl);
    const wholeLine = nl < text.length && text[nl] === '\n' || nl === text.length;
    if (startsLine && wholeLine && HEADING.test(line) && line.trim().length > 2) frag.append(h('strong', { class: 'help-heading', text: line }));
    else frag.append(line);
    if (nl < to) frag.append('\n');
    i = nl + 1;
  }
  return frag;
}

function link(shown, to, onFollow) {
  if (to.kind === 'url') {
    let ok = false;
    try { const u = new URL(to.url); ok = u.protocol === 'https:' || u.protocol === 'http:'; } catch { /* not a link */ }
    if (!ok) return document.createTextNode(shown);
    return h('a', { class: 'help-link external', href: to.url, target: '_blank', rel: 'noopener noreferrer', title: to.url, text: shown });
  }
  const a = h('a', { class: 'help-link', href: '#', role: 'link', title: to.kind === 'man' ? `man ${to.section || ''} ${to.topic}`.replace('  ', ' ') : `(${to.manual}) ${to.node}`, text: shown });
  a.addEventListener('click', (e) => { e.preventDefault(); onFollow(to); });
  return a;
}

function show(request, page, loading) {
  clear(panel);
  const title = page ? page.title || (request.topic || request.manual) : (request.topic || request.manual || '');
  const head = h('div', { class: 'help-head' },
    h('button', { type: 'button', class: 'help-nav', title: 'Back', text: '←', disabled: BACK.length === 0 }),
    h('button', { type: 'button', class: 'help-nav', title: 'Forward', text: '→', disabled: FORWARD.length === 0 }),
    h('div', { class: 'help-title' },
      h('strong', { text: title }),
      h('span', { class: 'help-sub', text: `${{ man: 'Manual page', info: 'Info', help: 'Shellogue help' }[request.kind]}${page && page.host ? ' · ' + page.host : ''}` })),
    h('button', { type: 'button', class: 'help-nav help-close', title: 'Close (Esc)', 'aria-label': 'Close', text: '×' }));
  const [back, fwd, , close] = head.children;
  back.addEventListener('click', () => step(BACK, FORWARD));
  fwd.addEventListener('click', () => step(FORWARD, BACK));
  close.addEventListener('click', closeHelp);
  panel.append(head);

  if (page && page.kind === 'info' && page.nav && Object.keys(page.nav).length) {
    const bar = h('div', { class: 'help-infonav' });
    for (const [name, label] of [['prev', '‹ Prev'], ['up', '↑ Up'], ['next', 'Next ›']]) {
      if (page.nav[name]) bar.append(navButton(label, `${name}: ${page.nav[name].node}`, page.nav[name]));
    }
    if (bar.children.length) panel.append(bar);
  }

  const body = h('div', { class: 'help-body', tabindex: '0' });
  if (loading) body.append(h('p', { class: 'muted', text: loading }));
  else if (!page.found) {
    body.append(h('p', { class: 'help-missing', text: page.note || 'Nothing was found.' }));
    if (page.kind === 'help' && page.topics && page.topics.length) { // a name that is not a page: offer the ones that are
      const list = h('p', { class: 'help-topics' }, 'Pages: ');
      page.topics.forEach((t, i) => {
        const a = h('a', { class: 'help-link', href: '#', role: 'link', text: t });
        a.addEventListener('click', (e) => { e.preventDefault(); openHelp({ kind: 'help', topic: t }); });
        list.append(i ? ', ' : '', a);
      });
      body.append(list);
    }
  } else if (page.kind === 'help') {
    body.append(renderDocument(page.dataset));
  } else {
    // Info arrives already broken into lines about 80 characters wide and cannot be asked for another width, so it keeps
    // its lines (and scrolls sideways if the panel is narrower); a manual page is formatted for the panel's width.
    const pre = h('pre', { class: 'help-text' + (page.kind === 'info' ? ' keep-lines' : '') });
    pre.append(linked(page.text, page.links || [], (to) => openHelp(toRequest(to)), page.kind === 'man'));
    body.append(pre);
    if (page.truncated) body.append(h('p', { class: 'muted', text: 'This page is long; the rest was cut off.' }));
  }
  panel.append(body);
  body.scrollTop = 0;
}

// ---- parsing what the user typed after /man and /info ----

const WORD = /^[A-Za-z0-9_][A-Za-z0-9_.+-]{0,63}$/;
const SECTION = /^([1-9][a-z]{0,3}|[nl])$/;
const NODE = /^[\p{L}\p{N}(\u2018\u201c][\p{L}\p{N} _.,()+&/\u2018\u2019\u201c\u201d-]{0,99}$/u;

/** The same checks the server makes, so a bad name is explained here instead of being sent. Returns '' when it is fine. */
export function problem(r) {
  if (r.kind === 'man') {
    if (!WORD.test(r.topic || '')) return 'A manual page name is letters, digits and . _ + - only, for example: /man ls';
    if (r.section && !SECTION.test(r.section)) return 'A section is a number such as 1, 5 or 8, for example: /man 5 passwd';
    return '';
  }
  if (r.node !== undefined) {
    if (!WORD.test(r.manual || '')) return 'An Info manual name is letters, digits and . _ + - only, for example: /info coreutils';
    return NODE.test(r.node) ? '' : 'That is not a plain Info node name.';
  }
  return WORD.test(r.topic || '') ? '' : 'An Info topic is letters, digits and . _ + - only, for example: /info ls';
}

/** /man ls, /man 5 passwd, /man passwd(5), /man ls(1) */
export function parseMan(args) {
  const words = args.map((a) => a.trim()).filter(Boolean);
  if (!words.length) return null;
  let m = /^([A-Za-z0-9_][A-Za-z0-9_.+-]*)\(([1-9][a-z]{0,3}|[nl])\)$/.exec(words[0]);
  if (words.length === 1 && m) return { kind: 'man', topic: m[1], section: m[2] };
  if (words.length >= 2 && /^([1-9][a-z]{0,3}|[nl])$/.test(words[0])) return { kind: 'man', topic: words[1], section: words[0] };
  return { kind: 'man', topic: words[0] };
}

/** /info ls, /info coreutils "ls invocation" */
export function parseInfo(args) {
  const words = args.map((a) => a.trim()).filter(Boolean);
  if (!words.length) return null;
  if (words.length >= 2) return { kind: 'info', manual: words[0], node: words.slice(1).join(' ') };
  return { kind: 'info', topic: words[0] };
}

// Draws a document dataset (docs/visualisation-recipes.md): the server turns a file's markdown into plain data (headings,
// paragraphs, lists, code, tables and inline text) and this draws it with fixed components. Every string is inserted as text,
// never as HTML. A picture is only drawn from a verified data: address, and a link is only made for an http or https address (checked again here, in case anything else arrives).
import { h } from './dom.js';

// The server checks the bytes of an embedded picture; this only makes sure nothing but a PNG, JPEG, GIF or WebP data address reaches src.
const DATA_IMAGE = /^data:image\/(?:png|jpeg|gif|webp);base64,[A-Za-z0-9+/]+={0,2}$/;
const MAX_DEPTH = 60; // the server stops well before this; it only guards the page against anything unexpected

function safeHref(url) {
  if (typeof url !== 'string' || url.length > 2000) return null;
  try {
    const u = new URL(url);
    return u.protocol === 'https:' || u.protocol === 'http:' ? u.href : null;
  } catch {
    return null;
  }
}

function link(url, kids) {
  const href = safeHref(url);
  return href ? h('a', { class: 'doc-link', href, target: '_blank', rel: 'noopener noreferrer', title: href }, kids) : h('span', null, kids);
}

function inline(n, depth) {
  if (depth > MAX_DEPTH) return '';
  const kids = () => (n.c || []).map((k) => inline(k, depth + 1));
  switch (n.t) {
    case 'text': return String(n.s ?? '');
    case 'code': return h('code', { class: 'doc-code', text: String(n.s ?? '') });
    case 'em': return h('em', null, kids());
    case 'strong': return h('strong', null, kids());
    case 'del': return h('del', null, kids());
    case 'br': return h('br');
    case 'link': return link(n.url, kids());
    case 'img': { // only an embedded picture the server verified is drawn; anything else is named, and linked when the address is safe
      if (typeof n.data === 'string' && DATA_IMAGE.test(n.data)) return h('img', { class: 'doc-pic', src: n.data, alt: String(n.alt || ''), loading: 'lazy', decoding: 'async' });
      const label = h('span', { class: 'doc-img' }, '[image] ', String(n.alt || ''));
      return n.url ? link(n.url, [label]) : label;
    }
    default: return '';
  }
}

const inlines = (list, depth) => (list || []).map((n) => inline(n, depth));

function block(b, depth) {
  if (depth > MAX_DEPTH) return '';
  switch (b.t) {
    case 'h': {
      const level = Math.min(6, Math.max(1, Number(b.level) || 1));
      return h('div', { class: `doc-h doc-h${level}`, role: 'heading', 'aria-level': String(level) }, inlines(b.c, depth + 1));
    }
    case 'p': return h('p', { class: 'doc-p' }, inlines(b.c, depth + 1));
    case 'code': return h('pre', { class: 'doc-pre' }, b.lang ? h('span', { class: 'doc-lang', text: String(b.lang) }) : null, h('code', { text: String(b.text ?? '') }));
    case 'quote': return h('blockquote', { class: 'doc-quote' }, (b.c || []).map((x) => block(x, depth + 1)));
    case 'ul':
    case 'ol': {
      const start = Number(b.start);
      const list = h(b.t, { class: 'doc-list', ...(b.t === 'ol' && Number.isInteger(start) && start !== 1 ? { start: String(start) } : {}) });
      for (const item of b.items || []) {
        const li = h('li', { class: item.task === undefined ? '' : 'doc-task' });
        if (item.task !== undefined) li.append(h('span', { class: 'doc-box', 'aria-label': item.task ? 'done' : 'not done', text: item.task ? '☑' : '☐' }), ' ');
        for (const x of item.c || []) li.append(block(x, depth + 1));
        list.append(li);
      }
      return list;
    }
    case 'hr': return h('hr', { class: 'doc-hr' });
    case 'html': return h('pre', { class: 'doc-pre doc-html', title: 'Raw HTML in the file is shown as text, not run' }, h('code', { text: String(b.text ?? '') }));
    case 'table': {
      const align = (i) => (['left', 'center', 'right'].includes(b.align?.[i]) ? ` doc-${b.align[i]}` : '');
      const head = h('tr', null, (b.head || []).map((c, i) => h('th', { class: 'doc-cell' + align(i) }, inlines(c, depth + 1))));
      const rows = (b.rows || []).map((r) => h('tr', null, r.map((c, i) => h('td', { class: 'doc-cell' + align(i) }, inlines(c, depth + 1)))));
      return h('div', { class: 'doc-table-wrap' }, h('table', { class: 'doc-table' }, h('thead', null, head), h('tbody', null, rows)));
    }
    default: return '';
  }
}

export function renderDocument(ds) {
  return h('div', { class: 'doc' }, (ds.blocks || []).map((b) => block(b, 0)));
}

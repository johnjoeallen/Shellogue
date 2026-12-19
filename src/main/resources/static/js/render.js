// Native renderers. Visualisation specs are plain data; nothing here evaluates output as code.
import { h, s, clear } from './dom.js';
import { formatBytes } from './format.js';
import { renderDocument } from './document.js';

const colour = (pct) => (pct >= 90 ? 'var(--red)' : pct >= 80 ? 'var(--yellow)' : 'var(--teal)');

export function renderRaw(raw) {
  return h('pre', { class: 'raw', text: raw });
}

/** A bar row with an arrow at the start of the line that expands the rest of that row's columns. */
function expandableRow(ds, r, label, cells) {
  // The label and the bar's value are already on the line, so the expanded part shows only the other columns.
  const extra = ds.columns.filter((c) => c.name !== ds.labelColumn && c.name !== ds.valueColumn);
  if (!extra.length) return h('div', { class: 'bar-row' }, h('span', { class: 'bar-arrow-spacer' }), ...cells);
  const detail = h('div', { class: 'bar-detail', hidden: true }, extra.map((c) => h('span', { class: 'kv' },
    h('span', { class: 'k', text: c.name }), h('span', { class: 'v', text: String(fmtCell(r[c.name], c)) }))));
  const arrow = h('button', {
    class: 'bar-arrow', type: 'button', 'aria-expanded': 'false', 'aria-label': `Show details for ${label}`, title: 'Show details',
    onclick: (e) => {
      e.stopPropagation();
      const open = detail.hidden;
      detail.hidden = !open;
      arrow.setAttribute('aria-expanded', String(open));
      arrow.title = open ? 'Hide details' : 'Show details';
    },
  });
  return h('div', { class: 'bar-row' }, arrow, ...cells, detail);
}

/**
 * Bars from the view spec: {label, value, max, colour: 'threshold' | 'scale' | 'blue', tooltip}. The bar is the value as a
 * share of max (100 for percentages, else the largest value); 'threshold' turns amber then red as it fills, and 'scale'
 * runs green, yellow, red from nothing to max (as the du tree does).
 */
export function renderBars(ds) {
  const v = ds.view;
  const column = ds.columns.find((c) => c.name === v.value);
  const max = v.max ?? (column.unit === 'percent' ? 100 : Math.max(...ds.rows.map((r) => r[v.value]), 1));
  return h('div', { class: 'bars' }, ds.rows.map((r) => {
    const share = Math.max(0, Math.min(100, (r[v.value] / max) * 100));
    return expandableRow(ds, r, String(r[v.label]), [
      h('span', { class: 'bar-label', text: String(r[v.label]), title: v.tooltip ? String(r[v.tooltip]) : undefined }),
      h('span', { class: 'bar-track' }, h('span', { class: 'bar-fill', style: { width: `${share}%`, background: v.colour === 'threshold' ? colour(share) : v.colour === 'scale' ? shareColour(share / 100) : 'var(--blue)' } })),
      h('span', { class: 'bar-value' + (column.unit === 'percent' ? '' : ' wide'), text: fmtCell(r[v.value], column) }),
    ]);
  }));
}

/** A ring of used against total, from the view spec: the rows named by view.total, view.used and view.remaining. */
export function renderDonut(ds) {
  const v = ds.view;
  const get = (name) => ds.rows.find((r) => r[v.label] === name)[v.value];
  const total = get(v.total), used = get(v.used), available = get(v.remaining);
  const pct = Math.round((used / total) * 100);
  const R = 52, C = 2 * Math.PI * R;
  const svg = s('svg', { viewBox: '0 0 140 140', class: 'donut', role: 'img', 'aria-label': `Memory ${pct}% used` },
    s('circle', { cx: 70, cy: 70, r: R, fill: 'none', stroke: 'var(--track)', 'stroke-width': 18 }),
    s('circle', { cx: 70, cy: 70, r: R, fill: 'none', stroke: 'var(--teal)', 'stroke-width': 18,
      'stroke-dasharray': `${(used / total) * C} ${C}`, transform: 'rotate(-90 70 70)' }),
    s('text', { x: 70, y: 68, 'text-anchor': 'middle', class: 'donut-pct', text: `${pct}%` }),
    s('text', { x: 70, y: 90, 'text-anchor': 'middle', class: 'donut-sub', text: `of ${formatBytes(total)}` }),
  );
  const legend = (label, value, c) => h('div', { class: 'legend-row' },
    h('span', { class: 'swatch', style: { background: c } }), h('span', { text: label }), h('span', { class: 'legend-val', text: formatBytes(value) }));
  return h('div', { class: 'donut-wrap' }, svg,
    h('div', { class: 'legend' }, legend('Used', used, 'var(--teal)'), legend('Available', available, 'var(--track)')));
}

/** Small to large, linearly: green at 0, yellow at half of the largest, red at all of it. */
function shareColour(share) {
  return share < 0.5
    ? `color-mix(in oklab, var(--yellow) ${Math.round(share * 200)}%, var(--teal))`
    : `color-mix(in oklab, var(--red) ${Math.round((share - 0.5) * 200)}%, var(--yellow))`;
}

/** Trees up to this many nodes open fully; larger ones open this many levels, so a big JSON file is not a wall of rows. */
const OPEN_FULLY = 60;
const OPEN_LEVELS = 2;

/**
 * A tree whose branches open and close: an arrow on every node that has children (click it, or the row; it is a real
 * button, so the keyboard works), and Expand all / Collapse all above. Labels and details are inserted as text.
 */
export function renderTree(ds, ui = {}) {
  const opened = ui.open ??= new Map(); // path -> open, kept by the page between redraws of a live panel
  const branches = []; // one function per node with children: set(open)
  let total = 0;
  const count = (n) => { total++; n.children.forEach(count); };
  ds.roots.forEach(count);
  const openLevels = total <= OPEN_FULLY ? Infinity : OPEN_LEVELS;

  const build = (n, depth, path = '') => {
    path += `/${n.label}`;
    const wrap = h('div', { class: 'tree-node' });
    const row = h('div', { class: 'tree-row' + (n.children.length ? ' has-children' : '') });
    if (n.children.length) {
      const button = h('button', { type: 'button', class: 'tree-toggle', 'aria-expanded': 'false' });
      const box = h('div', { class: 'tree-children' }, n.children.map((c) => build(c, depth + 1, path)));
      const set = (open) => {
        button.setAttribute('aria-expanded', String(open));
        button.setAttribute('aria-label', `${open ? 'Collapse' : 'Expand'} ${n.label}`);
        box.hidden = !open;
        opened.set(path, open);
      };
      const toggle = () => set(box.hidden);
      button.addEventListener('click', toggle);
      // Ctrl+click is left alone here: it folds the whole panel.
      row.addEventListener('click', (e) => { if (!e.ctrlKey && !e.metaKey && !e.target.closest('button') && !String(window.getSelection()).length) toggle(); });
      branches.push(set);
      set(opened.has(path) ? opened.get(path) : depth < openLevels);
      row.append(button);
      wrap.append(row, box);
    } else {
      row.append(h('span', { class: 'tree-icon tree-leaf', 'aria-hidden': 'true' }));
      wrap.append(row);
    }
    row.append(h('span', { class: 'tree-label', text: n.label }));
    if (typeof n.share === 'number') { // a size next to the largest (du): a bar and the size in columns of their own, so they line up at every depth
      const share = Math.max(0, Math.min(1, n.share));
      const tone = shareColour(share);
      row.classList.add('has-share');
      row.style.setProperty('--share-colour', tone);
      row.append(h('span', { class: 'tree-bar', 'aria-hidden': 'true' }, h('span', { class: 'tree-bar-fill', style: { width: `${Math.round(share * 100)}%` } })));
    }
    row.append(h('span', { class: 'tree-detail', text: n.detail }));
    if (typeof n.share === 'number') row.append(h('span', { class: 'tree-pct', text: `${Math.round(Math.max(0, Math.min(1, n.share)) * 100)}%` }));
    return wrap;
  };

  // The nodes are built first: that is what fills in the list of branches the buttons need. They are shown above them.
  const body = h('div', { class: 'tree' }, ds.roots.map((r) => build(r, 0, '')));
  const tools = branches.length === 0 ? null : h('div', { class: 'tree-tools' },
    h('button', { type: 'button', class: 'chip', text: 'Expand all', onclick: (e) => { e.stopPropagation(); branches.forEach((set) => set(true)); } }),
    h('button', { type: 'button', class: 'chip', text: 'Collapse all', onclick: (e) => { e.stopPropagation(); branches.forEach((set) => set(false)); } }));
  return h('div', { class: 'tree-wrap' }, tools, body);
}

function fmtCell(value, column) {
  if (value === null || value === undefined) return ''; // a value the output did not have
  if (column.unit === 'bytes') return formatBytes(value);
  if (column.unit === 'percent') return `${value}%`;
  return String(value);
}

export function renderTable(ds, ui = {}) {
  const state = ui.sort ??= { key: null, dir: 1 }; // kept by the page between redraws of a live panel
  const body = h('tbody');
  const head = h('tr');
  const draw = () => {
    clear(body);
    const rows = [...ds.rows];
    if (state.key) rows.sort((a, b) => (a[state.key] > b[state.key] ? 1 : a[state.key] < b[state.key] ? -1 : 0) * state.dir);
    for (const r of rows) {
      body.append(h('tr', {}, ds.columns.map((c) => h('td', { class: c.type === 'number' ? 'num' : '', text: fmtCell(r[c.name], c) }))));
    }
  };
  for (const c of ds.columns) {
    head.append(h('th', {
      class: c.type === 'number' ? 'num sortable' : 'sortable', tabindex: 0, role: 'button', text: c.name,
      onclick: () => { state.dir = state.key === c.name ? -state.dir : 1; state.key = c.name; draw(); },
      onkeydown: (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); e.target.click(); } },
    }));
  }
  draw();
  return h('div', { class: 'table-wrap' }, h('table', { class: 'data' }, h('thead', {}, head), body));
}

export function renderBarChart(ds) {
  const lc = ds.labelColumn, vc = ds.valueColumn;
  const column = ds.columns.find((c) => c.name === vc);
  const rows = [...ds.rows].sort((a, b) => b[vc] - a[vc]).slice(0, 12);
  const max = Math.max(...rows.map((r) => r[vc]), 1);
  return h('div', { class: 'bars' }, rows.map((r) => expandableRow(ds, r, r[lc], [
    h('span', { class: 'bar-label', text: r[lc], title: String(r[lc]) }),
    h('span', { class: 'bar-track' }, h('span', { class: 'bar-fill', style: { width: `${(r[vc] / max) * 100}%`, background: 'var(--blue)' } })),
    h('span', { class: 'bar-value wide', text: fmtCell(r[vc], column) }),
  ])));
}

/** Line chart over series of values from 0 to max (100 unless told otherwise). */
export function renderLines(series, { height = 150, labels = ['0 min', '5 min'], max = 100, unit = '%' } = {}) {
  const W = 600, H = height, pad = 40;
  const x = (i, n) => pad + (i / Math.max(n - 1, 1)) * (W - pad - 8);
  const y = (v) => 8 + (1 - v / max) * (H - 8 - 20);
  const kids = [];
  for (const g of [0, 1, 2, 3, 4].map((k) => (max * k) / 4)) {
    kids.push(s('line', { x1: pad, x2: W - 8, y1: y(g), y2: y(g), stroke: 'var(--grid)' }));
    kids.push(s('text', { x: 2, y: y(g) + 3, class: 'axis', text: `${+g.toFixed(2)}${unit}` }));
  }
  series.forEach((ser) => {
    const d = ser.values.map((v, i) => `${i ? 'L' : 'M'}${x(i, ser.values.length).toFixed(1)},${y(v).toFixed(1)}`).join(' ');
    kids.push(s('path', { d, fill: 'none', stroke: ser.colour, 'stroke-width': 2 }));
  });
  kids.push(s('text', { x: pad, y: H - 4, class: 'axis', text: labels[0] }));
  kids.push(s('text', { x: W - 8, y: H - 4, class: 'axis', 'text-anchor': 'end', text: labels[1] }));
  return s('svg', { viewBox: `0 0 ${W} ${H}`, class: 'lines', role: 'img', 'aria-label': 'Time series chart' }, ...kids);
}

const SERIES_COLOURS = ['var(--teal)', 'var(--blue)', 'var(--yellow)', 'var(--red)', 'var(--muted)', 'var(--text)'];

/** The smallest of 1, 2, 4, 8 or 10 times a power of ten that holds the value, so the quarter grid lines are round numbers. */
function niceMax(top) {
  if (!(top > 0)) return 4;
  const e = Math.pow(10, Math.floor(Math.log10(top)));
  return [1, 2, 4, 8, 10].map((m) => m * e).find((m) => top <= m) ?? 10 * e;
}

/**
 * Columns of a table as lines over its rows (vmstat's samples, ping's replies), from the view spec {series, unit}; the unit
 * is '%' unless the recipe says otherwise. The axis ends at a round number that holds the values, so an idle machine's few
 * per cent are readable and the grid lines are round numbers. One sample is not a line, so that is shown as the table.
 */
export function renderSeries(ds) {
  if (ds.rows.length < 2) return renderTable(ds);
  const names = ds.view.series;
  const series = names.map((n, i) => ({ values: ds.rows.map((r) => r[n]), colour: SERIES_COLOURS[i % SERIES_COLOURS.length] }));
  const legend = h('div', { class: 'legend' }, names.map((n, i) => h('div', { class: 'legend-row' },
    h('span', { class: 'swatch', style: { background: series[i].colour } }), h('span', { text: n }))));
  const top = Math.max(...series.flatMap((x) => x.values), 0);
  const unit = ds.view.unit ?? '%';
  const max = unit === '%' ? Math.min(100, niceMax(top)) : niceMax(top);
  return h('div', { class: 'series-wrap' }, renderLines(series, { labels: ['sample 1', `sample ${ds.rows.length}`], max, unit }), legend);
}

/** The default "visualised" view for a dataset: whatever its recipe's view asks for. */
export function renderNative(ds, lend, ui) {
  switch (ds.view?.type) {
    case 'bars': return renderBars(ds);
    case 'donut': return renderDonut(ds);
    case 'lines': return renderSeries(ds);
    case 'tree': return renderTree(ds, ui);
    case 'document': return renderDocument(ds, lend);
    default: return renderTable(ds, ui);
  }
}

/** True when the native view is already a chart, so the Chart button has nothing more to add. */
export const nativeIsChart = (ds) => ds.view?.type === 'bars' || ds.view?.type === 'donut' || ds.view?.type === 'lines';

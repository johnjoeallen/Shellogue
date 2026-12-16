// Deterministic format detection and command adapters.
// An adapter returns a typed dataset or null; null always means "show raw text".
// Adapters never invent columns, units or values.
import { parseSize } from './format.js';

const col = (name, type, unit) => ({ name, type, ...(unit ? { unit } : {}) });

function firstWord(cmd) { return cmd.trim().split(/\s+/)[0] || ''; }

function parseDf(raw, cmd) {
  const lines = raw.trim().split('\n');
  if (lines.length < 2 || !/^Filesystem\s+Size\s+Used\s+Avail(?:able)?\s+Use%\s+Mounted on/.test(lines[0])) return null;
  const rows = [];
  for (const line of lines.slice(1)) {
    const p = line.trim().split(/\s+/);
    if (p.length < 6) return null;
    const [fs, size, used, avail, pct, ...mount] = p;
    const sizeB = parseSize(size), usedB = parseSize(used), availB = parseSize(avail);
    const usePct = /^(\d+)%$/.exec(pct);
    if (sizeB === null || usedB === null || availB === null || !usePct) return null;
    rows.push({ Filesystem: fs, Size: sizeB, Used: usedB, Avail: availB, 'Use%': Number(usePct[1]), Mounted: mount.join(' ') });
  }
  return {
    kind: 'table', adapter: 'df', title: 'Disk utilisation', source: cmd,
    columns: [col('Filesystem', 'string'), col('Size', 'number', 'bytes'), col('Used', 'number', 'bytes'),
      col('Avail', 'number', 'bytes'), col('Use%', 'number', 'percent'), col('Mounted', 'string')],
    rows, labelColumn: 'Mounted', valueColumn: 'Use%',
  };
}

function parseFree(raw, cmd) {
  const lines = raw.trim().split('\n');
  const head = lines[0].trim().split(/\s+/);
  const mem = lines.find((l) => l.startsWith('Mem:'));
  if (!mem || head[0] !== 'total') return null;
  const unit = /\s-g\b/.test(cmd) ? 1024 ** 3 : /\s-k\b/.test(cmd) ? 1024 : 1024 ** 2; // free -m is the default demo unit
  const vals = mem.trim().split(/\s+/).slice(1).map(Number);
  if (vals.length !== head.length || vals.some(Number.isNaN)) return null;
  const rec = Object.fromEntries(head.map((n, i) => [n, vals[i] * unit]));
  if (rec.total === undefined || rec.used === undefined || rec.available === undefined) return null;
  return {
    kind: 'table', adapter: 'free', title: 'Memory allocation', source: cmd,
    columns: [col('Metric', 'string'), col('Bytes', 'number', 'bytes')],
    rows: Object.entries(rec).map(([Metric, Bytes]) => ({ Metric, Bytes })),
    labelColumn: 'Metric', valueColumn: 'Bytes', memory: rec,
  };
}

function parseLsblk(raw, cmd) {
  let json;
  try { json = JSON.parse(raw); } catch { return null; }
  if (!json || !Array.isArray(json.blockdevices)) return null;
  const walk = (d) => ({
    label: String(d.name),
    detail: [d.size, d.mountpoint, d.type].filter((x) => typeof x === 'string' && x).join(' · '),
    children: Array.isArray(d.children) ? d.children.map(walk) : [],
  });
  return { kind: 'tree', adapter: 'lsblk', title: 'Block devices', source: cmd, roots: json.blockdevices.map(walk) };
}

function parsePs(raw, cmd) {
  const lines = raw.trim().split('\n');
  const head = lines[0].trim().split(/\s+/);
  if (head.join(' ') !== 'PID USER RSS COMMAND') return null;
  const rows = [];
  for (const line of lines.slice(1)) {
    const p = line.trim().split(/\s+/);
    if (p.length < 4 || !/^\d+$/.test(p[0]) || !/^\d+$/.test(p[2])) return null;
    rows.push({ PID: Number(p[0]), USER: p[1], RSS: Number(p[2]) * 1024, COMMAND: p.slice(3).join(' ') });
  }
  return {
    kind: 'table', adapter: 'ps', title: 'Processes', source: cmd,
    columns: [col('PID', 'number'), col('USER', 'string'), col('RSS', 'number', 'bytes'), col('COMMAND', 'string')],
    rows, labelColumn: 'COMMAND', valueColumn: 'RSS', sortable: true,
  };
}

const ADAPTERS = { df: parseDf, free: parseFree, lsblk: parseLsblk, ps: parsePs };

/** Returns a dataset, or null when the output is unrecognised or ambiguous. */
export function parseOutput(cmd, raw) {
  const adapter = ADAPTERS[firstWord(cmd)];
  if (!adapter || !raw.trim()) return null;
  try { return adapter(raw, cmd); } catch { return null; }
}

export function toCsv(dataset) {
  if (dataset.kind !== 'table') return null;
  const esc = (v) => `"${String(v).replaceAll('"', '""')}"`;
  const names = dataset.columns.map((c) => c.name);
  return [names.map(esc).join(','), ...dataset.rows.map((r) => names.map((n) => esc(r[n])).join(','))].join('\n');
}

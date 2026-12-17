// Datasets are made on the server by recipes (docs/visualisation-recipes.md): live shells get theirs with the end of each
// command, and this asks for one for the simulated demo shell. A null always means "show the raw text".

/**
 * Asks the server to turn output into a dataset. Resolves to null when no recipe fits, or on any failure. With {@code as}
 * (/render md) it asks for the recipe of that name instead of matching the command, and 'unknown' means no such name.
 */
export async function visualise(headers, cmd, raw, as) {
  try {
    const r = await fetch('/api/visualise', { method: 'POST', headers, body: JSON.stringify({ command: cmd, output: raw, ...(as ? { as } : {}) }) });
    if (as && r.status === 404) return 'unknown';
    return r.status === 200 ? await r.json() : null;
  } catch {
    return null;
  }
}

export function toCsv(dataset) {
  if (dataset.kind !== 'table') return null;
  const esc = (v) => `"${String(v ?? '').replaceAll('"', '""')}"`;
  const names = dataset.columns.map((c) => c.name);
  return [names.map(esc).join(','), ...dataset.rows.map((r) => names.map((n) => esc(r[n])).join(','))].join('\n');
}

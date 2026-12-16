const UNITS = { K: 1024, M: 1024 ** 2, G: 1024 ** 3, T: 1024 ** 4, P: 1024 ** 5 };

/** "64G", "5.0G", "128M", "512" (bytes) -> bytes, or null when it is not a size. */
export function parseSize(text) {
  const m = /^(\d+(?:\.\d+)?)([KMGTP])?i?B?$/i.exec(text.trim());
  if (!m) return null;
  return Number(m[1]) * (m[2] ? UNITS[m[2].toUpperCase()] : 1);
}

export function formatBytes(bytes) {
  if (bytes === null || bytes === undefined) return '';
  const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB'];
  let v = bytes;
  let i = 0;
  while (v >= 1024 && i < units.length - 1) { v /= 1024; i++; }
  return `${v >= 100 || i === 0 ? Math.round(v) : v.toFixed(v >= 10 ? 0 : 1)} ${units[i]}`;
}

export function formatDuration(ms) {
  return ms < 1000 ? `${Math.round(ms)} ms` : `${(ms / 1000).toFixed(1)} s`;
}

export function formatTime(date) {
  return date.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', second: '2-digit' });
}

/**
 * Remote output is untrusted: remove terminal escape sequences and control characters before it is shown
 * or parsed. (It is only ever inserted as text, never as HTML.)
 */
export function sanitizeOutput(text) {
  return text
    .replace(/\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)?/g, '')      // OSC (titles, hyperlinks)
    .replace(/\x1b\[[0-9;?]*[ -\/]*[@-~]/g, '')                 // CSI (colours, cursor movement)
    .replace(/\x1b[@-Z\\-_]/g, '')                             // other two-byte escapes
    .replace(/\r\n/g, '\n')
    .replace(/[\x00-\x08\x0b-\x1f\x7f]/g, '');                // remaining control characters, keeping \n and \t
}

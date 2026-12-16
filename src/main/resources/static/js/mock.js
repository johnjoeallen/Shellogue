// Simulated hosts and a fake remote shell. Nothing here touches the network.
export const HOSTS = [
  { name: 'iris', hostname: 'iris.dublinux.lan', state: 'connected' },
  { name: 'fury', hostname: 'fury.dublinux.lan', state: 'connected' },
  { name: 'spitfire', hostname: 'spitfire.dublinux.lan', state: 'connected' },
  { name: 'tornado', hostname: 'tornado.dublinux.lan', state: 'disconnected' },
];

const DF = [
  ['/dev/nvme0n1p2', '64G', '24G', '40G', '38%', '/'],
  ['/dev/nvme0n1p3', '64G', '59G', '5.0G', '92%', '/var'],
  ['tmpfs', '32G', '2.9G', '29G', '9%', '/tmp'],
  ['/dev/sdb1', '4.0T', '3.4T', '600G', '85%', '/data'],
];

function df(args) {
  const paths = args.filter((a) => !a.startsWith('-'));
  const owner = (path) => DF.filter((r) => r[5] === '/' || path === r[5] || path.startsWith(r[5] + '/'))
    .sort((x, y) => y[5].length - x[5].length)[0];
  const rows = paths.length ? [...new Set(paths.map(owner))] : DF;
  const fmt = (r) => `${r[0].padEnd(15)} ${r[1].padStart(5)} ${r[2].padStart(5)} ${r[3].padStart(5)} ${r[4].padStart(4)} ${r[5]}`;
  return [`${'Filesystem'.padEnd(15)}  Size  Used Avail Use% Mounted on`, ...rows.map(fmt)];
}

const FREE = [
  '               total        used        free      shared  buff/cache   available',
  'Mem:          131072       56320        8192        1024       66560       74752',
  'Swap:           8192           0        8192',
];

const LSBLK = JSON.stringify({ blockdevices: [
  { name: 'nvme0n1', size: '2T', type: 'disk', children: [
    { name: 'nvme0n1p1', size: '1G', type: 'part', mountpoint: '/boot/efi' },
    { name: 'nvme0n1p2', size: '64G', type: 'part', mountpoint: '/' },
    { name: 'nvme0n1p3', size: '64G', type: 'part', mountpoint: '/var' } ] },
  { name: 'sda', size: '4T', type: 'disk' },
] }, null, 2);

const PS = [
  '    PID USER       RSS COMMAND',
  '   2210 app    4194304 java',
  '   1187 postgres 2097152 postgres',
  '    902 root   1048576 dockerd',
  '   1432 www-data 131072 nginx',
  '   1102 jallen    24576 sshd',
];

const LS = ['backups', 'app.log', 'syslog', 'syslog.1', 'auth.log', 'nginx'];

const expand = (text, env) => text.replace(/\$\{?([A-Za-z_][A-Za-z0-9_]*)\}?/g, (_, n) => env[n] ?? '');

export function newShell(host) {
  return { host, cwd: '~', env: { USER: 'jallen', HOME: '/home/jallen' } };
}

/**
 * Runs one simulated command against a persistent shell state.
 * Returns { lines, exit } and mutates shell.cwd / shell.env as a real shell would.
 */
export function execute(shell, input) {
  const trimmed = input.trim();
  const [cmd, ...args] = trimmed.split(/\s+/);
  const out = (lines, exit = 0) => ({ lines, exit });
  switch (cmd) {
    case 'pwd': return out([shell.cwd === '~' ? shell.env.HOME : shell.cwd]);
    case 'cd': { shell.cwd = args[0] ?? '~'; return out([]); }
    case 'export': {
      for (const a of args) { const m = /^([A-Za-z_]\w*)=(.*)$/.exec(a); if (m) shell.env[m[1]] = m[2].replace(/^"|"$/g, ''); }
      return out([]);
    }
    case 'echo': return out([expand(args.join(' ').replace(/^"(.*)"$/, '$1'), shell.env)]);
    case 'whoami': return out([shell.env.USER]);
    case 'hostname': return out([shell.host]);
    case 'date': return out([new Date().toString()]);
    case 'uptime': return out([` ${new Date().toTimeString().slice(0, 8)} up 41 days, 3:12, 2 users, load average: ${(Math.random() * 2).toFixed(2)}, 0.84, 0.77`]);
    case 'ls': return out(LS);
    case 'df': return out(df(args));
    case 'free': return out(FREE);
    case 'lsblk': return out(args.includes('-J') ? LSBLK.split('\n') : ['NAME  SIZE TYPE', 'nvme0n1  2T disk', 'sda  4T disk']);
    case 'ps': return out(PS);
    case '/usr/bin/java': return out(['openjdk version "25.0.4" 2026-07-21 LTS']);
    case 'sudo': return out([`sudo: a password is required`], 1);
    default: return out([`bash: ${cmd}: command not found`], 127);
  }
}

export function samplePoints(n, base, spread) {
  const v = [];
  let cur = base;
  for (let i = 0; i < n; i++) { cur = Math.min(98, Math.max(2, cur + (Math.random() - 0.5) * spread)); v.push(Math.round(cur)); }
  return v;
}

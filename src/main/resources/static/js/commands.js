// Slash command registry: the single source for the palette, help and routing.
export const COMMANDS = [
  { name: 'help', args: '[topic]', summary: 'Show help beside the chat: /help for everything, /help <topic> for one page' },
  { name: 'hosts', args: '', summary: 'List authorised host profiles' },
  { name: 'connect', args: '<host> [account]', summary: 'Connect or open a conversation on a host' },
  { name: 'disconnect', args: '', summary: 'Close the current SSH connection' },
  { name: 'sessions', args: '', summary: 'List active conversations and sessions' },
  { name: 'visual', args: '[reset]', summary: 'Toggle graphical output; reset forgets your Table/Chart choices' },
  { name: 'man', args: '[section] <topic>', summary: 'Show a manual page from the host in a panel beside the chat' },
  { name: 'info', args: '<topic> | <manual> <node>', summary: 'Show an Info manual from the host in a panel beside the chat' },
  { name: 'terminal', args: '', summary: 'Open another terminal on this host' },
  { name: 'chat', args: '[name]', summary: 'Open another chat on this host' },
  { name: 'title', args: '<name> | terminal <n> <name>', summary: 'Name this chat or a terminal' },
  { name: 'chart', args: '[bar]', summary: 'Chart selected output' },
  { name: 'table', args: '', summary: 'Render selected output as a table' },
  { name: 'tree', args: '', summary: 'Render selected hierarchical output' },
  { name: 'render', args: '[md|json|csv|tsv]', summary: 'Show the last output as a document, tree or table, e.g. /render md' },
  { name: 'images', args: '[on|off]', summary: 'Load the remote images in the last document; /images on or off does it for every document' },
  { name: 'watch', args: '<interval> <cmd>', summary: 'Monitor a command (e.g. /watch 5s uptime)' },
  { name: 'stop', args: '', summary: 'Stop the most recent watch' },
  { name: 'pin', args: '', summary: 'Pin selected output to the dashboard' },
  { name: 'export', args: 'csv', summary: 'Export selected structured output' },
  { name: 'history', args: '[text]', summary: 'Search past commands; open one to see its output, or show it again' },
  { name: 'clear', args: '', summary: 'Clear the visible conversation (the saved history and audit log are kept)' },
  { name: 'forget', args: '', summary: 'Clear this chat and delete its saved history, so it does not come back after a restart' },
  { name: 'keys', args: '', summary: 'Manage SSH identities and host profiles' },
  { name: 'ai', args: '[on|off|chat|shell|panel]', summary: 'Turn the AI assistant on or off, choose whether it sees your shell, show its panel' },
  { name: 'wrap', args: '', summary: 'Toggle line wrapping' },
  { name: 'timestamps', args: '', summary: 'Toggle timestamps on output' },
];

export const findCommand = (name) => COMMANDS.find((c) => c.name === name);

export function matchCommands(prefix) {
  const p = prefix.toLowerCase();
  return COMMANDS.filter((c) => c.name.startsWith(p));
}

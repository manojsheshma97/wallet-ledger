// Fills the Developer page from the files that bench/run.sh writes. No number is typed by hand.

const $ = id => document.getElementById(id);
const num = n => Number(n).toLocaleString('en-US');
const speed = n => n < 1 ? 'under 1' : num(n);

function h(tag, props, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(props ?? {})) node.setAttribute(key, value);
  node.append(...children);
  return node;
}

function table(head, rows) {
  return h('table', null,
    h('thead', null, h('tr', null, ...head.map(text => h('th', { scope: 'col' }, text)))),
    h('tbody', null, ...rows.map(({ used, cells }) => h('tr', used && { class: 'used' },
      ...cells.map((text, i) => i ? h('td', null, text) : h('th', { scope: 'row' }, text))))));
}

const WAYS = {
  used: ['Lighter lock, in id order (used)', 'FOR NO KEY UPDATE'],
  none: ['No lock', 'none'],
  'for-update': ['Full lock, in id order', 'FOR UPDATE'],
  'any-order': ['Lighter lock, sender first', 'FOR NO KEY UPDATE'],
  serializable: ['No lock, strictest isolation', 'SERIALIZABLE'],
};

function show(service, { locking, measuredOn, computer }) {
  const busy = service.spread.find(load => load.clients === 16);
  const tile = (value, text) => h('div', { class: 'tile' }, h('b', null, value), h('span', null, text));
  $('tiles').append(
    tile(num(service.books.wrongBalances), `wrong balances after ${num(service.books.transactions)} transactions`),
    tile(num(service.duplicates.moved), `transfers made from ${num(service.duplicates.sent)} repeated requests, exactly one each`),
    tile(num(busy.perSecond), `transfers a second with ${busy.clients} callers, on a busy laptop`),
    tile(`${num(Math.round(busy.p50))} ms`, 'typical time for one of those transfers'));

  const ways = [...locking.ways].sort((a, b) => b.perSecond - a.perSecond);
  const top = ways[0].perSecond;
  $('bars').append(...ways.map(way => h('li', way.id === 'used' && { class: 'used' },
    h('div', null, WAYS[way.id][0], h('span', null, `${speed(way.perSecond)} a second`)),
    h('i', { 'aria-hidden': 'true', style: `width:${Math.max(.5, 100 * way.perSecond / top)}%` }))));
  $('bars-note').textContent = `Transfers a second in PostgreSQL, with ${locking.clients} callers sharing ${locking.wallets} wallets. A longer bar is faster, but only counts if the balances are right.`;
  $('ways').append(table(['Way', 'In PostgreSQL', 'A second', 'Slowest to fastest', 'Retries per 100', 'Wrong balances'], ways.map(way => ({
    used: way.id === 'used',
    cells: [WAYS[way.id][0], WAYS[way.id][1], speed(way.perSecond), way.fastest < 1 ? 'all under 1' : `${num(way.slowest)} to ${num(way.fastest)}`,
      num(Math.round(100 * way.retries / way.done)),
      way.wrongBalances ? `⚠ ${way.wrongBalances} of ${locking.wallets}` : '✓ None'],
  }))));
  const strict = ways.find(way => way.id === 'serializable');
  $('ways-note').textContent = 'The two slowest ways let transfers block each other in a circle. PostgreSQL waits a second before it notices and cancels one, and everyone else waits too.'
    + (strict.stopped ? ` The strictest isolation also hit an internal PostgreSQL error in ${strict.stopped} rounds, which were run again.` : '');

  const { duplicates, kafka, bank } = service;
  $('broken').append(table(['What was done', 'What happened'], [
    [`${num(duplicates.transfers)} transfers were each sent ${duplicates.sent / duplicates.transfers} times at once`,
      `All ${num(duplicates.accepted)} requests got an answer, and the money moved ${num(duplicates.moved)} times.`],
    ['Kafka was switched off during transfers',
      `${num(kafka.load.requests)} transfers were made and ${num(kafka.load.failed)} failed. ${num(kafka.waiting)} events waited, and all were sent within ${num(kafka.caughtUpSeconds)} seconds of switching Kafka on.`],
    ['The bank took the money but its answers were lost',
      `After ${num(bank.answersLost)} lost answers the circuit breaker stopped calling. Once the bank recovered, all ${num(bank.completed)} deposits were finished within ${num(bank.recoveredSeconds)} seconds, each credited once.`],
  ].map(cells => ({ cells }))));

  $('loads').append(table(['Callers at once', 'Transfers a second', 'Typical time', 'Slowest 5%', 'Slowest 1%'],
    [...service.spread.map(load => [num(load.clients), load]), [`${service.hot.clients}, all on the same two wallets`, service.hot]].map(([name, load]) => ({
      cells: [name, `${num(load.perSecond)} (${num(load.slowest)} to ${num(load.fastest)})`, ...[load.p50, load.p95, load.p99].map(ms => `${num(Math.round(ms))} ms`)],
    }))));
  $('loads-note').textContent = `Through the whole service, over HTTP. ${service.computer}, measured on ${new Date(measuredOn + 'T00:00').toLocaleDateString('en-GB', { day: 'numeric', month: 'long', year: 'numeric' })}. Brackets show the slowest and fastest of three rounds; “slowest 5%” means that 5% took longer than this.`;
}

const load = async part => {
  const response = await fetch(`measured-${part}.json`);
  if (!response.ok) throw new Error(response.status);
  return response.json();
};
Promise.all([load('service'), load('locking')]).then(results => {
  show(...results);
  const part = location.hash && document.querySelector(location.hash);
  if (part) {
    if (part.matches('details')) part.open = true;
    part.scrollIntoView();
  }
}).catch(error => {
  console.error(error);
  $('error').hidden = false;
});

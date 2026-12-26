// The whole page: no framework, no build step. Text from the server is only ever set as text, never as HTML.

const view = document.getElementById('view');
const sheet = document.getElementById('sheet');
const toast = document.getElementById('toast');
const PAGE = 50;

/** h('button.pill', { onclick }, 'Send') */
function h(tag, props, ...children) {
  const [name, ...classes] = tag.split('.');
  const node = document.createElement(name);
  if (classes.length) node.className = classes.join(' ');
  for (const [key, value] of Object.entries(props ?? {})) {
    if (key in node && !key.includes('-')) node[key] = value;
    else node.setAttribute(key, value);
  }
  node.append(...children.flat().filter(child => child != null && child !== false));
  return node;
}

// ── Server ──────────────────────────────────────────────────────────────────

class Problem extends Error {
  constructor(message, answered) {
    super(message);
    this.answered = answered; // false: the request may still have gone through
  }
}

const MESSAGES = {
  INSUFFICIENT_FUNDS: () => 'There is not enough money in the wallet.',
  PAYMENT_LIMIT: (p, currency) => `One payment can be at most ${money(p.limit, currency)}.`,
  DAILY_LIMIT: (p, currency) => `A wallet can send at most ${money(p.limit, currency)} a day.`,
  WALLET_CLOSED: () => 'This wallet is closed.',
  WALLET_NOT_EMPTY: () => 'Move the money out first, then close the wallet.',
  DEPOSIT_IN_PROGRESS: () => 'A deposit has not finished yet. Try again when it has.',
  NOT_IN_REVIEW: () => 'This deposit is already being tried again.',
};

async function api(path, { body, key, currency, method = body || key ? 'POST' : 'GET' } = {}) {
  let response;
  try {
    response = await fetch(path, {
      method,
      headers: { ...(body && { 'Content-Type': 'application/json' }), ...(key && { 'Idempotency-Key': key }) },
      body: body && JSON.stringify(body),
    });
  } catch {
    throw new Problem(body && !key
      ? 'No answer from the server. Check whether it worked before you try again.'
      : 'No answer from the server. You can safely try again.', false);
  }
  if (response.ok) return response.json();
  const problem = await response.json().catch(() => ({}));
  const message = MESSAGES[problem.code]?.(problem, currency)
    ?? (response.status >= 500 ? 'Something went wrong. Try again in a moment.'
      : response.status === 404 ? 'That could not be found.' : 'Check the details and try again.');
  throw new Problem(message, response.status < 500);
}

// ── Money and dates ─────────────────────────────────────────────────────────

function money(minor, currency, sign = 'auto') {
  return new Intl.NumberFormat(currency === 'INR' ? 'en-IN' : 'en-US',
    { style: 'currency', currency, signDisplay: sign }).format(minor / 100);
}

/** '1,250.5' becomes 125050. Null if it is not an amount above zero. Never goes through a decimal number. */
function toMinor(text) {
  const match = /^(\d{1,10})(?:\.(\d{1,2}))?$/.exec(text.replace(/[,\s]/g, ''));
  const minor = match ? Number(match[1]) * 100 + Number((match[2] ?? '').padEnd(2, '0')) : 0;
  return minor > 0 ? minor : null;
}

function when(iso, long = false) {
  const date = new Date(iso);
  const time = date.toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
  if (!long && date.toDateString() === new Date().toDateString()) return `Today, ${time}`;
  const day = date.toLocaleDateString([], { day: 'numeric', month: long ? 'long' : 'short', year: 'numeric' });
  return `${day}, ${time}`;
}

// ── Sheets ──────────────────────────────────────────────────────────────────

let sheetBusy = false;
sheet.addEventListener('cancel', event => { if (sheetBusy) event.preventDefault(); });
sheet.addEventListener('click', event => { if (event.target === sheet && !sheetBusy) sheet.close(); });

function openSheet(...content) {
  sheet.replaceChildren(...content.filter(Boolean));
  sheetBusy = false;
  if (!sheet.open) sheet.showModal();
}

function say(message) {
  toast.textContent = message;
  toast.classList.add('show');
  clearTimeout(say.timer);
  say.timer = setTimeout(() => toast.classList.remove('show'), 2500);
}

/**
 * A form in a sheet. `submit(key)` does the work. The key stays the same until the details change or the
 * server gives a clear answer, so pressing the button again after a lost reply cannot move money twice.
 */
function formSheet({ title, about, fields, action, bad, submit, done }) {
  let key = crypto.randomUUID();
  const error = h('p.error', { role: 'alert', hidden: true });
  const button = h(bad ? 'button.pill.wide.bad' : 'button.pill.main.wide', { type: 'submit' }, action);
  const cancel = h('button.pill.wide', { type: 'button', onclick: () => sheet.close() }, 'Cancel');
  const form = h('form', {
    noValidate: true,
    oninput: () => { key = crypto.randomUUID(); error.hidden = true; },
    onsubmit: async event => {
      event.preventDefault();
      if (sheetBusy) return;
      sheetBusy = button.disabled = cancel.disabled = true;
      error.hidden = true;
      try {
        const result = await submit(key);
        sheetBusy = false;
        sheet.close();
        done(result);
      } catch (problem) {
        if (!(problem instanceof Problem)) console.error(problem);
        if (problem.answered) key = crypto.randomUUID();
        error.textContent = problem instanceof Problem ? problem.message : 'Something went wrong. Try again.';
        error.hidden = false;
      } finally {
        sheetBusy = button.disabled = cancel.disabled = false;
        if (sheet.open && document.activeElement?.tagName !== 'INPUT') button.focus();
      }
    },
  }, h('h2', { id: 'sheet-title' }, title), about && h('p.mute', {}, about), fields, error, button, cancel);
  openSheet(form);
  (form.querySelector('input, select') ?? cancel).focus();
}

function field(label, input) {
  return h('label', {}, label, input);
}

function amountInput(currency) {
  return h('input.amount', { inputMode: 'decimal', autocomplete: 'off', placeholder: money(0, currency) });
}

function readAmount(input) {
  const minor = toMinor(input.value);
  if (!minor) {
    input.focus();
    throw new Problem('Enter an amount, such as 250 or 99.50.', true);
  }
  return minor;
}

// ── Wallets ─────────────────────────────────────────────────────────────────

async function walletsPage() {
  const wallets = await api(`/wallets?limit=${PAGE}`);
  const list = h('ul.card', {}, wallets.map(walletRow));
  return [
    h('div.top', {}, h('h1', {}, 'Wallets'),
      wallets.length > 0 && h('button.pill.main', { onclick: newWallet }, 'New wallet')),
    wallets.length === 0
      ? empty('No wallets yet', 'Create one to add money, send it and see its history.',
        h('button.pill.main', { onclick: newWallet }, 'New wallet'))
      : list,
    moreButton(wallets, list, last => api(`/wallets?limit=${PAGE}&before=${last.id}`), walletRow),
  ];
}

function walletRow(wallet) {
  return h('li', {}, h('a.row', { href: `#/wallets/${wallet.id}` },
    h('span', {}, h('strong', {}, wallet.owner), h('small', {}, wallet.closedAt ? 'Closed' : wallet.currency)),
    h('span.num.chevron', {}, money(wallet.balance, wallet.currency))));
}

function newWallet() {
  const owner = h('input', { maxLength: 100, autocomplete: 'off' });
  const currency = h('select', {},
    h('option', { value: 'INR' }, 'Indian rupee'), h('option', { value: 'USD' }, 'US dollar'), h('option', { value: 'EUR' }, 'Euro'));
  formSheet({
    title: 'New wallet', action: 'Create',
    fields: [field('Name', owner), field('Currency', currency)],
    submit: () => {
      if (!owner.value.trim()) {
        owner.focus();
        throw new Problem('Enter a name for the wallet.', true);
      }
      return api('/wallets', { body: { owner: owner.value.trim(), currency: currency.value } });
    },
    done: wallet => { location.hash = `#/wallets/${wallet.id}`; },
  });
}

async function walletPage(id) {
  const [wallet, entries, payments] = await Promise.all([
    api(`/wallets/${id}`), api(`/wallets/${id}/entries?limit=${PAGE}`), api(`/payments?walletId=${id}&limit=${PAGE}`)]);
  const unfinished = payments.filter(payment => payment.status !== 'COMPLETED' && payment.status !== 'FAILED');
  const history = h('ul.card', {}, entries.map(entry => entryRow(entry, wallet)));
  refreshNeeded = unfinished.some(payment => payment.status !== 'NEEDS_REVIEW');
  return [
    h('a.back', { href: '#/' }, '‹ Wallets'),
    h('h1', {}, wallet.owner),
    h('p.balance', {}, money(wallet.balance, wallet.currency)),
    wallet.closedAt
      ? h('p.mute', {}, `Closed on ${when(wallet.closedAt, true)}`)
      : h('div.actions', {},
        h('button.pill.main', { onclick: () => addMoney(wallet) }, 'Add'),
        h('button.pill', { onclick: () => send(wallet) }, 'Send'),
        h('button.pill', { onclick: () => withdraw(wallet) }, 'Withdraw')),
    unfinished.length > 0 && [h('h2', {}, 'On the way'), h('ul.card', {}, unfinished.map(payment => paymentRow(payment)))],
    h('h2', {}, 'History'),
    entries.length ? history : empty('Nothing here yet', 'Money you add, send or receive shows up here.'),
    moreButton(entries, history, last => api(`/wallets/${id}/entries?limit=${PAGE}&before=${last.id}`),
      entry => entryRow(entry, wallet)),
    !wallet.closedAt && h('button.plain.bad.more', { onclick: () => close(wallet) }, 'Close wallet'),
  ];
}

function entryTitle(entry) {
  switch (entry.type) {
    case 'DEPOSIT': return 'Money added';
    case 'WITHDRAWAL': return 'Withdrawal';
    case 'REVERSAL': return entry.amount > 0 ? `Returned by ${entry.counterparty}` : `Returned to ${entry.counterparty}`;
    default: return entry.amount > 0 ? `From ${entry.counterparty}` : `To ${entry.counterparty}`;
  }
}

function entryRow(entry, wallet) {
  const details = [entry.reversed && 'Undone', entry.note, when(entry.createdAt)].filter(Boolean).join(' · ');
  const style = entry.reversed ? '.undone' : entry.amount > 0 ? '.good' : '';
  return h('li', {}, h('button.row', { onclick: () => entrySheet(entry, wallet) },
    h('span', {}, h('strong', {}, entryTitle(entry)), h('small', {}, details)),
    h(`span.num${style}`, {}, money(entry.amount, wallet.currency, 'exceptZero'))));
}

function entrySheet(entry, wallet) {
  const fact = (name, value) => value && h('div', {}, h('dt', {}, name), h('dd', {}, value));
  openSheet(
    h('h2', { id: 'sheet-title' }, entryTitle(entry)),
    h('p.balance', {}, money(entry.amount, wallet.currency, 'exceptZero')),
    h('dl.fact', {},
      fact('Date', when(entry.createdAt, true)),
      fact('Note', entry.note),
      fact('Balance after', money(entry.balanceAfter, wallet.currency)),
      fact('Status', entry.reversed ? 'Undone, money returned' : 'Completed'),
      fact('Reference', entry.transactionId)),
    entry.type === 'TRANSFER' && !entry.reversed
      && h('button.pill.wide.bad', { onclick: () => undo(entry, wallet) }, 'Undo transfer'),
    h('button.pill.main.wide', { onclick: () => sheet.close() }, 'Done'));
  sheet.querySelector('.main').focus();
}

function undo(entry, wallet) {
  const amount = money(Math.abs(entry.amount), wallet.currency);
  formSheet({
    title: 'Undo this transfer?', bad: true, action: 'Undo transfer',
    about: entry.amount < 0 ? `${amount} comes back from ${entry.counterparty}.` : `${amount} goes back to ${entry.counterparty}.`,
    submit: () => api(`/transactions/${entry.transactionId}/reversal`, { method: 'POST' }),
    done: () => { say('Transfer undone'); render(); },
  });
}

function addMoney(wallet) {
  const amount = amountInput(wallet.currency);
  formSheet({
    title: 'Add money', about: 'Collected from a pretend bank.', action: 'Add',
    fields: [field('Amount', amount)],
    submit: key => api(`/wallets/${wallet.id}/deposits`, { key, body: { amount: readAmount(amount), currency: wallet.currency } }),
    done: () => { say('Asking the bank'); render(); },
  });
}

async function send(wallet) {
  let others;
  try {
    others = (await api('/wallets?limit=200'))
      .filter(other => other.id !== wallet.id && other.currency === wallet.currency && !other.closedAt);
  } catch (problem) {
    return say(problem.message);
  }
  if (!others.length) {
    return say(`Create another ${wallet.currency} wallet first`);
  }
  const names = others.map(other => other.owner);
  const label = other => names.filter(name => name === other.owner).length > 1
    ? `${other.owner} (${other.id.slice(0, 4)})` : other.owner;
  const amount = amountInput(wallet.currency);
  const to = h('select', {}, others.map(other => h('option', { value: other.id }, label(other))));
  const note = h('input', { maxLength: 140, autocomplete: 'off', placeholder: 'Optional' });
  formSheet({
    title: 'Send money', about: `${money(wallet.balance, wallet.currency)} available`, action: 'Send',
    fields: [field('Amount', amount), field('To', to), field('Note', note)],
    submit: key => api('/transfers', {
      key, currency: wallet.currency,
      body: { fromWalletId: wallet.id, toWalletId: to.value, amount: readAmount(amount), currency: wallet.currency, note: note.value },
    }),
    done: () => { say('Money sent'); render(); },
  });
}

function withdraw(wallet) {
  const amount = amountInput(wallet.currency);
  formSheet({
    title: 'Withdraw', about: `${money(wallet.balance, wallet.currency)} available`, action: 'Withdraw',
    fields: [field('Amount', amount)],
    submit: key => api(`/wallets/${wallet.id}/withdrawals`, {
      key, currency: wallet.currency, body: { amount: readAmount(amount), currency: wallet.currency },
    }),
    done: () => { say('Money withdrawn'); render(); },
  });
}

function close(wallet) {
  formSheet({
    title: `Close ${wallet.owner}?`, bad: true, action: 'Close wallet',
    about: 'Its history stays, but it can never send or receive money again.',
    submit: () => api(`/wallets/${wallet.id}/close`, { method: 'POST' }),
    done: () => { say('Wallet closed'); render(); },
  });
}

// ── Deposits ────────────────────────────────────────────────────────────────

const FILTERS = [['', 'All'], ['PENDING', 'Waiting'], ['NEEDS_REVIEW', 'Review'], ['FAILED', 'Declined'], ['COMPLETED', 'Done']];
let filter = '';

const STATUS = {
  PENDING: payment => payment.attempts ? 'No answer from the bank, trying again' : 'Waiting for the bank',
  PROCESSING: () => 'Asking the bank',
  COMPLETED: () => 'Added',
  FAILED: payment => payment.failureReason === 'LIMIT_EXCEEDED' ? 'Declined: over the bank’s limit' : 'Declined by the bank',
  NEEDS_REVIEW: () => 'The bank never answered. Try again: you will not be charged twice.',
};

async function depositsPage() {
  const payments = await api(`/payments?limit=200${filter && `&status=${filter}`}`);
  refreshNeeded = payments.some(payment => payment.status === 'PENDING' || payment.status === 'PROCESSING');
  return [
    h('h1', {}, 'Deposits'),
    h('div.segments', { role: 'group', 'aria-label': 'Show' }, FILTERS.map(([value, label]) =>
      h('button', { 'aria-pressed': String(value === filter), onclick: () => { filter = value; render(`[aria-pressed=true]`); } }, label))),
    payments.length ? h('ul.card', {}, payments.map(payment => paymentRow(payment, true)))
      : empty('No deposits', filter ? 'None match this filter.' : 'Add money to a wallet and follow it here.'),
  ];
}

function paymentRow(payment, linked) {
  const tone = { FAILED: '.bad', NEEDS_REVIEW: '.warn' }[payment.status] ?? '';
  const text = h('span', {}, h('strong.num', {}, money(payment.amount, payment.currency)),
    h(`small${tone}`, {}, STATUS[payment.status](payment)), h('small', {}, ` · ${when(payment.createdAt)}`));
  if (payment.status === 'NEEDS_REVIEW') {
    return h('li', {}, h('div.row', {}, text, h('button.pill', {
      onclick: async event => {
        event.target.disabled = true;
        try {
          await api(`/payments/${payment.id}/retry`, { method: 'POST' });
        } catch (problem) {
          say(problem.message);
        }
        render();
      },
    }, 'Try again')));
  }
  return h('li', {}, linked ? h('a.row', { href: `#/wallets/${payment.walletId}` }, text, h('span.chevron')) : h('div.row', {}, text));
}

// ── Page ────────────────────────────────────────────────────────────────────

function empty(title, text, button) {
  return h('div.card.empty', {}, h('strong', {}, title), h('p.mute', {}, text), button);
}

function moreButton(items, list, load, row) {
  if (items.length < PAGE) return null;
  let last = items.at(-1);
  const button = h('button.plain.more', {
    onclick: async () => {
      button.disabled = true;
      try {
        const next = await load(last);
        list.append(...next.map(row));
        last = next.at(-1);
        button.hidden = next.length < PAGE;
      } catch (problem) {
        say(problem.message);
      }
      button.disabled = false;
    },
  }, 'Show more');
  return button;
}

let refreshTimer;
let refreshNeeded = false; // set by a page that shows a deposit still under way
let drawing = 0;

function refreshSoon() {
  clearTimeout(refreshTimer);
  refreshTimer = setTimeout(() => document.hidden || sheet.open ? refreshSoon() : render(null, true), 1000);
}

/** Draws the page for the current address. `focus` is what to focus afterwards. */
async function render(focus, refreshing = false) {
  const turn = ++drawing;
  clearTimeout(refreshTimer);
  const wallet = /^#\/wallets\/([0-9a-f-]{36})$/.exec(location.hash);
  const deposits = location.hash === '#/deposits';
  let content;
  refreshNeeded = false;
  try {
    content = await (wallet ? walletPage(wallet[1]) : deposits ? depositsPage() : walletsPage());
  } catch (problem) {
    if (!(problem instanceof Problem)) console.error(problem);
    content = [empty('Could not load this page', problem instanceof Problem && problem.answered ? problem.message
      : 'Check that the app is running.', h('button.pill.main', { onclick: () => render() }, 'Try again'))];
  }
  if (turn !== drawing) return;
  if (refreshNeeded) refreshSoon();
  document.querySelectorAll('.bar [data-tab]').forEach(tab => {
    if ((tab.dataset.tab === 'deposits') === deposits) tab.setAttribute('aria-current', 'page');
    else tab.removeAttribute('aria-current');
  });
  const page = h('div', {}, content.flat());
  // Nothing new: leave the page alone, so a refresh does not take away the keyboard focus.
  if (refreshing && page.textContent === view.textContent) return;
  view.replaceChildren(...page.childNodes);
  document.title = `${view.querySelector('h1')?.textContent ?? 'Wallet'} | Wallet`;
  if (focus) view.querySelector(focus)?.focus();
}

addEventListener('hashchange', async () => {
  if (sheet.open && !sheetBusy) sheet.close();
  await render();
  scrollTo(0, 0);
  view.focus({ preventScroll: true });
});
render();

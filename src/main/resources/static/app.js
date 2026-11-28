'use strict';

const $ = (id) => document.getElementById(id);
const fmt = new Intl.NumberFormat();
const FORM_KEY = 'file-search.form';
const AUTO_EXPAND = 3;

const state = { jobId: null, source: null, matches: [], occurrences: 0, highlighter: null, running: false, demo: null };

// ---------- tabs ----------
document.querySelectorAll('.tab').forEach((tab) => tab.addEventListener('click', () => showPage(tab.dataset.page)));

function showPage(name) {
  document.querySelectorAll('.tab').forEach((t) => {
    const active = t.dataset.page === name;
    t.classList.toggle('active', active);
    t.setAttribute('aria-selected', String(active));
  });
  $('page-search').hidden = name !== 'search';
  $('page-history').hidden = name !== 'history';
  if (name === 'history') loadHistory();
}

// ---------- live demo ----------
/** The public demo searches one bundled folder tree: swap the path box for a folder picker and hide history. */
function setUpDemo(d) {
  state.demo = d.demo;
  $('demo-banner').hidden = false;
  $('demo-corpus').textContent = d.demo.corpus;
  $('root-field').hidden = true;
  $('root').required = false;
  $('demo-root-field').hidden = false;
  const select = $('demo-root');
  select.replaceChildren(new Option('Everything', ''), ...d.demo.folders.map((f) => new Option(f + '/', f)));
  $('save-field').hidden = true;
  $('saveHistory').checked = false;
  document.querySelector('.tab[data-page="history"]').hidden = true;
  $('threads').max = d.demo.maxThreads;
  $('threads').value = d.threads;
  $('extensions').value = 'c,h';
  $('excluded').value = d.excludedDirectories.join(',');
  $('query').value = 'EXPORT_SYMBOL_GPL';
  $('query').placeholder = 'spin_lock, \\bstruct \\w+_ops\\b, …';
}

// ---------- form ----------
const fields = ['root', 'query', 'extensions', 'excluded', 'threads'];
const checks = ['ignoreCase', 'regex', 'saveHistory'];

async function initForm() {
  const saved = JSON.parse(localStorage.getItem(FORM_KEY) || 'null');
  try {
    const d = await api('GET', '/api/defaults');
    if (d.demo) { setUpDemo(d); return; }
  } catch (e) { /* the form still works without defaults */ }
  if (saved) {
    fields.forEach((f) => { if (saved[f] !== undefined) $(f).value = saved[f]; });
    checks.forEach((c) => { if (saved[c] !== undefined) $(c).checked = saved[c]; });
  } else {
    try {
      const d = await api('GET', '/api/defaults');
      // Only fill fields the user has not typed into while the request was in flight.
      const fill = (id, value) => { if ($(id).value === $(id).defaultValue) $(id).value = value; };
      fill('root', d.root);
      fill('threads', d.threads);
      fill('extensions', d.extensions.join(','));
      fill('excluded', d.excludedDirectories.join(','));
    } catch (e) { /* the form still works without defaults */ }
  }
}

function saveForm() {
  if (state.demo) return; // demo visitors get fresh defaults each time
  const values = {};
  fields.forEach((f) => { values[f] = $(f).value; });
  checks.forEach((c) => { values[c] = $(c).checked; });
  localStorage.setItem(FORM_KEY, JSON.stringify(values));
}

const splitList = (text) => text.split(',').map((s) => s.trim()).filter(Boolean);

$('search-form').addEventListener('submit', async (event) => {
  event.preventDefault();
  if (state.running) { stopSearch(); return; }
  showFormError(null);
  saveForm();
  const request = formRequest();
  setRunning(true);
  try {
    const { id } = await api('POST', '/api/searches', request);
    history.replaceState(null, '', '#search=' + id);
    follow(id, request);
  } catch (e) {
    setRunning(false);
    showFormError(e.message);
  }
});

function formRequest() {
  return {
    root: state.demo ? $('demo-root').value : $('root').value.trim(),
    query: $('query').value,
    ignoreCase: $('ignoreCase').checked,
    regex: $('regex').checked,
    extensions: splitList($('extensions').value),
    excludedDirectories: splitList($('excluded').value),
    threads: Number($('threads').value) || 1,
    saveHistory: $('saveHistory').checked,
  };
}

function showFormError(message) {
  $('form-error').hidden = !message;
  $('form-error').textContent = message || '';
}

function setRunning(running) {
  state.running = running;
  const button = $('search-button');
  button.textContent = running ? 'Stop search' : 'Search files';
  button.classList.toggle('stop', running);
  fields.concat(checks, ['demo-root']).forEach((f) => { $(f).disabled = running; });
}

async function stopSearch() {
  if (!state.jobId) return;
  $('search-button').disabled = true;
  $('status-text').textContent = 'Stopping…';
  try { await api('DELETE', '/api/searches/' + state.jobId); }
  catch (e) { showFormError(e.message); }
  finally { $('search-button').disabled = false; }
}

// ---------- live results over SSE ----------
function follow(id, request) {
  if (state.source) state.source.close();
  state.jobId = id;
  state.highlighter = makeHighlighter(request);
  resetResults();
  setRunning(true);
  setStatus('Discovering files…', 'indeterminate');

  const source = new EventSource('/api/searches/' + id + '/events');
  state.source = source;
  // The server replays the whole job to every new connection, so a reconnect starts from a clean list.
  source.addEventListener('open', resetResults);
  source.addEventListener('progress', (e) => onProgress(JSON.parse(e.data)));
  source.addEventListener('match', (e) => addMatch(JSON.parse(e.data)));
  source.addEventListener('done', (e) => { source.close(); onDone(JSON.parse(e.data)); });
  source.addEventListener('error', () => {
    if (source.readyState === EventSource.CLOSED && state.running) {
      setRunning(false);
      setStatus('Lost connection to the search (the server may have restarted).', 'failed');
      history.replaceState(null, '', location.pathname);
    }
  });
}

function onProgress({ filesDiscovered, filesScanned }) {
  if (!state.running) return;
  $('stat-files').textContent = fmt.format(filesScanned);
  if (filesDiscovered === 0 && filesScanned === 0) return;
  const pct = filesDiscovered ? (filesScanned / filesDiscovered) * 100 : 100;
  setStatus('Scanning files…', null, pct);
  $('progress-count').textContent = `${fmt.format(filesScanned)} / ${fmt.format(filesDiscovered)}`;
}

function addMatch(match) {
  state.matches.push(match);
  state.occurrences += match.occurrences;
  $('stat-matched').textContent = fmt.format(state.matches.length);
  $('stat-occurrences').textContent = fmt.format(state.occurrences);
  $('results-empty').hidden = true;
  const li = renderFile(match, state.matches.length <= AUTO_EXPAND, state.highlighter);
  li.hidden = !passesFilter(li);
  $('result-list').append(li);
}

function onDone(summary) {
  setRunning(false);
  if (summary.state === 'FAILED') {
    setStatus('Search failed: ' + summary.failure, 'failed');
    return;
  }
  $('stat-files').textContent = fmt.format(summary.filesScanned);
  $('stat-matched').textContent = fmt.format(summary.filesMatched);
  $('stat-occurrences').textContent = fmt.format(summary.occurrences);
  $('stat-time').textContent = seconds(summary.elapsedSeconds);
  const cancelled = summary.state === 'CANCELLED';
  setStatus(cancelled ? 'Search stopped · showing results found so far' : 'Search complete',
    cancelled ? 'cancelled' : 'done', 100);
  const saved = summary.savedRunId ? ` · saved as #${summary.savedRunId}` : '';
  $('details').textContent = [
    `${fmt.format(summary.linesScanned)} lines`,
    bytes(summary.bytesScanned),
    `${fmt.format(Math.round(summary.filesPerSecond))} files/s`,
    `${summary.averageFileMillis.toFixed(3)} ms avg per file`,
    summary.binaryFilesSkipped ? `${fmt.format(summary.binaryFilesSkipped)} binary skipped` : null,
  ].filter(Boolean).join(' · ') + saved;
  if (state.matches.length === 0) $('results-empty').textContent = 'No matches.';
  renderErrors(summary.errors);
}

function setStatus(text, kind, pct) {
  $('status-text').textContent = text;
  const bar = $('progress-bar');
  bar.className = 'bar' + (kind ? ' ' + kind : '');
  bar.style.width = kind === 'indeterminate' ? '' : (pct ?? 0) + '%';
}

function resetResults() {
  state.matches = [];
  state.occurrences = 0;
  $('result-list').replaceChildren();
  $('results-empty').hidden = false;
  $('results-empty').textContent = 'Results appear here as soon as each file is scanned.';
  ['stat-files', 'stat-matched', 'stat-occurrences', 'stat-time'].forEach((id) => { $(id).textContent = '—'; });
  $('progress-count').textContent = '';
  $('details').textContent = '';
  $('error-box').hidden = true;
}

function renderErrors(errors) {
  $('error-box').hidden = errors.length === 0;
  if (!errors.length) return;
  $('error-summary').textContent = `${errors.length} file${errors.length === 1 ? '' : 's'} could not be read`;
  $('error-list').replaceChildren(...errors.map((e) => {
    const li = document.createElement('li');
    const code = document.createElement('code');
    code.textContent = e.path;
    li.append(code, ' — ' + e.reason);
    return li;
  }));
}

$('filter').addEventListener('input', applyFilter);
function applyFilter() {
  for (const li of $('result-list').children) li.hidden = !passesFilter(li);
}
function passesFilter(li) {
  const term = $('filter').value.trim().toLowerCase();
  return term === '' || li.dataset.path.toLowerCase().includes(term);
}

// ---------- rendering ----------
function renderFile(match, expanded, highlighter) {
  const li = $('file-template').content.firstElementChild.cloneNode(true);
  li.dataset.path = match.path;
  li.querySelector('.path').textContent = match.path;
  li.querySelector('.badge').textContent = fmt.format(match.occurrences);
  const head = li.querySelector('.file-head');
  const lines = li.querySelector('.lines');
  let rendered = false;
  // Lines are built on first expand: a broad query can return thousands of lines per file.
  const toggle = (open) => {
    if (open && !rendered) { renderLines(lines, match.lines, highlighter); rendered = true; }
    head.setAttribute('aria-expanded', String(open));
    lines.hidden = !open;
  };
  head.addEventListener('click', () => toggle(lines.hidden));
  toggle(expanded);
  return li;
}

function renderLines(list, lines, highlighter) {
  const fragment = document.createDocumentFragment();
  for (const line of lines) {
    const row = document.createElement('li');
    const ln = document.createElement('span');
    ln.className = 'ln';
    ln.textContent = line.lineNumber;
    const code = document.createElement('span');
    code.className = 'code';
    highlightInto(code, line.text, highlighter);
    row.append(ln, code);
    fragment.append(row);
  }
  list.append(fragment);
}

/** Builds a JS regex that mirrors the search, for highlighting only; the Java engine stays the source of truth. */
function makeHighlighter({ query, regex, ignoreCase }) {
  const source = regex ? query : query.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  try { return new RegExp(source, 'gu' + (ignoreCase ? 'i' : '')); } catch { return null; }
}

function highlightInto(element, text, highlighter) {
  if (!highlighter) { element.textContent = text; return; }
  let last = 0;
  highlighter.lastIndex = 0;
  for (const m of text.matchAll(highlighter)) {
    if (m[0].length === 0) continue;
    element.append(text.slice(last, m.index));
    const mark = document.createElement('mark');
    mark.textContent = m[0];
    element.append(mark);
    last = m.index + m[0].length;
  }
  element.append(text.slice(last));
}

// ---------- history ----------
$('refresh-history').addEventListener('click', loadHistory);

async function loadHistory() {
  const body = document.querySelector('#history-table tbody');
  try {
    const runs = await api('GET', '/api/history?limit=100');
    $('history-empty').hidden = runs.length > 0;
    body.replaceChildren(...runs.map(historyRow));
  } catch (e) {
    $('history-empty').hidden = false;
    $('history-empty').textContent = 'Could not load history: ' + e.message;
  }
}

function historyRow(run) {
  const tr = document.createElement('tr');
  const cells = [
    ['#' + run.id], [localTime(run.createdAt)], [run.query, 'query'], [run.threads, 'num'],
    [fmt.format(run.filesScanned), 'num'], [fmt.format(run.filesMatched), 'num'],
    [fmt.format(run.occurrences), 'num'], [seconds(run.elapsedSeconds), 'num'],
    [fmt.format(Math.round(run.filesPerSecond)), 'num'], [run.errorCount, 'num'],
  ];
  for (const [value, cls] of cells) {
    const td = document.createElement('td');
    td.textContent = value;
    if (cls) td.className = cls;
    if (cls === 'query') td.title = run.query;
    tr.append(td);
  }
  tr.addEventListener('click', () => showHistoryDetail(run, tr));
  return tr;
}

async function showHistoryDetail(run, row) {
  document.querySelectorAll('#history-table tr.selected').forEach((r) => r.classList.remove('selected'));
  row.classList.add('selected');
  $('history-detail').hidden = false;
  $('history-detail-title').textContent = `#${run.id} · “${run.query}” · ${fmt.format(run.filesMatched)} matching files`;
  const list = $('history-matches');
  list.replaceChildren();
  try {
    const matches = await api('GET', `/api/history/${run.id}/matches`);
    // History does not store the regex/case flags per line, so highlight as a literal, case-insensitive match.
    const highlighter = makeHighlighter({ query: run.query, regex: false, ignoreCase: true });
    list.append(...matches.map((m, i) => renderFile(m, i < AUTO_EXPAND, highlighter)));
    $('history-detail').scrollIntoView({ behavior: 'smooth', block: 'start' });
  } catch (e) {
    const li = document.createElement('li');
    li.className = 'error';
    li.textContent = e.message;
    list.append(li);
  }
}

// ---------- helpers ----------
async function api(method, url, body) {
  const response = await fetch(url, {
    method,
    headers: body ? { 'Content-Type': 'application/json' } : {},
    body: body ? JSON.stringify(body) : undefined,
  });
  if (response.status === 202 || response.status === 204) return null;
  const data = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(data.error || `Request failed (${response.status})`);
  return data;
}

const seconds = (s) => (s < 1 ? `${Math.round(s * 1000)} ms` : `${s.toFixed(2)} s`);
function bytes(n) {
  if (n < 1e3) return n + ' B';
  if (n < 1e6) return (n / 1e3).toFixed(1) + ' kB';
  if (n < 1e9) return (n / 1e6).toFixed(1) + ' MB';
  return (n / 1e9).toFixed(2) + ' GB';
}
function localTime(sqliteUtc) {
  const date = new Date(sqliteUtc.replace(' ', 'T') + 'Z');
  return isNaN(date) ? sqliteUtc : date.toLocaleString();
}

// ---------- start ----------
initForm().then(() => {
  const match = location.hash.match(/^#search=([\w-]+)$/);
  if (match) follow(match[1], formRequest()); // reattach to a search that was running before a reload
});

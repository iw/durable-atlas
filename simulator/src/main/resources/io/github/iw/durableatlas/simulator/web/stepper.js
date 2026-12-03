/* Durable Atlas · Step through. The page keeps a scenario in the simulator's own format: the
   workflow, its input, and the user's actions in order. Every answer or action is added to it and
   the whole scenario runs again on the server, which returns where the workflow stands: what it
   asks now, every run's history, and where each action was applied. What a side effect draws is
   added too, so that every later run records the same value. Rewind and Undo cut the scenario and
   run it again. The scenario lives in the address (#s=…), so a reload restores it. */
'use strict';

const J = v => JSON.stringify(v, null, 2);
const shortType = t => String(t || '').replace(/\b[a-z_][\w]*\./g, '').replace(/\$/g, '.');
const ICON = {ok: '<svg viewBox="0 0 12 12" aria-hidden="true"><path d="M2.5 6.2l2.3 2.3 4.7-4.9" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/></svg>',
  bad: '<svg viewBox="0 0 12 12" aria-hidden="true"><path d="M6 2.6v4.1M6 9.3v.1" stroke="currentColor" stroke-width="2.2" stroke-linecap="round"/></svg>'};
const KINDS = {act: ['act', 'Activity'], local: ['act', 'Local activity'], wait: ['wait', 'Wait'], nexus: ['nexus', 'Nexus operation'], timer: ['wait', 'Time'],
  child: ['child', 'Child workflow'], start: ['act', 'Start'], signal: ['wait', 'Signal'], update: ['wait', 'Update'], query: ['wait', 'Query'],
  cancel: ['bad', 'Cancel'], decision: ['child', 'Decision'], call: ['act', 'Downstream call']};
const kind = k => `<span class="kind ${KINDS[k][0]}">${KINDS[k][1]}</span>`;

let SESSION = null, scenario = null, last = null, busy = false, failure = null;
let draft = null, saved = null;   // the start being filled in; the saved scenario it was filled from
let MAP = null, mapRun = null, pinned = false, painted = {}, seen = new Set(), ghost = false, mapZoom = 0;

/* ---------- forms made from the skeletons the server reads off the user's types ---------- */
const FORMS = {};
const P = path => esc(JSON.stringify(path));
const scalar = k => ['string', 'integer', 'number', 'boolean', 'enum'].includes(k);
const tableable = sk => sk.kind === 'object' && !sk.recursive && (sk.properties || []).every(p => scalar(p.kind) || (p.kind === 'array' && scalar(p.items?.kind)) || p.kind === 'none');
function exampleOf(sk) {
  if (!sk) return null;
  if ('example' in sk) return structuredClone(sk.example);
  switch (sk.kind) {
    case 'boolean': return false; case 'integer': case 'number': return 0; case 'string': return '';
    case 'enum': return sk.values?.[0] ?? null; case 'array': return []; case 'map': return {};
    case 'object': return Object.fromEntries((sk.properties || []).map(p => [p.name, 'default' in p ? structuredClone(p.default) : exampleOf(p)]));
    default: return null;
  }
}
function newForm(id, sk, value) { FORMS[id] = {sk, value: value === undefined ? exampleOf(sk) : structuredClone(value), json: false}; return formHtml(id); }
function formHtml(id) {
  const F = FORMS[id], sk = F.sk;
  if (!sk || sk.kind === 'none') return `<div class="form" data-form="${esc(id)}"></div>`;
  const toggle = scalar(sk.kind) ? '' : `<button class="jt" type="button" data-json-toggle="${esc(id)}">${F.json ? 'Edit as fields' : 'Edit as JSON'}</button>`;
  const inner = F.json || ['any', 'map'].includes(sk.kind) || sk.recursive ? jsonArea([], F.value) : field(sk, F.value, [], null);
  return `<div class="form" data-form="${esc(id)}">${inner}${['any', 'map'].includes(sk.kind) ? '' : toggle}</div>`;
}
const jsonArea = (path, v) => `<textarea class="json" data-p="${P(path)}" data-mode="json" spellcheck="false" aria-label="JSON">${esc(v === undefined ? '' : J(v))}</textarea>`;
function input(sk, v, path, label, nullable) {
  const lab = label ? ` aria-label="${esc(label)}"` : '';
  const n = nullable ? ' data-null="1"' : '';
  switch (sk.kind) {
    case 'boolean': return `<input type="checkbox" data-p="${P(path)}" data-mode="boolean"${v ? ' checked' : ''}${lab}>`;
    case 'integer': case 'number': return `<input type="number" ${sk.kind === 'integer' ? 'step="1"' : 'step="any"'} class="mono" data-p="${P(path)}" data-mode="${sk.kind}"${n} value="${esc(v ?? '')}"${nullable ? ' placeholder="empty: null"' : ''}${lab}>`;
    case 'enum': return `<select data-p="${P(path)}" data-mode="enum"${lab}>${nullable || v == null ? `<option value=""${v == null ? ' selected' : ''}>null</option>` : ''}${sk.values.map(x => `<option${x === v ? ' selected' : ''}>${esc(x)}</option>`).join('')}</select>`;
    case 'string': return `<input type="text" class="mono" data-p="${P(path)}" data-mode="string"${n} value="${esc(v ?? '')}"${nullable ? ' placeholder="empty: null"' : sk.format === 'date-time' ? ' placeholder="2026-01-01T00:00:00Z"' : ''}${lab}>`;
    case 'array': if (scalar(sk.items?.kind)) return `<input type="text" class="mono" data-p="${P(path)}" data-mode="csv" data-item="${esc(sk.items.kind)}" value="${esc((v || []).join(', '))}" placeholder="comma-separated"${lab}>`;
  }
  return `<input type="text" class="mono" data-p="${P(path)}" data-mode="jsonline" value="${esc(v === undefined ? '' : JSON.stringify(v))}"${lab}>`;
}
function field(sk, v, path, label, nullable) {
  if (sk.kind === 'none') return '';
  if (sk.kind === 'object' && !sk.recursive && sk.properties) {
    const props = sk.properties.map(p => {
      const pv = v?.[p.name], inner = field(p, pv, [...path, p.name], p.name, p.nullable);
      return p.kind === 'object' || (p.kind === 'array' && !scalar(p.items?.kind)) ? `<div style="grid-column:1/-1">${inner}</div>`
        : `<div><label>${esc(p.name)}<small>${esc(shortType(p.type))}${p.nullable ? '?' : ''}</small>${input(p, pv, [...path, p.name], p.name, p.nullable)}</label></div>`;
    }).join('');
    const body = `<div class="fields">${props}</div>`;
    return path.length ? `<fieldset class="obj" data-p="${P(path)}" data-mode="fields"><legend>${esc(label)}: ${esc(shortType(sk.type))}</legend>${body}</fieldset>` : `<div data-p="${P(path)}" data-mode="fields">${body}</div>`;
  }
  if (sk.kind === 'array' && tableable(sk.items)) {
    const cols = sk.items.properties.filter(p => p.kind !== 'none'), rows = Array.isArray(v) ? v : [];
    const table = `<div class="tablewrap"><table class="t" data-p="${P(path)}" data-mode="table"><thead><tr>${cols.map(c => `<th>${esc(c.name)}</th>`).join('')}<th></th></tr></thead><tbody>${rows.map((r, i) =>
      `<tr>${cols.map(c => `<td>${input(c, r?.[c.name], [...path, i, c.name], c.name, c.nullable)}</td>`).join('')}<td><button class="x" type="button" data-del-row="${P(path)}" data-i="${i}" aria-label="Remove row">×</button></td></tr>`).join('')}</tbody></table></div>`;
    const add = `<button class="link" type="button" data-add-row="${P(path)}">Add ${esc(shortType(sk.items.type))}</button>`;
    return path.length ? `<fieldset class="obj"><legend>${esc(label)}: ${esc(shortType(sk.type))}</legend>${table}${add}</fieldset>` : `${table}${add}`;
  }
  if (scalar(sk.kind) || (sk.kind === 'array' && scalar(sk.items?.kind))) {
    return path.length ? `<label>${esc(label)}<small>${esc(shortType(sk.type))}</small>${input(sk, v, path, label, nullable)}</label>` : input(sk, v, path, label || 'value', nullable);
  }
  return path.length ? `<fieldset class="obj"><legend>${esc(label)}: ${esc(shortType(sk.type))} (JSON)</legend>${jsonArea(path, v)}</fieldset>` : jsonArea(path, v);
}
function readEl(el) {
  const m = el.dataset.mode, raw = el.value;
  const num = x => x === '' ? null : Number(x);
  switch (m) {
    case 'boolean': return el.checked;
    case 'integer': case 'number': return raw === '' ? (el.dataset.null ? null : 0) : Number(raw);
    case 'string': return raw === '' && el.dataset.null ? null : raw;
    case 'enum': return raw === '' ? null : raw;
    case 'csv': { const items = raw.split(',').map(s => s.trim()).filter(Boolean); return /integer|number/.test(el.dataset.item) ? items.map(num) : items; }
    case 'jsonline': case 'json': if (!raw.trim()) return null; try { return JSON.parse(raw); } catch (e) { throw new Error(`Not JSON: ${raw.slice(0, 60)}`); }
  }
  return undefined;
}
function readAt(root, sk, path) {
  const el = root.querySelector(`[data-p="${CSS.escape(JSON.stringify(path))}"]`);
  if (!el) return exampleOf(sk);
  const m = el.dataset.mode;
  if (m === 'fields') return Object.fromEntries(sk.properties.filter(p => p.kind !== 'none').map(p => [p.name, readAt(root, p, [...path, p.name])]));
  if (m === 'table') {
    const n = el.querySelectorAll(':scope > tbody > tr').length;
    return Array.from({length: n}, (_, i) => Object.fromEntries(sk.items.properties.filter(p => p.kind !== 'none').map(p => [p.name, readAt(root, p, [...path, i, p.name])])));
  }
  return readEl(el);
}
function readForm(id) {
  const F = FORMS[id], root = document.querySelector(`[data-form="${CSS.escape(id)}"]`);
  if (!F || !F.sk || F.sk.kind === 'none') return null;
  if (!root) return F.value;
  const v = readAt(root, F.sk, []);
  F.value = v;
  return v;
}
function rerenderForm(id) { const el = document.querySelector(`[data-form="${CSS.escape(id)}"]`); if (el) el.outerHTML = formHtml(id); }
function atPath(o, path) { for (const k of path) o = o?.[k]; return o; }

/* ---------- running ---------- */
async function run() {
  if (!scenario) { last = null; render(); return; }
  busy = true; failure = null; topBar();
  $('#main').classList.add('busy');
  try {
    last = await api('run', scenario);
    // Every run starts from scratch, so a side effect's function would draw again: keep what it drew.
    if (last.drawn?.length && last.actionsUsed === scenario.actions.length) {
      scenario = {...scenario, actions: [...scenario.actions, ...last.drawn]};
      last = {...last, actionsUsed: scenario.actions.length};
    }
  } catch (e) {
    failure = e;
  } finally {
    busy = false; $('#main').classList.remove('busy');
  }
  const reset = (last?.log || []).find(l => l.reset)?.reset;
  if (reset && reset !== resetNote) { resetNote = reset; const open = $('#session').open; sessionPanel(); $('#session').open = open; }
  render(); saveHash();
}
function push(action, opts = {}) {
  let actions = scenario.actions.slice(0, last && ['mismatch', 'ended-early'].includes(last.status) ? last.actionsUsed : undefined);
  if (opts.drop) actions = actions.filter(a => !opts.drop(a));
  scenario = {...scenario, actions: [...actions, action]};
  run();
}
function rewind(i) { scenario = {...scenario, actions: scenario.actions.slice(0, i)}; run(); }
function undo() {
  if (!scenario) return;
  // The value a side effect drew goes with the action that led to it.
  const i = scenario.actions.findLastIndex(a => !('sideEffect' in a));
  if (i < 0) restart(); else rewind(i);
}
function restart() {
  if (scenario) draft = draftOf(scenario);
  scenario = null; last = null; failure = null; pinned = false; MAP = null; painted = {}; seen = new Set(); mapRun = null;
  render(); saveHash(); scrollTo({top: 0});
}

/* ---------- the start ---------- */
function workflow(type) { return SESSION?.workflows.find(w => w.type === type); }
function draftOf(s) {
  return {type: s.workflow.type, id: s.workflow.id, taskQueue: s.workflow.taskQueue, startTime: s.startTime || SESSION.defaults.startTime,
    children: s.defaults?.children || 'ask', externals: s.defaults?.externals || 'stand-in', input: structuredClone(s.input || [])};
}
function newDraft(type) {
  const w = workflow(type) || SESSION.workflows[0];
  if (!w) return null;
  const file = SESSION.scenarios.find(s => s.workflowType === w.type && !s.error);
  return {type: w.type, id: `${w.type.replace(/Workflow$/, '').replace(/([a-z])([A-Z])/g, '$1-$2').toLowerCase() || 'workflow'}-1`,
    taskQueue: w.taskQueue || file?.taskQueue || SESSION.setup.taskQueues[0] || 'simulator', startTime: SESSION.defaults.startTime,
    children: SESSION.defaults.children, externals: SESSION.defaults.externals, input: (w.input || []).map(exampleOf)};
}
function inputCard() {
  if (!SESSION.workflows.length) return `<div class="card end-bad"><h3>No workflow found</h3><div class="ctx">The simulator found no class that implements a workflow interface in the classpath's directories. Name them with <code>--workflows</code>.</div></div>`;
  const w = workflow(draft.type);
  const files = SESSION.scenarios.filter(s => !s.error);
  const params = (w.input || []).map((p, i) => `<div class="sec"><div class="lbl">${esc(p.name || 'argument ' + (i + 1))}: ${esc(shortType(p.type))}</div>${newForm('in' + i, p, draft.input[i])}</div>`).join('');
  const sig = `${w.method}(${(w.input || []).map((p, i) => `${p.name ? p.name + ': ' : ''}${shortType(p.type)}`).join(', ')})`;
  return `<div class="card act" data-card="input"><h3>Start a workflow</h3>
    <div class="ctx">Its input is the one thing you give at the start; everything after this comes from the workflow's code.</div>
    ${files.length ? `<div class="sec"><div class="lbl">Play a saved scenario<small>its input and all its answers; rewind any step to change it from there</small></div><div class="saved">${files.map(s => `<button class="btn sm" type="button" data-saved="${esc(s.name)}" aria-pressed="${s.name === saved?.name}">${esc(s.name)} · ${s.actions}</button>`).join('')}</div>
</div>` : ''}
    <div class="sec"><div class="fields">
      <div><label for="d-type">Workflow type<small>${SESSION.workflows.length} found</small></label><select id="d-type">${SESSION.workflows.map(x => `<option${x.type === draft.type ? ' selected' : ''}>${esc(x.type)}</option>`).join('')}</select></div>
      <div><label for="d-id">Workflow id<small>String</small></label><input id="d-id" type="text" class="mono" value="${esc(draft.id)}"></div>
      <div><label for="d-tq">Task queue<small>${SESSION.level2?.workflows?.[w.type] ? `the application's worker polls ${esc(SESSION.level2.workflows[w.type].join(' or '))}` : w.taskQueue ? 'as seen before' : 'any: every task queue is served'}</small></label><input id="d-tq" type="text" class="mono" value="${esc(draft.taskQueue)}"></div>
      <div><label for="d-time">Start time<small>UTC; time stands still until you move it</small></label><input id="d-time" type="text" class="mono" value="${esc(draft.startTime)}"></div>
    </div>
    <details class="sec"><summary class="lbl" style="cursor:pointer">Children and external workflows</summary><div class="fields" style="margin-top:8px">
      <div><label for="d-children">Child workflows<small>defaults.children</small></label><select id="d-children"><option value="run"${draft.children === 'run' ? ' selected' : ''}>run their code</option><option value="ask"${draft.children === 'ask' ? ' selected' : ''}>ask each time</option></select></div>
      <div><label for="d-ext">Workflows it signals<small>defaults.externals</small></label><select id="d-ext"><option value="stand-in"${draft.externals !== 'missing' ? ' selected' : ''}>a stand-in takes the signal</option><option value="missing"${draft.externals === 'missing' ? ' selected' : ''}>missing: the signal fails</option></select></div>
    </div></details></div>
    ${params ? `<div class="sec"><div class="lbl">Input of <code>${esc(sig)}</code></div></div>${params}` : `<p class="note">${esc(w.method)}() takes no input.</p>`}
    <div class="acts"><button class="btn go big" type="button" data-start>Start the workflow</button></div></div>`;
}
function readDraft() {
  const w = workflow(draft.type);
  draft = {...draft, id: $('#d-id').value.trim(), taskQueue: $('#d-tq').value.trim(), startTime: $('#d-time').value.trim(),
    children: $('#d-children').value, externals: $('#d-ext').value, input: (w.input || []).map((_, i) => readForm('in' + i))};
}
function scenarioOf(d) {
  const s = {schemaVersion: 1, workflow: {type: d.type, taskQueue: d.taskQueue, id: d.id}, startTime: d.startTime, input: d.input, actions: []};
  const defaults = {};
  if (d.children === 'run') defaults.children = 'run';
  if (d.externals === 'missing') defaults.externals = 'missing';
  if (Object.keys(defaults).length) s.defaults = defaults;
  return s;
}

/* ---------- what happened: the actions, and what each led to ---------- */
const li = (cls, inner, run) => `<li class="${cls}${run && run.role && run.role !== 'main' ? ' in' : ''}"><span class="dot">${/\bdone\b/.test(cls) ? ICON.ok : /\bfail\b/.test(cls) ? ICON.bad : ''}</span>${inner}</li>`;
const rw = i => `<button class="rw" type="button" data-rw="${i}" title="Take this back, and everything after it">Rewind</button>`;
const runByKey = k => last?.runs.find(r => r.key === k);
const runById = id => last?.runs.filter(r => r.workflowId === id).at(-1);
function where(run) {
  if (!run) return '';
  const n = +String(run.key || '').split('.').pop();
  return run.role === 'main' ? `${esc(run.type)}${n > 1 ? ` · run ${n}` : ''}` : `${esc(run.type)} <code>${esc(run.workflowId)}</code>`;
}
function replyText(a) {
  if (a.failure) return `<span class="bad">failed</span> with ${esc(a.failure.type)}${a.failure.message ? ': ' + esc(a.failure.message) : ''}${a.failure.nonRetryable ? ' (non-retryable)' : ''}`;
  if (a.timeout) return '<span class="bad">timed out</span>';
  if (a.cancelled) return 'reported that it was cancelled';
  return a.result == null ? 'returned nothing' : `returned <code>${esc(short(a.result, 80))}</code>`;
}
function actionLine(a, i, logs) {
  const inRun = a.in ? runById(a.in) || {role: 'child', workflowId: a.in} : null;
  const extra = [a.in ? `in <code>${esc(a.in)}</code>` : '', a.occurrence ? `call ${a.occurrence}` : '', a.attempt ? `attempt ${a.attempt}` : ''].filter(Boolean).join(' · ');
  let k = 'act', title = '', sum = '', bad = false;
  const logText = logs.map(l => l.update ? (l.accepted ? `accepted${'result' in l ? `, returned <code>${esc(short(l.result, 60))}</code>` : ''}${l.failure ? `, then <span class="bad">failed</span>: ${esc(l.failure)}` : ''}` : `<span class="bad">rejected</span>${l.rejection ? ': ' + esc(l.rejection) : ''}`)
    : l.query ? `answered <code>${esc(short(l.result, 80))}</code>` : l.advance ? esc(deadlineWords(l.advance)) : '').filter(Boolean).join(' · ');
  if ('answer' in a) {
    k = a.answer.includes('.') ? 'nexus' : 'act'; title = a.answer; sum = replyText(a) + (a.repeat ? ', and for every later attempt' : ''); bad = !!(a.failure || a.timeout);
  } else if ('signal' in a) { k = 'signal'; title = a.signal; sum = a.args?.length ? `with <code>${esc(short(a.args, 80))}</code>` : 'no arguments'; }
  else if ('update' in a) { k = 'update'; title = a.update; sum = (a.args?.length ? `<code>${esc(short(a.args, 60))}</code> · ` : '') + logText; bad = logs.some(l => l.accepted === false || l.failure); }
  else if ('query' in a) { k = 'query'; title = a.query; sum = logText; }
  else if ('cancel' in a) { k = 'cancel'; title = 'Cancel the workflow'; sum = 'the workflow is asked to cancel'; }
  else if ('advance' in a) { k = 'timer'; title = a.advance === 'next' ? 'Let time pass to the next deadline' : `Let ${esc(durWords(isoSeconds(a.advance)))} pass`; sum = logText; }
  else if ('suggestContinueAsNew' in a) { k = 'timer'; title = a.suggestContinueAsNew ? 'The service suggests continue-as-new' : 'The service stops suggesting continue-as-new'; sum = 'from now on, every workflow task says so'; }
  else if ('child' in a) { k = 'child'; title = a.child; sum = `${a.id ? `<code>${esc(a.id)}</code> · ` : a.occurrence ? `child ${a.occurrence} · ` : ''}${a.run ? 'runs its own code' : 'answered as a whole: ' + replyText(a)}`; bad = !!a.failure; }
  else if ('version' in a) { k = 'decision'; title = `Version of ${a.version}`; sum = `records version ${esc(a.value)}`; }
  else if ('sideEffect' in a) { k = 'decision'; title = `Side effect ${a.sideEffect}`; sum = `records <code>${esc(short(a.value, 60))}</code> on every step from here; rewind it to draw again`; }
  else if ('respond' in a) {
    const r = respondOf(a), status = a.status ?? 200;
    k = 'call'; title = r.type;
    const at = [r.in && r.in !== scenario.workflow.id ? `in <code>${esc(r.in)}</code>` : '', r.occurrence > 1 ? `occurrence ${r.occurrence}` : '', r.attempt ? `attempt ${r.attempt}` : '', r.call ? `request ${r.call}` : ''].filter(Boolean).join(' · ');
    const what = a.fault ? `<span class="bad">${a.fault === 'reset' ? 'connection reset' : 'no answer: the request times out'}</span>`
      : `answered <span class="code ${status >= 500 ? 'c5' : status >= 400 ? 'c4' : ''}">${esc(status)}</span>${a.body !== undefined && a.body !== null ? ` <code>${esc(short(a.body, 80))}</code>` : ''}`;
    sum = at ? `${at} · ${what}` : what; bad = !!a.fault || status >= 400;
    return li(bad ? 'fail' : 'done', `<div class="line">${kind(k)}<span class="ttl">${esc(title)}</span>${rw(i)}<span class="sum">${sum}</span></div>`, r.in && r.in !== scenario.workflow.id ? runById(r.in) || {role: 'child', workflowId: r.in} : inRun);
  }
  else { title = 'Action'; sum = `<code>${esc(short(a, 100))}</code>`; }
  if (extra && !('child' in a)) sum = `${extra} · ${sum}`;
  return li(bad ? 'fail' : 'done', `<div class="line">${kind(k)}<span class="ttl">${esc(title)}</span>${rw(i)}<span class="sum">${sum}</span></div>`, inRun);
}
/* A response, in either form: {"respond": "Charge", "call": 1, ...} or {"respond": "order-1/Charge#1@1/1", ...}. */
function respondOf(a) {
  const m = /^(.+)\/([^/#@]+)#(\d+)@(\d+)\/(\d+)$/.exec(a.respond);
  return m ? {type: m[2], in: m[1], occurrence: +m[3], attempt: +m[4], call: +m[5]} : {type: a.respond, in: a.in, occurrence: a.occurrence, attempt: a.attempt, call: a.call};
}
const isoSeconds = d => { const m = /^P(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:([\d.]+)S)?)?$/.exec(d || ''); return m ? (+m[1] || 0) * 86400 + (+m[2] || 0) * 3600 + (+m[3] || 0) * 60 + (+m[4] || 0) : NaN; };
const autoLine = (s, run) => li('auto', `<div class="line"><span class="ttl">${s.cap}</span>${s.sub ? `<span class="sum">${esc(s.sub)}</span>` : ''}</div>`, run);
const noteLine = (text, run) => li('auto', `<div class="line"><span>${esc(text)}</span></div>`, run);

/* Each run's history walked over its diagram; each step lands after the action it followed. */
async function walks() {
  const out = [];
  for (const run of last.runs) {
    if (run.role === 'stand-in' || !run.history) continue;
    const d = await diagramOf(run.type);
    const events = normalise(run.history);
    const R = walk(events, d ? graphOf(d.layout) : NO_GRAPH, run.type);
    const marks = (last.progress || []).map(m => m[run.key] ?? 0);
    R.steps.forEach((s, i) => {
      if (run.role === 'main' && run.key.endsWith('.1') && i === 0) return;
      const id = s.evIds[0];
      let slot = -1;
      marks.forEach((b, j) => { if (id > b) slot = j; });
      out.push({slot, run, step: s});
    });
  }
  return out;
}

/* ---------- the open questions ---------- */
const handlerOpts = (w, run) => w ? [
  ...w.signals.map(h => ({kind: 'signal', h})), ...w.updates.map(h => ({kind: 'update', h})), ...w.queries.map(h => ({kind: 'query', h}))] : [];
function handlerHtml(kindName, h, qi) {
  const id = `${kindName}:${h.name}:${qi}`;
  const args = h.args.map((p, i) => `<div>${p.name ? `<div class="typ">${esc(p.name)}: ${esc(shortType(p.type))}</div>` : `<div class="typ">${esc(shortType(p.type))}</div>`}${newForm(`${id}:${i}`, p)}</div>`).join('');
  const verb = kindName === 'signal' ? 'Send' : kindName === 'update' ? 'Send the update' : 'Ask';
  return `<div class="opt" data-h="${esc(kindName)}" data-name="${esc(h.name)}" data-fid="${esc(id)}" data-n="${h.args.length}"><b>${esc(kindName === 'signal' ? 'Signal' : kindName === 'update' ? 'Update' : 'Query')} ${esc(h.name)}</b>${h.validator ? '<span class="note" style="margin:0">a validator checks it first</span>' : ''}${args}<button class="btn${kindName === 'signal' ? ' go' : ''}" type="button" data-send>${verb}</button></div>`;
}
function outsideHtml(run, qi) {
  const w = workflow(run.type), opts = handlerOpts(w);
  return `${opts.map(o => handlerHtml(o.kind, o.h, qi)).join('')}
    <div class="opt" data-other><b>By name</b><div class="row2"><select data-ok aria-label="Kind"><option>signal</option><option>update</option><option>query</option></select><input type="text" class="mono" data-oname placeholder="name" aria-label="Name"></div><input type="text" class="mono" data-oargs placeholder='arguments as JSON, e.g. ["x"]' aria-label="Arguments"><button class="btn" type="button" data-send-other>Send</button></div>
    <div class="opt"><b>Cancel the workflow</b><span class="note" style="margin:0">Asks ${esc(run.type)} to cancel, as a client would.</span><button class="btn warn" type="button" data-cancel>Cancel it</button></div>`;
}
function retryText(r) {
  if (!r) return '';
  if (r.retries === false) return `<b>No retries</b>: ${esc(r.reason || 'it gets one attempt')}, so a failure or a timeout here is final.`;
  const max = r.maximumAttempts ? `at most ${r.maximumAttempts} attempt${r.maximumAttempts === 1 ? '' : 's'}` : 'attempts without end';
  return `Retry policy: ${max}${r.initialInterval ? `, first after ${durWords(isoSeconds(r.initialInterval))}` : ''}${r.backoffCoefficient ? `, ×${r.backoffCoefficient}` : ''}${r.maximumInterval ? `, at most ${durWords(isoSeconds(r.maximumInterval))} apart` : ''}${r.doNotRetry?.length ? `; never for ${r.doNotRetry.map(esc).join(', ')}` : ''}.`;
}
function valueOpt(qi, sk, verb) {
  if (!sk || sk.kind === 'none') return `<div class="opt"><b>Return nothing</b><span class="note" style="margin:0">${sk ? 'It returns no value.' : 'Its result type is not known; it gets null.'}</span><button class="btn go" type="button" data-value>${verb}</button></div>`;
  return `<div class="opt"><b>A value: ${esc(shortType(sk.type))}</b>${newForm('v' + qi, sk)}<button class="btn go" type="button" data-value>${verb}</button></div>`;
}
const failOpt = (type, verb) => `<div class="opt"><b>A failure</b><input type="text" class="mono" data-ftype value="${esc(type)}" aria-label="Failure type"><input type="text" data-fmsg value="Simulated failure" aria-label="Message"><label class="check"><input type="checkbox" data-fnr>non-retryable</label><button class="btn warn" type="button" data-fail>${verb}</button></div>`;
function childWhole(run, qi) {
  const w = workflow(run.type);
  return `<details class="outside"><summary>Answer the child ${esc(run.type)} <code>${esc(run.workflowId)}</code> as a whole instead</summary><div class="opts3" data-child-whole="${esc(run.workflowId)}" data-type="${esc(run.type)}">
    ${valueOpt('cw' + qi, w?.returns, 'Return it from the child')}${failOpt('ChildFailed', 'Fail the child')}</div></details>`;
}
function activityCard(q, qi) {
  const t = q.startToClose ? isoSeconds(q.startToClose) : NaN;
  const ctx = [`${q.kind === 'localActivity' ? 'Local activity' : 'Activity'} in ${where(q.run)}`, q.attempt > 1 ? `<b>attempt ${q.attempt}</b>` : '', q.taskQueue ? `task queue <code>${esc(q.taskQueue)}</code>` : '',
    q.startToClose ? `start-to-close ${esc(durWords(t))}` : '', q.occurrence > 1 ? `call ${q.occurrence} of it in this run` : ''].filter(Boolean).join(' · ');
  const sig = `${q.type}(${q.args.map(a => short(a, 46)).join(', ')})`;
  return `<div class="card act" data-q="${qi}"><h3>${esc(q.type)}</h3><div class="ctx">${ctx}</div>
    ${q.retry ? `<p class="note">${retryText(q.retry)}</p>` : ''}
    ${q.reached?.length ? `<div class="err">${esc(q.message || `${q.type} tried to reach ${q.reached.join(', ')}; answer this activity as a whole`)}${q.failure ? `<details class="arg"><summary>How its code ended</summary><pre>${esc(q.failure)}</pre></details>` : ''}</div>` : ''}
    ${lastFailureNote(q.attempt, q.lastFailure)}
    <div class="sec"><div class="lbl">The workflow called it with</div><details class="arg"><summary>${esc(sig)}</summary><pre>${esc(J(q.args))}</pre></details></div>
    <div class="sec"><div class="lbl">Answer it as a whole: its code is not run</div><div class="opts3">
      ${valueOpt(qi, q.returns, 'Complete it')}${failOpt('ApplicationFailure', 'Fail it')}
      ${q.kind === 'localActivity' || q.startToClose ? `<div class="opt"><b>No answer in time</b><span class="note" style="margin:0">${q.startToClose ? `The attempt runs out of its ${esc(durWords(t))} start-to-close timeout.` : 'The attempt times out.'}</span><button class="btn warn" type="button" data-timeout>Let it time out</button></div>` : ''}
      ${q.cancelRequested ? `<div class="opt"><b>Cancelled</b><span class="note" style="margin:0">The workflow asked it to cancel; it reports that it did.</span><button class="btn" type="button" data-cancelled>Report it cancelled</button></div>` : ''}
    </div>${q.retry?.retries === false ? '' : `<label class="check" style="margin-top:10px"><input type="checkbox" data-repeat> The same answer for every later attempt (up to 100)</label>`}</div>
    ${q.run.role === 'child' ? childWhole(q.run, qi) : ''}</div>`;
}
function childCard(q, qi) {
  return `<div class="card" data-q="${qi}" style="border-left-color:var(--child)"><h3>Child ${esc(q.type)}</h3><div class="ctx">Started by ${where(runByKey(q.run.parentKey)) || 'its parent'} as <code>${esc(q.workflowId)}</code>${q.occurrence ? ` · child ${q.occurrence} of its type` : ''}</div>
    <div class="sec"><div class="lbl">Its input</div><pre>${esc(J(q.args))}</pre></div>
    <div class="sec"><div class="opts3"><div class="opt"><b>Run its code</b><span class="note" style="margin:0">Its own questions follow, in its own tab on the map.</span><button class="btn go" type="button" data-child-run>Run it</button></div>
    ${valueOpt(qi, q.returns, 'Return it')}${failOpt('ChildFailed', 'Fail it')}</div></div></div>`;
}
function nexusCard(q, qi) {
  return `<div class="card nexus" data-q="${qi}"><h3>${esc(q.service)}.${esc(q.operation)}</h3><div class="ctx">Nexus operation through endpoint <code>${esc(q.endpoint)}</code> · in ${where(q.run)} · answered as a whole: its handler is not run</div>
    <div class="sec"><div class="lbl">The workflow sent</div><pre>${esc(J(q.input))}</pre></div>
    <div class="sec"><div class="opts3">${valueOpt(qi, q.returns, 'Complete it')}${failOpt('HandlerError', 'Fail it')}</div></div></div>`;
}
const deadlineWords = what => what.replace(/\btimer [0-9a-f-]{36} \((P[^)]*)\)/g, (_, d) => `a timer of ${durWords(isoSeconds(d))}`);
function waitingCard(q, qi) {
  const now = Date.parse(last.now), dl = q.deadlines || [];
  const next = dl[0];
  const dls = dl.map(d => `<li>${esc(deadlineWords(d.what))} · ${esc(human(Date.parse(d.at) - now))} from now (${esc(d.at.slice(11, 19))} UTC${d.at.slice(0, 10) !== last.now.slice(0, 10) ? ', ' + esc(d.at.slice(0, 10)) : ''})</li>`).join('');
  // Stand-ins for the workflows it signals wait too, for nothing the user can give.
  const standIns = last.runs.filter(r => r.role === 'stand-in').map(r => ` ${r.workflowId}:`);
  const aws = (q.awaits || []).filter(a => !standIns.some(s => a.includes(s))).map(a => `<li><code>${esc(a)}</code></li>`).join('');
  const can = (scenario.actions || []).filter(a => 'suggestContinueAsNew' in a).at(-1)?.suggestContinueAsNew;
  return `<div class="card" data-q="${qi}"><h3>${where(q.run)} is waiting</h3>
    <div class="ctx">Nothing happens until time passes or something arrives from outside. Time moves only when you say so.</div>
    ${aws || dls ? `<div class="sec">${aws ? `<div class="lbl">It waits in</div><ul class="hl">${aws}</ul>` : ''}${dls ? `<div class="lbl" style="margin-top:8px">Deadlines</div><ul class="hl">${dls}</ul>` : ''}</div>` : ''}
    <div class="sec"><div class="opts3">
      <div class="opt"><b>Let time pass</b>${next ? `<button class="btn go" type="button" data-next>To the next deadline: ${esc(human(Date.parse(next.at) - now))}</button>` : '<span class="note" style="margin:0">No deadline: only something from outside wakes it.</span>'}
        <div class="row2"><input type="number" min="1" value="5" data-adv aria-label="How long"><select data-advu aria-label="Unit"><option value="M">minutes</option><option value="H">hours</option><option value="D">days</option></select><button class="btn" type="button" data-advance>Let it pass</button></div></div>
      ${outsideHtml(q.run, qi)}
      <div class="opt"><b>Continue-as-new</b><span class="note" style="margin:0">${can ? 'The service suggests it on every workflow task.' : 'The service can suggest it, as it does when a history grows long.'}</span><button class="btn" type="button" data-can="${can ? 'off' : 'on'}">${can ? 'Stop suggesting it' : 'Suggest it from now on'}</button></div>
    </div></div></div>`;
}
const lastFailureNote = (attempt, f) => f ? `<p class="retry">Attempt ${attempt - 1} ran its real code and failed: ${esc(f)}</p>` : '';
/* Which request of the analysis (--ir) a call is: the one it matched, how sure, and what the code reads. */
function irLine(q) {
  const ir = q.ir, a = q.activity;
  if (!ir) return `<div class="host">No analysis given (<code>--ir</code>): the body is any JSON.</div>`;
  if (ir.match === 'none') return `<div class="host">Not a request the analysis found: ${esc(ir.why || `none of ${a.type}'s requests fits`)}.</div>`;
  const what = ir.target ? `<code>${esc([ir.method, ir.target].filter(Boolean).join(' '))}</code>` : ir.operation ? `<code>${esc([ir.service, ir.operation].filter(Boolean).join('.'))}</code>` : '';
  const expects = [ir.status ? `expects ${esc(ir.status)}` : '', ir.receives ? `reads the body as <code>${esc(shortType(ir.receives))}</code>` : ''].filter(Boolean).join(' and ');
  return `<div class="irm ${ir.match === 'exact' ? 'exact' : 'weak'}"><b>${ir.match === 'exact' ? 'Matches' : 'May be'}</b> request ${(ir.index ?? 0) + 1} of ${esc(a.type)} in the analysis${what ? `: ${what}` : ''}${expects ? `; the code ${expects}` : ''}.
    ${ir.why ? `<span class="why">${esc(ir.why)}${ir.ambiguous ? '; another request fits as well' : ''}</span>` : ''}</div>`;
}
/* A request an activity's real code sent, caught on its way out: answered with a response or a fault,
   or the activity as a whole. */
function callCard(q, qi) {
  const r = q.request || {}, ir = q.ir || {}, a = q.activity || {};
  const model = ir.model, codes = [...new Set([...(ir.status ? [ir.status] : []), 200, 201, 202, 204, 400, 404, 409, 500, 503])];
  const hdrs = Object.entries(r.headers || {}).map(([k, v]) => `${esc(k)}: ${esc([].concat(v).join(', '))}`).join('\n');
  const via = r.route === 'proxy' ? 'sent through the simulator as its proxy' : r.key ? `its address comes from <code>${esc(r.key)}</code>, pointed at the simulator` : '';
  const ctx = [`${a.local ? 'Local activity' : 'Activity'} in ${where(q.run)}`, a.attempt > 1 ? `<b>attempt ${a.attempt}</b>` : '', a.occurrence > 1 ? `occurrence ${a.occurrence} in this run` : '',
    `request ${q.call} of this attempt`, 'its real code is running'].filter(Boolean).join(' · ');
  return `<div class="card act" data-q="${qi}"><h3>${esc(a.type)}</h3><div class="ctx">${ctx}</div>
    ${lastFailureNote(a.attempt, a.lastFailure)}
    <div class="sec"><div class="lbl">Its code sends</div><div class="req"><span class="m ${esc(r.method)}">${esc(r.method)}</span><span class="u">${esc(r.url)}</span></div>
      ${via ? `<div class="host">${via}</div>` : ''}${irLine(q)}
      ${hdrs ? `<details class="arg"><summary>Headers</summary><pre>${hdrs}</pre></details>` : ''}${r.body !== undefined && r.body !== null ? `<pre>${esc(typeof r.body === 'string' ? r.body : J(r.body))}</pre>` : ''}</div>
    <div class="sec"><div class="lbl">Answer with status</div><div class="chips" role="group" aria-label="Response status">${codes.map((c, i) => `<button class="chip ${c >= 500 ? 'e5' : c >= 400 ? 'e4' : ''}" type="button" aria-pressed="${i === 0}" data-code="${c}">${c}</button>`).join('')}<button class="chip e5" type="button" aria-pressed="false" data-code="timeout">no answer</button><button class="chip e5" type="button" aria-pressed="false" data-code="reset">reset</button><input type="number" class="ocode mono" data-ocode min="100" max="599" step="1" placeholder="other" aria-label="Another status"></div></div>
    <div class="sec" data-bodysec><div class="lbl">${model ? 'and body: ' + esc(shortType(ir.receives || model.type)) : ir.receives ? `and a JSON body (${esc(shortType(ir.receives))})` : 'and a JSON body'}</div><div data-bodyf>${newForm('call' + qi, model || {kind: 'any', type: 'JSON'}, model ? undefined : null)}</div>
      <details class="arg"><summary>Response headers</summary><textarea class="json" data-rhdr spellcheck="false" aria-label="Response headers" placeholder="Content-Type: application/json"></textarea></details></div>
    <div class="acts"><button class="btn go big" type="button" data-respond>Respond</button></div>
    <details class="outside"><summary>Answer ${esc(a.type)} as a whole instead: its code stops here</summary><div class="opts3" data-whole>${valueOpt('w' + qi, a.returns, 'Complete it')}${failOpt('ApplicationFailure', 'Fail it')}</div></details></div>`;
}
function questionCard(q, qi) {
  switch (q.kind) {
    case 'activity': case 'localActivity': return activityCard(q, qi);
    case 'child': return childCard(q, qi);
    case 'nexus': return nexusCard(q, qi);
    case 'waiting': return waitingCard(q, qi);
    case 'call': return callCard(q, qi);
  }
  return `<div class="card" data-q="${qi}"><h3>${esc(q.kind)}</h3><pre>${esc(J(q))}</pre></div>`;
}

/* ---------- where it ended ---------- */
const endActs = (undoLabel = 'Undo the last action') => `<div class="acts"><button class="btn go" type="button" data-replay>Replay this run</button><button class="btn" type="button" data-hist>History JSON</button><button class="btn" type="button" data-download>Download scenario</button>${scenario.actions.length ? `<button class="btn" type="button" data-undo>${esc(undoLabel)}</button>` : ''}<button class="btn" type="button" data-restart>Start again</button></div>`;
function endCard() {
  const e = last.end || {}, main = last.runs.filter(r => r.role === 'main').at(-1), type = main?.type || scenario.workflow.type;
  switch (e.event) {
    case 'WORKFLOW_EXECUTION_COMPLETED': return `<div class="card end-ok"><h3>${esc(type)} completed</h3><div class="ctx">Its result, as the workflow's code computed it</div><pre>${esc(J(e.result ?? null))}</pre>${endActs()}</div>`;
    case 'WORKFLOW_EXECUTION_FAILED': return `<div class="card end-bad"><h3>${esc(type)} failed</h3><div class="ctx">${(e.causes || [{type: e.type, message: e.message}]).map(c => `${esc(c.type)}: ${esc(c.message)}`).join('<br>caused by ')}</div>${endActs()}</div>`;
    case 'WORKFLOW_EXECUTION_CANCELED': return `<div class="card end-bad"><h3>${esc(type)} was cancelled</h3><div class="ctx">It ended as cancelled: whatever it did not undo before it stopped stays done.</div>${endActs()}</div>`;
  }
  return `<div class="card end-bad"><h3>${esc(type)} ended</h3><div class="ctx">${esc((e.event || '').replace(/^WORKFLOW_EXECUTION_/, '').toLowerCase().replace(/_/g, ' '))}${e.message ? ': ' + esc(e.message) : ''}</div>${endActs()}</div>`;
}
function describeAction(a) { return a ? short(a, 120) : ''; }
function mismatchCard() {
  const i = last.actionsUsed, a = scenario.actions[i], rest = scenario.actions.length - i - 1;
  return `<div class="card end-bad"><h3>Action ${i + 1} does not fit</h3>
    <div class="ctx">The workflow did not ask for <code>${esc(describeAction(a))}</code> at this point: ${esc(last.mismatch)}.</div>
    <p class="note">An earlier answer or the code changed, so the workflow took another way. Drop the action and those after it, or drop only this one; or answer what it asks now, below, in its place.</p>
    <div class="acts"><button class="btn go" type="button" data-rw="${i}">Drop it${rest ? ` and the ${rest} after it` : ''}</button>${rest ? `<button class="btn" type="button" data-drop="${i}">Drop only this one</button>` : ''}<button class="btn" type="button" data-download>Download scenario</button></div></div>`;
}
function endedEarlyCard() {
  const i = last.actionsUsed, rest = scenario.actions.length - i;
  return `<div class="card end-bad"><h3>The workflow ended before action ${i + 1}</h3>
    <div class="ctx">${rest} action${rest === 1 ? ' was' : 's were'} not applied: ${scenario.actions.slice(i).map(a => `<code>${esc(describeAction(a))}</code>`).join(', ')}.</div>
    <p class="note">An earlier answer or the code changed, and the workflow ended sooner. Drop what is left to go on from the end.</p>
    <div class="acts"><button class="btn go" type="button" data-rw="${i}">Drop ${rest === 1 ? 'it' : 'them'}</button></div></div>`;
}
function stuckCard() {
  return `<div class="card end-bad"><h3>The workflow cannot go on</h3><div class="ctx">${esc(last.stuck)}</div>
    <p class="note">Nothing you answer gets it further: a workflow task fails, or the simulator could not run its code. Undo the last action, or fix the code and start the simulator again; the scenario stays in this page's address.</p>${endActs()}</div>`;
}
function errorCard() {
  return `<div class="card end-bad"><h3>The simulator could not run the scenario</h3><div class="ctx">${esc(failure.message)}</div>${failure.status === 401 ? '' : endActs()}</div>`;
}

/* ---------- the page ---------- */
async function render() {
  topBar();
  const steps = $('#steps');
  if (failure?.status === 401 || !SESSION) { steps.innerHTML = ''; return; }
  if (!scenario) { if (!draft) draft = newDraft(); steps.innerHTML = draft ? li('now', inputCard()) : li('now', inputCard()); paintMap(); return; }
  if (!last) { steps.innerHTML = failure ? li('fail', errorCard()) : ''; return; }
  const W = await walks();
  const logs = (last.log || []);
  const main = last.runs.find(r => r.role === 'main');
  const used = last.actionsUsed;
  let h = '';
  h += li('done', `<div class="line">${kind('start')}<span class="ttl">${esc(scenario.workflow.type)} started</span><button class="rw" type="button" data-rw="start" title="Back to its input">Rewind</button><span class="sum"><code>${esc(scenario.workflow.id)}</code> on task queue <code>${esc(scenario.workflow.taskQueue)}</code> · input <code>${esc(short(scenario.input, 110))}</code></span></div>`, main);
  const slotLines = slot => {
    let s = '';
    for (const l of logs.filter(l => (l.action ?? 0) - 1 === slot)) { const t = l.external || l.repeat || l.clock || (l.denied && 'Refused: ' + l.denied); if (t) s += noteLine(t, main); }
    for (const w of W.filter(w => w.slot === slot)) s += autoLine(w.step, w.run);
    return s;
  };
  h += slotLines(-1);
  for (let i = 0; i < Math.min(used, scenario.actions.length); i++) {
    h += actionLine(scenario.actions[i], i, logs.filter(l => l.action === i + 1 && (l.update || l.query || l.advance)));
    h += slotLines(i);
  }
  if (failure) h += li('fail', errorCard());
  else if (last.status === 'mismatch') h += li('fail', mismatchCard());
  else if (last.status === 'ended-early') h += li('fail', endedEarlyCard());
  else if (last.status === 'stuck') h += li('fail', stuckCard());
  if (!failure && (last.status === 'waiting' || last.status === 'mismatch')) {
    last.questions.forEach((q, qi) => { h += li('now', questionCard(q, qi), q.run); });
    const others = last.questions.filter(q => q.kind !== 'waiting');
    if (others.length && !last.questions.some(q => q.kind === 'waiting') && main && !main.last.startsWith('WORKFLOW_EXECUTION_')) {
      h += li('', `<details class="outside"><summary>Or send something from outside now: a signal, an update, a query, a cancellation</summary><div class="opts3" data-outside>${outsideHtml(runByKey(others[0].run.key)?.role === 'main' ? others[0].run : main, 'o')}</div></details>`);
    }
  }
  if (!failure && (last.status === 'ended' || last.status === 'ended-early')) h += li(last.end?.event === 'WORKFLOW_EXECUTION_COMPLETED' ? 'done' : 'fail', endCard(), main);
  steps.innerHTML = h;
  const now = $('#steps li.now, #steps .card.end-ok, #steps .card.end-bad');
  if (now) { const b = now.getBoundingClientRect(); if (b.top < 70 || b.top > innerHeight * 0.6) scrollTo({top: scrollY + b.top - 90, behavior: reduced ? 'auto' : 'smooth'}); }
  paintMap();
}
function topBar() {
  const p = $('#status');
  let c = '', t = 'Not started';
  if (busy) [c, t] = ['busy', 'Running…'];
  else if (failure) [c, t] = ['bad', failure.status === 401 ? 'No session' : 'Error'];
  else if (last) {
    const ev = last.end?.event;
    [c, t] = last.status === 'waiting' ? ['run', 'Waiting for you'] : last.status === 'mismatch' ? ['bad', 'Does not fit'] : last.status === 'stuck' ? ['bad', 'Stuck']
      : ev === 'WORKFLOW_EXECUTION_COMPLETED' ? ['ok', 'Completed'] : ev === 'WORKFLOW_EXECUTION_CANCELED' ? ['bad', 'Cancelled'] : ['bad', 'Failed'];
  }
  p.className = 'pill ' + c; p.querySelector('span').textContent = t;
  if (last && scenario) {
    const d = new Date(last.now), t0 = Date.parse(last.startTime || scenario.startTime || last.now);
    $('#clock').innerHTML = `<b>${d.toLocaleDateString('en-GB', {day: 'numeric', month: 'short', timeZone: 'UTC'})} ${d.toISOString().slice(11, 19)}</b> UTC · T+${esc(human(d - t0) || '0 s')}`;
  } else $('#clock').textContent = '';
  $('#undo').disabled = !scenario || busy; $('#restart').disabled = !scenario || busy;
  $('#replay').disabled = !last?.id; $('#download').disabled = !scenario;
}
function banner(text) { const b = $('#banner'); b.hidden = !text; b.textContent = text || ''; }

/* ---------- answering ---------- */
function target(q) {
  const run = q.run, o = {};
  if (run.role !== 'main') o.in = run.workflowId;
  return o;
}
function answerBase(q) {
  const o = {answer: q.kind === 'nexus' ? `${q.service}.${q.operation}` : q.type, ...target(q)};
  const twins = last.questions.filter(x => x.kind === q.kind && (x.type === q.type) && x.run.key === q.run.key);
  if (twins.length > 1 && q.occurrence) o.occurrence = q.occurrence;
  return o;
}
function failureOf(el) {
  const f = {type: el.querySelector('[data-ftype]').value.trim() || 'ApplicationFailure', message: el.querySelector('[data-fmsg]').value};
  if (el.querySelector('[data-fnr]').checked) f.nonRetryable = true;
  return f;
}
function argsOf(opt) {
  const fid = opt.dataset.fid, n = +opt.dataset.n;
  return Array.from({length: n}, (_, i) => readForm(`${fid}:${i}`));
}
/* Response headers, one "Name: value" a line; a name given twice keeps both values. */
function headersOf(text) {
  const out = {};
  for (const line of text.split('\n')) {
    const i = line.indexOf(':'); if (i < 1) { if (line.trim()) throw new Error(`Not a header: ${line.trim()}`); continue; }
    const k = line.slice(0, i).trim(), v = line.slice(i + 1).trim();
    out[k] = k in out ? [].concat(out[k], v) : v;
  }
  return out;
}
function withArgs(o, args) { if (args.length) o.args = args; return o; }

$('#steps').addEventListener('click', e => {
  const b = e.target.closest('button'); if (!b || busy) return;
  try { click(b); } catch (err) { banner(err.message); setTimeout(() => banner(''), 6000); }
});
function click(b) {
  if (b.dataset.rw !== undefined) { if (b.dataset.rw === 'start') restart(); else rewind(+b.dataset.rw); return; }
  if (b.dataset.drop !== undefined) { const i = +b.dataset.drop; scenario = {...scenario, actions: scenario.actions.filter((_, j) => j !== i)}; run(); return; }
  if (b.hasAttribute('data-replay')) { openReplay(); return; }
  if (b.hasAttribute('data-hist')) { showHist(); return; }
  if (b.hasAttribute('data-download')) { download(); return; }
  if (b.hasAttribute('data-undo')) { undo(); return; }
  if (b.hasAttribute('data-restart')) { restart(); return; }
  if (b.dataset.jsonToggle) { const id = b.dataset.jsonToggle, F = FORMS[id]; F.value = readForm(id); F.json = !F.json; rerenderForm(id); return; }
  if (b.dataset.addRow || b.dataset.delRow) {
    const id = b.closest('[data-form]').dataset.form, F = FORMS[id], path = JSON.parse(b.dataset.addRow || b.dataset.delRow);
    F.value = readForm(id);
    const arr = path.length ? atPath(F.value, path) : F.value, sk = path.reduce((s, k) => typeof k === 'number' ? s.items : s.properties.find(p => p.name === k), F.sk);
    if (b.dataset.addRow) arr.push(exampleOf(sk.items)); else arr.splice(+b.dataset.i, 1);
    rerenderForm(id); return;
  }
  if (b.dataset.saved) { loadSaved(b.dataset.saved); return; }
  if (b.hasAttribute('data-start')) {
    readDraft();
    if (!draft.id || !draft.taskQueue) throw new Error('A workflow id and a task queue are needed.');
    scenario = scenarioOf(draft); pinned = false; run(); return;
  }
  const card = b.closest('[data-q]');
  if (!card && !b.closest('[data-outside]')) return;
  const qi = card ? +card.dataset.q : -1, q = card ? last.questions[qi] : null;
  const opt = b.closest('.opt');
  // something from outside: handlers, cancel, time, continue-as-new
  if (b.hasAttribute('data-send')) {
    const kindName = opt.dataset.h, o = withArgs({[kindName]: opt.dataset.name}, argsOf(opt));
    push(o); return;
  }
  if (b.hasAttribute('data-send-other')) {
    const name = opt.querySelector('[data-oname]').value.trim(); if (!name) throw new Error('Give the name of the signal, update or query.');
    const raw = opt.querySelector('[data-oargs]').value.trim(); let args = [];
    if (raw) { try { args = JSON.parse(raw); } catch { throw new Error('The arguments are not JSON.'); } if (!Array.isArray(args)) args = [args]; }
    push(withArgs({[opt.querySelector('[data-ok]').value]: name}, args)); return;
  }
  if (b.hasAttribute('data-cancel')) { push({cancel: true}); return; }
  if (b.hasAttribute('data-next')) { push({advance: 'next'}); return; }
  if (b.hasAttribute('data-advance')) {
    const n = Math.max(1, Math.floor(+opt.querySelector('[data-adv]').value || 0)), u = opt.querySelector('[data-advu]').value;
    push({advance: u === 'D' ? `P${n}D` : `PT${n}${u}`}); return;
  }
  if (b.dataset.can) { push({suggestContinueAsNew: b.dataset.can === 'on'}); return; }
  // a child answered as a whole, from one of its own questions: its earlier answers go
  const whole = b.closest('[data-child-whole]');
  if (whole) {
    const id = whole.dataset.childWhole, o = {child: whole.dataset.type, id};
    if (b.hasAttribute('data-value')) o.result = readForm('vcw' + qi); else o.failure = failureOf(opt);
    push(o, {drop: a => a.in === id || ('child' in a && a.id === id)}); return;
  }
  if (!q) return;
  if (q.kind === 'child') {
    const o = {child: q.type, id: q.workflowId};
    if (b.hasAttribute('data-child-run')) o.run = true;
    else if (b.hasAttribute('data-value')) o.result = readForm('v' + qi);
    else if (b.hasAttribute('data-fail')) o.failure = failureOf(opt);
    else return;
    push(o); return;
  }
  if (q.kind === 'call') {
    const a = q.activity;
    if (b.dataset.code !== undefined) {
      card.querySelectorAll('.chip').forEach(c => c.setAttribute('aria-pressed', c === b));
      card.querySelector('[data-ocode]').value = '';
      card.querySelector('[data-bodysec]').hidden = ['timeout', 'reset'].includes(b.dataset.code); return;
    }
    if (b.hasAttribute('data-respond')) {
      const other = card.querySelector('[data-ocode]').value.trim();
      if (other && !(+other >= 100 && +other <= 599)) throw new Error('A status is a number from 100 to 599.');
      const code = other || card.querySelector('.chip[aria-pressed=true]')?.dataset.code || '200';
      const o = {respond: a.type, call: q.call, ...target(q), occurrence: a.occurrence, attempt: a.attempt};
      if (['timeout', 'reset'].includes(code)) o.fault = code;
      else {
        o.status = +code;
        const headers = headersOf(card.querySelector('[data-rhdr]').value);
        if (Object.keys(headers).length) o.headers = headers;
        const body = readForm('call' + qi);
        if (body !== null && body !== undefined) o.body = body;
      }
      push(o); return;
    }
    const o = {answer: a.type, ...target(q), occurrence: a.occurrence, attempt: a.attempt};
    if (b.hasAttribute('data-value')) o.result = a.returns && a.returns.kind !== 'none' ? readForm('vw' + qi) : null;
    else if (b.hasAttribute('data-fail')) o.failure = failureOf(opt); else return;
    push(o, {drop: x => {
      if (!('respond' in x)) return false;
      const r = respondOf(x);
      return r.type === a.type && (r.in ?? scenario.workflow.id) === q.run.workflowId && (r.occurrence ?? a.occurrence) === a.occurrence && (r.attempt ?? a.attempt) === a.attempt;
    }}); return;
  }
  const o = answerBase(q), repeat = card.querySelector('[data-repeat]')?.checked;
  if (b.hasAttribute('data-value')) o.result = q.returns && q.returns.kind !== 'none' ? readForm('v' + qi) : null;
  else if (b.hasAttribute('data-fail')) o.failure = failureOf(opt);
  else if (b.hasAttribute('data-timeout')) o.timeout = true;
  else if (b.hasAttribute('data-cancelled')) o.cancelled = true;
  else return;
  if (repeat) o.repeat = true;
  push(o);
}
// Another status takes the place of the chips.
$('#steps').addEventListener('input', e => {
  if (!e.target.matches('[data-ocode]')) return;
  const card = e.target.closest('[data-q]'), on = !!e.target.value;
  if (on) { card.querySelectorAll('.chip').forEach(c => c.setAttribute('aria-pressed', 'false')); card.querySelector('[data-bodysec]').hidden = false; }
});
$('#steps').addEventListener('change', e => {
  if (e.target.id === 'd-type') { readDraft(); draft = newDraft(e.target.value); render(); }
});
async function loadSaved(name) {
  try { const s = await api('scenarios/' + encodeURIComponent(name)); draft = draftOf(s); saved = {name, scenario: s}; scenario = structuredClone(s); pinned = false; run(); }
  catch (e) { banner(e.message); }
}
let resetNote = null;
function sessionPanel() {
  const el = $('#session'), l2 = SESSION.level2;
  el.hidden = false;
  if (SESSION.mode !== 2 || !l2) { el.innerHTML = `<summary><span class="mode">Level 1</span>Every activity is answered as a whole: its code does not run.</summary>`; return; }
  const routes = l2.routes || [], boot = l2.boot || [];
  const routeList = routes.map(r => r.route === 'proxy'
    ? `<li>Plain http to any other host goes through the simulator as its proxy, port <code>${esc(r.port)}</code></li>`
    : `<li><code>${esc(r.key)}</code> was <code>${esc(r.original || '')}</code>, now <code>${esc(r.redirect || '')}</code></li>`).join('');
  const bootList = boot.length ? `<ul class="hl">${boot.map(d => `<li><code>${esc(d.kind)} ${esc(d.target)}</code> by ${esc(d.component || 'unknown code')}${d.thread ? ` on thread <code>${esc(d.thread)}</code>` : ''}</li>`).join('')}</ul>`
    : '<p class="note">Nothing was refused while the application started.</p>';
  el.innerHTML = `<summary><span class="mode l2">Level 2</span>Activities run their real code; each request they send is asked here. ${routes.length} route${routes.length === 1 ? '' : 's'} · ${boot.length ? `<b class="bad">${boot.length} refused at start</b>` : 'nothing refused at start'}</summary>
    <div class="sbody">
      <p>${esc((l2.registration || '').replace(/^./, c => c.toUpperCase()))}${l2.activityTypes ? `: ${l2.activityTypes.map(t => `<code>${esc(t)}</code>`).join(', ')}` : ''}.</p>
      ${resetNote ? `<p>Before each run: ${esc(resetNote)}.</p>` : ''}
      <div class="lbl">Where requests go</div>
      <ul class="hl">${routeList}</ul>
      <p class="note">Anything else is refused: https through the proxy, other connections (JDBC, raw sockets) and looking up names${l2.guard ? '' : `; on Java ${esc(l2.java || '')} a connection to a numeric address is not caught`}.${l2.ir ? ` Requests are matched with the analysis <code>${esc(l2.ir)}</code>.` : ' No analysis given (<code>--ir</code>).'}</p>
      <div class="lbl">Refused while the application started</div>${bootList}
    </div>`;
}
$('#undo').addEventListener('click', () => { if (!busy) undo(); });
$('#restart').addEventListener('click', () => { if (!busy) restart(); });

/* ---------- the map: each run's history so far on its diagram ---------- */
function runState(r) { return /COMPLETED$|CONTINUED_AS_NEW$/.test(r.last) ? 'ok' : /FAILED$|TIMED_OUT$|TERMINATED$|CANCELED$/.test(r.last) && r.last.startsWith('WORKFLOW_EXECUTION') ? 'bad' : 'run'; }
let paintSeq = 0;
async function paintMap() {
  const seq = ++paintSeq;
  if (!last) {
    $('#runs').innerHTML = scenario || draft ? `<button type="button" aria-pressed="true"><i></i>${esc((scenario?.workflow.type) || draft?.type || '')}</button>` : '';
    const type = scenario?.workflow.type || draft?.type; if (!type) return;
    const d = await diagramOf(type); if (seq !== paintSeq) return;
    if (!d) { $('#mapbox').innerHTML = noDiagram(type); MAP = null; return; }
    MAP = attachDiagram($('#mapbox'), d, type, {ghost}); MAP.runKey = null; fitMap();
    const s = [...MAP.G.nodes.values()].find(n => n.kind === 'start' && !n.parent && !n.handler);
    if (s) { applyFrame(MAP, {frame: {node: {[s.id]: {st: 'run', n: 1}}, edge: {}, timers: []}, drawn: [], shown: []}, null, {}); mapCamera(s.id); }
    return;
  }
  const runs = last.runs.filter(r => r.role !== 'stand-in');
  const open = last.questions?.[0];
  // A child about to start is a node of its parent's diagram: the parent's map shows where it stands.
  if (!pinned && open?.run?.key) mapRun = open.kind === 'child' && open.run.parentKey ? open.run.parentKey : open.run.key;
  if (!runs.some(r => r.key === mapRun)) mapRun = runs.filter(r => r.role === 'main').at(-1)?.key || runs[0]?.key;
  const run = runs.find(r => r.key === mapRun);
  $('#runs').innerHTML = runs.map(r => `<button type="button" data-run="${esc(r.key)}" aria-pressed="${r.key === mapRun}"><i class="${runState(r)}"></i>${r.role === 'main' ? esc(r.type) + (r.key.endsWith('.1') ? '' : ' · run ' + esc(r.key.split('.').pop())) : esc(r.workflowId)}</button>`).join('');
  if (!run) return;
  const d = await diagramOf(run.type); if (seq !== paintSeq) return;
  if (!d) { $('#mapbox').innerHTML = noDiagram(run.type); MAP = null; return; }
  if (!MAP || MAP.runKey !== run.key) { MAP = attachDiagram($('#mapbox'), d, run.type, {ghost}); MAP.runKey = run.key; fitMap(); }
  const events = normalise(run.history);
  // A local activity leaves no event until it ends: the marker it will leave places the question.
  const asked = (last.questions || []).filter(q => q.run.key === run.key && ['activity', 'localActivity', 'call'].includes(q.kind)).map(q => q.kind === 'call' ? {...q.activity, call: true} : {...q, local: q.kind === 'localActivity'});
  for (const q of asked) if (q.local) {
    const lastEv = events.at(-1);
    events.push({id: lastEv.id + 1, time: lastEv.time, iso: lastEv.iso, type: 'MarkerRecorded', pending: true,
      a: {markerName: 'LocalActivity', details: {type: {payloads: [{metadata: {encoding: btoa('json/plain')}, data: btoa(unescape(encodeURIComponent(JSON.stringify(q.type))))}]}}}});
  }
  const R = walk(events, MAP.G, run.type), f = R.steps.at(-1).frame;
  let prev = painted[run.key];
  if (!seen.has(run.key)) prev = {n: 0, frame: {node: {}, edge: {}}};
  const forward = prev && R.steps.length >= prev.n && MAP.painted === run.key;
  const fresh = forward ? R.steps.slice(prev.n) : [];
  applyFrame(MAP, {frame: f, drawn: fresh.flatMap(s => s.drawn), shown: fresh.flatMap(s => s.shown)}, forward ? prev.frame : null, {anim: forward && fresh.length > 0, speed: 1.3});
  timersAt(MAP, f, f.clock);
  painted[run.key] = {n: R.steps.length, frame: f}; seen.add(run.key); MAP.painted = run.key;
  // The activity a question waits on pulses, with its attempt, whether its code runs or not.
  let focus = R.steps.at(-1).focus;
  for (const q of asked) {
    const n = [...MAP.G.nodes.values()].find(n => n.kind === (q.local ? 'localActivity' : 'activity') && MAP.G.named(n.id, q.type)), d = n && MAP.deco[n.id];
    if (!d) continue;
    d.ring.setAttribute('class', 'ring run');
    d.att.classList.toggle('on', q.attempt > 1); d.att.querySelector('text').textContent = `attempt ${q.attempt}`;
    focus = n.id;
  }
  if (focus) mapCamera(focus);
}
const noDiagram = type => `<div class="nodiag">There is no diagram of <b>${esc(type)}</b>. Start the simulator with <code>--diagrams</code> and the directory where <code>durable-atlas run</code> wrote its diagrams.</div>`;
function fitMap() {
  if (!MAP) return;
  const w = MAP.svg.viewBox.baseVal.width, avail = $('#mapsheet').clientWidth;
  MAP.svg.style.width = (w * (mapZoom || Math.max(avail < 500 ? 0.5 : 0.58, Math.min(1, avail / w)))) + 'px';
}
function mapCamera(id) {
  const d = MAP?.deco[id]; if (!d) return;
  const sh = $('#mapsheet'), sc = MAP.svg.getBoundingClientRect().width / MAP.svg.viewBox.baseVal.width;
  const x = (d.box.x + 16) * sc, y = (d.box.y + 16) * sc, w = d.box.w * sc, h = d.box.h * sc, pad = 30;
  if (x < sh.scrollLeft + pad || x + w > sh.scrollLeft + sh.clientWidth - pad || y < sh.scrollTop + pad || y + h > sh.scrollTop + sh.clientHeight - pad)
    sh.scrollTo({left: Math.max(0, x + w / 2 - sh.clientWidth / 2), top: Math.max(0, y + h / 2 - sh.clientHeight / 2), behavior: 'auto'});
}
$('#runs').addEventListener('click', e => { const b = e.target.closest('[data-run]'); if (!b) return; mapRun = b.dataset.run; pinned = mapRun !== (last?.questions?.[0]?.run?.key ?? mapRun); paintMap(); });
document.querySelectorAll('[data-ghost]').forEach(b => b.addEventListener('click', () => { ghost = b.dataset.ghost === '1'; MAP?.svg.classList.toggle('ghost', ghost); document.querySelectorAll('[data-ghost]').forEach(x => x.setAttribute('aria-pressed', x === b)); }));
const curZ = () => MAP.svg.getBoundingClientRect().width / MAP.svg.viewBox.baseVal.width;
$('#zin').addEventListener('click', () => { if (!MAP) return; mapZoom = Math.min(1.6, (mapZoom || curZ()) * 1.2); fitMap(); });
$('#zout').addEventListener('click', () => { if (!MAP) return; mapZoom = Math.max(0.25, (mapZoom || curZ()) / 1.2); fitMap(); });
$('#zfit').addEventListener('click', () => { if (!MAP) return; mapZoom = $('#mapsheet').clientWidth / MAP.svg.viewBox.baseVal.width; fitMap(); });
new ResizeObserver(() => { if (MAP && !mapZoom) fitMap(); }).observe($('#mapsheet'));

/* ---------- handing over: Replay, the histories, the scenario as a file, and the page's address ---------- */
function openReplay() { if (last?.id) location.href = `replay.html#result=${encodeURIComponent(last.id)}&run=${encodeURIComponent(mapRun || '')}`; }
$('#replay').addEventListener('click', openReplay);
const hist = $('#hist');
function showHist() {
  const runs = last.runs;
  $('#hrun').innerHTML = runs.map((r, i) => `<option value="${i}"${r.key === mapRun ? ' selected' : ''}>${esc(r.type)} · ${esc(r.key)}${r.role === 'stand-in' ? ' (stand-in)' : ''}</option>`).join('');
  const fill = () => { const r = runs[+$('#hrun').value]; $('#htext').value = JSON.stringify(r.history, null, 2); $('#hdown').href = `api/results/${encodeURIComponent(last.id)}/histories/${encodeURIComponent(r.key)}.json`; $('#hdown').download = `${r.key}.json`; };
  $('#hrun').onchange = fill; fill(); hist.showModal();
}
$('#hcopy').addEventListener('click', async () => { const t = $('#htext'); try { await navigator.clipboard.writeText(t.value); $('#hcopy').textContent = 'Copied'; } catch { t.select(); $('#hcopy').textContent = 'Selected'; } setTimeout(() => $('#hcopy').textContent = 'Copy', 1500); });
function download() {
  if (!scenario) return;
  const blob = new Blob([J(scenario) + '\n'], {type: 'application/json'}), a = document.createElement('a');
  a.href = URL.createObjectURL(blob); a.download = `${scenario.workflow.type}.${scenario.workflow.id}.scenario.json`;
  document.body.appendChild(a); a.click(); a.remove(); setTimeout(() => URL.revokeObjectURL(a.href), 1000);
}
$('#download').addEventListener('click', download);
const odlg = $('#opendlg');
$('#open').addEventListener('click', () => { $('#oerr').hidden = true; odlg.showModal(); $('#otext').focus(); });
$('#ofile').addEventListener('change', async e => { const f = e.target.files[0]; if (f) $('#otext').value = await f.text(); });
$('#oload').addEventListener('click', e => {
  e.preventDefault();
  let s; try { s = JSON.parse($('#otext').value); } catch (err) { $('#oerr').hidden = false; $('#oerr').textContent = 'That is not JSON: ' + err.message; return; }
  if (!s?.workflow?.type || !Array.isArray(s.input ?? [])) { $('#oerr').hidden = false; $('#oerr').textContent = 'That is not a scenario: it names no workflow type.'; return; }
  s.actions = s.actions || [];
  scenario = s; pinned = false; MAP = null; painted = {}; seen = new Set(); odlg.close(); run();
});
let saveT;
function saveHash() {
  clearTimeout(saveT);
  saveT = setTimeout(async () => { try { history.replaceState(null, '', scenario ? '#s=' + await gz(JSON.stringify(scenario)) : location.pathname + location.search); } catch {} }, 150);
}

/* A hook to show any result without the server, for trying cards out: atlasShow({status: 'waiting', questions: [...], runs: [...]}). */
window.atlasShow = (result, s) => { scenario = s || scenario || {schemaVersion: 1, workflow: {type: result.runs?.[0]?.type || 'Workflow', taskQueue: 'simulator', id: 'preview'}, input: [], actions: []}; last = result; failure = null; render(); };

(async () => {
  try { SESSION = await api('session'); }
  catch (e) { failure = e; banner(e.status === 401 ? NO_SESSION : e.message); topBar(); return; }
  sessionPanel();
  const m = /^#s=(.+)$/.exec(location.hash);
  if (m) { try { scenario = JSON.parse(await ungz(m[1])); } catch { scenario = null; } }
  draft = scenario ? draftOf(scenario) : newDraft();
  if (scenario) run(); else render();
})();

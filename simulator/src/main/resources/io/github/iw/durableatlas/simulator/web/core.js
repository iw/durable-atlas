/* Durable Atlas simulator: what both pages share. Reading a Temporal history, walking it over a
   workflow's diagram (one step per meaningful event), drawing each step on the diagram, and talking
   to the simulator's server. */
'use strict';
const $ = s => document.querySelector(s);
const esc = s => String(s ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const NS = 'http://www.w3.org/2000/svg';
const reduced = matchMedia('(prefers-reduced-motion: reduce)').matches;

/* ---------- reading a history ---------- */
const camel = t => t.replace(/^EVENT_TYPE_/, '').toLowerCase().replace(/(^|_)([a-z])/g, (_, a, b) => b.toUpperCase());
function timeOf(t) {
  if (typeof t === 'string') return Date.parse(t);
  if (t && typeof t === 'object') return (+t.seconds || 0) * 1000 + (+t.nanos || 0) / 1e6;
  return NaN;
}
function normalise(json) {
  const evs = Array.isArray(json) ? json : json?.events || json?.history?.events;
  if (!Array.isArray(evs) || !evs.length) throw new Error('There is no "events" array in it.');
  return evs.map((e, i) => {
    const raw = String(e.eventType ?? '');
    const type = /^[A-Z_]+$/.test(raw) ? camel(raw) : raw.replace(/^EventType/, '');
    const key = Object.keys(e).find(k => k.endsWith('EventAttributes') || k === 'attributes');
    return {id: +e.eventId || i + 1, time: timeOf(e.eventTime), iso: e.eventTime, type, a: (key && e[key]) || {}};
  });
}
function b64(s) { try { return new TextDecoder().decode(Uint8Array.from(atob(s), c => c.charCodeAt(0))); } catch { return null; } }
function payload(p) {
  if (!p) return undefined;
  const enc = b64(p.metadata?.encoding || '') || '';
  if (enc === 'binary/null') return null;
  const txt = p.data != null ? b64(p.data) : '';
  if (enc.startsWith('json/')) { try { return JSON.parse(txt); } catch { return txt; } }
  return `(${enc || 'unknown encoding'})`;
}
const val = x => x?.payloads ? (x.payloads.length ? payload(x.payloads[0]) : undefined) : x?.metadata ? payload(x) : undefined;
const short = (v, n = 110) => { if (v === undefined) return ''; const s = JSON.stringify(v); return s.length > n ? s.slice(0, n - 1) + '…' : s; };
function decodeAll(o) {
  if (Array.isArray(o)) return o.map(decodeAll);
  if (o && typeof o === 'object') {
    if (Array.isArray(o.payloads)) return o.payloads.map(payload);
    if (o.metadata && 'data' in o) return payload(o);
    const r = {}; for (const [k, v] of Object.entries(o)) r[k] = k === 'stackTrace' ? String(v).split('\n').slice(0, 3).join('\n') + '\n…' : decodeAll(v); return r;
  }
  return o;
}
const failMsg = f => f ? `${f.applicationFailureInfo?.type ? f.applicationFailureInfo.type + ': ' : ''}${f.message || ''}` + (f.cause ? ` (cause: ${failMsg(f.cause)})` : '') : '';
const secs = d => d == null ? NaN : typeof d === 'string' ? parseFloat(d) : (+d.seconds || 0) + (+d.nanos || 0) / 1e9;
function labelSecs(label) {
  const m = /(?:TIMEOUT|TIMER)\s*·?\s*([0-9DHMS ]+)$/i.exec(label || ''); if (!m) return NaN;
  let s = 0; for (const [, n, u] of m[1].toUpperCase().matchAll(/(\d+)\s*(MS|D|H|M|S)/g)) s += +n * ({MS:.001, S:1, M:60, H:3600, D:86400}[u]); return s;
}
function human(ms) {
  if (!isFinite(ms)) return '';
  const s = ms / 1000;
  if (s < 60) return `${+s.toFixed(s < 10 ? 3 : 1)} s`;
  const d = Math.floor(s / 86400), h = Math.floor(s % 86400 / 3600), m = Math.floor(s % 3600 / 60);
  return d ? `${d} d${h ? ' ' + h + ' h' : ''}` : h ? `${h} h${m ? ' ' + m + ' min' : ''}` : `${m} min`;
}
const durWords = sec => human(sec * 1000).replace(/ min$/, ' minutes').replace(/^1 minutes$/, '1 minute').replace(/ d$/, ' days').replace(/^1 days$/, '1 day').replace(/ h$/, ' hours');

/* ---------- the diagram as a graph ---------- */
function graphOf(layout) {
  const nodes = new Map(), out = new Map(), kids = new Map();
  for (const r of layout.regions || []) nodes.set(r.id, {id: r.id, kind: r.kind, region: true, name: [r.title || r.kind], label: r.title || '', parent: r.parent, box: r.box});
  for (const n of layout.nodes) nodes.set(n.id, {...n, label: n.kindLabel || ''});
  const edges = layout.edges.map((e, i) => ({...e, i, text: e.label?.text || ''}));
  for (const e of edges) { if (!out.has(e.from)) out.set(e.from, []); out.get(e.from).push(e); }
  for (const n of nodes.values()) if (n.parent) { if (!kids.has(n.parent)) kids.set(n.parent, []); kids.get(n.parent).push(n.id); }
  const anc = id => { const r = []; let p = nodes.get(id)?.parent; while (p) { r.push(p); p = nodes.get(p)?.parent; } return r; };
  const entries = r => (kids.get(r) || []).filter(k => !edges.some(e => e.to === k && nodes.get(e.from)?.parent === r));
  const nm = id => (nodes.get(id)?.name || []).join(' ');
  // An activity's node can show the request it sends on a second line (`Charge`, `POST payments`).
  const head = id => (nodes.get(id)?.name || [])[0] || '';
  const named = (id, name) => nm(id) === name || head(id) === name;
  return {nodes, edges, out, kids, anc, entries, nm, head, named};
}

/* ---------- walking a history over the graph: one step per meaningful event ---------- */
function walk(evs, G, wf) {
  const S = {node: {}, edge: {}, front: new Set(), sched: {}, timers: {}, timedOut: new Set(), gate: {}, upd: {}, status: 'running', t0: evs[0].time, clock: evs[0].time, unm: []};
  const steps = [], evStep = {}, evNode = {}, evFlag = {};
  const N = id => G.nodes.get(id), nm = G.nm, hd = G.head;
  const st = id => S.node[id] || (S.node[id] = {st: 'pass', n: 0});

  function moves(u) {
    const r = [], n = N(u);
    for (const e of G.out.get(u) || []) {
      if (e.kind === 'wakes') continue;
      if (n?.kind === 'await' && (G.out.get(u) || []).some(x => x.kind === 'timeout')) { if (S.timedOut.has(u) !== (e.kind === 'timeout')) continue; }
      if (S.gate[u] && /^v\d+$/i.test(e.text) && e.text.toLowerCase() !== S.gate[u]) continue;
      r.push({to: e.to, e});
    }
    if (n?.region) for (const k of G.entries(u)) r.push({to: k, enter: true});
    return r;
  }
  function route(target) {
    const srcs = [...new Set([...S.front].flatMap(f => [f, ...G.anc(f)]))];
    if (!srcs.length) return null;
    if (S.front.has(target)) return [];
    const prev = new Map(srcs.map(s => [s, null])), q = [...srcs];
    while (q.length) {
      const u = q.shift();
      for (const mv of moves(u)) {
        if (prev.has(mv.to)) continue;
        prev.set(mv.to, {from: u, ...mv});
        if (mv.to === target) { const path = []; let x = target; while (prev.get(x)) { path.unshift(prev.get(x)); x = prev.get(x).from; } return path; }
        q.push(mv.to);
      }
    }
    return null;
  }
  function pick(pred) {
    const c = [...G.nodes.values()].filter(n => !n.region && pred(n));
    if (c.length < 2) return c[0] || null;
    let best = c[0], bl = Infinity;
    for (const n of c) { const p = route(n.id); const l = p ? p.length : Infinity; if (l < bl) { bl = l; best = n; } }
    return best;
  }
  function go(id, state, fx) {
    const path = route(id);
    if (path === null) { S.front.add(id); fx.note = 'reached with no drawn path'; }
    else {
      const start = path.length ? path[0].from : id, sn = N(start);
      const keep = sn?.region && sn.kind === 'parallel' && path[0]?.enter;
      if (!keep) for (const f of [...S.front]) if (f === start || G.anc(f).includes(start)) S.front.delete(f);
      if (sn?.region && path[0]?.enter && sn.kind === 'loop') st(start).n++;
      for (const mv of path) {
        if (mv.e) { S.edge[mv.e.i] = (S.edge[mv.e.i] || 0) + 1; fx.drawn.push(mv.e.i); }
        if (mv.to !== id) { const s = st(mv.to); if (!s.n) { s.n = 1; fx.shown.push(mv.to); } }
      }
      S.front.add(id);
    }
    for (const a of G.anc(id)) { const s = st(a); if (!s.n) { s.n = 1; fx.shown.push(a); } }
    const s = st(id); if (!s.n) fx.shown.push(id); s.n++; s.st = state; delete s.flash;
    fx.focus = id;
  }
  function set(id, state, extra) { if (!id) return; const s = st(id); s.st = state; if (state === 'done') s.flash = 1; Object.assign(s, extra || {}); }
  const fx0 = () => ({drawn: [], shown: [], focus: null});
  const B = s => `<b>${esc(s)}</b>`;

  let last = null;
  for (const e of evs) {
    const a = e.a, fx = fx0();
    for (const s of Object.values(S.node)) delete s.flash;
    let cap = null, sub = '', tone = '', kind = '', node = null, merge = false;
    switch (e.type) {
      case 'WorkflowExecutionStarted': {
        const s = pick(n => n.kind === 'start' && !n.handler && !n.parent);
        if (s) { st(s.id).n = 1; st(s.id).st = 'done'; fx.shown.push(s.id); S.front = new Set([s.id]); fx.focus = s.id; node = s.id; }
        cap = `${B(a.workflowType?.name || wf)} started on task queue ${B(a.taskQueue?.name || '?')}`; sub = short(val(a.input), 160); kind = 'act'; break;
      }
      case 'MarkerRecorded': {
        const d = a.details || {}, m = a.markerName;
        if (m === 'LocalActivity') {
          // A pending local activity leaves nothing in the history until it ends: the simulator's page
          // adds the marker it will leave, marked pending, to place the open question on the diagram.
          const type = val(d.type), n = pick(n => n.kind === 'localActivity' && G.named(n.id, type)) || pick(n => n.kind === 'localActivity');
          if (n) { go(n.id, e.pending ? 'run' : a.failure ? 'fail' : 'done', fx); if (!a.failure && !e.pending) st(n.id).flash = 1; node = n.id; }
          cap = e.pending ? `${B(type)} runs as a local activity and waits for its answer` : a.failure ? `Local activity ${B(type)} failed` : `${B(type)} ran as a local activity, in the workflow's own task: one marker, no activity task`;
          sub = e.pending ? '' : a.failure ? failMsg(a.failure) : (val(d.result) !== undefined ? '→ ' + short(val(d.result)) : 'returned nothing'); kind = a.failure ? 'bad' : 'act'; tone = a.failure ? 'bad' : '';
        } else if (m === 'Version') {
          const id = val(d.changeId), v = val(d.version), n = pick(n => n.kind === 'versionGate' && nm(n.id) === id) || pick(n => n.kind === 'versionGate');
          if (n) { S.gate[n.id] = v === -1 ? 'default' : 'v' + v; go(n.id, 'done', fx); st(n.id).flash = 1; node = n.id; }
          cap = `Version gate ${B(id)}: this run records version ${B(v)}, so it takes the ${B('v' + v)} branch from now on`; kind = 'act';
        } else if (m === 'SideEffect' || m === 'MutableSideEffect') {
          const n = pick(n => n.kind === 'sideEffect');
          if (n) { go(n.id, 'done', fx); st(n.id).flash = 1; node = n.id; }
          cap = `Side effect ${B(n ? nm(n.id) : '')} recorded: replays read this value instead of running it again`; sub = '→ ' + short(val(d.data)); kind = 'act';
        } else { cap = `Marker ${B(m)} recorded`; kind = ''; }
        break;
      }
      case 'ActivityTaskScheduled': {
        const type = a.activityType?.name;
        let n = pick(n => n.kind === 'activity' && G.named(n.id, type));
        if (!n) {
          const u = pick(n => n.kind === 'unknown');
          S.unm.push({id: e.id, name: type, behind: u?.id});
          evFlag[e.id] = 'u';
          if (u) { go(u.id, 'run', fx); st(u.id).note = type; node = u.id; S.sched[e.id] = u.id; }
          cap = `${B(type)} scheduled. It has no node of its own: it lies behind the unknown call ${B(u ? nm(u.id) : '?')}`; kind = 'child'; tone = '';
        } else {
          go(n.id, 'run', fx); node = n.id; S.sched[e.id] = n.id;
          const prev = last && last.type === 'ActivityTaskScheduled' && last.wtc === a.workflowTaskCompletedEventId;
          if (prev) { merge = true; last.names.push(type); cap = `${last.names.map(B).join(' and ')} scheduled together: they run at the same time`; }
          else cap = `${B(type)} scheduled on task queue ${B(a.taskQueue?.name || '?')}`;
          sub = 'input ' + short(val(a.input)); kind = 'act';
        }
        break;
      }
      case 'ActivityTaskStarted': {
        const id = S.sched[a.scheduledEventId]; node = id;
        if ((a.attempt || 1) > 1) { set(id, 'run', {att: a.attempt}); evFlag[e.id] = 'r'; cap = `${B(hd(id) || st(id).note)} started attempt ${B(a.attempt)}: the ${a.attempt - 1 === 1 ? 'first attempt' : a.attempt - 1 + ' earlier attempts'} failed and Temporal retried`; sub = a.lastFailure ? 'last failure: ' + failMsg(a.lastFailure) : ''; kind = 'wait'; fx.focus = id; }
        break;
      }
      case 'ActivityTaskCompleted': {
        const id = S.sched[a.scheduledEventId]; node = id; set(id, 'done'); const r = val(a.result);
        cap = `${B(st(id).note || hd(id))} completed`; sub = r === undefined ? 'returned nothing' : '→ ' + short(r); kind = 'ok'; fx.focus = id; break;
      }
      case 'ActivityTaskFailed': case 'ActivityTaskTimedOut': {
        const id = S.sched[a.scheduledEventId]; node = id; set(id, 'fail'); evFlag[e.id] = 'f';
        cap = `${B(st(id).note || hd(id))} ${e.type.endsWith('TimedOut') ? 'timed out' : 'failed'}${a.retryState && a.retryState !== 'RETRY_STATE_IN_PROGRESS' ? ' and will not be retried' : ''}`; sub = failMsg(a.failure); kind = 'bad'; tone = 'bad'; fx.focus = id; break;
      }
      case 'ActivityTaskCancelRequested': { const id = S.sched[a.scheduledEventId]; node = id; cap = `The workflow asked ${B(hd(id))} to cancel`; kind = 'wait'; fx.focus = id; break; }
      case 'ActivityTaskCanceled': { const id = S.sched[a.scheduledEventId]; node = id; set(id, 'cancel'); cap = `${B(hd(id))} was cancelled`; kind = 'bad'; fx.focus = id; break; }
      case 'TimerStarted': {
        const sec = secs(a.startToFireTimeout);
        const n = pick(n => (n.kind === 'await' || n.kind === 'timer') && Math.abs(labelSecs(n.label) - sec) < 1) || pick(n => n.kind === 'timer' || n.kind === 'await');
        if (n) { go(n.id, 'run', fx); S.timers[a.timerId] = {node: n.id, start: e.time, dur: sec * 1000}; node = n.id; }
        cap = n?.kind === 'await' ? `Waiting until ${B(nm(n.id))}, for at most ${B(durWords(sec))}` : `Timer ${B(n ? nm(n.id) : a.timerId)} started: ${B(durWords(sec))}`; kind = 'wait'; break;
      }
      case 'TimerFired': {
        const t = S.timers[a.timerId], id = t?.node; node = id; delete S.timers[a.timerId];
        if (id && N(id).kind === 'await') { S.timedOut.add(id); set(id, 'done', {note: 'timed out'}); cap = `Nothing came in time: the wait for ${B(nm(id))} timed out`; tone = 'bad'; kind = 'bad'; }
        else { set(id, 'done'); cap = `Timer ${B(id ? nm(id) : a.timerId)} fired`; kind = 'ok'; }
        fx.focus = id; break;
      }
      case 'TimerCanceled': {
        const t = S.timers[a.timerId], id = t?.node; node = id; delete S.timers[a.timerId]; set(id, 'done');
        cap = id && N(id).kind === 'await' ? `The wait for ${B(nm(id))} ended before its timeout, so its timer is cancelled` : `Timer ${B(id ? nm(id) : a.timerId)} cancelled`; kind = 'ok'; fx.focus = id; break;
      }
      case 'WorkflowExecutionSignaled': {
        const h = 'signal-' + a.signalName; node = N(h) ? h : null;
        if (node) { const s = st(h); if (!s.n) fx.shown.push(h); s.n++; s.st = 'done'; s.flash = 1;
          for (const w of (G.out.get(h) || []).filter(w => w.kind === 'wakes')) if (S.node[w.to]?.n) { S.edge[w.i] = (S.edge[w.i] || 0) + 1; fx.drawn.push(w.i); } }
        const woke = (G.out.get(h) || []).find(w => w.kind === 'wakes' && S.node[w.to]?.n);
        cap = `Signal ${B(a.signalName)} received${woke ? `: it wakes ${B(nm(woke.to))}` : ''}`; sub = val(a.input) !== undefined ? 'input ' + short(val(a.input)) : ''; kind = 'wait'; fx.focus = h; break;
      }
      case 'WorkflowExecutionUpdateAccepted': {
        const name = a.acceptedRequest?.input?.name, h = 'update-' + name; node = N(h) ? h : null; S.upd[a.protocolInstanceId] = h;
        if (node) { const s = st(h); if (!s.n) fx.shown.push(h); s.n++; s.st = 'run'; }
        cap = `Update ${B(name)} accepted: its validator let it in`; sub = 'args ' + short(val(a.acceptedRequest?.input?.args)); kind = 'wait'; fx.focus = node; break;
      }
      case 'WorkflowExecutionUpdateCompleted': {
        const h = S.upd[a.meta?.updateId], f = a.outcome?.failure; node = N(h) ? h : null; set(node, f ? 'fail' : 'done');
        cap = f ? `Update ${B(h?.replace('update-', ''))} failed` : `Update ${B(h?.replace('update-', ''))} completed`; sub = f ? failMsg(f) : '→ ' + short(val(a.outcome?.success)); kind = f ? 'bad' : 'ok'; fx.focus = node; break;
      }
      case 'StartChildWorkflowExecutionInitiated': {
        const type = a.workflowType?.name, n = pick(n => n.kind === 'childWorkflow' && nm(n.id) === type) || pick(n => n.kind === 'childWorkflow');
        if (n) { go(n.id, 'run', fx); S.sched[e.id] = n.id; node = n.id; }
        cap = `Child ${B(type)} started as ${B(a.workflowId)}`; sub = 'input ' + short(val(a.input)); kind = 'child'; break;
      }
      case 'ChildWorkflowExecutionCompleted': {
        const id = S.sched[a.initiatedEventId]; node = id; set(id, 'done');
        cap = `Child ${B(a.workflowExecution?.workflowId)} completed`; sub = '→ ' + short(val(a.result)); kind = 'ok'; fx.focus = id; break;
      }
      case 'ChildWorkflowExecutionFailed': case 'ChildWorkflowExecutionTimedOut': case 'ChildWorkflowExecutionTerminated': case 'ChildWorkflowExecutionCanceled': case 'StartChildWorkflowExecutionFailed': {
        const id = S.sched[a.initiatedEventId]; node = id; set(id, e.type.endsWith('Canceled') ? 'cancel' : 'fail'); evFlag[e.id] = 'f';
        cap = `Child ${B(a.workflowExecution?.workflowId || a.workflowId)} ${e.type.replace(/^(Start)?ChildWorkflowExecution/, '').replace('Canceled', 'Cancelled').replace(/([A-Z])/g, ' $1').trim().toLowerCase()}`; sub = failMsg(a.failure) || a.cause || ''; kind = 'bad'; tone = 'bad'; fx.focus = id; break;
      }
      case 'SignalExternalWorkflowExecutionInitiated': {
        const n = pick(n => n.kind === 'signalExternal' && (nm(n.id) === a.signalName || nm(n.id).endsWith('.' + a.signalName))) || pick(n => n.kind === 'signalExternal');
        if (n) { go(n.id, 'run', fx); S.sched[e.id] = n.id; node = n.id; }
        cap = `Signal ${B(a.signalName)} sent to ${B(a.workflowExecution?.workflowId)}`; sub = val(a.input) !== undefined ? 'input ' + short(val(a.input)) : ''; kind = 'child'; break;
      }
      case 'ExternalWorkflowExecutionSignaled': { const id = S.sched[a.initiatedEventId]; node = id; set(id, 'done'); cap = `${B(a.workflowExecution?.workflowId)} got the signal`; kind = 'ok'; fx.focus = id; break; }
      case 'SignalExternalWorkflowExecutionFailed': { const id = S.sched[a.initiatedEventId]; node = id; set(id, 'fail'); evFlag[e.id] = 'f'; cap = `The signal to ${B(a.workflowExecution?.workflowId)} could not be delivered`; sub = a.cause || ''; kind = 'bad'; tone = 'bad'; fx.focus = id; break; }
      case 'NexusOperationScheduled': {
        const op = `${a.service}.${a.operation}`, n = pick(n => n.kind === 'nexusOperation' && nm(n.id) === op) || pick(n => n.kind === 'nexusOperation');
        if (n) { go(n.id, 'run', fx); S.sched[e.id] = n.id; node = n.id; }
        cap = `Nexus operation ${B(op)} called through endpoint ${B(a.endpoint)}`; sub = 'input ' + short(val(a.input)); kind = 'act'; break;
      }
      case 'NexusOperationCompleted': { const id = S.sched[a.scheduledEventId]; node = id; set(id, 'done'); cap = `Nexus operation ${B(nm(id))} completed`; sub = '→ ' + short(val(a.result)); kind = 'ok'; fx.focus = id; break; }
      case 'NexusOperationFailed': case 'NexusOperationTimedOut': case 'NexusOperationCanceled': { const id = S.sched[a.scheduledEventId]; node = id; set(id, e.type.endsWith('Canceled') ? 'cancel' : 'fail'); evFlag[e.id] = 'f'; cap = `Nexus operation ${B(nm(id))} ${e.type.replace('NexusOperation', '').replace('TimedOut', 'timed out').replace('Canceled', 'cancelled').toLowerCase()}`; sub = failMsg(a.failure); kind = 'bad'; tone = 'bad'; fx.focus = id; break; }
      case 'WorkflowExecutionCompleted': {
        const n = pick(n => n.kind === 'end' && !n.parent); if (n) { go(n.id, 'done', fx); st(n.id).flash = 1; node = n.id; }
        S.status = 'completed'; cap = `${B(wf)} completed`; sub = '→ ' + short(val(a.result), 220); kind = 'ok'; tone = 'ok'; break;
      }
      case 'WorkflowExecutionFailed': {
        const types = []; for (let f = a.failure; f; f = f.cause) if (f.applicationFailureInfo?.type) types.push(f.applicationFailureInfo.type);
        const n = pick(n => n.kind === 'fail' && types.includes(nm(n.id)));
        if (n) { go(n.id, 'fail', fx); node = n.id; }
        S.status = 'failed'; evFlag[e.id] = 'f'; cap = `${B(wf)} failed${n ? ` at ${B(nm(n.id))}` : ''}`; sub = failMsg(a.failure); kind = 'bad'; tone = 'bad'; break;
      }
      case 'WorkflowExecutionContinuedAsNew': {
        const n = pick(n => n.kind === 'continueAsNew'); if (n) { go(n.id, 'done', fx); st(n.id).flash = 1; node = n.id; }
        S.status = 'continuedAsNew'; cap = `${B(wf)} continued as new: a fresh run with a fresh history takes over`; sub = 'input ' + short(val(a.input)); kind = 'ok'; tone = 'ok'; break;
      }
      case 'WorkflowExecutionTimedOut': case 'WorkflowExecutionTerminated': case 'WorkflowExecutionCanceled': {
        for (const s of Object.values(S.node)) if (s.st === 'run') s.st = 'cancel';
        S.status = e.type.replace('WorkflowExecution', '').toLowerCase(); evFlag[e.id] = 'f';
        cap = `${B(wf)} was ${{timedout: 'timed out', canceled: 'cancelled'}[S.status] || S.status}`; sub = a.reason || ''; kind = 'bad'; tone = 'bad'; break;
      }
      case 'WorkflowExecutionCancelRequested': cap = `Someone asked ${B(wf)} to cancel`; sub = a.cause || ''; kind = 'wait'; break;
      default: break;
    }
    if (node) evNode[e.id] = node;
    if (merge) {
      const p = steps.at(-1); p.evIds.push(e.id); p.cap = cap; p.drawn.push(...fx.drawn); p.shown.push(...fx.shown); p.frame = snap(S, e.time); evStep[e.id] = steps.length - 1; continue;
    }
    if (cap === null) { evStep[e.id] = Math.max(0, steps.length - 1); if (steps.length) steps.at(-1).tail.push(e.id); continue; }
    S.clock = e.time;
    steps.push({evIds: [e.id], tail: [], time: e.time, cap, sub, tone, kind, focus: fx.focus || node, drawn: fx.drawn, shown: fx.shown, frame: snap(S, e.time)});
    evStep[e.id] = steps.length - 1;
    last = e.type === 'ActivityTaskScheduled' && !evFlag[e.id] ? {type: e.type, wtc: a.workflowTaskCompletedEventId, names: [a.activityType?.name]} : null;
  }
  return {steps, evStep, evNode, evFlag, unm: S.unm, t0: S.t0};
}
function snap(S, clock) {
  return {node: JSON.parse(JSON.stringify(S.node)), edge: {...S.edge}, status: S.status, clock, timers: Object.values(S.timers).map(t => ({...t}))};
}


/* ---------- drawing a frame on the tool's own SVG ---------- */
function attachDiagram(box, d, wf, o = {}) {
  box.innerHTML = d.svg;
  const svg = box.querySelector('svg');
  svg.removeAttribute('width'); svg.removeAttribute('height');
  svg.classList.add('rv'); svg.classList.toggle('ghost', !!o.ghost);
  svg.querySelectorAll('a').forEach(a => { a.removeAttribute('href'); a.removeAttributeNS('http://www.w3.org/1999/xlink', 'href'); });
  const G = graphOf(d.layout);
  const el = id => svg.querySelector(`[id="${CSS.escape(id)}"]`);
  const domEdges = [...svg.querySelectorAll('.edges > .edge')], used = new Set();
  const edgeEl = G.edges.map(e => { const x = domEdges.find((d, j) => !used.has(j) && d.dataset.from === e.from && d.dataset.to === e.to && d.dataset.kind === e.kind); if (x) used.add(domEdges.indexOf(x)); return x; });
  const labelEl = G.edges.map(e => svg.querySelector(`.edge-labels > .edge-label[data-from="${CSS.escape(e.from)}"][data-to="${CSS.escape(e.to)}"][data-kind="${CSS.escape(e.kind)}"]`));
  const ov = document.createElementNS(NS, 'g'); ov.setAttribute('class', 'rv-ov'); svg.querySelector('.diagram').appendChild(ov);
  const trace = document.createElementNS(NS, 'g'); trace.setAttribute('class', 'rv-trace'); svg.querySelector('.diagram').appendChild(trace);
  const deco = {};
  for (const n of G.nodes.values()) {
    const g = el(n.id); if (!g) continue;
    const r = n.region ? g.querySelector('rect') : g.querySelector('rect');
    const x = +r.getAttribute('x'), y = +r.getAttribute('y'), w = +r.getAttribute('width'), h = +r.getAttribute('height'), rx = +r.getAttribute('rx') || 10;
    const dg = document.createElementNS(NS, 'g');
    dg.innerHTML = (n.region ? '' : `<rect class="ring" x="${x - 6}" y="${y - 6}" width="${w + 12}" height="${h + 12}" rx="${rx + 6}"/>`) +
      `<g class="bdg cnt"><rect x="${x + w - 30}" y="${y - 11}" width="34" height="20" rx="10" fill="#101820"/><text x="${x + w - 13}" y="${y + 3}"></text></g>` +
      `<g class="bdg ok"><circle cx="${x + w}" cy="${y}" r="10" fill="#16A34A"/><path d="M${x + w - 4.5} ${y}l3 3 6-6" fill="none" stroke="#fff" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/></g>` +
      `<g class="bdg bad"><circle cx="${x + w}" cy="${y}" r="10" fill="#DC2626"/><text x="${x + w}" y="${y + 4}">!</text></g>` +
      `<g class="bdg att"><rect x="${x + w - 56}" y="${y + h - 9}" width="60" height="20" rx="10" fill="#B45309"/><text x="${x + w - 26}" y="${y + h + 5}"></text></g>` +
      `<g class="bdg note"><rect x="${x + 8}" y="${y + h + 4}" width="${Math.max(120, w - 16)}" height="20" rx="6" fill="#6D28D9"/><text x="${x + 8 + Math.max(120, w - 16) / 2}" y="${y + h + 18}"></text></g>` +
      `<g class="bdg tbar"><rect class="bar-track" x="${x + 10}" y="${y + h + 5}" width="${w - 20}" height="5" rx="2.5"/><rect class="bar-fill" x="${x + 10}" y="${y + h + 5}" width="0" height="5" rx="2.5"/></g>`;
    ov.appendChild(dg);
    deco[n.id] = {g: dg, ring: dg.querySelector('.ring'), cnt: dg.querySelector('.cnt'), ok: dg.querySelector('.ok'), bad: dg.querySelector('.bad'), att: dg.querySelector('.att'), note: dg.querySelector('.note'), tbar: dg.querySelector('.tbar'), fill: dg.querySelector('.bar-fill'), box: {x, y, w, h}};
    if (!n.region && o.onNode) g.addEventListener('click', () => o.onNode(n.id));
  }
  return {wf, svg, G, el, edgeEl, labelEl, deco, trace};
}

function applyFrame(D, step, prev, o = {}) {
  const anim = !!o.anim, speed = o.speed || 1, f = step.frame;
  const {svg, G, el, edgeEl, labelEl, deco} = D;
  svg.classList.toggle('noanim', !anim);
  // nodes and regions
  const order = new Map(step.shown.map((id, i) => [id, i]));
  for (const n of G.nodes.values()) {
    const g = el(n.id); if (!g) continue;
    const s = f.node[n.id], on = !!(s && s.n);
    g.classList.toggle('rv-off', !on);
    g.classList.toggle('rv-pass', on && !n.region && s.st === 'pass');
    g.classList.toggle('rv-cancel', on && s.st === 'cancel');
    g.classList.remove('rv-pop');
    if (anim && on && !(prev?.node[n.id]?.n) && !n.region) { g.style.animationDelay = ((order.has(n.id) ? 0.2 * order.get(n.id) + 0.15 : 0) / speed) + 's'; void g.getBBox(); g.classList.add('rv-pop'); }
    const d = deco[n.id]; if (!d) continue;
    if (d.ring) { d.ring.setAttribute('class', 'ring' + (on ? (s.st === 'run' ? ' run' : s.st === 'fail' ? ' fail' : s.st === 'cancel' ? ' cancel' : '') : ''));
      if (anim && on && s.flash) { void d.ring.getBBox(); d.ring.classList.add('flash'); } }
    const cnt = on ? (n.region ? s.n : s.n) : 0;
    d.cnt.classList.toggle('on', cnt > 1); d.cnt.querySelector('text').textContent = '×' + cnt;
    d.ok.classList.toggle('on', on && !n.region && s.st === 'done' && n.kind !== 'start');
    d.bad.classList.toggle('on', on && s.st === 'fail');
    d.att.classList.toggle('on', on && s.att > 1); d.att.querySelector('text').textContent = `attempt ${s?.att || ''}`;
    d.note.classList.toggle('on', on && !!s.note && n.kind === 'unknown'); d.note.querySelector('text').textContent = s?.note ? `${s.note} · behind this call` : '';
    if (cnt > 1 && d.ok.classList.contains('on')) d.cnt.setAttribute('transform', 'translate(-16 0)'); else d.cnt.removeAttribute('transform');
  }
  // edges
    G.edges.forEach((e, i) => {
    const on = !!f.edge[i];
    edgeEl[i]?.classList.toggle('rv-off', !on); labelEl[i]?.classList.toggle('rv-off', !on);
    edgeEl[i]?.classList.toggle('rv-on', on);
  });
  D.trace.replaceChildren();
  if (anim && !reduced) step.drawn.forEach((i, k) => {
    const p = edgeEl[i]?.querySelector('.e'); if (!p) return;
    const len = p.getTotalLength(), t = document.createElementNS(NS, 'path');
    t.setAttribute('d', p.getAttribute('d')); t.setAttribute('class', 'trace');
    t.style.setProperty('--len', len); t.style.setProperty('--del', (0.22 * k / speed) + 's'); t.style.setProperty('--dur', (0.55 / speed) + 's');
    D.trace.appendChild(t);
  });
}
function timersAt(D, f, t) {
  for (const d of Object.values(D.deco)) d.tbar.classList.remove('on');
  for (const tm of f.timers) {
    const d = D.deco[tm.node]; if (!d) continue;
    d.tbar.classList.add('on'); d.fill.setAttribute('width', Math.max(0, Math.min(1, (t - tm.start) / tm.dur)) * (d.box.w - 20));
  }
}

/* ---------- handing a run between pages: gzip + base64url in the URL ---------- */
const b64url = u8 => { let s = ''; for (let i = 0; i < u8.length; i += 0x8000) s += String.fromCharCode(...u8.subarray(i, i + 0x8000)); return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, ''); };
const unb64url = s => Uint8Array.from(atob(s.replace(/-/g, '+').replace(/_/g, '/')), c => c.charCodeAt(0));
async function gz(str) { const buf = await new Response(new Blob([str]).stream().pipeThrough(new CompressionStream('gzip'))).arrayBuffer(); return b64url(new Uint8Array(buf)); }
async function ungz(s) { return await new Response(new Blob([unb64url(s)]).stream().pipeThrough(new DecompressionStream('gzip'))).text(); }

/* ---------- the simulator's server ---------- */
class ApiError extends Error { constructor(message, status) { super(message); this.status = status; } }
async function api(path, body) {
  const init = body === undefined ? {credentials: 'same-origin'} : {method: 'POST', credentials: 'same-origin', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body)};
  let r;
  try { r = await fetch('api/' + path, init); } catch (e) { throw new ApiError('The simulator does not answer: is it still running?', 0); }
  const j = await r.json().catch(() => ({error: `${r.status} ${r.statusText}`}));
  if (!r.ok) throw new ApiError(j.error || r.statusText, r.status);
  return j;
}
const NO_SESSION = 'This page has no session with the simulator. Open the address it printed when it started: it ends in ?token=…';

/* Diagrams come from the server as the tool wrote them: the drawing, with its positioned graph in the metadata. */
const DIAGRAMS = {};
function diagramOf(type) {
  if (!(type in DIAGRAMS)) DIAGRAMS[type] = fetch(`api/diagrams/${encodeURIComponent(type)}.svg`, {credentials: 'same-origin'})
    .then(r => r.ok ? r.text() : null).then(t => t && parseDiagram(t)).catch(() => null);
  return DIAGRAMS[type];
}
function parseDiagram(text) {
  const doc = new DOMParser().parseFromString(text, 'image/svg+xml');
  const el = doc.getElementsByTagNameNS('urn:durable-atlas:svg-diagram:1', 'layout')[0];
  if (!el) return null;
  const layout = JSON.parse(el.textContent);
  const svg = text.replace(/<\?xml[^>]*>\s*/, '').replace(/<metadata>[\s\S]*?<\/metadata>\s*/, '');
  return {svg, layout};
}
const NO_GRAPH = graphOf({nodes: [], edges: [], regions: []});

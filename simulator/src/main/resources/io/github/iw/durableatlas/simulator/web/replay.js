/* Durable Atlas · Replay. Walks a history over its workflow's diagram, step by step. The histories
   come from the runs the simulator kept in this session (group "This session"), or from a file. */
'use strict';

/* ---------- mounting and drawing ---------- */
let D = null, R = null, H = null;      // diagram, replay, history
let cur = 0, playing = false, speed = 1, zoom = 0, gen = 0, filterNode = null;

function render(anim) {
  if (!R || !R.steps.length) return;
  const step = R.steps[cur], f = step.frame, prev = anim && cur > 0 ? R.steps[cur - 1].frame : null;
  applyFrame(D, step, prev, {anim, speed});
  timersAt(D, f, f.clock);
  const c = $('#cap'); c.className = 'cap' + (step.tone ? ' tone-' + step.tone : '');
  $('#capn').textContent = `${cur + 1} / ${R.steps.length}`;
  $('#capt').innerHTML = step.cap + (step.sub ? `<span class="s">${esc(step.sub)}</span>` : '');
  status(f.status); clock(f.clock);
  $('#scrub').value = cur;
  [...$('#ticks').children].forEach((t, i) => t.classList.toggle('past', i <= cur));
  const lastEv = Math.max(...step.evIds, ...step.tail);
  for (const li of $('#evlist').children) {
    const id = +li.dataset.id;
    li.classList.toggle('now', step.evIds.includes(id));
    li.classList.toggle('future', id > lastEv);
  }
  if (follow) { scrollList(); if (step.focus) camera(step.focus); }
}
function status(s) {
  const p = $('#status'), map = {running: ['run', 'Running'], completed: ['ok', 'Completed'], failed: ['bad', 'Failed'], continuedAsNew: ['can', 'Continued as new'], timedout: ['bad', 'Timed out'], terminated: ['bad', 'Terminated'], canceled: ['bad', 'Cancelled']};
  const [c, t] = map[s] || ['', s || '—']; p.className = 'pill ' + c; p.querySelector('span').textContent = t;
}
function clock(t) {
  const d = new Date(t);
  const ds = d.toLocaleDateString('en-GB', {day: 'numeric', month: 'short', year: 'numeric', timeZone: 'UTC'});
  const ts = d.toISOString().slice(11, 23);
  $('#clock').innerHTML = `<b>${ds} ${ts}</b> UTC · T+${esc(human(t - R.t0) || '0 s')}`;
}
function camera(id) {
  const d = D.deco[id]; if (!d) return;
  const sh = $('#sheet'), sc = D.svg.getBoundingClientRect().width / D.svg.viewBox.baseVal.width;
  const x = (d.box.x + 16) * sc, y = (d.box.y + 16) * sc, w = d.box.w * sc, h = d.box.h * sc;
  const pad = 40;
  if (x < sh.scrollLeft + pad || x + w > sh.scrollLeft + sh.clientWidth - pad || y < sh.scrollTop + pad || y + h > sh.scrollTop + sh.clientHeight - pad)
    sh.scrollTo({left: Math.max(0, x + w / 2 - sh.clientWidth / 2), top: Math.max(0, y + h / 2 - sh.clientHeight / 2), behavior: reduced ? 'auto' : 'smooth'});
}
function scrollList() {
  const box = $('#evlist'), li = box.querySelector('li.now'); if (!li || li.offsetParent === null) return;
  const top = li.offsetTop - box.offsetTop, bot = top + li.offsetHeight;
  if (top < box.scrollTop + 30 || bot > box.scrollTop + box.clientHeight - 30) box.scrollTop = Math.max(0, top - box.clientHeight / 3);
}
function fit() {
  if (!D) return;
  const w = D.svg.viewBox.baseVal.width, avail = $('#sheet').clientWidth;
  const z = zoom || Math.max(0.5, Math.min(1, avail / w));
  D.svg.style.width = (w * z) + 'px';
}

/* ---------- playing ---------- */
const sleep = ms => new Promise(r => setTimeout(r, ms));
async function interlude(from, to, token) {
  const box = $('#interlude'), dur = (reduced ? 500 : 1500) / speed, f = R.steps[cur].frame;
  box.textContent = `⏩ ${durWords((to - from) / 1000)} pass`; box.classList.add('on');
  const t0 = performance.now();
  await new Promise(res => {
    const tick = now => {
      if (token !== gen) return res();
      const k = Math.min(1, (now - t0) / dur), e = k < .5 ? 2 * k * k : 1 - (-2 * k + 2) ** 2 / 2, t = from + (to - from) * e;
      clock(t); timersAt(D, f, t);
      if (k < 1) requestAnimationFrame(tick); else res();
    };
    requestAnimationFrame(tick);
  });
  await sleep(250 / speed);
  box.classList.remove('on');
}
async function forward(token) {
  if (!R || cur >= R.steps.length - 1) return false;
  const a = R.steps[cur], b = R.steps[cur + 1];
  if (b.time - a.time > 60000) await interlude(a.time, b.time, token);
  if (token !== gen) return false;
  cur++; render(true); return true;
}
async function play() {
  if (!R) return;
  if (cur >= R.steps.length - 1) { cur = 0; render(false); await sleep(400); }
  playing = true; setPlayIcon(); const token = ++gen;
  while (playing && token === gen) {
    if (!(await forward(token))) break;
    const s = R.steps[cur];
    await sleep((1300 + 220 * Math.max(0, s.drawn.length - 1)) / speed);
  }
  if (token === gen) { playing = false; setPlayIcon(); }
}
function pause() { playing = false; gen++; $('#interlude').classList.remove('on'); setPlayIcon(); }
function seek(k, anim) { if (!R) return; pause(); cur = Math.max(0, Math.min(R.steps.length - 1, k)); render(!!anim); }
function setPlayIcon() { $('#i-play').hidden = playing; $('#i-pause').hidden = !playing; $('#b-play').setAttribute('aria-label', playing ? 'Pause' : 'Play'); }

/* ---------- events list ---------- */
const EV_NAMES = {WorkflowTaskScheduled: 'Workflow task scheduled', WorkflowTaskStarted: 'Workflow task started', WorkflowTaskCompleted: 'Workflow task completed'};
const humanType = t => EV_NAMES[t] || t.replace('Canceled', 'Cancelled').replace(/([a-z])([A-Z])/g, '$1 $2').replace(/^(\w)(.*)$/, (_, a, b) => a + b.toLowerCase());
function subject(e) {
  const a = e.a;
  return a.activityType?.name || (a.markerName ? a.markerName + (a.markerName === 'LocalActivity' ? ' · ' + val(a.details?.type) : a.markerName === 'Version' ? ' · ' + val(a.details?.changeId) : '') : '') ||
    a.signalName && (a.workflowExecution?.workflowId ? `${a.signalName} → ${a.workflowExecution.workflowId}` : a.signalName) ||
    (a.workflowType?.name && (a.workflowId ? `${a.workflowType.name} · ${a.workflowId}` : a.workflowType.name)) ||
    (a.workflowExecution?.workflowId) || (a.operation && `${a.service}.${a.operation}`) ||
    (a.startToFireTimeout && human(secs(a.startToFireTimeout) * 1000)) || a.acceptedRequest?.input?.name || '';
}
function buildList() {
  const ol = $('#evlist'); ol.replaceChildren();
  for (const e of H.events) {
    const li = document.createElement('li'), wft = /^WorkflowTask/.test(e.type), fl = R.evFlag[e.id];
    li.dataset.id = e.id; if (wft) li.className = 'wft';
    li.innerHTML = `<button class="ev" type="button"><span class="id">${e.id}</span><span class="tm">+${esc(human(e.time - R.t0) || '0 s')}</span><span class="ty"><b>${esc(humanType(e.type))}</b> <span>${esc(subject(e))}</span>${fl === 'u' ? '<em class="u">no node</em>' : fl === 'f' ? '<em class="f">failure</em>' : fl === 'r' ? '<em class="r">retry</em>' : ''}</span></button><button class="more" type="button" aria-expanded="false" aria-label="Details of event ${e.id}">›</button><div class="det" hidden></div>`;
    li.querySelector('.ev').addEventListener('click', () => seek(R.evStep[e.id] ?? 0, false));
    li.querySelector('.more').addEventListener('click', ev => {
      const b = ev.currentTarget, det = li.querySelector('.det'), open = b.getAttribute('aria-expanded') !== 'true';
      b.setAttribute('aria-expanded', open); det.hidden = !open;
      if (open && !det.innerHTML) det.innerHTML = `<dl><dt>time</dt><dd>${esc(e.iso)}</dd>${R.evNode[e.id] ? `<dt>node</dt><dd>${esc(D.G.nm(R.evNode[e.id]))} <span style="color:var(--muted)">${esc(R.evNode[e.id])}</span></dd>` : ''}</dl><pre>${esc(JSON.stringify(decodeAll(e.a), null, 2))}</pre>`;
    });
    ol.appendChild(li);
  }
  $('#evcount').textContent = `${H.events.length}`;
  const u = $('#unm');
  u.hidden = !R.unm.length;
  u.innerHTML = R.unm.length ? `<b>${R.unm.length} event${R.unm.length > 1 ? 's' : ''} with no node of their own.</b> ` + R.unm.map(x => `<button type="button" data-ev="${x.id}">#${x.id} ${esc(x.name)}</button>${x.behind ? ` may lie behind <i>${esc(D.G.nm(x.behind))}</i>` : ''}`).join('; ') + '. The diagram cannot tell more, because the call is chosen at run time.' : '';
  u.querySelectorAll('[data-ev]').forEach(b => b.addEventListener('click', () => seek(R.evStep[+b.dataset.ev], false)));
}
function setFilter(id) {
  if (!R) return;
  filterNode = id === filterNode ? null : id;
  const ids = new Set(Object.entries(R.evNode).filter(([, n]) => n === filterNode).map(([k]) => +k));
  for (const li of $('#evlist').children) li.classList.toggle('filtered', !!filterNode && !ids.has(+li.dataset.id));
  $('#filter').hidden = !filterNode;
  if (filterNode) $('#ftext').innerHTML = `Events of <b>${esc(D.G.nm(filterNode))}</b> · ${ids.size}`;
  D.svg.querySelectorAll('.sel').forEach(x => x.remove());
  if (filterNode && D.deco[filterNode]) { const b = D.deco[filterNode].box, r = document.createElementNS(NS, 'rect'); r.setAttribute('class', 'sel'); r.setAttribute('x', b.x - 11); r.setAttribute('y', b.y - 11); r.setAttribute('width', b.w + 22); r.setAttribute('height', b.h + 22); r.setAttribute('rx', 16); D.deco[filterNode].g.appendChild(r); }
}

/* ---------- loading ---------- */
function clear(message) {
  pause(); D = null; R = null; H = null;
  $('#svgbox').innerHTML = ''; $('#evlist').replaceChildren(); $('#evcount').textContent = ''; $('#unm').hidden = true; $('#ticks').replaceChildren();
  $('#scrub').max = 0; $('#capn').textContent = ''; $('#capt').textContent = message; $('#rel').hidden = true; status(''); $('#clock').textContent = '';
}
async function load(name, json) {
  pause();
  let events; try { events = normalise(json); } catch (err) { return err.message; }
  if (events[0].type !== 'WorkflowExecutionStarted') return 'The first event is not a WorkflowExecutionStarted event.';
  const wf = events[0].a?.workflowType?.name;
  const d = await diagramOf(wf);
  if (!d) {
    clear('');
    $('#svgbox').innerHTML = `<div class="nodiag">There is no diagram of <b>${esc(wf || 'this workflow type')}</b>. Start the simulator with <code>--diagrams</code> and the directory where <code>durable-atlas run</code> wrote its diagrams.</div>`;
    return `${name}: no diagram of ${wf || 'its workflow type'}.`;
  }
  H = {name, events, wf};
  D = attachDiagram($('#svgbox'), d, wf, {ghost, onNode: setFilter}); fit();
  R = walk(events, D.G, wf);
  filterNode = null; $('#filter').hidden = true;
  buildList();
  const ticks = $('#ticks'); ticks.replaceChildren(...R.steps.map(s => { const i = document.createElement('i'); i.className = s.kind ? 'k-' + s.kind : ''; return i; }));
  $('#scrub').max = R.steps.length - 1;
  cur = 0; render(false);
  $('#capt').innerHTML = `${esc(name)}: ${events.length} events, ${R.steps.length} steps. Press <b>Play</b> or <b>Space</b> to replay it; <b>←</b> and <b>→</b> step.`;
  return null;
}

/* Where the histories come from: the runs kept in this session (fetched when chosen), or files. */
const SOURCES = {};
function addSource(key, source, group) {
  SOURCES[key] = source;
  const sel = $('#pick'); let og = [...sel.querySelectorAll('optgroup')].find(g => g.label === group);
  if (!og) { og = document.createElement('optgroup'); og.label = group; sel.appendChild(og); }
  let o = [...sel.options].find(x => x.value === key);
  if (!o) { o = document.createElement('option'); o.value = key; og.appendChild(o); }
  o.textContent = source.label;
}
async function choose(key) {
  const s = SOURCES[key]; if (!s) return;
  $('#pick').value = key;
  if (s.result) wanted.add(s.result);
  let json = s.json;
  if (!json) {
    try { json = s.json = await api(`results/${encodeURIComponent(s.result)}/histories/${encodeURIComponent(s.run.key)}.json`); }
    catch (e) { clear(e.status === 401 ? NO_SESSION : `The history of ${s.label} could not be fetched: ${e.message}`); return; }
  }
  const err = await load(s.label, json); if (err) $('#capt').textContent = err;
  relations(s);
}
/* A session's run says whose child it is and which children it started: each is one click away. */
function relations(s) {
  const box = $('#rel');
  if (!s.result) { box.hidden = true; return; }
  const runs = RESULTS[s.result]?.runs || [];
  const key = r => `run:${s.result}:${r.key}`, link = r => `<button type="button" data-k="${esc(key(r))}">${esc(r.role === 'main' ? `${r.type} ${r.key}` : r.workflowId)}</button>`;
  const parent = runs.find(r => r.key === s.run.parentKey);
  const children = runs.filter(r => r.parentKey === s.run.key && r.role === 'child');
  const runsOfMain = s.run.role === 'main' ? runs.filter(r => r.role === 'main' && r.key !== s.run.key) : [];
  const parts = [];
  if (parent) parts.push(`Child of ${link(parent)}`);
  if (children.length) parts.push(`Started ${children.map(link).join(', ')}`);
  if (runsOfMain.length) parts.push(`Other runs: ${runsOfMain.map(link).join(', ')}`);
  box.innerHTML = parts.join('<span aria-hidden="true">·</span>');
  box.hidden = !parts.length;
  box.querySelectorAll('[data-k]').forEach(b => b.addEventListener('click', () => choose(b.dataset.k)));
}
const RESULTS = {};
const GROUP = 'This session';
async function loadSession() {
  let list;
  try { list = await api('results'); } catch (e) { return e; }
  const sel = $('#pick'), chosen = sel.value;
  [...sel.querySelectorAll('optgroup')].filter(g => g.label === GROUP).forEach(g => g.remove());
  for (const k of Object.keys(SOURCES)) if (k.startsWith('run:')) delete SOURCES[k];
  for (const res of list) {
    if (res.superseded && !wanted.has(res.id)) continue;
    RESULTS[res.id] = res;
    const ending = {waiting: 'waiting', ended: 'ended', 'ended-early': 'ended early', mismatch: 'does not fit', stuck: 'stuck'}[res.status] || res.status;
    for (const run of res.runs.filter(r => r.role !== 'stand-in')) {
      const depth = run.role === 'main' ? 0 : 1;
      const n = run.key.split('.').pop();
      const what = run.role === 'main' ? `${run.type} ${run.workflowId}${n !== '1' ? ' · run ' + n : ''} · ${res.actions} actions, ${ending}` : `${run.type} ${run.workflowId}`;
      addSource(`run:${res.id}:${run.key}`, {label: `${res.id} ${depth ? '  ↳ ' : ''}${what}`, result: res.id, run}, GROUP);
    }
  }
  if (chosen && SOURCES[chosen]) sel.value = chosen;
  return null;
}
const wanted = new Set();
$('#pick').addEventListener('change', e => choose(e.target.value));

/* ---------- controls ---------- */
let ghost = false, follow = true;
$('#b-play').addEventListener('click', () => playing ? pause() : play());
$('#b-next').addEventListener('click', async () => { pause(); const t = ++gen; await forward(t); });
$('#b-prev').addEventListener('click', () => seek(cur - 1));
$('#b-first').addEventListener('click', () => seek(0));
$('#b-last').addEventListener('click', () => R && seek(R.steps.length - 1));
$('#scrub').addEventListener('input', e => seek(+e.target.value));
document.querySelectorAll('[data-speed]').forEach(b => b.addEventListener('click', () => { speed = +b.dataset.speed; document.querySelectorAll('[data-speed]').forEach(x => x.setAttribute('aria-pressed', x === b)); }));
document.querySelectorAll('[data-ghost]').forEach(b => b.addEventListener('click', () => { ghost = b.dataset.ghost === '1'; D?.svg.classList.toggle('ghost', ghost); document.querySelectorAll('[data-ghost]').forEach(x => x.setAttribute('aria-pressed', x === b)); }));
$('#follow').addEventListener('change', e => { follow = e.target.checked; });
$('#wft').addEventListener('change', e => document.body.classList.toggle('show-wft', e.target.checked));
$('#fclear').addEventListener('click', () => setFilter(filterNode));
const curZ = () => D.svg.getBoundingClientRect().width / D.svg.viewBox.baseVal.width;
$('#zin').addEventListener('click', () => { if (!D) return; zoom = Math.min(2, (zoom || curZ()) * 1.2); fit(); });
$('#zout').addEventListener('click', () => { if (!D) return; zoom = Math.max(0.3, (zoom || curZ()) / 1.2); fit(); });
$('#zfit').addEventListener('click', () => { zoom = 0; fit(); });
new ResizeObserver(() => { if (!zoom) fit(); }).observe($('#sheet'));
document.addEventListener('keydown', e => {
  if (e.target.closest('input[type=text],textarea,select,dialog') || e.metaKey || e.ctrlKey || e.altKey) return;
  if (e.key === ' ' && !e.target.closest('button')) { e.preventDefault(); playing ? pause() : play(); }
  else if (e.key === 'ArrowRight' && e.target.id !== 'scrub') { e.preventDefault(); $('#b-next').click(); }
  else if (e.key === 'ArrowLeft' && e.target.id !== 'scrub') { e.preventDefault(); seek(cur - 1); }
  else if (e.key === 'Home') seek(0); else if (e.key === 'End' && R) seek(R.steps.length - 1);
});
// Runs made in the other page since this one opened join the list when it comes back into view.
document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'visible') loadSession(); });

/* ---------- open a history ---------- */
const dlg = $('#dlg');
$('#open').addEventListener('click', () => { $('#perr').textContent = ''; dlg.showModal(); $('#paste').focus(); });
$('#pfile').addEventListener('change', async e => { const f = e.target.files[0]; if (f) $('#paste').value = await f.text(); });
$('#pload').addEventListener('click', async e => {
  e.preventDefault();
  let json; try { json = JSON.parse($('#paste').value); } catch (err) { $('#perr').textContent = 'That is not JSON: ' + err.message; return; }
  let first; try { first = normalise(json)[0]; } catch (err) { $('#perr').textContent = err.message; return; }
  const key = 'file:' + Date.now(), label = `${first?.a?.workflowType?.name || 'History'} · opened ${new Date().toLocaleTimeString('en-GB', {hour: '2-digit', minute: '2-digit'})}`;
  const err = await load(label, json); if (err) { $('#perr').textContent = err; return; }
  addSource(key, {label, json}, 'Opened here'); $('#pick').value = key; $('#rel').hidden = true; dlg.close();
});

/* ---------- start: #result=<id>&run=<key> opens a kept run, as the steps page's "Replay this run" does ---------- */
(async () => {
  const p = new URLSearchParams(location.hash.slice(1)), id = p.get('result'), key = p.get('run');
  if (id) wanted.add(id);
  const failed = await loadSession();
  if (failed) { clear(failed.status === 401 ? NO_SESSION : failed.message); return; }
  let start = Object.keys(SOURCES)[0];
  if (id) {
    const res = RESULTS[id];
    if (!res) { clear(`The run ${id} is no longer kept: the simulator keeps the latest results only, and none from before it started again. Choose another, or open a history from a file.`); return; }
    start = SOURCES[`run:${id}:${key}`] ? `run:${id}:${key}` : `run:${id}:${res.runs.find(r => r.role === 'main')?.key}`;
    $('#back').hidden = false;
    // Back to the steps that made this run, even when this page was opened on its own.
    api(`results/${encodeURIComponent(id)}/scenario`).then(async s => { $('#back').href = './#s=' + await gz(JSON.stringify(s)); }).catch(() => {});
  }
  if (!start) { clear('No run in this session yet. Step through a workflow first, or open a history from a file.'); return; }
  await choose(start);
})();

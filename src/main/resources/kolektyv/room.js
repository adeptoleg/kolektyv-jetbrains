// Room of one task (Kolektyv plugin tab). Data comes only from the plugin (window.kolektyv.receive); every text of
// the server goes into the DOM through textContent / createTextNode, never as HTML. Actions go back through
// window.kolektyvPost (the bridge the plugin defines after the load); nothing here talks to the network.
(function () {
  'use strict';
  var $ = function (id) { return document.getElementById(id); };
  var T = {};
  var MAX = 1000;
  var card = null;
  var ready = false;
  var queue = [];
  var waiting = {};     // path -> [img] while the plugin reads the image
  var questionDrafts = {};
  var SVG = 'http://www.w3.org/2000/svg';

  function post(msg) {
    var s = JSON.stringify(msg);
    if (ready && window.kolektyvPost) window.kolektyvPost(s); else queue.push(s);
  }
  window.kolektyvBridgeReady = function () {
    ready = true;
    queue.splice(0).forEach(function (s) { window.kolektyvPost(s); });
  };

  function el(tag, cls, text) {
    var e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text != null) e.textContent = String(text);
    return e;
  }
  function t(key) { return T[key] || key; }

  // ---- text segments: plain text, file paths, project images; URLs and `code` inside text ----
  var URL_RE = /https?:\/\/[^\s<>"'`]+/g;
  function textNodes(parent, s) {
    var parts = s.split('`');
    parts.forEach(function (part, i) {
      if (i % 2 === 1 && i < parts.length - 1) { parent.appendChild(el('code', null, part)); return; }
      if (i % 2 === 1) part = '`' + part;          // an unclosed backtick stays text
      var at = 0, m;
      URL_RE.lastIndex = 0;
      while ((m = URL_RE.exec(part)) !== null) {
        if (m.index > at) parent.appendChild(document.createTextNode(part.slice(at, m.index)));
        var url = m[0].replace(/[).,;:!?]+$/, '');
        var a = el('a', null, url);
        a.title = url;
        a.addEventListener('click', (function (u) { return function (e) { e.preventDefault(); post({op: 'url', url: u}); }; })(url));
        parent.appendChild(a);
        at = m.index + url.length;
        URL_RE.lastIndex = at;
      }
      if (at < part.length) parent.appendChild(document.createTextNode(part.slice(at)));
    });
  }

  function segments(parent, segs) {
    (segs || []).forEach(function (s) {
      if (s.t === 'path') {
        var a = el('a', null, s.v);
        a.title = s.path + (s.line ? ':' + s.line : '');
        a.addEventListener('click', function (e) { e.preventDefault(); post({op: 'open', path: s.path, line: s.line || null}); });
        parent.appendChild(a);
      } else if (s.t === 'image') {
        var link = el('a', null, s.v);
        link.addEventListener('click', function (e) { e.preventDefault(); post({op: 'open', path: s.path, line: null}); });
        parent.appendChild(link);
        parent.appendChild(image(s.path));
      } else {
        textNodes(parent, s.v || '');
      }
    });
  }

  // Images: the plugin sends each as a data: URI on request. Memory is bounded: at most MAX_IMAGES previews hold their
  // data at once and the cache holds only the data of shown previews, at most IMAGE_BYTES in all; an older preview is
  // unloaded (a click loads it again) and a preview whose feed row or question is gone gives its data back.
  var MAX_IMAGES = 24;
  var IMAGE_BYTES = 48 * 1024 * 1024;
  var cache = {};       // path -> {data, refs}
  var cacheBytes = 0;
  var loaded = [];      // previews that hold data, oldest first
  var refused = {};     // path -> true

  function failed() { return el('span', 'error', ' ' + t('room.image_failed')); }

  function image(path) {
    if (refused[path]) return failed();
    var img = el('img', 'thumb unloaded');
    img.alt = path;
    img.dataset.path = path;
    img.addEventListener('click', function () {
      if (img.classList.contains('unloaded')) request(img); else img.classList.toggle('full');
    });
    request(img);
    return img;
  }

  function request(img) {
    var path = img.dataset.path;
    if (cache[path]) { show(img); return; }
    if (waiting[path]) { if (waiting[path].indexOf(img) < 0) waiting[path].push(img); return; }
    waiting[path] = [img];
    post({op: 'image', path: path});
  }

  function show(img) {
    var c = cache[img.dataset.path];
    if (!c || !img.classList.contains('unloaded')) return;
    img.src = c.data;
    img.classList.remove('unloaded');
    c.refs++;
    loaded.push(img);
    trimImages();
  }

  function unload(img) {
    if (img.classList.contains('unloaded')) return;
    img.removeAttribute('src');
    img.classList.add('unloaded');
    img.classList.remove('full');
    var path = img.dataset.path, c = cache[path];
    if (c && --c.refs <= 0) { cacheBytes -= c.data.length; delete cache[path]; }
  }

  /** Gives back the data of previews that left the page, then unloads the oldest ones over the limits. */
  function trimImages() {
    var kept = [];
    loaded.forEach(function (img) { if (img.isConnected) kept.push(img); else unload(img); });
    loaded = kept;
    while (loaded.length > 1 && (loaded.length > MAX_IMAGES || cacheBytes > IMAGE_BYTES)) unload(loaded.shift());
  }

  function onImage(path, data) {
    // an answer nobody waits for (asked before a reset) changes nothing, not even the refused list
    var list = waiting[path];
    if (!list) return;
    delete waiting[path];
    if (!(typeof data === 'string' && data.indexOf('data:image/') === 0)) {
      refused[path] = true;
      list.forEach(function (img) { if (img.isConnected) img.replaceWith(failed()); });
      return;
    }
    if (!cache[path]) { cache[path] = {data: data, refs: 0}; cacheBytes += data.length; }
    list.forEach(function (img) { if (img.isConnected) show(img); });
    var c = cache[path];
    if (c && c.refs <= 0) { cacheBytes -= c.data.length; delete cache[path]; }
  }

  // ---- card ----
  function decisionButton(d) {
    var b = el('button', null, d.label);
    b.disabled = !d.enabled;
    if (d.why) b.title = d.why;
    b.addEventListener('click', function () { post({op: 'decide', key: d.key, decision: d.decision}); });
    return b;
  }

  function renderCard(c) {
    var was = card, stick = sticks();
    card = c;
    $('title').textContent = c ? c.title : t('room.loading');
    $('status-chip').textContent = c ? c.statusText || c.status : '';
    $('status-chip').className = c ? tone(c.status) : '';
    $('spend').textContent = c && c.header ? c.header : '';
    var dec = $('decisions');
    dec.replaceChildren();
    // the decision about a plan stands at the plan, not above everything
    if (c && !c.review) c.decisions.forEach(function (d) { dec.appendChild(decisionButton(d)); });
    renderPlan(c);
    renderQuestions(c);
    renderCharts(c);
    // a plan came: who followed the feed sees it; who reads something else keeps the place (#to-plan leads there)
    if (c && c.review && !(was && was.review)) { if (!was || stick) main.scrollTop = 0; }
    else if (stick) main.scrollTop = main.scrollHeight;
    placed();
  }

  /** The same colors as in the lists of the plugin (Tone.of); an unknown status has none. */
  function tone(status) {
    if (/^(running|planning|working|verifying|reviewing|replanning)$/.test(status)) return 'tone-busy';
    if (status === 'done') return 'tone-done';
    if (/^(plan_review|paused|waiting)$/.test(status)) return 'tone-wait';
    if (/^(failed|blocked)$/.test(status)) return 'tone-fail';
    return '';
  }

  // ---- plan: what the user decides on (plan_review), later the steps and how far they are ----
  // What is open stays open across the refreshes: `open` remembers it by key, and the section is rebuilt only when its
  // data changed (so the selection and the place stay too).
  var open = {};
  var planKey = null;

  /** True while the plan is on the screen and the user reads it: new events then never scroll it away. */
  function readsPlan() {
    if (!card) return false;
    var reads = card.review || Object.keys(open).some(function (k) { return open[k] && k.indexOf('run:') === 0 && k !== 'run:all'; });
    return reads && planShown();
  }
  function planShown() { var p = $('plan'); return p.offsetTop + p.offsetHeight > main.scrollTop + 8; }

  /** [box] and a button that opens and closes it; [d] — open until the user says otherwise. */
  function fold(key, d, label, box) {
    var b = el('button', 'fold');
    var mark = el('span', 'mark');
    b.type = 'button';
    b.dataset.k = key;
    b.appendChild(mark);
    b.appendChild(el('span', null, label));
    function paint() {
      var on = key in open ? open[key] : d;
      mark.textContent = on ? '▾' : '▸';
      b.setAttribute('aria-expanded', String(on));
      box.hidden = !on;
      return on;
    }
    var on = paint();
    b.addEventListener('click', function () { open[key] = on = !on; paint(); placed(); });
    return b;
  }

  /** A text with its file links; a long one shows its beginning until the user asks for the rest. */
  function longText(key, segs) {
    var wrap = el('div', 'long');
    var body = el('div', 'body');
    segments(body, segs);
    wrap.appendChild(body);
    var all = body.textContent;
    if (all.length <= 260 && all.split('\n').length <= 4) return wrap;
    var b = el('button', 'more');
    b.type = 'button';
    b.dataset.k = key;
    function paint() {
      body.classList.toggle('clamp', !open[key]);
      b.textContent = t(open[key] ? 'plan.less' : 'plan.more');
      b.setAttribute('aria-expanded', String(!!open[key]));
    }
    paint();
    b.addEventListener('click', function () {
      open[key] = !open[key];
      paint();
      // closed from its end: its beginning can be above the screen by now
      var top = wrap.offsetTop - 60;
      if (!open[key] && top < main.scrollTop) main.scrollTop = Math.max(0, top);
      placed();
    });
    wrap.appendChild(b);
    return wrap;
  }

  /** One named field of a step; nothing for an empty one. */
  function field(box, label, content) {
    if (!content) return;
    var row = el('div', 'field');
    row.appendChild(el('span', 'label', label));
    row.appendChild(content);
    box.appendChild(row);
  }
  function mono(text) { return text ? el('code', null, text) : null; }

  function fileList(files) {
    if (!files || !files.length) return null;
    var box = el('div', 'files');
    files.forEach(function (f) {
      var row = el('div', f.read ? 'file read' : 'file');
      row.appendChild(el('span', 'act', f.action));
      segments(row, [f.path]);
      box.appendChild(row);
    });
    return box;
  }

  function decisionList(list) {
    var box = el('div', 'rules');
    list.forEach(function (d) {
      var row = el('div', 'rule');
      row.appendChild(el('span', 'label', d.id + ' '));
      segments(row, d.text);
      if (d.basis) row.appendChild(el('span', 'basis', d.basis));
      if (d.quote) row.appendChild(el('span', 'label', ' «' + d.quote + '»'));
      box.appendChild(row);
    });
    return box;
  }

  function step(c, n, mode) {
    var row = el('div', 'step' + (n.child ? ' child' : '') + (n.status === 'blocked' ? ' blocked' : ''));
    var body = el('div', 'step-body');
    if (n.goal && n.goal.length) body.appendChild(longText(mode + 'goal:' + n.id, n.goal));
    field(body, t('roadmap.files'), fileList(n.files));
    field(body, t('plan.after'), n.after ? el('span', null, n.after) : null);
    field(body, t('step.check'), mono(n.check));
    field(body, t('step.done_when'), n.doneWhen && n.doneWhen.length ? longText(mode + 'done:' + n.id, n.doneWhen) : null);
    field(body, t('plan.rules'), n.rules ? el('span', null, n.rules) : null);
    var head = el('div', 'step-head');
    var name = n.n + '. ' + n.title;
    head.appendChild(body.childNodes.length ? fold(mode + 'step:' + n.id, c.review, name, body) : el('span', 'name', name));
    // before the approval every step waits: to say it at each one tells nothing
    if (!(c.review && n.status === 'pending')) head.appendChild(el('span', ('state ' + tone(n.status)).trim(), n.statusText || n.status));
    n.decisions.forEach(function (d) { head.appendChild(decisionButton(d)); });
    row.appendChild(head);
    row.appendChild(body);
    return row;
  }

  function part(box, key, d, label, content) {
    box.appendChild(fold(key, d, label, content));
    box.appendChild(content);
  }

  /** What the user should know before the steps: warnings, then what was decided without the user. */
  function brief(box, c, p) {
    if (p.summary) box.appendChild(el('div', 'summary', p.summary.join(' · ')));
    if (p.critic) box.appendChild(el('div', 'note', t('plan.critic')));
    if (p.uncommitted) {
      var note = el('div', 'note');
      if (p.uncommitted.found) {
        note.appendChild(el('div', null, t('plan.uncommitted')));
        p.uncommitted.files.forEach(function (f) { var r = el('div', 'file'); segments(r, [f]); note.appendChild(r); });
        if (p.uncommitted.more) note.appendChild(el('div', null, p.uncommitted.more));
      }
      note.appendChild(el('div', null, p.uncommitted.why));
      box.appendChild(note);
    }
  }

  function about(box, c, p, mode) {
    if (p.undecided && p.undecided.length) part(box, mode + 'undecided', c.review, p.undecidedTitle, decisionList(p.undecided));
    if (p.human && p.human.length) part(box, mode + 'human', false, p.humanTitle, decisionList(p.human));
    if (p.deferred && p.deferred.length) {
      var later = el('div', 'rules');
      p.deferred.forEach(function (d) {
        var row = el('div', 'rule', d.title);
        if (d.why) row.appendChild(el('span', 'label', ' — ' + d.why));
        later.appendChild(row);
      });
      part(box, mode + 'deferred', false, p.deferredTitle, later);
    }
    if ((p.goal && p.goal.length) || p.check) {
      var goal = el('div', 'rules');
      if (p.goal && p.goal.length) { var text = el('div', 'body'); segments(text, p.goal); goal.appendChild(text); }
      field(goal, t('plan.task_check'), mono(p.check));
      part(box, mode + 'task', false, t('plan.task_goal'), goal);
    }
  }

  function renderPlan(c) {
    var box = $('plan');
    var key = c ? JSON.stringify([c.review, c.plan, c.nodes, c.review ? c.decisions : null]) : '';
    if (key === planKey) return;
    planKey = key;
    var active = document.activeElement;
    var focused = active && active.dataset && active.dataset.k;
    var p = (c && c.plan) || {};
    box.className = c && c.review ? 'review' : '';
    if (!c || (!c.review && !c.nodes.length)) { box.replaceChildren(); return; }
    var all = el('div');
    if (c.review) {
      var bar = el('div', 'bar');
      bar.appendChild(el('h2', null, t('plan.title')));
      var buttons = el('div', 'buttons');
      c.decisions.forEach(function (d, i) {
        var b = decisionButton(d);
        if (i === 0) b.className = 'primary';
        buttons.appendChild(b);
      });
      bar.appendChild(buttons);
      all.appendChild(bar);
      brief(all, c, p);
      about(all, c, p, 'plan:');
      c.nodes.forEach(function (n) { all.appendChild(step(c, n, 'plan:')); });
    } else {
      var rest = el('div');
      about(rest, c, p, 'run:');
      c.nodes.forEach(function (n) { if (n.status !== 'blocked') rest.appendChild(step(c, n, 'run:')); });
      var h = el('h2');
      h.appendChild(fold('run:all', true, p.progress || '', rest));
      all.appendChild(h);
      // a step that waits for the user is never hidden with the others
      c.nodes.forEach(function (n) { if (n.status === 'blocked') all.appendChild(step(c, n, 'run:')); });
      all.appendChild(rest);
    }
    box.replaceChildren(all);
    if (focused) box.querySelectorAll('button[data-k]').forEach(function (b) { if (b.dataset.k === focused) b.focus(); });
  }

  // Questions are updated in place while the same questions are open, so a textarea being edited keeps its text, its
  // caret and its selection across the 5 s refreshes; a new or closed question rebuilds the list, keeping the drafts
  // and the caret of the focused answer.
  var shownQuestions = '';   // ids of the rendered questions
  var questionViews = {};    // id -> {body, bodyKey, area, button}

  function questionBody(view, q) {
    var key = JSON.stringify(q.body) + '|' + q.askedBy;
    if (view.bodyKey === key) return;
    view.bodyKey = key;
    view.body.replaceChildren(el('span', 'who', q.askedBy + ': '));
    segments(view.body, q.body);
  }

  function renderQuestions(c) {
    var box = $('questions');
    var qs = c ? c.questions : [];
    var ids = qs.map(function (q) { return q.id; }).join(',');
    if (ids === shownQuestions && ids !== '') {
      qs.forEach(function (q) {
        var v = questionViews[q.id];
        questionBody(v, q);
        v.area.disabled = !q.enabled;
        v.button.disabled = !q.enabled;
      });
      box.querySelector('h2').textContent = t('room.questions') + ' (' + qs.length + ')';
      trimImages();
      return;
    }
    var active = document.activeElement;
    var focused = active && active.dataset && active.dataset.q ? {id: active.dataset.q, start: active.selectionStart, end: active.selectionEnd} : null;
    box.querySelectorAll('textarea[data-q]').forEach(function (a) { questionDrafts[a.dataset.q] = a.value; });
    box.replaceChildren();
    questionViews = {};
    shownQuestions = ids;
    if (qs.length) box.appendChild(el('h2', null, t('room.questions') + ' (' + qs.length + ')'));
    qs.forEach(function (q) {
      var wrap = el('div', 'question');
      var view = {body: el('div', 'body'), bodyKey: null};
      questionBody(view, q);
      wrap.appendChild(view.body);
      var row = el('div', 'row');
      var area = el('textarea');
      area.rows = 2;
      area.dataset.q = q.id;
      area.placeholder = t('room.answer_hint');
      area.value = questionDrafts[q.id] || '';
      area.disabled = !q.enabled;
      area.addEventListener('input', function () { questionDrafts[q.id] = area.value; });
      var b = el('button', null, t('room.answer'));
      b.disabled = !q.enabled;
      var send = function () { if (area.value.trim()) post({op: 'answer', id: q.id, text: area.value}); };
      b.addEventListener('click', send);
      area.addEventListener('keydown', function (e) { if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) { e.preventDefault(); send(); } });
      row.appendChild(area);
      row.appendChild(b);
      wrap.appendChild(row);
      box.appendChild(wrap);
      view.area = area;
      view.button = b;
      questionViews[q.id] = view;
      if (focused && focused.id === q.id) {
        area.focus();
        if (focused.start != null) area.setSelectionRange(focused.start, focused.end);
      }
    });
    trimImages();
  }

  // ---- charts (SVG, from the card data) ----
  function svg(tag, attrs, text) {
    var e = document.createElementNS(SVG, tag);
    Object.keys(attrs || {}).forEach(function (k) { e.setAttribute(k, String(attrs[k])); });
    if (text != null) e.textContent = String(text);
    return e;
  }

  function figure(caption, node) {
    var f = el('figure');
    f.appendChild(el('figcaption', null, caption));
    f.appendChild(node);
    return f;
  }

  function renderCharts(c) {
    var box = $('charts');
    box.replaceChildren();
    if (!c) return;
    var css = getComputedStyle(document.documentElement);
    var accent = css.getPropertyValue('--accent').trim() || '#3574f0';
    var err = css.getPropertyValue('--error').trim() || '#f75464';
    var line = css.getPropertyValue('--border').trim() || '#43454a';

    // spend against the budget
    var W = 260, H = 34;
    var s = svg('svg', {width: W, height: H, viewBox: '0 0 ' + W + ' ' + H, role: 'img'});
    var budget = typeof c.budget === 'number' && c.budget > 0 ? c.budget : null;
    var share = budget ? Math.min(1, c.spent / budget) : 0;
    s.appendChild(svg('rect', {x: 0, y: 4, width: W, height: 12, rx: 3, fill: 'none', stroke: line}));
    if (budget) s.appendChild(svg('rect', {x: 0, y: 4, width: Math.max(2, W * share), height: 12, rx: 3, fill: share >= 0.9 ? err : accent}));
    s.appendChild(svg('text', {x: 0, y: 30}, budget ? ('$' + c.spent.toFixed(2) + ' / $' + budget.toFixed(2) + ' · ' + Math.round(share * 100) + '%')
      : ('$' + c.spent.toFixed(2) + ' · ' + t('room.budget_none'))));
    box.appendChild(figure(t('room.chart_spend'), s));

    // attempts per node, once there are any
    if (c.nodes.some(function (n) { return n.attempts > 0; })) {
      var max = Math.max.apply(null, c.nodes.map(function (n) { return n.attempts; }).concat([1]));
      var bw = 18, gap = 6, ch = 60;
      var w = c.nodes.length * (bw + gap);
      var a = svg('svg', {width: w, height: ch + 16, viewBox: '0 0 ' + w + ' ' + (ch + 16), role: 'img'});
      c.nodes.forEach(function (n, i) {
        var h = Math.max(2, ch * n.attempts / max);
        var r = svg('rect', {x: i * (bw + gap), y: ch - h, width: bw, height: h, rx: 2,
          fill: n.status === 'blocked' ? err : accent});
        r.appendChild(svg('title', {}, n.n + '. ' + n.title + ' — ' + n.attempts));
        a.appendChild(r);
        a.appendChild(svg('text', {x: i * (bw + gap) + bw / 2, y: ch + 13, 'text-anchor': 'middle'}, n.n));
      });
      box.appendChild(figure(t('room.chart_attempts'), a));
    }
  }

  // ---- feed ----
  var main = null;
  function atBottom() { return main.scrollTop + main.clientHeight >= main.scrollHeight - 8; }
  /** The feed follows its end only for who stands there and does not read the plan. */
  function sticks() { return atBottom() && !readsPlan(); }
  function placed() {
    if (atBottom()) $('newer').hidden = true;
    $('to-plan').hidden = !(card && (card.review || card.nodes.length)) || planShown();
  }

  function addEvents(list) {
    var feed = $('feed');
    var stick = sticks();
    var first = !feed.childElementCount;
    list.forEach(function (e) {
      var row = el('div', 'ev');
      row.appendChild(el('span', 'meta', e.time));
      row.appendChild(el('span', 'kind', e.kind));
      row.appendChild(el('span', 'meta', ' · ' + e.role + ' —'));
      var body = el('span', 'body');
      segments(body, e.body);
      row.appendChild(body);
      feed.appendChild(row);
    });
    while (feed.childElementCount > MAX) feed.removeChild(feed.firstElementChild);
    trimImages();
    if (stick) main.scrollTop = main.scrollHeight;
    else if (list.length && !first && !atBottom()) $('newer').hidden = false;
  }

  // ---- messages from the plugin ----
  function applyTheme(theme) {
    var root = document.documentElement.style;
    Object.keys(theme || {}).forEach(function (k) {
      if (/^[a-z]+$/.test(k) && typeof theme[k] === 'string') root.setProperty('--' + k, theme[k]);
    });
  }

  function setLine(id, text, error) {
    var e = $(id);
    e.textContent = text || '';
    e.classList.toggle('error', !!error);
  }

  window.kolektyv = {
    receive: function (m) {
      if (!m || typeof m.type !== 'string') return;
      switch (m.type) {
        case 'init':
          T = m.texts || {};
          MAX = m.max || MAX;
          applyTheme(m.theme);
          $('send').textContent = t('room.send');
          $('message').placeholder = t('room.message_hint');
          $('feed-title').textContent = t('room.feed');
          $('newer').textContent = t('room.newer');
          $('to-plan').textContent = t('plan.view') + ' ↑';
          if (!card) $('title').textContent = t('room.loading');
          break;
        case 'reset':
          open = {};
          renderCard(null);
          $('feed').replaceChildren();
          trimImages();
          // image answers of the old connection are dropped: a path refused or asked there is asked again
          waiting = {};
          refused = {};
          // the request of the old connection never reports back: the composer is free again
          $('message').disabled = false;
          $('send').disabled = false;
          setLine('status-line', '');
          setLine('action-line', '');
          break;
        case 'card': renderCard(m.card); break;
        case 'events': addEvents(m.events || []); break;
        case 'status': setLine('status-line', m.text, !!m.text); break;
        case 'action': setLine('action-line', m.text, m.error); break;
        case 'sending':
          $('message').disabled = !!m.on;
          $('send').disabled = !!m.on;
          break;
        case 'sent': $('message').value = ''; break;
        case 'answered': delete questionDrafts[m.id]; break;
        case 'image': onImage(m.path, m.data); break;
      }
    }
  };

  function send() {
    var text = $('message').value;
    if (text.trim() && !$('message').disabled) post({op: 'send', text: text});
  }

  document.addEventListener('DOMContentLoaded', function () {
    main = $('main');
    $('send').addEventListener('click', send);
    $('message').addEventListener('keydown', function (e) {
      if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) { e.preventDefault(); send(); }
    });
    main.addEventListener('scroll', placed);
    $('to-plan').addEventListener('click', function () { main.scrollTop = 0; placed(); });
    $('newer').addEventListener('click', function () { main.scrollTop = main.scrollHeight; $('newer').hidden = true; });
    // a click on any other link never navigates the room
    document.addEventListener('click', function (e) { if (e.target.closest && e.target.closest('a')) e.preventDefault(); }, true);
    post({op: 'ready'});
  });
  if (document.readyState !== 'loading') document.dispatchEvent(new Event('DOMContentLoaded'));
})();

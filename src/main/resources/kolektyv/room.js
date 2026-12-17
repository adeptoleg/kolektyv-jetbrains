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
    b.addEventListener('click', function () { post({op: 'decide', key: d.key, decision: d.decision}); });
    return b;
  }

  function renderCard(c) {
    card = c;
    $('title').textContent = c ? c.title : t('room.loading');
    $('status-chip').textContent = c ? c.status : '';
    $('status-chip').className = c ? tone(c.status) : '';
    $('spend').textContent = c && c.header ? c.header : '';
    var dec = $('decisions');
    dec.replaceChildren();
    if (c) c.decisions.forEach(function (d) { dec.appendChild(decisionButton(d)); });
    renderCharts(c);
    renderNodes(c);
    renderQuestions(c);
  }

  /** The same colors as in the lists of the plugin (Tone.of); an unknown status has none. */
  function tone(status) {
    if (/^(running|planning|working|verifying|reviewing|replanning)$/.test(status)) return 'tone-busy';
    if (status === 'done') return 'tone-done';
    if (/^(plan_review|paused|waiting)$/.test(status)) return 'tone-wait';
    if (/^(failed|blocked)$/.test(status)) return 'tone-fail';
    return '';
  }

  function renderNodes(c) {
    var box = $('nodes');
    box.replaceChildren();
    if (!c || !c.nodes.length) return;
    box.appendChild(el('h2', null, c.nodesTitle));
    c.nodes.forEach(function (n) {
      var row = el('div', 'node' + (n.status === 'blocked' ? ' blocked' : ''));
      row.appendChild(el('span', null, n.n + '. ' + n.title));
      row.appendChild(el('span', ('state ' + tone(n.status)).trim(), n.status + ' · ' + n.attempts));
      n.decisions.forEach(function (d) { row.appendChild(decisionButton(d)); });
      box.appendChild(row);
    });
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

    // attempts per node
    if (c.nodes.length) {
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

  function addEvents(list) {
    var feed = $('feed');
    var stick = atBottom();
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
    else if (list.length) $('newer').hidden = false;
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
          if (!card) $('title').textContent = t('room.loading');
          break;
        case 'reset':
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
    main.addEventListener('scroll', function () { if (atBottom()) $('newer').hidden = true; });
    $('newer').addEventListener('click', function () { main.scrollTop = main.scrollHeight; $('newer').hidden = true; });
    // a click on any other link never navigates the room
    document.addEventListener('click', function (e) { if (e.target.closest && e.target.closest('a')) e.preventDefault(); }, true);
    post({op: 'ready'});
  });
  if (document.readyState !== 'loading') document.dispatchEvent(new Event('DOMContentLoaded'));
})();

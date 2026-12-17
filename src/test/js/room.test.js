// Behaviour tests of the room page script (src/main/resources/kolektyv/room.js) without a browser: a minimal DOM,
// enough for the parts the script uses. Run: node src/test/js/room.test.js (RoomScriptTest runs it when node exists).
'use strict';
const fs = require('fs');
const vm = require('vm');
const path = require('path');
const assert = require('assert');

class ClassList {
  constructor(el) { this.el = el; }
  get set() { return new Set(this.el.className.split(/\s+/).filter(Boolean)); }
  write(s) { this.el.className = [...s].join(' '); }
  add(c) { const s = this.set; s.add(c); this.write(s); }
  remove(c) { const s = this.set; s.delete(c); this.write(s); }
  contains(c) { return this.set.has(c); }
  toggle(c, on) { const s = this.set; const v = on === undefined ? !s.has(c) : !!on; v ? s.add(c) : s.delete(c); this.write(s); return v; }
}

class Node {
  constructor(doc) { this.ownerDocument = doc; this.parentNode = null; this.childNodes = []; }
  get isConnected() { let n = this; while (n.parentNode) n = n.parentNode; return n === this.ownerDocument.root; }
  appendChild(c) { if (c.parentNode) c.parentNode.removeChild(c); c.parentNode = this; this.childNodes.push(c); return c; }
  removeChild(c) { const i = this.childNodes.indexOf(c); if (i >= 0) this.childNodes.splice(i, 1); c.parentNode = null; return c; }
  replaceChildren(...cs) { this.childNodes.slice().forEach((c) => this.removeChild(c)); cs.forEach((c) => this.appendChild(c)); }
  replaceWith(n) { const p = this.parentNode; if (!p) return; const i = p.childNodes.indexOf(this); if (n.parentNode) n.parentNode.removeChild(n); p.childNodes[i] = n; n.parentNode = p; this.parentNode = null; }
  get textContent() { return this.childNodes.map((c) => c.textContent).join(''); }
  set textContent(v) { this.replaceChildren(); if (v !== '') this.appendChild(new Text(this.ownerDocument, String(v))); }
}
class Text extends Node { constructor(doc, v) { super(doc); this.data = v; } get textContent() { return this.data; } }

class Element extends Node {
  constructor(doc, tag) {
    super(doc); this.tagName = tag.toUpperCase(); this.className = ''; this.dataset = {}; this.attrs = {}; this.listeners = {};
    this.classList = new ClassList(this); this.disabled = false; this.hidden = false; this.value = ''; this.style = { setProperty() {} };
    this.scrollTop = 0; this.scrollHeight = 0; this.clientHeight = 0; this.selectionStart = 0; this.selectionEnd = 0;
  }
  get id() { return this.attrs.id || ''; }
  setAttribute(k, v) { this.attrs[k] = String(v); }
  removeAttribute(k) { delete this.attrs[k]; }
  get src() { return this.attrs.src || ''; }
  set src(v) { this.attrs.src = v; }
  get firstElementChild() { return this.childNodes.find((c) => c instanceof Element) || null; }
  get childElementCount() { return this.childNodes.filter((c) => c instanceof Element).length; }
  addEventListener(t, f) { (this.listeners[t] = this.listeners[t] || []).push(f); }
  dispatchEvent(e) { (this.listeners[e.type] || []).forEach((f) => f(e)); }
  focus() { this.ownerDocument.activeElement = this; }
  setSelectionRange(a, b) { this.selectionStart = a; this.selectionEnd = b; }
  closest() { return null; }
  all() { const out = []; const walk = (n) => n.childNodes.forEach((c) => { if (c instanceof Element) { out.push(c); walk(c); } }); walk(this); return out; }
  querySelectorAll(sel) {
    const m = /^(\w+)(?:\[data-(\w+)(?:="([^"]*)")?\])?$/.exec(sel);
    return this.all().filter((e) => e.tagName === m[1].toUpperCase() && (!m[2] || (m[2] in e.dataset && (m[3] === undefined || e.dataset[m[2]] === m[3]))));
  }
  querySelector(sel) { return this.querySelectorAll(sel)[0] || null; }
}

function makeDocument(html) {
  const doc = { activeElement: null, readyState: 'complete', listeners: {} };
  doc.root = new Element(doc, 'html');
  doc.documentElement = doc.root;
  doc.createElement = (t) => new Element(doc, t);
  doc.createElementNS = (_, t) => new Element(doc, t);
  doc.createTextNode = (v) => new Text(doc, v);
  doc.getElementById = (id) => doc.root.all().find((e) => e.id === id) || null;
  doc.addEventListener = (t, f) => { (doc.listeners[t] = doc.listeners[t] || []).push(f); };
  doc.dispatchEvent = (e) => { (doc.listeners[e.type] || []).forEach((f) => f(e)); };
  // the elements of room.html the script looks up by id
  for (const id of html.match(/id="[\w-]+"/g).map((s) => s.slice(4, -1))) {
    const tag = /<(\w+)[^>]*id="/.exec(html.slice(html.lastIndexOf('<', html.indexOf(`id="${id}"`))))[1];
    const e = new Element(doc, tag); e.setAttribute('id', id); doc.root.appendChild(e);
  }
  return doc;
}

function load() {
  const dir = path.join(__dirname, '..', '..', 'main', 'resources', 'kolektyv');
  const doc = makeDocument(fs.readFileSync(path.join(dir, 'room.html'), 'utf8'));
  const posted = [];
  const win = {};
  const ctx = { window: win, document: doc, Event: class { constructor(t) { this.type = t; } }, JSON, Math, Object, String, Array, Set,
    setTimeout, getComputedStyle: () => ({ getPropertyValue: () => '' }) };
  vm.createContext(ctx);
  vm.runInContext(fs.readFileSync(path.join(dir, 'room.js'), 'utf8'), ctx);
  win.kolektyvPost = (s) => posted.push(JSON.parse(s));
  win.kolektyvBridgeReady();
  const k = win.kolektyv;
  k.receive({ type: 'init', texts: {}, theme: {}, max: 1000 });
  return { doc, posted, k, $: (id) => doc.getElementById(id) };
}

const event = (id, imgPath) => ({ id, time: '00:00:00', kind: 'k', role: 'r', body: [{ t: 'image', path: imgPath, v: imgPath }] });
const data = (bytes) => 'data:image/png;base64,' + 'A'.repeat(bytes);
const previews = (doc) => doc.root.all().filter((e) => e.tagName === 'IMG');
const loaded = (doc) => previews(doc).filter((e) => !e.classList.contains('unloaded'));
const card = (enabled) => ({ type: 'card', card: { id: 't', title: 'T', status: 'running', header: 'h', spent: 1, budget: 3, decisions: [],
  nodesTitle: 'N', nodes: [], questions: [{ id: 'q1', askedBy: 'w', enabled, body: [{ t: 'text', v: 'Q?' }] }] } });

const tests = {
  'a status has the color of its meaning, an unknown one has none'() {
    const { k, $ } = load();
    const shown = (status) => {
      const c = card(true);
      c.card.status = status;
      c.card.nodes = [{ n: 1, title: 'A', status, attempts: 1, decisions: [] }];
      k.receive(c);
      return $('status-chip').className;
    };
    assert.deepStrictEqual(['running', 'done', 'plan_review', 'failed', 'draft', 'x tone-done'].map(shown), ['tone-busy', 'tone-done', 'tone-wait', 'tone-fail', '', '']);
  },
  'at most 24 previews hold data, older ones unload and load again on click'() {
    const { doc, posted, k } = load();
    k.receive({ type: 'events', events: Array.from({ length: 30 }, (_, i) => event(i + 1, `img/${i}.png`)) });
    assert.strictEqual(posted.filter((p) => p.op === 'image').length, 30);
    for (let i = 0; i < 30; i++) k.receive({ type: 'image', path: `img/${i}.png`, data: data(10) });
    assert.strictEqual(loaded(doc).length, 24);
    const first = previews(doc)[0];
    assert.ok(first.classList.contains('unloaded') && !first.src);
    first.dispatchEvent({ type: 'click' });   // data was given back: asked again
    assert.strictEqual(posted.filter((p) => p.op === 'image' && p.path === 'img/0.png').length, 2);
  },
  'image bytes are bounded by 48 MB'() {
    const { doc, k } = load();
    const six = 6 * 1024 * 1024;
    k.receive({ type: 'events', events: Array.from({ length: 12 }, (_, i) => event(i + 1, `big/${i}.png`)) });
    for (let i = 0; i < 12; i++) k.receive({ type: 'image', path: `big/${i}.png`, data: data(six) });
    const bytes = loaded(doc).reduce((s, e) => s + e.src.length, 0);
    assert.ok(bytes <= 48 * 1024 * 1024 + 64, `loaded ${bytes}`);
    assert.strictEqual(loaded(doc).length, 7);
  },
  'feed rows that leave the page give their image data back'() {
    const { doc, posted, k } = load();
    k.receive({ type: 'init', texts: {}, theme: {}, max: 3 });
    k.receive({ type: 'events', events: [1, 2, 3, 4, 5].map((i) => event(i, `f/${i}.png`)) });
    [1, 2, 3, 4, 5].forEach((i) => k.receive({ type: 'image', path: `f/${i}.png`, data: data(10) }));
    assert.strictEqual(loaded(doc).length, 3);
    // rows 1 and 2 left the page: their data is gone from the cache, the same image is asked for again
    k.receive({ type: 'events', events: [event(6, 'f/1.png')] });
    assert.strictEqual(posted.filter((p) => p.op === 'image' && p.path === 'f/1.png').length, 2);
  },
  'reset frees the composer and forgets pending and refused images'() {
    const { doc, posted, k, $ } = load();
    k.receive({ type: 'events', events: [event(1, 'a.png'), event(2, 'b.png')] });
    k.receive({ type: 'image', path: 'b.png', data: null });   // refused
    k.receive({ type: 'sending', on: true });
    k.receive({ type: 'reset' });
    assert.strictEqual($('message').disabled, false);
    assert.strictEqual($('send').disabled, false);
    // a late answer for the old connection changes nothing
    k.receive({ type: 'image', path: 'a.png', data: null });
    k.receive({ type: 'events', events: [event(3, 'a.png'), event(4, 'b.png')] });
    const asked = posted.filter((p) => p.op === 'image').map((p) => p.path);
    assert.deepStrictEqual(asked, ['a.png', 'b.png', 'a.png', 'b.png']);
    assert.strictEqual(previews(doc).length, 2);
  },
  'an answer being edited keeps its element, caret and selection across refreshes'() {
    const { doc, k } = load();
    k.receive(card(true));
    const a = doc.root.querySelector('textarea[data-q="q1"]');
    a.focus(); a.value = 'abcdef'; a.dispatchEvent({ type: 'input' }); a.setSelectionRange(2, 4);
    k.receive(card(true));
    const b = doc.root.querySelector('textarea[data-q="q1"]');
    assert.strictEqual(a, b);
    assert.deepStrictEqual([b.selectionStart, b.selectionEnd, b.value], [2, 4, 'abcdef']);
    k.receive(card(false));
    assert.strictEqual(b.disabled, true);
  },
  'server text never becomes markup'() {
    const { doc, k } = load();
    k.receive({ type: 'events', events: [{ id: 1, time: 't', kind: '<b>k</b>', role: 'r', body: [{ t: 'text', v: '<img src=x onerror=alert(1)>' }] }] });
    assert.strictEqual(previews(doc).length, 0);
    assert.ok(doc.getElementById('feed').textContent.includes('<img src=x onerror=alert(1)>'));
  },
};

let failed = 0;
for (const [name, fn] of Object.entries(tests)) {
  try { fn(); console.log('ok   ' + name); } catch (e) { failed++; console.log('FAIL ' + name + '\n     ' + (e.stack || e).toString().split('\n').slice(0, 3).join('\n     ')); }
}
process.exit(failed ? 1 : 0);

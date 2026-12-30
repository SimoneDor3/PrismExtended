'use strict';
// A party's page for guests: what's playing in Prism, a search, and "Suggest". Talks only to the device it was loaded from.
// Everything that comes from there (titles, names) goes on the page as text, never as markup.
(() => {
  const $ = (id) => document.getElementById(id);
  let words = {};
  let timer = 0;
  let playing = '';
  let away = 0;

  // ------------------------------------------------------------ Talking to Prism

  async function ask(path, body) {
    const stop = new AbortController();
    const limit = setTimeout(() => stop.abort(), 18000);
    try {
      const o = { credentials: 'same-origin', cache: 'no-store', signal: stop.signal };
      if (body !== undefined) Object.assign(o, { method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Prism': '1' }, body: JSON.stringify(body) });
      const r = await fetch(path, o);
      const j = await r.json().catch(() => ({}));
      reached(true);
      if (r.status === 401) showJoin();
      return { ok: r.ok, status: r.status, body: j };
    } catch (e) {
      reached(false);
      return { ok: false, status: 0, body: {} };
    } finally {
      clearTimeout(limit);
    }
  }

  // (Once is a hiccup of the Wi-Fi.)
  function reached(yes) {
    away = yes ? 0 : away + 1;
    $('gone').hidden = away < 2;
  }

  async function start() {
    const h = await ask('/api/hello');
    if (!h.ok) {
      if (words.gone) $('gone').hidden = false;
      setTimeout(start, 3000);
      return;
    }
    words = h.body.words;
    document.documentElement.lang = h.body.lang;
    document.documentElement.dir = h.body.dir;
    document.title = `${words.title} · Prism`;
    document.querySelectorAll('[data-word]').forEach((e) => { e.textContent = words[e.dataset.word]; });
    $('q').placeholder = words.find;
    $('q').setAttribute('aria-label', words.find);
    if (h.body.in) showApp(); else showJoin();
  }

  // ------------------------------------------------------------ Coming in

  // The QR code's link carries the way in after its #; it is taken off the address once it has been used.
  const invite = () => location.hash.replace(/^#/, '').replace(/[^0-9a-f]/g, '').slice(0, 64);

  function showJoin() {
    clearTimeout(timer);
    if (!$('join').hidden) return;
    $('app').hidden = true;
    $('join').hidden = false;
    $('code-field').hidden = invite() !== '';
    backdrop(null);
  }

  // Another QR code scanned with the page open.
  addEventListener('hashchange', () => { if (!$('join').hidden) $('code-field').hidden = invite() !== ''; });

  $('join-form').addEventListener('submit', async (e) => {
    e.preventDefault();
    const button = e.target.querySelector('button');
    button.disabled = true;
    $('join-error').textContent = '';
    const r = await ask('/api/join', { name: $('name').value, code: $('code').value, invite: invite() });
    button.disabled = false;
    if (r.ok) {
      $('code').value = '';
      history.replaceState(null, '', location.pathname);
      showApp();
      return;
    }
    $('join-error').textContent = r.body.text || words.gone;
    // An old QR code: the code on the host's screen still works.
    if (r.body.error === 'code') $('code-field').hidden = false;
    if (r.body.error === 'code') history.replaceState(null, '', location.pathname);
  });

  // ------------------------------------------------------------ The party

  function showApp() {
    $('join').hidden = true;
    $('app').hidden = false;
    look();
  }

  async function look() {
    clearTimeout(timer);
    if (document.hidden || $('app').hidden) return;
    const r = await ask('/api/state');
    if (r.ok) draw(r.body);
    if (!$('app').hidden) { clearTimeout(timer); timer = setTimeout(look, 4000); }
  }
  document.addEventListener('visibilitychange', look);

  const by = (name) => (name ? words.by.replace('%1$s', () => name) : '');

  function draw(s) {
    $('me').textContent = s.name;
    const now = s.now;
    $('title').textContent = now ? now.title : words.nothing;
    $('artist').textContent = now ? now.artist : '';
    $('by').textContent = by(now && now.by);
    const art = $('art');
    art.hidden = !(now && now.art);
    if (now && now.art && art.getAttribute('src') !== now.art) art.src = now.art;
    backdrop(now && now.art);
    fill('next', s.next, (x) => by(x.by));
    fill('mine', s.mine, (x) => ({ added: words.added, no: words.no })[x.fate] || words.waiting);
  }

  function backdrop(url) {
    const v = url ? `url("${url.replace(/["\\\s]/g, '')}")` : 'none';
    if (playing !== v) { playing = v; $('backdrop').style.backgroundImage = v; }
  }

  const drawn = {};
  function fill(id, songs, note) {
    const sig = JSON.stringify(songs);
    if (drawn[id] === sig) return;
    drawn[id] = sig;
    $(`${id}-card`).hidden = songs.length === 0;
    $(id).replaceChildren(...songs.map((x) => row(x, note(x))));
  }

  function el(tag, cls, text) {
    const e = document.createElement(tag);
    e.className = cls;
    if (text !== undefined) e.textContent = text;
    return e;
  }

  function row(song, note, button) {
    const li = el('li', 'row');
    const img = el('img', 'thumb');
    img.alt = '';
    img.loading = 'lazy';
    if (song.art) img.src = song.art;
    const text = el('div', 'text');
    text.append(el('div', 't', song.title), el('div', 'a', song.artist));
    for (const line of text.children) line.dir = 'auto';
    if (note) text.append(el('div', 'fate', note));
    li.append(img, text);
    if (button) li.append(button);
    return li;
  }

  // ------------------------------------------------------------ Searching and suggesting

  let asked = 0;
  $('search-form').addEventListener('submit', async (e) => {
    e.preventDefault();
    const q = $('q').value.trim();
    const list = $('results');
    if (!q) { list.replaceChildren(); return; }
    $('q').blur();
    const mine = ++asked;
    list.replaceChildren(el('li', 'empty busy'));
    const r = await ask('/api/search', { q });
    if (mine !== asked) return;
    if (!r.ok) { list.replaceChildren(el('li', 'empty', r.body.text || words.gone)); return; }
    if (!r.body.songs.length) { list.replaceChildren(el('li', 'empty', words.none)); return; }
    list.replaceChildren(...r.body.songs.map((song) => {
      const b = el('button', 'suggest', words.suggest);
      b.type = 'button';
      b.setAttribute('aria-label', `${words.suggest}: ${song.title}`);
      b.addEventListener('click', () => suggest(song, b));
      return row(song, '', b);
    }));
  });

  async function suggest(song, button) {
    button.disabled = true;
    const r = await ask('/api/suggest', { id: song.id });
    if (!r.ok) {
      // (In the queue already, or suggested: there's nothing more to ask for.)
      button.disabled = r.status === 409;
      toast(r.body.text || words.gone);
      return;
    }
    toast({ added: words.added, no: words.no }[r.body.fate] || words.waiting);
    look();
  }

  $('leave').addEventListener('click', async () => {
    await ask('/api/leave', {});
    $('results').replaceChildren();
    $('q').value = '';
    showJoin();
  });

  let toastTimer = 0;
  function toast(text) {
    $('toast').textContent = text;
    $('toast').hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { $('toast').hidden = true; }, 3500);
  }

  start();
})();

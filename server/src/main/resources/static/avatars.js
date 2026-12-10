/* avatars.js: pick an avatar, and show everyone's avatar. */
(function () {
  var AVATARS = [
    { id: 'fox',     e: '🦊', h: 25  },
    { id: 'panda',   e: '🐼', h: 215 },
    { id: 'frog',    e: '🐸', h: 130 },
    { id: 'unicorn', e: '🦄', h: 300 },
    { id: 'octopus', e: '🐙', h: 340 },
    { id: 'alien',   e: '👾', h: 265 },
    { id: 'robot',   e: '🤖', h: 190 },
    { id: 'cat',     e: '🐱', h: 45  },
    { id: 'lion',    e: '🦁', h: 35  },
    { id: 'penguin', e: '🐧', h: 200 },
    { id: 'owl',     e: '🦉', h: 20  },
    { id: 'dragon',  e: '🐲', h: 105 }
  ];
  var byId = {};
  AVATARS.forEach(function (a) { byId[a.id] = a; });

  var map = {};                                   // username -> avatar id (everyone's pick)
  var originalPaint = window.paintAvatar;         // the letter circle from index.html

  // Replace the avatar painter: emoji if the person chose one, otherwise the letter
  window.paintAvatar = function (node, name, online) {
    var a = byId[map[name]];
    if (!a) {
      originalPaint(node, name, online);
      node.classList.remove('emoji');
      return;
    }
    node.textContent = a.e;
    node.style.setProperty('--h', a.h);
    node.classList.add('emoji');
    node.classList.toggle('online', !!online);
  };

  function who() { return (typeof me !== 'undefined') ? me : null; }
  function token() { return (typeof authToken !== 'undefined') ? authToken : null; }
  function localKey() { return 'relay_avatar_' + who(); }

  // Redraw everything that shows an avatar
  function repaint() {
    var name = who();
    if (!name) return;
    window.paintAvatar(document.getElementById('me-avatar'), name, false);
    if (typeof renderContacts === 'function') renderContacts();   // also redraws the header avatar
    markPicker();
  }

  // ---- talking to the server ----
  function save(id) {
    if (!token()) return;
    fetch('/api/avatar', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'Authorization': 'Bearer ' + token() },
      body: JSON.stringify({ avatar: id })
    }).catch(function () {});                     // if the server cannot store it yet, the local copy still works
  }

  function load() {
    var name = who();
    if (!name || !token()) return Promise.resolve();
    return fetch('/api/avatars', { headers: { 'Authorization': 'Bearer ' + token() } })
      .then(function (r) { if (!r.ok) throw new Error('no avatar endpoint'); return r.json(); })
      .then(function (data) {
        Object.keys(data || {}).forEach(function (u) { if (byId[data[u]]) map[u] = data[u]; });
      })
      .catch(function () {})
      .then(function () {
        // use the copy saved on this device if the server does not have one for me yet
        if (!map[name]) {
          var local = null;
          try { local = localStorage.getItem(localKey()); } catch (e) {}
          if (byId[local]) { map[name] = local; save(local); }
        }
        repaint();
        askOnce();
      });
  }

  function choose(id) {
    var name = who();
    if (!name) return;
    map[name] = id;
    try { localStorage.setItem(localKey(), id); } catch (e) {}
    save(id);
    repaint();
  }

  // ---- the picker window ----
  var picker = document.createElement('div');
  picker.className = 'invite';
  picker.addEventListener('click', function (e) { if (e.target === picker) picker.classList.remove('open'); });

  var card = document.createElement('div');
  card.className = 'invite-card glass';
  var title = document.createElement('h3');
  title.textContent = 'Choose your avatar';
  var sub = document.createElement('p');
  sub.textContent = 'Everyone in the chat will see it.';
  var grid = document.createElement('div');
  grid.className = 'av-grid';
  AVATARS.forEach(function (a) {
    var b = document.createElement('button');
    b.type = 'button';
    b.className = 'av-pick';
    b.dataset.id = a.id;
    b.style.setProperty('--h', a.h);
    b.textContent = a.e;
    b.onclick = function () { choose(a.id); };
    grid.appendChild(b);
  });
  var done = document.createElement('button');
  done.type = 'button';
  done.className = 'invite-done';
  done.textContent = 'Done';
  done.onclick = function () { picker.classList.remove('open'); };
  card.appendChild(title);
  card.appendChild(sub);
  card.appendChild(grid);
  card.appendChild(done);
  picker.appendChild(card);
  document.body.appendChild(picker);

  function markPicker() {
    var mine = map[who()];
    var items = grid.querySelectorAll('.av-pick');
    for (var i = 0; i < items.length; i++) items[i].classList.toggle('on', items[i].dataset.id === mine);
  }

  document.addEventListener('keydown', function (e) { if (e.key === 'Escape') picker.classList.remove('open'); });
  document.getElementById('me-avatar').addEventListener('click', function () { picker.classList.add('open'); });
  document.getElementById('me-avatar').title = 'Change your avatar';

  // Open the picker once, the first time someone logs in without an avatar
  function askOnce() {
    var name = who();
    if (!name || map[name]) return;
    var key = 'relay_avatar_asked_' + name;
    try {
      if (localStorage.getItem(key)) return;
      localStorage.setItem(key, '1');
    } catch (e) {}
    picker.classList.add('open');
  }

  // Notice login/logout, and refresh other people's avatars every ~12 seconds
  var lastWho = null, ticks = 0;
  setInterval(function () {
    var name = who();
    if (!name) { lastWho = null; return; }
    if (name !== lastWho) { lastWho = name; ticks = 0; map = {}; load(); return; }
    if (++ticks % 4 === 0) load();
  }, 3000);
})();
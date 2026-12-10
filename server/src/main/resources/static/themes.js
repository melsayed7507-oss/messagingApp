/* themes.js: chat background picker. Adds a palette button to the chat header. */
(function () {
  var THEMES = [
    { id: 'aurora', name: 'Aurora' },
    { id: 'sunset', name: 'Sunset' },
    { id: 'ocean', name: 'Ocean' },
    { id: 'forest', name: 'Forest' },
    { id: 'candy', name: 'Candy' },
    { id: 'stars', name: 'Stars' },
    { id: 'doodles', name: 'Doodles' },
    { id: 'blueprint', name: 'Blueprint' },
    { id: 'neon', name: 'Neon' },
    { id: 'polka', name: 'Polka' },
    { id: 'plain', name: 'Plain' }
  ];
  var KEY = 'relay_chat_bg';
  var chat = document.getElementById('chat');
  var head = document.querySelector('.conv-head');
  if (!chat || !head) return;

  function saved() {
    try {
      var id = localStorage.getItem(KEY);
      for (var i = 0; i < THEMES.length; i++) if (THEMES[i].id === id) return id;
    } catch (e) {}
    return 'aurora';
  }

  function apply(id) {
    if (id === 'aurora') {                       // aurora = the original look
      chat.removeAttribute('data-bg');
      chat.style.removeProperty('--chat-bg');
    } else {
      chat.setAttribute('data-bg', id);
      chat.style.setProperty('--chat-bg', 'var(--bg-' + id + ')');
    }
    var swatches = document.querySelectorAll('#bg-grid .bg-sw');
    for (var i = 0; i < swatches.length; i++) {
      swatches[i].classList.toggle('on', swatches[i].dataset.id === id);
    }
  }

  function choose(id) {
    apply(id);
    try { localStorage.setItem(KEY, id); } catch (e) {}
  }

  // ---- the picker window ----
  var picker = document.createElement('div');
  picker.id = 'bg-picker';
  picker.className = 'invite';
  picker.addEventListener('click', function (e) { if (e.target === picker) picker.classList.remove('open'); });

  var card = document.createElement('div');
  card.className = 'invite-card glass';
  var title = document.createElement('h3');
  title.textContent = 'Chat background';
  var sub = document.createElement('p');
  sub.textContent = 'Only you see this, on this device.';
  var grid = document.createElement('div');
  grid.id = 'bg-grid';
  grid.className = 'bg-grid';

  THEMES.forEach(function (t) {
    var b = document.createElement('button');
    b.type = 'button';
    b.className = 'bg-sw';
    b.dataset.id = t.id;
    b.style.background = 'var(--bg-' + t.id + ')';
    var label = document.createElement('span');
    label.textContent = t.name;
    b.appendChild(label);
    b.onclick = function () { choose(t.id); };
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

  document.addEventListener('keydown', function (e) {
    if (e.key === 'Escape') picker.classList.remove('open');
  });

  // ---- the palette button in the chat header ----
  var btn = document.createElement('button');
  btn.type = 'button';
  btn.className = 'icon-btn';
  btn.title = 'Chat background';
  btn.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 3a9 9 0 1 0 0 18c1.1 0 1.8-.9 1.5-1.9-.3-1 .4-2.1 1.5-2.1H17a4 4 0 0 0 4-4c0-5-4-10-9-10z"/><circle cx="7.5" cy="11" r="1"/><circle cx="10" cy="7" r="1"/><circle cx="15" cy="7" r="1"/></svg>';
  btn.onclick = function () { picker.classList.add('open'); };
  head.insertBefore(btn, document.getElementById('e2e-badge'));

  apply(saved());
})();
// Quest Live: the PC dashboard for a Quest streaming with Casnt Go Live.
(() => {
  const $ = (id) => document.getElementById(id);
  const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));
  let st = {};
  const fmt = (s) => { s = Math.max(0, Math.floor(s)); const h = Math.floor(s / 3600), m = Math.floor(s / 60) % 60, x = s % 60; return (h ? h + ':' + String(m).padStart(2, '0') : m) + ':' + String(x).padStart(2, '0'); };
  const cmd = (d, v) => window.casnt.questLive({ do: d, value: v });
  document.querySelectorAll('[data-ql]').forEach((b) => b.addEventListener('click', () => {
    if (b.dataset.ql === 'end' && !confirm('End the stream on your Quest?')) return;
    cmd(b.dataset.ql);
  }));
  const say = () => { const t = $('ql-say').value.trim(); if (t) { cmd('say', t); $('ql-say').value = ''; } };
  $('ql-send').addEventListener('click', say);
  $('ql-say').addEventListener('keydown', (e) => { if (e.key === 'Enter') say(); });
  function paint() {
    const live = st.status === 'live';
    $('ql-badge').textContent = st.running ? ({ live: '● LIVE', test: 'TEST', reconnecting: 'Reconnecting…', connecting: 'Connecting…' }[st.status] || 'Starting…') : 'Not live';
    const parts = [];
    if (st.startedAt) parts.push(fmt((Date.now() - st.startedAt) / 1000));
    if (st.quality) parts.push(st.quality);
    if (live) parts.push((st.kbps / 1000).toFixed(1) + ' Mbps');
    if (st.running) parts.push(st.fps + ' fps');
    (st.dests || []).forEach((d) => parts.push(d.name + ': ' + d.status));
    if (st.battery >= 0) parts.push('🔋 ' + st.battery + '%');
    $('ql-stats').textContent = parts.join('  ·  ');
    $('ql-viewers').textContent = st.viewers >= 0 ? '👀 ' + st.viewers : '';
    $('ql-sub').textContent = st.running ? 'Your Quest is streaming with Casnt Go Live.' : 'When your Quest goes live with Casnt Go Live, its chat, stats and controls show up here.';
    $('ql-mic').textContent = st.mic ? '🎙️ Mic ON' : '🎙️ Mic OFF';
    $('ql-game').textContent = st.game ? '🎮 Game ON' : '🎮 Game OFF';
    $('ql-rec').textContent = st.recording ? '⏺ Recording' : '⏺ Record';
    $('ql-tts').textContent = st.tts ? '🗣️ Read chat ON' : '🗣️ Read chat OFF';
    const sc = $('ql-scenes'); sc.innerHTML = '';
    (st.scenes || []).forEach((s) => {
      const b = document.createElement('button');
      b.className = 'btn small' + (s.id === st.scene ? '' : ' dark');
      b.textContent = s.name; b.onclick = () => cmd('scene', s.id); sc.appendChild(b);
    });
  }
  function addChat(m) {
    const box = $('ql-chat'); const d = document.createElement('div'); const ev = m.kind && m.kind !== 'chat';
    d.innerHTML = (ev ? '★ ' : '') + '<b style="color:' + esc(m.color || '#FFE27A') + '">' + esc(m.name || '') + '</b>' + (ev ? ' ' : ': ') + esc(m.text || '');
    const atEnd = box.scrollTop + box.clientHeight >= box.scrollHeight - 30;
    box.appendChild(d); while (box.children.length > 200) box.removeChild(box.firstChild);
    if (atEnd) box.scrollTop = box.scrollHeight;
  }
  window.casnt.on('ql-state', (s) => { st = s || {}; paint(); });
  window.casnt.on('ql-chat', addChat);
  window.casnt.on('ql-bye', () => { st = {}; paint(); });
  setInterval(() => { if (st.running) paint(); }, 1000);
  paint();
})();

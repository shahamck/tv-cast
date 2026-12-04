/* TV Cast sender: plain web app served by the TV itself. No install needed. */
(function () {
  'use strict';
  var $ = function (id) { return document.getElementById(id); };
  var TOKEN_KEY = 'tvcast.token', NAME_KEY = 'tvcast.name';

  // A token handed over in the URL hash (when switching http → https) wins.
  var hash = new URLSearchParams(location.hash.slice(1));
  if (hash.get('t')) {
    localStorage.setItem(TOKEN_KEY, hash.get('t'));
    if (hash.get('n')) localStorage.setItem(NAME_KEY, hash.get('n'));
    history.replaceState(null, '', location.pathname);
  }
  var token = localStorage.getItem(TOKEN_KEY) || '';
  var ua = navigator.userAgent;
  var isIOS = /iPhone|iPad|iPod/.test(ua) || (/Macintosh/.test(ua) && navigator.maxTouchPoints > 1);
  var isMobile = isIOS || /Android|Mobile/.test(ua);

  var ws = null, wsTimer = null, myIp = '', tvIp = location.hostname, httpsPort = 0, receiverOnline = true;
  var status = { kind: 'idle' };
  var seeking = false, volDragging = false;
  var sent = [];      // { src, name, kind, thumb }
  var activeSent = -1;
  var pc = null, stream = null, liveKind = null, liveId = '';
  var myId = '';
  var resumeInfo = null; // { idx, t } of the file this device was streaming, to pick up after a reconnect
  var streamFiles = {};  // sid -> File being streamed to the TV from this device

  // ------------------------------------------------------------------ helpers
  function defaultName() {
    var dev = /iPhone/.test(ua) ? 'iPhone' : /iPad/.test(ua) || (isIOS && !/iPhone/.test(ua)) ? 'iPad' : /Android/.test(ua) ? 'Android' : /Mac/.test(ua) ? 'Mac' : /Windows/.test(ua) ? 'PC' : 'Device';
    var br = /Edg\//.test(ua) ? 'Edge' : /Firefox|FxiOS/.test(ua) ? 'Firefox' : /Chrome|CriOS/.test(ua) ? 'Chrome' : /Safari/.test(ua) ? 'Safari' : '';
    return dev + (br && !isIOS ? ' · ' + br : '');
  }
  var name = localStorage.getItem(NAME_KEY) || defaultName();

  var snackTimer;
  function snack(text) {
    var s = $('snack');
    s.textContent = text;
    s.classList.add('show');
    clearTimeout(snackTimer);
    snackTimer = setTimeout(function () { s.classList.remove('show'); }, 2800);
  }
  function fmt(s) {
    s = Math.max(0, Math.floor(s || 0));
    var h = Math.floor(s / 3600), m = Math.floor(s / 60) % 60, x = s % 60;
    return (h ? h + ':' + String(m).padStart(2, '0') : m) + ':' + String(x).padStart(2, '0');
  }
  function send(obj) {
    if (ws && ws.readyState === 1) { ws.send(JSON.stringify(obj)); return true; }
    snack('Not connected to the TV');
    return false;
  }
  function setConn(state, text) {
    var c = $('conn');
    c.className = 'conn ' + state;
    $('connText').textContent = text;
  }
  function show(view) {
    $('pair').classList.toggle('hidden', view !== 'pair');
    $('main').classList.toggle('hidden', view !== 'main');
  }

  // ------------------------------------------------------------------ pairing
  function startPairing(err) {
    show('pair');
    setConn('', 'Not paired');
    $('nameInput').value = name;
    var pin = new URLSearchParams(location.search).get('pin');
    if (pin && /^\d{4}$/.test(pin)) $('pinInput').value = pin;
    $('pairErr').textContent = err || '';
    if (!pin) setTimeout(function () { $('pinInput').focus(); }, 50);
  }

  $('pairForm').addEventListener('submit', function (e) {
    e.preventDefault();
    var pin = $('pinInput').value.trim();
    name = ($('nameInput').value.trim() || defaultName()).slice(0, 40);
    if (!/^\d{4}$/.test(pin)) { $('pairErr').textContent = 'The PIN has 4 digits.'; return; }
    $('pairBtn').disabled = true;
    fetch('/api/pair', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ pin: pin, name: name }) })
      .then(function (r) { return r.json().then(function (j) { return { ok: r.ok, status: r.status, j: j }; }); })
      .then(function (res) {
        $('pairBtn').disabled = false;
        if (res.ok && res.j.token) {
          token = res.j.token;
          localStorage.setItem(TOKEN_KEY, token);
          localStorage.setItem(NAME_KEY, name);
          history.replaceState(null, '', location.pathname);
          enterMain();
        } else if (res.status === 429) {
          $('pairErr').textContent = 'Too many tries. Wait ' + (res.j.wait || 60) + ' s.';
        } else {
          $('pairErr').textContent = 'That PIN doesn’t match the one on the TV.';
          $('pinInput').select();
        }
      })
      .catch(function () { $('pairBtn').disabled = false; $('pairErr').textContent = 'Can’t reach the TV. Same Wi-Fi?'; });
  });
  $('pinInput').addEventListener('input', function () {
    this.value = this.value.replace(/\D/g, '').slice(0, 4);
  });

  function checkToken() {
    if (!token) return startPairing();
    fetch('/api/check', { headers: { 'X-Token': token } })
      .then(function (r) { return r.json().then(function (j) { return { ok: r.ok, j: j }; }); })
      .then(function (res) {
        httpsPort = res.j.https || 0;
        if (res.ok) enterMain();
        else { token = ''; localStorage.removeItem(TOKEN_KEY); startPairing('This TV forgot this device. Enter the PIN again.'); }
      })
      .catch(function () { setConn('warn', 'TV not reachable'); setTimeout(checkToken, 3000); });
  }

  function enterMain() {
    show('main');
    setupTiles();
    connect();
  }

  $('forgetBtn').addEventListener('click', function () {
    if (!confirm('Disconnect this device from the TV?')) return;
    localStorage.removeItem(TOKEN_KEY);
    token = '';
    if (ws) { ws.onclose = null; ws.close(); }
    stopLive(true);
    startPairing();
  });

  // ------------------------------------------------------------------ socket
  function connect() {
    clearTimeout(wsTimer);
    var proto = location.protocol === 'https:' ? 'wss://' : 'ws://';
    ws = new WebSocket(proto + location.host + '/ws?t=' + encodeURIComponent(token) + '&name=' + encodeURIComponent(name));
    setConn('warn', 'Connecting…');
    ws.onopen = function () { setConn('on', 'Connected'); };
    ws.onmessage = function (e) {
      var m;
      try { m = JSON.parse(e.data); } catch (_) { return; }
      onMessage(m);
    };
    ws.onclose = function () {
      setConn('warn', 'Reconnecting…');
      stopLive(true);
      wsTimer = setTimeout(checkToken, 1500);
    };
  }

  function onMessage(m) {
    switch (m.type) {
      case 'hello':
        myIp = m.ip; myId = m.id; tvIp = m.tvIp || tvIp; httpsPort = m.https || 0;
        streamFiles = {}; // the server forgets streams of a closed socket
        if (resumeInfo && sent[resumeInfo.idx] && sent[resumeInfo.idx].file) {
          var ri = resumeInfo;
          resumeInfo = null;
          setTimeout(function () { playSent(ri.idx, ri.t); snack('Picking up where you left off'); }, 300);
        }
        setReceiver(m.receiver);
        $('footInfo').textContent = name + ' → ' + tvIp;
        send({ type: 'status?' });
        break;
      case 'receiver': setReceiver(m.online); break;
      case 'status': onStatus(m); break;
      case 'read': serveRead(m); break;
      case 'rtc-answer': if (pc && m.id === liveId) pc.setRemoteDescription({ type: 'answer', sdp: m.sdp }).then(tuneBitrate).catch(function (e) { snack('Stream failed: ' + e.message); stopLive(); }); break;
      case 'rtc-ice': if (pc && m.id === liveId && m.candidate) pc.addIceCandidate(m.candidate).catch(function () {}); break;
      case 'rtc-ended': if (pc && m.id === liveId) stopLive(true); break;
    }
  }

  function setReceiver(on) {
    receiverOnline = !!on;
    $('offline').classList.toggle('hidden', receiverOnline);
  }

  // ------------------------------------------------------------------ now playing
  var KIND_LABEL = { video: 'Playing video', audio: 'Playing audio', image: 'Showing photo', live: 'Live', web: 'Web page', external: 'Opened on TV', idle: 'Nothing playing' };

  function onStatus(s) {
    status = s;
    var media = s.kind === 'video' || s.kind === 'audio';
    $('nowKind').textContent = (KIND_LABEL[s.kind] || 'On TV') + (s.from && s.kind !== 'idle' ? ' · from ' + s.from : '');
    $('nowTitle').textContent = s.kind === 'idle' ? 'Send a link, photo or video.' : (s.name || '');
    $('stopBtn').classList.toggle('hidden', s.kind === 'idle');
    $('seekRow').classList.toggle('hidden', !media || !s.d);
    $('mediaControls').classList.toggle('hidden', !media);
    var showGallery = s.kind === 'image' && sent.filter(function (x) { return x.kind === 'image'; }).length > 1;
    $('galleryControls').classList.toggle('hidden', !showGallery);
    if (showGallery) updateGalleryCount();
    if (media) {
      $('playIcon').innerHTML = s.paused ? '<path d="M7 5v14l12-7z"/>' : '<path d="M6 5h4v14H6zM14 5h4v14h-4z"/>';
      if (!seeking && s.d) {
        $('seek').value = Math.round(1000 * s.t / s.d);
        $('tNow').textContent = fmt(s.t);
      }
      $('tDur').textContent = fmt(s.d);
    }
    if (!volDragging && isFinite(s.volume)) $('volume').value = s.volume;
    var isVideo = s.kind === 'video';
    $('subsRow').classList.toggle('hidden', !isVideo);
    if (isVideo) {
      var sb = s.subs;
      $('subsName').textContent = sb ? sb.name : 'Off';
      $('subAdd').firstChild.textContent = sb ? 'Change' : 'Add';
      $('subOff').classList.toggle('hidden', !sb);
      $('subsOffset').classList.toggle('hidden', !sb);
      $('subsOffset').textContent = sb ? (sb.offset > 0 ? '+' : '') + Number(sb.offset || 0).toFixed(1) + 's' : '';
      Array.prototype.forEach.call(document.querySelectorAll('[data-suboff]'), function (b) { b.classList.toggle('hidden', !sb); });
    }
    var al = isVideo && s.audio && s.audio.tracks && s.audio.tracks.length ? s.audio : null;
    $('audioRow').classList.toggle('hidden', !al);
    if (al) {
      var sel = $('audioSelect'), sig = JSON.stringify(al.tracks);
      if (sel.dataset.sig !== sig) {
        sel.dataset.sig = sig;
        sel.innerHTML = '';
        al.tracks.forEach(function (t) {
          var o = document.createElement('option');
          o.value = t.i;
          o.textContent = t.label;
          sel.appendChild(o);
        });
      }
      if (document.activeElement !== sel) sel.value = String(al.selected);
      var single = al.tracks.length < 2;
      sel.disabled = single;
      $('audioNote').classList.toggle('hidden', !single);
    }
    var mine = !!s.owner && s.owner === myId;
    if (mine && activeSent >= 0) resumeInfo = { idx: activeSent, t: s.t || 0 };
    else if (s.kind !== undefined) resumeInfo = null;
    $('streamBar').classList.toggle('hidden', !mine);
    if (mine) {
      $('streamText').textContent = 'Streaming from this device. Keep this page open' + (isMobile ? ' and the screen on.' : '.');
      keepAwake(true);
    } else keepAwake(false);
  }

  // ------------------------------------------------------------------ streaming files (nothing stored on the TV)
  // The TV asks for byte ranges as its player needs them; this page answers from the local file.
  function serveRead(m) {
    var f = streamFiles[m.sid];
    if (!f || !(m.len > 0)) return;
    f.slice(m.start, m.start + m.len).arrayBuffer().then(function (buf) {
      if (!ws || ws.readyState !== 1) return;
      var out = new Uint8Array(4 + buf.byteLength);
      new DataView(out.buffer).setUint32(0, m.rid);
      out.set(new Uint8Array(buf), 4);
      ws.send(out);
    }).catch(function () {});
  }

  function registerStream(file) {
    var q = 'ws=' + encodeURIComponent(myId) + '&size=' + file.size + '&name=' + encodeURIComponent(file.name || 'video');
    return fetch('/api/stream?' + q, { method: 'POST', headers: { 'X-Token': token } })
      .then(function (r) { return r.json().then(function (j) { if (!r.ok) throw new Error(j.error || 'HTTP ' + r.status); return j; }); })
      .then(function (j) { streamFiles[j.sid] = file; return j.src; });
  }

  // Phones sleep and suspend the tab, which would cut the stream. Wake Lock needs https, so on
  // plain http fall back to a tiny muted looping video, which keeps iOS / Android awake.
  var wakeLock = null, awakeVideo = null;
  function keepAwake(on) {
    if (!on) {
      if (wakeLock) { wakeLock.release().catch(function () {}); wakeLock = null; }
      if (awakeVideo) awakeVideo.pause();
      return;
    }
    if (navigator.wakeLock && window.isSecureContext) {
      if (!wakeLock) navigator.wakeLock.request('screen').then(function (l) { wakeLock = l; l.addEventListener('release', function () { wakeLock = null; }); }).catch(function () {});
      return;
    }
    if (!isMobile) return;
    if (!awakeVideo) {
      awakeVideo = document.createElement('video');
      awakeVideo.src = 'keepawake.mp4';
      awakeVideo.muted = true; awakeVideo.loop = true;
      awakeVideo.setAttribute('playsinline', ''); awakeVideo.setAttribute('muted', '');
      awakeVideo.style.cssText = 'position:fixed;width:1px;height:1px;opacity:0.01;pointer-events:none;bottom:0;left:0';
      document.body.appendChild(awakeVideo);
    }
    if (awakeVideo.paused) awakeVideo.play().catch(function () {});
  }

  window.addEventListener('beforeunload', function (e) {
    if (status.owner && status.owner === myId) { e.preventDefault(); e.returnValue = ''; }
  });
  $('streamStop').addEventListener('click', function () { send({ type: 'control', action: 'stop' }); });

  $('playBtn').addEventListener('click', function () { send({ type: 'control', action: 'toggle' }); });
  $('stopBtn').addEventListener('click', function () {
    if (pc) stopLive();
    send({ type: 'control', action: 'stop' });
  });
  Array.prototype.forEach.call(document.querySelectorAll('[data-skip]'), function (b) {
    b.addEventListener('click', function () { send({ type: 'control', action: 'skip', d: Number(b.dataset.skip) }); });
  });
  Array.prototype.forEach.call(document.querySelectorAll('[data-vol]'), function (b) {
    b.addEventListener('click', function () { send({ type: 'control', action: 'volStep', d: Number(b.dataset.vol) }); });
  });
  var seek = $('seek');
  seek.addEventListener('input', function () { seeking = true; if (status.d) $('tNow').textContent = fmt(status.d * seek.value / 1000); });
  seek.addEventListener('change', function () {
    seeking = false;
    if (status.d) send({ type: 'control', action: 'seek', t: status.d * seek.value / 1000 });
  });
  var vol = $('volume'), volTimer;
  vol.addEventListener('input', function () {
    volDragging = true;
    clearTimeout(volTimer);
    volTimer = setTimeout(function () { send({ type: 'control', action: 'volume', v: Number(vol.value) }); }, 80);
  });
  vol.addEventListener('change', function () { volDragging = false; send({ type: 'control', action: 'volume', v: Number(vol.value) }); });

  // ------------------------------------------------------------------ links
  $('linkForm').addEventListener('submit', function (e) {
    e.preventDefault();
    var url = $('linkInput').value.trim();
    if (!url) return;
    if (send({ type: 'open', url: url })) { $('linkInput').value = ''; $('linkInput').blur(); snack('Sent to TV'); }
  });

  // ------------------------------------------------------------------ files
  function kindOf(file) {
    var t = file.type || '', n = file.name || '';
    if (window.TVSubs && TVSubs.isSubtitle(file)) return 'subtitle';
    if (/^image\//.test(t) || /\.(jpe?g|png|gif|webp|heic|heif|avif)$/i.test(n)) return 'image';
    if (/^audio\//.test(t) || /\.(mp3|m4a|aac|wav|flac|ogg|opus)$/i.test(n)) return 'audio';
    return 'video';
  }

  // HEIC photos (iPhone, Mac) don't show in Android's WebView. Convert where this browser can decode them.
  function prepare(file) {
    if (!/heic|heif/i.test(file.type + file.name) || !window.createImageBitmap) return Promise.resolve(file);
    return createImageBitmap(file).then(function (bmp) {
      var max = 3840, s = Math.min(1, max / Math.max(bmp.width, bmp.height));
      var c = document.createElement('canvas');
      c.width = Math.round(bmp.width * s); c.height = Math.round(bmp.height * s);
      c.getContext('2d').drawImage(bmp, 0, 0, c.width, c.height);
      return new Promise(function (res) {
        c.toBlob(function (b) { res(b ? new File([b], file.name.replace(/\.\w+$/, '') + '.jpg', { type: 'image/jpeg' }) : file); }, 'image/jpeg', 0.92);
      });
    }).catch(function () { return file; });
  }

  function upload(file, row) {
    return new Promise(function (resolve, reject) {
      var x = new XMLHttpRequest();
      x.open('PUT', '/api/upload?name=' + encodeURIComponent(file.name || 'upload'));
      x.setRequestHeader('X-Token', token);
      x.upload.onprogress = function (e) {
        if (!e.lengthComputable) return;
        var p = Math.round(100 * e.loaded / e.total);
        row.querySelector('.q-pct').textContent = p + '%';
        row.querySelector('.q-bar i').style.width = p + '%';
      };
      x.onload = function () {
        var j = {};
        try { j = JSON.parse(x.responseText); } catch (_) {}
        if (x.status === 200) resolve(j); else reject(new Error(j.error || ('HTTP ' + x.status)));
      };
      x.onerror = function () { reject(new Error('upload failed')); };
      x.send(file);
    });
  }

  function sendFiles(files) {
    files = Array.prototype.slice.call(files || []);
    if (!files.length) return;
    // Subtitle files picked along with videos are matched to them by name.
    var subFiles = files.filter(function (f) { return kindOf(f) === 'subtitle'; });
    files = files.filter(function (f) { return kindOf(f) !== 'subtitle'; });
    if (!files.length) {
      // Only a subtitle file: add it to whatever video is playing.
      if (status.kind === 'video') attachSubs(subFiles[0]);
      else snack('Pick a video to go with the subtitles');
      return;
    }
    var first = true;
    var chain = Promise.resolve();
    files.forEach(function (orig) {
      // Videos and music are streamed from this device; photos are small, so they're uploaded.
      if (kindOf(orig) !== 'image') {
        var item = { name: orig.name || 'Video', kind: kindOf(orig), file: orig, thumb: null, subs: null };
        var match = subFiles.filter(function (sf) { return TVSubs.matches(orig, sf); })[0]
          || (files.length === 1 && subFiles.length === 1 ? subFiles[0] : null);
        sent.push(item);
        renderSent();
        var idx = sent.length - 1, isFirst = first;
        first = false;
        var ready = match ? loadSubs(match).then(function (sb) { item.subs = sb; snack('Subtitles added: ' + sb.name); }, subsError)
          : item.kind === 'video' && isFirst ? askSubs(item) : Promise.resolve();
        // Read the file's audio-track list (headers only) so the TV can offer a choice like VLC.
        if (item.kind === 'video' && window.TVMediaInfo) {
          var tracks = TVMediaInfo.audioTracks(orig).then(function (t) { item.audio = t; });
          ready = Promise.all([ready, tracks]);
        }
        if (isFirst) {
          if (match || item.kind !== 'video') keepAwake(true); // still inside the file-pick gesture
          ready.then(function () { playSent(idx); });
        }
        return;
      }
      var row = document.createElement('div');
      row.className = 'q';
      row.innerHTML = '<div class="q-row"><span class="q-name"></span><span class="q-pct">0%</span></div><div class="q-bar"><i></i></div>';
      row.querySelector('.q-name').textContent = orig.name || 'Camera';
      $('queue').appendChild(row);
      chain = chain.then(function () {
        return prepare(orig).then(function (file) {
          return upload(file, row).then(function (j) {
            var item = { src: j.src, name: orig.name || 'Camera', kind: kindOf(file), thumb: null };
            if (item.kind === 'image') item.thumb = URL.createObjectURL(file);
            sent.push(item);
            renderSent();
            if (first) { first = false; playSent(sent.length - 1); }
            row.remove();
          });
        }).catch(function (err) {
          row.classList.add('err');
          row.querySelector('.q-pct').textContent = err.message;
          setTimeout(function () { row.remove(); }, 6000);
        });
      });
    });
  }

  // ------------------------------------------------------------------ subtitles
  function loadSubs(file) {
    return file.arrayBuffer().then(function (buf) {
      var name = (file.name || 'Subtitles').replace(/\.[^.]+$/, '');
      return { name: name, cues: TVSubs.parse(TVSubs.decode(buf), file.name) };
    });
  }
  function subsError(e) { snack(e && e.message ? e.message : 'Couldn’t read those subtitles'); }

  /** Asks whether to add subtitles to a video that was picked without them. Resolves when answered. */
  function askSubs(item) {
    return new Promise(function (resolve) {
      var sheet = $('subSheet'), pick = $('subPick');
      $('subSheetBody').textContent = item.name;
      sheet.classList.remove('hidden');
      function done(subs) {
        sheet.classList.add('hidden');
        pick.onchange = null;
        $('subSkip').onclick = null;
        sheet.onclick = null;
        item.subs = subs || null;
        resolve();
      }
      $('subSkip').onclick = function () { keepAwake(true); done(null); };
      sheet.onclick = function (e) { if (e.target === sheet) done(null); };
      pick.onchange = function () {
        var f = pick.files && pick.files[0];
        pick.value = '';
        if (!f) return;
        keepAwake(true);
        loadSubs(f).then(function (sb) { done(sb); }, function (e) { subsError(e); done(null); });
      };
    });
  }

  /** Adds or replaces subtitles on the video that's playing now. */
  function attachSubs(file) {
    loadSubs(file).then(function (sb) {
      if (activeSent >= 0 && sent[activeSent] && status.owner === myId) sent[activeSent].subs = sb;
      send({ type: 'subs', name: sb.name, cues: sb.cues });
      snack('Subtitles added: ' + sb.name);
    }, subsError);
  }

  $('audioSelect').addEventListener('change', function () {
    send({ type: 'audio-track', i: Number(this.value) });
    this.blur();
  });
  $('subInput').addEventListener('change', function () { if (this.files[0]) attachSubs(this.files[0]); this.value = ''; });
  $('subOff').addEventListener('click', function () {
    if (activeSent >= 0 && sent[activeSent] && status.owner === myId) sent[activeSent].subs = null;
    send({ type: 'subs', off: true });
  });
  Array.prototype.forEach.call(document.querySelectorAll('[data-suboff]'), function (b) {
    b.addEventListener('click', function () { send({ type: 'subs-offset', d: Number(b.dataset.suboff) }); });
  });
  // iOS greys out file types it doesn't know (.srt, .ass) when they're listed, so let it show everything.
  if (isIOS) Array.prototype.forEach.call(document.querySelectorAll('.sub-input'), function (i) { i.removeAttribute('accept'); });


  function playSent(i, at) {
    var it = sent[i];
    if (!it) return;
    activeSent = i;
    renderSent();
    if (!it.file) { send({ type: 'play', kind: it.kind, src: it.src, name: it.name }); return; }
    keepAwake(true); // inside the tap / file-pick gesture, so the phone allows it
    registerStream(it.file).then(function (src) {
      var msg = { type: 'play', kind: it.kind, src: src, name: it.name, size: it.file.size, at: at || 0 };
      if (it.subs) { msg.subs = it.subs; }
      if (it.audio) { msg.audio = it.audio; }
      send(msg);
    }).catch(function (e) { snack('Couldn’t stream: ' + e.message); });
  }

  function renderSent() {
    var g = $('sent');
    $('sentWrap').classList.toggle('hidden', !sent.length);
    g.innerHTML = '';
    sent.forEach(function (it, i) {
      var b = document.createElement('button');
      b.className = 'thumb' + (i === activeSent ? ' active' : '');
      b.type = 'button';
      if (it.thumb) { var im = document.createElement('img'); im.src = it.thumb; im.alt = ''; b.appendChild(im); }
      else { var s = document.createElement('span'); s.textContent = it.name.slice(0, 18); b.appendChild(s); }
      if (it.kind !== 'image') { var t = document.createElement('span'); t.className = 'tag'; t.textContent = it.kind === 'audio' ? '♪' : '▶'; b.appendChild(t); }
      b.addEventListener('click', function () { playSent(i); });
      g.appendChild(b);
    });
  }

  function imageIdx() { return sent.map(function (x, i) { return x.kind === 'image' ? i : -1; }).filter(function (i) { return i >= 0; }); }
  function updateGalleryCount() {
    var ids = imageIdx(), pos = ids.indexOf(activeSent);
    $('galleryCount').textContent = (pos + 1) + ' / ' + ids.length;
  }
  function stepGallery(d) {
    var ids = imageIdx(); if (!ids.length) return;
    var pos = ids.indexOf(activeSent);
    playSent(ids[(pos + d + ids.length) % ids.length]);
  }
  $('prevBtn').addEventListener('click', function () { stepGallery(-1); });
  $('nextBtn').addEventListener('click', function () { stepGallery(1); });

  $('fileInput').addEventListener('change', function () { sendFiles(this.files); this.value = ''; });
  $('cameraInput').addEventListener('change', function () { sendFiles(this.files); this.value = ''; });

  // Desktop: drag & drop files or links anywhere.
  var dragDepth = 0;
  document.addEventListener('dragenter', function (e) { e.preventDefault(); if (token) { dragDepth++; $('drop').classList.remove('hidden'); } });
  document.addEventListener('dragleave', function () { if (--dragDepth <= 0) { dragDepth = 0; $('drop').classList.add('hidden'); } });
  document.addEventListener('dragover', function (e) { e.preventDefault(); });
  document.addEventListener('drop', function (e) {
    e.preventDefault();
    dragDepth = 0;
    $('drop').classList.add('hidden');
    if (!token) return;
    var dt = e.dataTransfer;
    if (dt.files && dt.files.length) return sendFiles(dt.files);
    var url = dt.getData('text/uri-list') || dt.getData('text/plain');
    if (url && send({ type: 'open', url: url.split('\n')[0].trim() })) snack('Sent to TV');
  });
  // Paste a link or image anywhere outside an input.
  document.addEventListener('paste', function (e) {
    if (!token || /INPUT|TEXTAREA/.test((e.target || {}).tagName)) return;
    var files = e.clipboardData && e.clipboardData.files;
    if (files && files.length) return sendFiles(files);
    var text = e.clipboardData && e.clipboardData.getData('text');
    if (text && /^https?:\/\//i.test(text.trim()) && send({ type: 'open', url: text.trim() })) snack('Sent to TV');
  });

  // ------------------------------------------------------------------ live: screen + camera (WebRTC)
  var canScreen = !isMobile; // desktop Chrome / Safari / Edge / Firefox
  var canCamera = true;

  function setupTiles() {
    var secure = window.isSecureContext;
    $('screenTile').classList.toggle('hidden', !canScreen);
    $('screenSub').textContent = secure ? 'Tab, window or screen' : 'Needs secure mode';
    $('liveSub').textContent = secure ? 'Stream in real time' : 'Needs secure mode';
    // Without capture support the photo tile already opens the camera on phones.
    $('cameraTile').classList.toggle('hidden', !isMobile);
  }

  function secureSheet(what) {
    if (!httpsPort) { snack('Secure mode isn’t available on this TV'); return; }
    var url = 'https://' + location.hostname + ':' + httpsPort + '/#t=' + encodeURIComponent(token) + '&n=' + encodeURIComponent(name);
    $('sheetTitle').textContent = 'Switch to secure mode';
    $('sheetBody').innerHTML = '';
    var p1 = document.createElement('span');
    p1.textContent = 'Browsers only allow ' + what + ' on a secure (https) page. Your TV made its own certificate, so the browser will warn that the connection “isn’t private”. That’s expected on your home network: choose ' +
      (isIOS ? '“Show Details” → “visit this website”.' : '“Advanced” → “Proceed”.') + ' You only need to do this once.';
    $('sheetBody').appendChild(p1);
    $('sheetGo').href = url;
    $('sheet').classList.remove('hidden');
  }
  $('sheetCancel').addEventListener('click', function () { $('sheet').classList.add('hidden'); });
  $('sheet').addEventListener('click', function (e) { if (e.target === this) this.classList.add('hidden'); });

  $('screenTile').addEventListener('click', function () {
    if (!window.isSecureContext) return secureSheet('screen sharing');
    if (!navigator.mediaDevices || !navigator.mediaDevices.getDisplayMedia) return snack('This browser can’t share its screen');
    startLive('screen');
  });
  $('liveTile').addEventListener('click', function () {
    if (!window.isSecureContext) return secureSheet('live camera');
    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) return snack('This browser can’t stream its camera');
    startLive('camera');
  });
  $('liveStop').addEventListener('click', function () { stopLive(); });

  function fixCandidate(line) {
    return myIp ? String(line).replace(/ [0-9a-f-]+\.local /i, ' ' + myIp + ' ') : line;
  }

  function startLive(kind) {
    if (pc) stopLive();
    var get = kind === 'screen'
      ? navigator.mediaDevices.getDisplayMedia({ video: { frameRate: { ideal: 30, max: 60 }, width: { max: 1920 }, height: { max: 1080 } }, audio: true })
      : navigator.mediaDevices.getUserMedia({ video: { facingMode: 'environment', width: { ideal: 1920 }, height: { ideal: 1080 } }, audio: true });
    get.then(function (s) {
      stream = s;
      liveKind = kind;
      liveId = Math.random().toString(36).slice(2);
      var id = liveId;
      pc = new RTCPeerConnection({ iceServers: [] });
      var conn = pc;
      s.getTracks().forEach(function (t) {
        if (t.kind === 'video' && kind === 'screen' && 'contentHint' in t) t.contentHint = 'detail';
        conn.addTrack(t, s);
        t.addEventListener('ended', function () { if (pc === conn) stopLive(); });
      });
      preferH264(conn);
      conn.onicecandidate = function (e) {
        if (e.candidate) send({ type: 'rtc-ice', id: id, candidate: { candidate: fixCandidate(e.candidate.candidate), sdpMid: e.candidate.sdpMid, sdpMLineIndex: e.candidate.sdpMLineIndex } });
      };
      conn.onconnectionstatechange = function () {
        if (pc !== conn) return;
        if (conn.connectionState === 'connected') $('liveText').textContent = (kind === 'screen' ? 'Sharing screen' : 'Streaming camera') + ' to TV';
        if (conn.connectionState === 'failed') { snack('Couldn’t reach the TV for streaming'); stopLive(); }
      };
      $('liveBar').classList.remove('hidden');
      $('liveText').textContent = 'Connecting…';
      return conn.createOffer().then(function (o) { return conn.setLocalDescription(o); }).then(function () {
        var sdp = conn.localDescription.sdp.split('\r\n').map(function (l) { return l.indexOf('a=candidate') === 0 ? fixCandidate(l) : l; }).join('\r\n');
        send({ type: 'rtc-offer', id: id, sdp: sdp, label: kind === 'screen' ? 'Screen' : 'Camera' });
      });
    }).catch(function (e) {
      if (e && e.name !== 'NotAllowedError' && e.name !== 'AbortError') snack('Couldn’t start: ' + (e.message || e.name));
      stopLive(true);
    });
  }

  // The TV decodes H.264 in hardware; VP8/VP9 may fall back to software.
  function preferH264(conn) {
    if (!window.RTCRtpSender || !RTCRtpSender.getCapabilities) return;
    var caps = RTCRtpSender.getCapabilities('video');
    if (!caps) return;
    var h264 = caps.codecs.filter(function (c) { return /h264/i.test(c.mimeType); });
    var rest = caps.codecs.filter(function (c) { return !/h264/i.test(c.mimeType); });
    if (!h264.length) return;
    conn.getTransceivers().forEach(function (t) {
      if (t.sender && t.sender.track && t.sender.track.kind === 'video' && t.setCodecPreferences) {
        try { t.setCodecPreferences(h264.concat(rest)); } catch (_) {}
      }
    });
  }

  function tuneBitrate() {
    if (!pc) return;
    pc.getSenders().forEach(function (s) {
      if (!s.track || s.track.kind !== 'video' || !s.getParameters) return;
      var p = s.getParameters();
      if (!p.encodings || !p.encodings.length) p.encodings = [{}];
      p.encodings[0].maxBitrate = 8000000;
      if (liveKind === 'screen') p.degradationPreference = 'maintain-resolution';
      s.setParameters(p).catch(function () {});
    });
  }

  function stopLive(quiet) {
    if (!pc && !stream) { $('liveBar').classList.add('hidden'); return; }
    if (!quiet) send({ type: 'rtc-stop', id: liveId });
    if (pc) { try { pc.close(); } catch (_) {} }
    if (stream) stream.getTracks().forEach(function (t) { t.stop(); });
    pc = null; stream = null; liveKind = null; liveId = '';
    $('liveBar').classList.add('hidden');
  }

  // ------------------------------------------------------------------ boot
  document.addEventListener('visibilitychange', function () {
    if (document.visibilityState !== 'visible' || !token) return;
    if (!ws || ws.readyState > 1) checkToken();
    else if (ws.readyState === 1) send({ type: 'status?' }); // phones pause background pages; refresh what the TV is doing
  });
  checkToken();
})();

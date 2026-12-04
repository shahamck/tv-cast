/* TV Cast receiver: runs in the TV app's WebView (or a browser tab for development). */
(function () {
  'use strict';
  var KEY = new URLSearchParams(location.hash.slice(1)).get('k') || '';
  var Native = window.Native || null; // Android bridge, absent in a desktop browser
  var $ = function (id) { return document.getElementById(id); };

  var els = {
    idle: $('idle'), stage: $('stage'), image: $('image'), video: $('video'), live: $('live'),
    frame: $('frame'), audio: $('audio'), audioTitle: $('audioTitle'), spinner: $('spinner'),
    hud: $('hud'), hudTitle: $('hudTitle'), hudFrom: $('hudFrom'), hudFill: $('hudFill'),
    hudT: $('hudT'), hudD: $('hudD'), toast: $('toast'), devices: $('devices'), subs: $('subs')
  };

  var info = {};
  var ws = null;
  var devices = {};      // sender id -> name
  var current = null;    // { kind: video|audio|image|live|web|external, name, from }
  var pc = null, liveFrom = null, liveId = '', remoteSet = false, pendingIce = [];

  // ------------------------------------------------------------------ idle screen
  function tickClock() {
    var d = new Date();
    $('clock').textContent = String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0');
  }
  setInterval(tickClock, 10000); tickClock();

  function loadInfo() {
    return fetch('/api/info?k=' + encodeURIComponent(KEY)).then(function (r) { return r.json(); }).then(function (j) {
      info = j;
      var url = 'http://' + j.ip + ':' + j.http;
      $('url').textContent = url.replace('http://', '');
      $('pin').textContent = j.pin;
      drawQr(url + '/?pin=' + j.pin);
    }).catch(function () { setTimeout(loadInfo, 2000); });
  }

  function drawQr(text) {
    if (!window.qrcode) return;
    var q = qrcode(0, 'M');
    q.addData(text);
    q.make();
    var n = q.getModuleCount(), m = 2, size = n + m * 2, d = '';
    for (var r = 0; r < n; r++) for (var c = 0; c < n; c++) if (q.isDark(r, c)) d += 'M' + (c + m) + ' ' + (r + m) + 'h1v1h-1z';
    $('qr').innerHTML = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ' + size + ' ' + size + '" shape-rendering="crispEdges">' +
      '<rect width="100%" height="100%" fill="#fff"/><path fill="#0a0a0b" d="' + d + '"/></svg>';
  }

  function renderDevices() {
    var ids = Object.keys(devices);
    els.devices.innerHTML = ids.length ? '' : '<span>No devices connected</span>';
    ids.forEach(function (id) {
      var s = document.createElement('span');
      s.className = 'chip';
      s.textContent = devices[id];
      els.devices.appendChild(s);
    });
  }

  var toastTimer;
  function toast(text) {
    els.toast.textContent = text;
    els.toast.classList.add('show');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { els.toast.classList.remove('show'); }, 3200);
  }

  // ------------------------------------------------------------------ socket
  function connect() {
    var proto = location.protocol === 'https:' ? 'wss://' : 'ws://';
    ws = new WebSocket(proto + location.host + '/ws?role=receiver&k=' + encodeURIComponent(KEY));
    ws.onmessage = function (e) {
      var env;
      try { env = JSON.parse(e.data); } catch (_) { return; }
      try { handle(env.from, env.msg || {}); } catch (err) { console.error(err); }
    };
    ws.onclose = function () { setTimeout(connect, 1000); };
  }

  function send(to, obj) {
    if (ws && ws.readyState === 1) ws.send(to + '\n' + JSON.stringify(obj));
  }

  function handle(from, m) {
    if (from === 'server') {
      if (m.type === 'join') {
        devices[m.id] = m.name;
        renderDevices();
        toast(m.name + ' connected');
        sendStatus(m.id);
      } else if (m.type === 'leave') {
        if (devices[m.id]) toast(devices[m.id] + ' left');
        var who = devices[m.id] || 'The device';
        delete devices[m.id];
        renderDevices();
        if (liveFrom === m.id) stopAll();
        else if (current && current.owner === m.id) {
          // The file lived on that device; it resumes from here if the page reconnects.
          stopAll();
          toast(who + ' disconnected. Reopen TV Cast there to continue.');
        }
      } else if (m.type === 'info') {
        loadInfo();
      }
      return;
    }
    var name = devices[from] || 'Device';
    switch (m.type) {
      case 'open': openUrl(String(m.url || ''), from, name); break;
      case 'play': playMedia(m, from, name); break;
      case 'control': control(m); break;
      case 'rtc-offer': startLive(from, name, m); break;
      case 'rtc-ice': if (m.id === liveId) addIce(from, m.candidate); break;
      case 'rtc-stop': if (liveFrom === from && m.id === liveId) stopAll(); break;
      case 'status?': sendStatus(from); break;
      case 'subs': setSubs(m.off ? null : m, name); break;
      case 'audio-track': selectAudio(Number(m.i)); break;
      case 'subs-offset': if (subs && isFinite(m.d)) { subs.offset = Math.round((subs.offset + Number(m.d)) * 10) / 10; toast('Subtitles ' + (subs.offset > 0 ? '+' : '') + subs.offset.toFixed(1) + 's'); sendStatus('*'); } break;
    }
  }

  // ------------------------------------------------------------------ content
  function hideMedia() {
    [els.image, els.video, els.live, els.frame, els.audio, els.spinner].forEach(function (el) { el.classList.add('hidden'); });
  }

  function showStage() {
    els.idle.classList.add('hidden');
    els.stage.classList.remove('hidden');
    if (Native && Native.toFront) Native.toFront();
  }

  function stopAll(silent) {
    // Another app (e.g. YouTube) can't be remote-controlled; coming back to the front stops it.
    if (current && current.kind === 'external' && Native && Native.toFront) Native.toFront();
    if (current && current.native) leaveNative();
    var v = els.video;
    v.pause(); v.removeAttribute('src'); v.load();
    els.image.removeAttribute('src');
    els.frame.removeAttribute('src');
    stopLive();
    if (Native && Native.closeWeb) Native.closeWeb();
    hideMedia();
    setSubs(null);
    current = null;
    els.stage.classList.add('hidden');
    els.idle.classList.remove('hidden');
    hideHud();
    if (!silent) sendStatus('*');
  }

  var YT = /^(?:https?:\/\/)?(?:www\.|m\.|music\.)?(?:youtube\.com\/(?:watch\?(?:.*&)?v=|shorts\/|live\/|embed\/)|youtu\.be\/)([\w-]{6,})/i;
  var VIDEO_EXT = /\.(mp4|m4v|mov|webm|mkv)(\?|#|$)/i;
  var AUDIO_EXT = /\.(mp3|m4a|aac|wav|ogg|oga|flac)(\?|#|$)/i;
  var IMAGE_EXT = /\.(jpe?g|png|gif|webp|avif|bmp|svg)(\?|#|$)/i;

  function hostOf(url) {
    try { return new URL(url).hostname.replace(/^www\./, ''); } catch (_) { return url; }
  }
  function lastPart(url) {
    try { return decodeURIComponent(new URL(url).pathname.split('/').pop()) || hostOf(url); } catch (_) { return url; }
  }

  function openUrl(url, from, name) {
    url = url.trim();
    if (!url) return;
    if (!/^[a-z][a-z0-9+.-]*:/i.test(url)) url = 'https://' + url;
    if (!/^https?:/i.test(url)) return; // no intent:, file:, javascript: …
    var yt = url.match(YT);
    if (VIDEO_EXT.test(url)) return playMedia({ kind: 'video', src: url, name: lastPart(url) }, from, name);
    if (AUDIO_EXT.test(url)) return playMedia({ kind: 'audio', src: url, name: lastPart(url) }, from, name);
    if (IMAGE_EXT.test(url)) return playMedia({ kind: 'image', src: url, name: lastPart(url) }, from, name);

    stopAll(true);
    if (yt && Native && Native.openExternal && Native.openExternal(url)) {
      current = { kind: 'external', name: 'YouTube', from: name };
      toast('Opening YouTube from ' + name);
      sendStatus('*');
      return;
    }
    if (Native && Native.openWeb) {
      Native.openWeb(url);
      current = { kind: 'web', name: hostOf(url), from: name, url: url };
    } else {
      // Desktop dev fallback: show it in an iframe (many sites refuse to be framed).
      showStage();
      els.frame.src = yt ? 'https://www.youtube.com/embed/' + yt[1] + '?autoplay=1' : url;
      els.frame.classList.remove('hidden');
      current = { kind: 'web', name: hostOf(url), from: name, url: url };
    }
    toast(name + ' opened ' + hostOf(url));
    sendStatus('*');
  }

  function mediaUrl(src) {
    if (src.charAt(0) === '/') return src + (src.indexOf('?') < 0 ? '?' : '&') + 'k=' + encodeURIComponent(KEY);
    return src;
  }

  function playMedia(m, from, name) {
    var kind = m.kind === 'image' || m.kind === 'audio' ? m.kind : 'video';
    var src = mediaUrl(String(m.src || ''));
    if (!src) return;
    var keepVideo = current && (current.kind === 'video' || current.kind === 'audio') && kind !== 'image';
    if (!keepVideo) stopAll(true);
    else { stopLive(); hideMedia(); }
    showStage();
    current = { kind: kind, name: m.name || 'Untitled', from: name, src: src, mime: m.mime || '', size: Number(m.size) || 0,
      owner: String(m.src || '').indexOf('/stream/') === 0 ? from : null, resumeAt: Number(m.at) > 2 ? Number(m.at) : 0 };

    if (kind === 'image') {
      var img = els.image;
      els.spinner.classList.remove('hidden');
      img.style.opacity = 0;
      img.onload = function () { els.spinner.classList.add('hidden'); img.classList.remove('hidden'); img.style.opacity = 1; };
      img.onerror = function () { els.spinner.classList.add('hidden'); toast("Couldn't show " + current.name); };
      img.src = src;
      showHud(true);
      sendStatus('*');
      return;
    }

    var v = els.video;
    els.spinner.classList.remove('hidden');
    if (kind === 'audio') {
      els.audio.classList.remove('hidden');
      els.audioTitle.textContent = current.name;
    } else {
      v.classList.remove('hidden');
    }
    setSubs(kind === 'video' && m.subs ? m.subs : null);
    current.audioInfo = Array.isArray(m.audio) ? m.audio.slice(0, 32) : null;
    // Only the native player can switch audio tracks, so multi-audio files start there.
    var multiAudio = current.audioInfo && current.audioInfo.length > 1;
    if (kind === 'video' && (NATIVE_FIRST.test(src) || multiAudio) && goNative('')) return;
    v.src = src;
    v.currentTime = 0;
    var p = v.play();
    if (p && p.catch) p.catch(function () { /* autoplay blocked in a desktop tab; the sender can press play */ });
    showHud();
    sendStatus('*');
  }

  // ------------------------------------------------------------------ native player
  // Android's own MediaPlayer has the TV's hardware decoders (AC3, E-AC3, DTS, HEVC, MKV).
  // It draws behind this page, which turns transparent so the HUD still shows on top.
  var NATIVE_FIRST = /\.(mkv|avi|ts|m2ts|wmv|flv)(\?|$)/i;
  var nativePoll = null, nativeLast = '';

  function goNative(reason) {
    if (!current || (current.kind !== 'video' && current.kind !== 'audio') || current.native) return false;
    if (!Native || !Native.nativePlay) return false;
    var v = els.video, at = v.currentTime || 0;
    v.pause(); v.removeAttribute('src'); v.load();
    current.native = true;
    current.resumeAt = Math.max(current.resumeAt || 0, at > 2 ? at : 0);
    hideMedia();
    if (current.kind === 'audio') els.audio.classList.remove('hidden');
    els.spinner.classList.remove('hidden');
    document.documentElement.classList.add('native');
    Native.nativePlay(new URL(current.src, location.href).href);
    nativeLast = 'preparing';
    clearInterval(nativePoll);
    nativePoll = setInterval(pollNative, 500);
    if (reason) toast(reason + ' Switched to the TV’s own player.');
    showHud();
    sendStatus('*');
    return true;
  }

  function leaveNative() {
    clearInterval(nativePoll);
    nativePoll = null;
    if (Native && Native.nativeControl) Native.nativeControl('stop', 0);
    document.documentElement.classList.remove('native');
  }

  function nativeState() {
    try { return JSON.parse(Native.nativeState()); } catch (_) { return { state: 'error', t: 0, d: 0 }; }
  }

  function pollNative() {
    if (!current || !current.native) return;
    var st = nativeState();
    if (st.state === 'playing' && current.resumeAt) { Native.nativeControl('seek', current.resumeAt); current.resumeAt = 0; }
    els.spinner.classList.toggle('hidden', st.state !== 'preparing' && st.state !== 'buffering');
    els.stage.classList.toggle('paused', st.state === 'paused');
    if (st.state !== nativeLast) {
      nativeLast = st.state;
      if (st.state === 'paused') showHud();
      if (st.state === 'error') {
        clearInterval(nativePoll);
        toast(current.owner ? 'Lost the stream from ' + current.from + ', or this TV can’t play ' + current.name
                            : "This TV can't play " + current.name);
      }
      sendStatus('*');
    }
    var tj = Native.nativeTracks ? String(Native.nativeTracks()) : '';
    if (tj !== current.tracksJson) {
      current.tracksJson = tj;
      try { current.tracks = JSON.parse(tj); } catch (_) { current.tracks = null; }
      sendStatus('*');
    }
    updateHud();
    throttledStatus();
  }

  // ------------------------------------------------------------------ audio tracks
  var ISO3 = { eng: 'en', hin: 'hi', tam: 'ta', tel: 'te', mal: 'ml', kan: 'kn', ben: 'bn', mar: 'mr', guj: 'gu', pan: 'pa', urd: 'ur',
    ori: 'or', asm: 'as', san: 'sa', nep: 'ne', sin: 'si', ara: 'ar', fre: 'fr', fra: 'fr', ger: 'de', deu: 'de', spa: 'es', ita: 'it',
    por: 'pt', rus: 'ru', jpn: 'ja', kor: 'ko', chi: 'zh', zho: 'zh', tha: 'th', vie: 'vi', ind: 'id', msa: 'ms', may: 'ms', tur: 'tr',
    per: 'fa', fas: 'fa', heb: 'he', dut: 'nl', nld: 'nl', pol: 'pl', swe: 'sv', nor: 'no', dan: 'da', fin: 'fi', gre: 'el', ell: 'el' };
  var langNames = window.Intl && Intl.DisplayNames ? new Intl.DisplayNames(['en'], { type: 'language' }) : null;
  function langName(code) {
    code = String(code || '').toLowerCase().split(/[-_]/)[0];
    if (!code || code === 'und' || code === 'mis' || code === 'zxx') return '';
    var two = ISO3[code] || code;
    try { var n = langNames && langNames.of(two); if (n && n.toLowerCase() !== two) return n; } catch (_) {}
    return code.toUpperCase();
  }
  var MIME_CODEC = { 'audio/ac3': 'AC3', 'audio/ac4': 'AC4', 'audio/vnd.dts.uhd;profile=p2': 'DTS:X', 'audio/mhm1': 'MPEG-H', 'audio/eac3': 'E-AC3', 'audio/eac3-joc': 'Atmos', 'audio/mp4a-latm': 'AAC', 'audio/vnd.dts': 'DTS',
    'audio/vnd.dts.hd': 'DTS-HD', 'audio/true-hd': 'TrueHD', 'audio/mpeg': 'MP3', 'audio/opus': 'Opus', 'audio/vorbis': 'Vorbis', 'audio/flac': 'FLAC', 'audio/raw': 'PCM' };
  function channels(n) { return n === 1 ? 'Mono' : n === 2 ? 'Stereo' : n === 6 ? '5.1' : n === 8 ? '7.1' : n ? n + 'ch' : ''; }

  /** Tracks as the TV's player sees them, labelled with what the phone read from the file. */
  function audioList() {
    if (!current || current.kind !== 'video') return null;
    var t = current.native && current.tracks;
    if (!t || !t.audio || !t.audio.length) {
      // Web player: it can't switch, but show what the phone read from the file (one track).
      var fi = current.audioInfo;
      if (!fi || !fi.length) return null;
      t = { audio: fi.map(function (f, k) { return { i: k }; }), selected: 0 };
    }
    var info = current.audioInfo && current.audioInfo.length === t.audio.length ? current.audioInfo : null;
    var seen = {};
    var list = t.audio.map(function (a, k) {
      var f = info ? info[k] : {};
      var lang = langName(a.lang && a.lang !== 'und' ? a.lang : f.lang);
      var title = a.label || f.title || '';
      var parts = [lang || 'Track ' + (k + 1)];
      if (title && title.toLowerCase() !== lang.toLowerCase()) parts.push(title);
      var tech = [MIME_CODEC[a.mime] || f.codec || '', channels(a.ch || f.ch)].filter(Boolean).join(' ');
      if (tech) parts.push(tech);
      var label = parts.join(' · ') + (a.ok === false ? ' (not supported)' : '');
      seen[label] = (seen[label] || 0) + 1;
      return { i: a.i, label: label };
    });
    list.forEach(function (x, k) { if (seen[x.label] > 1) x.label += ' (' + (k + 1) + ')'; });
    return { tracks: list, selected: t.selected };
  }

  function selectAudio(i) {
    var list = audioList();
    if (!list || list.tracks.length < 2 || !current.native || !isFinite(i)) return;
    var pick = list.tracks.filter(function (x) { return x.i === i; })[0];
    if (!pick) return;
    Native.nativeSelectAudio(i);
    toast('Audio: ' + pick.label);
    showHud();
  }

  // Menu on the remote during playback steps through the audio tracks.
  window.tvMenu = function () {
    var list = audioList();
    if (!list) return false;
    if (list.tracks.length < 2) { toast('This video has one audio track: ' + list.tracks[0].label); return true; }
    var k = 0;
    list.tracks.forEach(function (x, n) { if (x.i === list.selected) k = n; });
    selectAudio(list.tracks[(k + 1) % list.tracks.length].i);
    return true;
  };

  /** Position of whatever is playing: {t, d, paused} in seconds. */
  function mediaTime() {
    if (current && current.native) {
      var st = nativeState();
      return { t: st.t || 0, d: st.d || 0, paused: !(st.state === 'playing' || st.state === 'buffering' || st.state === 'preparing') };
    }
    var v = els.video;
    return { t: v.currentTime || 0, d: isFinite(v.duration) ? v.duration : 0, paused: v.paused };
  }

  els.video.addEventListener('error', function () {
    if (!current || (current.kind !== 'video' && current.kind !== 'audio')) return;
    var code = els.video.error ? els.video.error.code : 0;
    if (code === 2 && current.owner) {
      // MEDIA_ERR_NETWORK on a stream: the sending device went away.
      toast('Lost the stream from ' + current.from + '. Keep the page open on that device.');
      els.spinner.classList.add('hidden');
      sendStatus('*');
      return;
    }
    if (!goNative('This format needs the TV’s player.')) toast("This TV can't play " + current.name);
    sendStatus('*');
  });

  // Chrome's player skips audio it can't decode (AC3 / DTS, common in movie files) and plays
  // the picture silently. Spot that and use the TV's player, which has those decoders.
  var audioCheck;
  els.video.addEventListener('playing', function () {
    clearTimeout(audioCheck);
    var c = current;
    if (!c || c.kind !== 'video' || c.audioChecked) return;
    audioCheck = setTimeout(function () {
      var v = els.video;
      if (current !== c || v.paused || !('webkitAudioDecodedByteCount' in v)) return;
      c.audioChecked = true;
      var silentPicture = v.webkitVideoDecodedByteCount > 0 && v.webkitAudioDecodedByteCount === 0;
      var noPicture = v.videoWidth === 0 && v.webkitAudioDecodedByteCount > 0;
      // A silent MP4 is usually just a clip without audio, so only act on movie containers / big files.
      if (silentPicture && (/\.(mkv|avi|ts|m2ts|wmv|mov)(\?|$)/i.test(c.src) || c.size > 300e6)) goNative('No sound in the web player.');
      else if (noPicture) goNative('No picture in the web player.');
    }, 3000);
  });

  ['playing', 'pause', 'seeked', 'loadedmetadata', 'volumechange', 'ended'].forEach(function (ev) {
    els.video.addEventListener(ev, function () {
      if (ev === 'playing' || ev === 'loadedmetadata') els.spinner.classList.add('hidden');
      if (ev === 'pause' || ev === 'seeked' || ev === 'playing') showHud();
      els.stage.classList.toggle('paused', els.video.paused);
      sendStatus('*');
    });
  });
  els.video.addEventListener('loadedmetadata', function () {
    if (current && current.resumeAt && !current.native) { els.video.currentTime = current.resumeAt; current.resumeAt = 0; }
  });
  els.video.addEventListener('waiting', function () { els.spinner.classList.remove('hidden'); });
  els.video.addEventListener('timeupdate', function () { updateHud(); throttledStatus(); });

  function control(m) {
    var v = els.video, playing = current && (current.kind === 'video' || current.kind === 'audio');
    if (playing && current.native && /^(toggle|play|pause|seek|skip)$/.test(m.action)) {
      var val = m.action === 'seek' ? Number(m.t) : m.action === 'skip' ? Number(m.d) : 0;
      if (isFinite(val)) Native.nativeControl(m.action, val);
      showHud();
      setTimeout(function () { sendStatus('*'); }, 300);
      return;
    }
    switch (m.action) {
      case 'toggle': if (playing) { v.paused ? v.play() : v.pause(); } break;
      case 'play': if (playing) v.play(); break;
      case 'pause': if (playing) v.pause(); break;
      case 'seek': if (playing && isFinite(m.t)) v.currentTime = Math.max(0, Number(m.t)); break;
      case 'skip': if (playing && isFinite(m.d)) v.currentTime = Math.max(0, v.currentTime + Number(m.d)); break;
      case 'stop': stopAll(); return;
      case 'volume': setVolume(Number(m.v)); break;
      case 'volStep': stepVolume(Number(m.d) > 0 ? 1 : -1); break;
      case 'mute': v.muted = !v.muted; break;
      case 'back': if (Native && Native.webBack) Native.webBack(); break;
    }
    sendStatus('*');
  }

  // ------------------------------------------------------------------ volume
  function getVolume() {
    if (Native && Native.getVolume) {
      var p = String(Native.getVolume()).split('/');
      return Math.round(100 * Number(p[0]) / Math.max(1, Number(p[1])));
    }
    return Math.round(els.video.volume * 100);
  }
  function setVolume(pct) {
    if (!isFinite(pct)) return;
    pct = Math.max(0, Math.min(100, pct));
    if (Native && Native.setVolume) Native.setVolume(pct);
    else els.video.volume = pct / 100;
  }
  function stepVolume(dir) {
    if (Native && Native.stepVolume) Native.stepVolume(dir);
    else setVolume(getVolume() + dir * 5);
  }

  // ------------------------------------------------------------------ status → senders
  function sendStatus(to) {
    var v = els.video, c = current;
    var s = { type: 'status', volume: getVolume(), muted: v.muted };
    if (c) {
      s.kind = c.kind; s.name = c.name; s.from = c.from;
      if (c.kind === 'video' || c.kind === 'audio') {
        var mt = mediaTime();
        s.paused = mt.paused; s.t = mt.t; s.d = mt.d;
      }
      if (c.kind === 'live') s.liveFrom = liveFrom;
      if (c.owner) s.owner = c.owner;
      if (subs) s.subs = { name: subs.name, offset: subs.offset, count: subs.cues.length };
      var al = c.kind === 'video' && audioList();
      if (al) s.audio = al;
    } else s.kind = 'idle';
    send(to || '*', s);
  }
  var lastStatus = 0;
  function throttledStatus() {
    var now = Date.now();
    if (now - lastStatus > 1000) { lastStatus = now; sendStatus('*'); }
  }

  // ------------------------------------------------------------------ HUD
  var hudTimer;
  function showHud(noBar) {
    if (!current) return;
    els.hudTitle.textContent = current.name;
    els.hudFrom.textContent = 'from ' + current.from;
    els.hud.classList.toggle('nobar', !!noBar || current.kind === 'live');
    updateHud();
    els.hud.classList.add('show');
    clearTimeout(hudTimer);
    hudTimer = setTimeout(function () { if (!mediaTime().paused || noBar || (current && current.kind === 'live')) hideHud(); }, 3500);
  }
  function hideHud() { els.hud.classList.remove('show'); }
  function fmt(s) {
    s = Math.max(0, Math.floor(s || 0));
    var h = Math.floor(s / 3600), m = Math.floor(s / 60) % 60, x = s % 60;
    return (h ? h + ':' + String(m).padStart(2, '0') : m) + ':' + String(x).padStart(2, '0');
  }
  function updateHud() {
    var mt = mediaTime(), d = mt.d;
    els.hudFill.style.width = d ? (100 * mt.t / d) + '%' : '0';
    els.hudT.textContent = fmt(mt.t);
    els.hudD.textContent = d ? fmt(d) : '';
  }

  // ------------------------------------------------------------------ live (WebRTC)
  // Browsers hide LAN IPs behind random "xxxx.local" mDNS names. Both ends know the
  // real addresses (the TV knows its own; each sender learns its own from the server),
  // so candidates are rewritten to plain IPs to avoid relying on mDNS resolution.
  function fixCandidate(line) {
    return info.ip ? String(line).replace(/ [0-9a-f-]+\.local /i, ' ' + info.ip + ' ') : line;
  }

  function stopLive() {
    if (pc) { try { pc.close(); } catch (_) {} }
    if (pc && liveFrom) send(liveFrom, { type: 'rtc-ended', id: liveId });
    pc = null; liveFrom = null; liveId = ''; remoteSet = false; pendingIce = [];
    els.live.srcObject = null;
  }

  function startLive(from, name, m) {
    stopAll(true);
    liveFrom = from;
    liveId = String(m.id || '');
    var id = liveId;
    current = { kind: 'live', name: m.label || 'Screen', from: name };
    var conn = new RTCPeerConnection({ iceServers: [] });
    pc = conn;
    conn.ontrack = function (e) {
      var stream = e.streams && e.streams[0] ? e.streams[0] : new MediaStream([e.track]);
      if (els.live.srcObject !== stream) els.live.srcObject = stream;
      els.live.muted = false;
      var p = els.live.play();
      if (p && p.catch) p.catch(function () { els.live.muted = true; els.live.play(); });
      els.spinner.classList.add('hidden');
      els.live.classList.remove('hidden');
    };
    conn.onicecandidate = function (e) {
      if (e.candidate) send(from, { type: 'rtc-ice', id: id, candidate: { candidate: fixCandidate(e.candidate.candidate), sdpMid: e.candidate.sdpMid, sdpMLineIndex: e.candidate.sdpMLineIndex } });
    };
    conn.onconnectionstatechange = function () {
      if (pc !== conn) return;
      if (conn.connectionState === 'failed') { toast('Connection to ' + name + ' failed'); stopAll(); }
    };
    showStage();
    hideMedia();
    els.spinner.classList.remove('hidden');
    showHud(true);
    toast(name + ' is sharing ' + (m.label || 'a screen').toLowerCase());
    conn.setRemoteDescription({ type: 'offer', sdp: m.sdp }).then(function () {
      remoteSet = true;
      pendingIce.splice(0).forEach(function (c) { conn.addIceCandidate(c).catch(function () {}); });
      return conn.createAnswer();
    }).then(function (ans) {
      return conn.setLocalDescription(ans);
    }).then(function () {
      var sdp = conn.localDescription.sdp.split('\r\n').map(function (l) { return l.indexOf('a=candidate') === 0 ? fixCandidate(l) : l; }).join('\r\n');
      send(from, { type: 'rtc-answer', id: id, sdp: sdp });
      sendStatus('*');
    }).catch(function (err) {
      toast('Could not start stream: ' + err.message);
      stopAll();
    });
  }

  function addIce(from, c) {
    if (!pc || from !== liveFrom || !c) return;
    if (!remoteSet) pendingIce.push(c);
    else pc.addIceCandidate(c).catch(function () {});
  }

  // ------------------------------------------------------------------ subtitles
  var subs = null; // { name, cues: [[start, end, html]], offset }
  var subsShown = '';

  function esc(t) {
    return String(t).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
      .replace(/&lt;(\/?)([ibu])&gt;/gi, '<$1$2>'); // only <i> <b> <u> survive
  }

  function setSubs(m, fromName) {
    if (!m || !m.cues || !m.cues.length) {
      subs = null;
    } else {
      var cues = [];
      for (var i = 0; i < m.cues.length && i < 20000; i++) {
        var c = m.cues[i];
        if (c && isFinite(c[0]) && isFinite(c[1])) cues.push([Number(c[0]), Number(c[1]), esc(c[2])]);
      }
      cues.sort(function (a, b) { return a[0] - b[0]; });
      subs = { name: String(m.name || 'Subtitles').slice(0, 80), cues: cues, offset: 0 };
      if (fromName) toast('Subtitles on: ' + subs.name);
    }
    renderSubs();
    if (fromName) sendStatus('*');
  }

  function renderSubs() {
    var html = '';
    if (subs && current && current.kind === 'video') {
      var t = mediaTime().t - subs.offset, cues = subs.cues;
      // last cue starting at or before t, then any overlapping ones just before it
      var lo = 0, hi = cues.length - 1, at = -1;
      while (lo <= hi) {
        var mid = (lo + hi) >> 1;
        if (cues[mid][0] <= t) { at = mid; lo = mid + 1; } else hi = mid - 1;
      }
      var lines = [];
      for (var i = at; i >= 0 && i > at - 8; i--) if (cues[i][1] > t) lines.unshift(cues[i][2]);
      html = lines.join('\n');
    }
    if (html !== subsShown) {
      subsShown = html;
      els.subs.innerHTML = html ? '<span>' + html + '</span>' : '';
    }
  }
  setInterval(renderSubs, 100);

  // ------------------------------------------------------------------ TV remote
  document.addEventListener('keydown', function (e) {
    if (!current) return;
    var k = e.key;
    if (k === 'Enter' || k === ' ' || k === 'MediaPlayPause') { control({ action: 'toggle' }); e.preventDefault(); }
    else if (k === 'ArrowRight' || k === 'MediaFastForward') { control({ action: 'skip', d: 10 }); }
    else if (k === 'ArrowLeft' || k === 'MediaRewind') { control({ action: 'skip', d: -10 }); }
    else if (k === 'ArrowUp' || k === 'ArrowDown') { showHud(); }
  });

  // Called by the Android app for the remote's Back key; true = handled here.
  window.tvBack = function () {
    if (current) { stopAll(); return true; }
    return false;
  };
  // Called by the Android app when its web overlay was closed with Back.
  window.tvWebClosed = function () {
    if (current && current.kind === 'web') { current = null; sendStatus('*'); }
  };

  renderDevices();
  loadInfo().then(connect);
})();

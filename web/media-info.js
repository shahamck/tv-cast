/* Reads the audio-track list of a local video file (MKV/WebM or MP4/MOV) without loading it:
   only the headers are read, with File.slice. → [{ lang, title, codec, ch }] or null. */
(function (root) {
  'use strict';

  function read(file, start, len) {
    return file.slice(start, Math.min(file.size, start + len)).arrayBuffer().then(function (b) { return new Uint8Array(b); });
  }
  function text(bytes) {
    return new TextDecoder('utf-8').decode(bytes).replace(/\0+$/, '').trim();
  }
  function uint(bytes) {
    var v = 0;
    for (var i = 0; i < bytes.length; i++) v = v * 256 + bytes[i];
    return v;
  }

  // ------------------------------------------------------------------ Matroska / WebM
  // EBML variable-length integer; IDs keep their marker bit, sizes drop it.
  function vint(b, pos, isId) {
    var first = b[pos];
    if (first === undefined) return null;
    var len = 1, mask = 0x80;
    while (len <= 8 && !(first & mask)) { len++; mask >>= 1; }
    if (len > 8 || pos + len > b.length) return null;
    var val = isId ? first : first & (mask - 1);
    var ones = (first & (mask - 1)) === mask - 1;
    for (var i = 1; i < len; i++) {
      val = val * 256 + b[pos + i];
      if (b[pos + i] !== 0xff) ones = false;
    }
    return { v: val, n: len, unknown: !isId && ones };
  }
  // Element header at pos → { id, start (of data), end } (end = Infinity for unknown size).
  function el(b, pos) {
    var id = vint(b, pos, true);
    if (!id) return null;
    var sz = vint(b, pos + id.n, false);
    if (!sz) return null;
    var start = pos + id.n + sz.n;
    return { id: id.v, start: start, end: sz.unknown ? Infinity : start + sz.v };
  }

  var MKV_CODEC = { A_AAC: 'AAC', A_AC3: 'AC3', A_EAC3: 'E-AC3', A_DTS: 'DTS', A_TRUEHD: 'TrueHD', A_OPUS: 'Opus', A_VORBIS: 'Vorbis', A_FLAC: 'FLAC', 'A_MPEG/L3': 'MP3', 'A_MPEG/L2': 'MP2', A_PCM: 'PCM' };

  function mkvTracks(b) {
    var out = [];
    for (var p = 0; p < b.length;) {
      var e = el(b, p);
      if (!e || e.end > b.length) break;
      if (e.id === 0xAE) { // TrackEntry
        var t = { type: 0, lang: 'eng', title: '', codec: '', ch: 0 };
        for (var q = e.start; q < e.end;) {
          var c = el(b, q);
          if (!c || c.end > e.end) break;
          var d = b.subarray(c.start, c.end);
          if (c.id === 0x83) t.type = uint(d);
          else if (c.id === 0x22B59C) t.lang = text(d) || t.lang;
          else if (c.id === 0x22B59D) t.lang = text(d) || t.lang; // LanguageIETF wins when present
          else if (c.id === 0x536E) t.title = text(d);
          else if (c.id === 0x86) { var id = text(d); t.codec = MKV_CODEC[id] || MKV_CODEC[id.split('/')[0]] || id.replace(/^A_/, ''); }
          else if (c.id === 0xE1) { // Audio
            for (var r = c.start; r < c.end;) {
              var a = el(b, r);
              if (!a || a.end > c.end) break;
              if (a.id === 0x9F) t.ch = uint(b.subarray(a.start, a.end));
              r = a.end;
            }
          }
          q = c.end;
        }
        if (t.type === 2) out.push({ lang: t.lang, title: t.title, codec: t.codec, ch: t.ch });
      }
      p = e.end;
    }
    return out;
  }

  function mkv(file) {
    return read(file, 0, 2 << 20).then(function (b) {
      var h = el(b, 0);
      if (!h || h.id !== 0x1A45DFA3) return null;
      var seg = el(b, h.end);
      if (!seg || seg.id !== 0x18538067) return null;
      var tracksAt = -1;
      for (var p = seg.start; p < b.length;) {
        var e = el(b, p);
        if (!e) break;
        if (e.id === 0x1654AE6B) { // Tracks
          if (e.end <= b.length) return mkvTracks(b.subarray(e.start, e.end));
          tracksAt = p;
          break;
        }
        if (e.id === 0x114D9B74 && e.end <= b.length) { // SeekHead → where Tracks lives
          for (var q = e.start; q < e.end;) {
            var s = el(b, q);
            if (!s || s.end > e.end) break;
            if (s.id === 0x4DBB) {
              var sid = 0, spos = -1;
              for (var r = s.start; r < s.end;) {
                var f = el(b, r);
                if (!f || f.end > s.end) break;
                if (f.id === 0x53AB) sid = uint(b.subarray(f.start, f.end));
                if (f.id === 0x53AC) spos = uint(b.subarray(f.start, f.end));
                r = f.end;
              }
              if (sid === 0x1654AE6B && spos >= 0) tracksAt = seg.start + spos;
            }
            q = s.end;
          }
        }
        if (e.id === 0x1F43B675 || e.end === Infinity) break; // reached the media clusters
        p = e.end;
      }
      if (tracksAt < 0) return null;
      return read(file, tracksAt, 1 << 20).then(function (t) {
        var e = el(t, 0);
        return e && e.id === 0x1654AE6B && e.end <= t.length ? mkvTracks(t.subarray(e.start, e.end)) : null;
      });
    });
  }

  // ------------------------------------------------------------------ MP4 / MOV
  function box(b, pos, end) {
    if (pos + 8 > end) return null;
    var size = uint(b.subarray(pos, pos + 4)), type = String.fromCharCode(b[pos + 4], b[pos + 5], b[pos + 6], b[pos + 7]), head = 8;
    if (size === 1) { size = uint(b.subarray(pos + 8, pos + 16)); head = 16; }
    else if (size === 0) size = end - pos;
    if (size < head) return null;
    return { type: type, start: pos + head, end: Math.min(end, pos + size), rawEnd: pos + size };
  }
  function child(b, start, end, type) {
    for (var p = start; p < end;) {
      var x = box(b, p, end);
      if (!x) return null;
      if (x.type === type) return x;
      p = x.rawEnd;
    }
    return null;
  }
  var MP4_CODEC = { mp4a: 'AAC', 'ac-3': 'AC3', 'ec-3': 'E-AC3', Opus: 'Opus', fLaC: 'FLAC', alac: 'ALAC', '.mp3': 'MP3', dtsc: 'DTS', dtsh: 'DTS-HD', lpcm: 'PCM', sowt: 'PCM', twos: 'PCM' };
  var GENERIC_NAME = /handler|core media|mainconcept|gpac|l-smash|^\s*$/i;

  function mp4Tracks(b) {
    var out = [];
    for (var p = 0; p < b.length;) {
      var trak = box(b, p, b.length);
      if (!trak) break;
      p = trak.rawEnd;
      if (trak.type !== 'trak') continue;
      var mdia = child(b, trak.start, trak.end, 'mdia');
      if (!mdia) continue;
      var hdlr = child(b, mdia.start, mdia.end, 'hdlr');
      if (!hdlr || String.fromCharCode.apply(null, b.subarray(hdlr.start + 8, hdlr.start + 12)) !== 'soun') continue;
      var t = { lang: 'und', title: '', codec: '', ch: 0 };
      var name = text(b.subarray(hdlr.start + 24, hdlr.end));
      if (!GENERIC_NAME.test(name)) t.title = name;
      var mdhd = child(b, mdia.start, mdia.end, 'mdhd');
      if (mdhd) {
        var at = mdhd.start + (b[mdhd.start] === 1 ? 32 : 20), packed = ((b[at] << 8) | b[at + 1]) & 0x7fff;
        t.lang = String.fromCharCode(((packed >> 10) & 31) + 0x60, ((packed >> 5) & 31) + 0x60, (packed & 31) + 0x60);
      }
      var minf = child(b, mdia.start, mdia.end, 'minf'), stbl = minf && child(b, minf.start, minf.end, 'stbl');
      var stsd = stbl && child(b, stbl.start, stbl.end, 'stsd');
      var entry = stsd && box(b, stsd.start + 8, stsd.end);
      if (entry) {
        t.codec = MP4_CODEC[entry.type] || entry.type.trim();
        t.ch = (b[entry.start + 16] << 8) | b[entry.start + 17];
      }
      out.push(t);
    }
    return out;
  }

  // Walk top-level boxes by their headers (mdat can be gigabytes) until moov is found.
  function mp4(file) {
    function at(pos, n) {
      if (pos + 8 > file.size || n > 256) return Promise.resolve(null);
      return read(file, pos, 16).then(function (h) {
        if (h.length < 8) return null;
        var size = uint(h.subarray(0, 4)), type = String.fromCharCode(h[4], h[5], h[6], h[7]), head = 8;
        if (size === 1) { size = uint(h.subarray(8, 16)); head = 16; }
        else if (size === 0) size = file.size - pos;
        if (size < head) return null;
        if (type === 'moov') {
          if (size > 64 << 20) return null;
          return read(file, pos, size).then(function (m) { return mp4Tracks(m.subarray(head)); });
        }
        return at(pos + size, n + 1);
      });
    }
    return at(0, 0);
  }

  /** Audio tracks of a video file, or null when the format isn't recognised. Never rejects. */
  function audioTracks(file) {
    var n = (file.name || '').toLowerCase();
    var p = /\.(mkv|mka|webm)$/.test(n) || /matroska|webm/.test(file.type || '') ? mkv(file)
      : /\.(mp4|m4v|mov|3gp)$/.test(n) || /mp4|quicktime/.test(file.type || '') ? mp4(file) : Promise.resolve(null);
    return p.then(function (t) { return t && t.length ? t.slice(0, 32) : null; }, function () { return null; });
  }

  var api = { audioTracks: audioTracks };
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.TVMediaInfo = api;
})(this);

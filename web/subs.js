/* Subtitle files → cues [[startSeconds, endSeconds, text], …]. SRT, WebVTT, ASS/SSA. */
(function (root) {
  'use strict';
  var EXT = /\.(srt|vtt|ass|ssa)$/i;
  var MAX_CUES = 20000;

  /** Subtitle files come in many encodings: UTF-8, UTF-16 (with BOM) and Windows-1252 are the usual ones. */
  function decode(buf) {
    var b = new Uint8Array(buf);
    if (b[0] === 0xff && b[1] === 0xfe) return new TextDecoder('utf-16le').decode(buf);
    if (b[0] === 0xfe && b[1] === 0xff) return new TextDecoder('utf-16be').decode(buf);
    try { return new TextDecoder('utf-8', { fatal: true }).decode(buf); } catch (_) {}
    return new TextDecoder('windows-1252').decode(buf);
  }

  // 01:02:03,456 · 01:02:03.456 · 02:03.456 (VTT without hours) · 1:02:03.45 (ASS centiseconds)
  function time(str) {
    var m = /(?:(\d+):)?(\d{1,2}):(\d{1,2})[,.](\d{1,3})/.exec(str);
    if (!m) return NaN;
    var frac = m[4];
    return (Number(m[1] || 0) * 3600) + Number(m[2]) * 60 + Number(m[3]) + Number(frac) / Math.pow(10, frac.length);
  }

  function cleanText(t) {
    return t
      .replace(/\{\\[^}]*\}/g, '')                     // SRT/ASS override tags like {\an8}
      .replace(/<(?!\/?[ibu]>)[^>]*>/gi, '')           // keep only <i> <b> <u>
      .replace(/[ \t]+\n/g, '\n')
      .trim();
  }

  function parseSrtVtt(text) {
    var cues = [];
    var blocks = text.replace(/\r\n?/g, '\n').split(/\n{2,}/);
    for (var i = 0; i < blocks.length && cues.length < MAX_CUES; i++) {
      var lines = blocks[i].split('\n');
      for (var j = 0; j < lines.length; j++) {
        if (lines[j].indexOf('-->') < 0) continue;
        var parts = lines[j].split('-->');
        var s = time(parts[0]), e = time(parts[1]);
        var body = cleanText(lines.slice(j + 1).join('\n'));
        if (isFinite(s) && isFinite(e) && e > s && body) cues.push([s, e, body]);
        break;
      }
    }
    return cues;
  }

  function parseAss(text) {
    var cues = [];
    var fmt = null, inEvents = false;
    var lines = text.replace(/\r\n?/g, '\n').split('\n');
    for (var i = 0; i < lines.length && cues.length < MAX_CUES; i++) {
      var line = lines[i].trim();
      if (/^\[/.test(line)) { inEvents = /^\[events\]/i.test(line); continue; }
      if (!inEvents) continue;
      if (/^format:/i.test(line)) {
        fmt = line.slice(7).split(',').map(function (f) { return f.trim().toLowerCase(); });
        continue;
      }
      if (!/^dialogue:/i.test(line) || !fmt) continue;
      var rest = line.slice(9), fields = [];
      for (var k = 0; k < fmt.length - 1; k++) {
        var c = rest.indexOf(',');
        fields.push(rest.slice(0, c).trim());
        rest = rest.slice(c + 1);
      }
      fields.push(rest);
      var s = time(fields[fmt.indexOf('start')]), e = time(fields[fmt.indexOf('end')]);
      var body = cleanText(fields[fmt.indexOf('text')].replace(/\\[Nn]/g, '\n').replace(/\\h/g, ' '));
      if (isFinite(s) && isFinite(e) && e > s && body) cues.push([s, e, body]);
    }
    return cues;
  }

  /** @return cues sorted by start time (throws if nothing usable was found). */
  function parse(text, name) {
    text = String(text).replace(/^﻿/, '');
    var cues = /\.(ass|ssa)$/i.test(name || '') || /^\s*\[script info\]/i.test(text) ? parseAss(text) : parseSrtVtt(text);
    if (!cues.length) throw new Error('No subtitles found in ' + (name || 'that file'));
    cues.sort(function (a, b) { return a[0] - b[0]; });
    return cues;
  }

  function isSubtitle(file) {
    return EXT.test(file.name || '') || /subrip|vtt|x-ssa|x-ass/i.test(file.type || '');
  }

  /** "Movie.2019.1080p.mkv" ↔ "Movie.2019.1080p.en.srt" */
  function matches(video, sub) {
    var v = (video.name || '').replace(/\.[^.]+$/, '').toLowerCase();
    var s = (sub.name || '').replace(/\.[^.]+$/, '').toLowerCase();
    return !!v && (s === v || s.indexOf(v + '.') === 0 || s.indexOf(v + '_') === 0 || s.indexOf(v + ' ') === 0);
  }

  var api = { decode: decode, parse: parse, isSubtitle: isSubtitle, matches: matches };
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.TVSubs = api;
})(this);

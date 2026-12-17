/*
 * Skrib note editor (runs inside JavaFX WebView; local resource, no network, no libraries).
 *
 * Security model:
 *  - Notes are passed in as DATA (JSON strings), parsed with DOMParser into an inert document,
 *    sanitised there (scripts, frames, objects, on* handlers, javascript: URLs removed) and only
 *    then adopted into the live page. Nothing from a note ever executes.
 *  - No Java object is exposed to this page. JS -> Java messages travel through window.status
 *    ("skrib:" + JSON), Java -> JS calls use JSON-encoded arguments.
 *  - Links never navigate the page; clicks are reported to Java which decides what to do.
 *  - Resource attributes (img src, srcset, video, audio, link href...) are neutralised before the
 *    content goes live, so remote URLs are never fetched; local vault images are shown via data:
 *    URIs supplied by Java. The original attribute values are stashed and restored on serialize.
 */
(function () {
  'use strict';

  const doc = document.getElementById('doc');
  const text = document.getElementById('text');
  const sug = document.getElementById('suggest');
  const preview = document.getElementById('skrib-preview');
  const gutter = document.getElementById('skrib-gutter');
  const decorations = document.getElementById('skrib-decorations');
  const mirror = document.getElementById('skrib-measure');
  const emojiArt = 'META-INF/resources/webjars/github-com-jdecked-twemoji/14.1.0/72x72/';
  const emojiSegmenter = typeof Intl.Segmenter === 'function' ? new Intl.Segmenter(undefined, { granularity: 'grapheme' }) : null;
  const emojiStyle = /\p{Emoji_Presentation}|\uFE0F|\u20E3/u;
  const missingEmoji = new Set();
  const COLOR_HEX = /^#[0-9a-f]{6}$/i;
  const RICH_FORMAT = {
    ALIGN_LEFT: 'justifyLeft', ALIGN_CENTER: 'justifyCenter', ALIGN_RIGHT: 'justifyRight', JUSTIFY: 'justifyFull',
    INDENT: 'indent', OUTDENT: 'outdent', SUPERSCRIPT: 'superscript', SUBSCRIPT: 'subscript',
    FONT_FAMILY: 'fontName', FONT_SIZE: 'fontSize', TEXT_COLOR: 'foreColor', HIGHLIGHT_COLOR: 'backColor'
  };
  const BLANK_IMG = 'data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7';
  const DANGEROUS_TAGS = new Set(['SCRIPT', 'IFRAME', 'OBJECT', 'EMBED', 'FRAME', 'FRAMESET', 'APPLET', 'BASE', 'PORTAL', 'NOSCRIPT']);
  const URL_ATTRS = new Set(['href', 'src', 'action', 'formaction', 'xlink:href', 'data', 'poster', 'background', 'lowsrc', 'dynsrc']);
  const RESOURCE_ATTRS = {
    IMG: ['src', 'srcset'], VIDEO: ['src', 'poster'], AUDIO: ['src'], SOURCE: ['src', 'srcset'], TRACK: ['src'],
    INPUT: ['src'], LINK: ['href'], IMAGE: ['href', 'xlink:href'], BODY: ['background'], TABLE: ['background'],
    TD: ['background'], TH: ['background'], TR: ['background']
  };

  const state = {
    kind: 'HTML', editable: true, active: false, composing: false, meta: null, seq: 0,
    suggest: null, suggestReq: 0, find: { q: '', index: 0 }, wordsTimer: 0,
    links: [], paintFrame: 0, reveal: null, revealPending: false, linkEdit: null,
    projection: null, mouse: null, keepCaretVisible: false,
    lines: null, plain: null, linkModel: null, emojis: null, htmlRows: null, gutterFrame: 0,
    formatFrame: 0, formatKey: '', formatBookmark: null
  };

  window.addEventListener('error', e => send({ t: 'error', msg: String(e.message), line: e.lineno || 0 }));

  // ------------------------------------------------------------------ messaging
  function send(msg) {
    msg.seq = ++state.seq;
    window.status = 'skrib:' + JSON.stringify(msg);
  }

  // ------------------------------------------------------------------ helpers
  function esc(s) {
    return String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
  }
  function escAttr(s) {
    return esc(s).replace(/"/g, '&quot;');
  }
  function attrsOf(el) {
    const out = [];
    if (!el) return out;
    for (const a of Array.from(el.attributes)) out.push([a.name, a.value]);
    return out;
  }
  function attrString(list) {
    return list.map(a => ' ' + a[0] + '="' + escAttr(a[1]) + '"').join('');
  }
  function isActiveUrl(v) {
    const s = String(v || '').replace(/[\u0000-\u0020\u007f-\u00a0]/g, '').toLowerCase();
    return s.startsWith('javascript:') || s.startsWith('vbscript:') || s.startsWith('data:text/html')
      || s.startsWith('data:application/') || s.startsWith('data:image/svg');
  }
  function inside(node, selector) {
    const el = node && (node.nodeType === 1 ? node : node.parentElement);
    return !!(el && el.closest(selector));
  }

  // ------------------------------------------------------------------ sanitising
  /** Remove active content from an inert DOM. Returns true if anything was removed. */
  function sanitize(root) {
    let found = false;
    const all = Array.from((root.querySelectorAll ? root : root.documentElement).querySelectorAll('*'));
    for (const el of all) {
      const tag = el.tagName.toUpperCase();
      if (DANGEROUS_TAGS.has(tag) || (tag === 'META' && /refresh/i.test(el.getAttribute('http-equiv') || ''))
          || (tag === 'LINK' && /import/i.test(el.getAttribute('rel') || ''))) {
        el.remove();
        found = true;
        continue;
      }
      for (const a of Array.from(el.attributes)) {
        const n = a.name.toLowerCase();
        if (n.startsWith('on') || (URL_ATTRS.has(n) && isActiveUrl(a.value))
            || (n === 'style' && /expression\s*\(|javascript:/i.test(a.value))) {
          el.removeAttribute(a.name);
          found = true;
        }
      }
    }
    return found;
  }

  /** Stash resource URLs so nothing is fetched; local vault images become data: URIs from Java. */
  function neutralize(root, images) {
    for (const el of Array.from(root.querySelectorAll('*'))) {
      const attrs = RESOURCE_ATTRS[el.tagName.toUpperCase()];
      if (!attrs) continue;
      const stash = {};
      let blocked = false;
      for (const name of attrs) {
        if (!el.hasAttribute(name)) continue;
        const v = el.getAttribute(name);
        if (el.tagName.toUpperCase() === 'IMG' && name === 'src' && /^data:image\/(png|jpe?g|gif|webp|bmp)/i.test(v)) continue;
        stash[name] = v;
        if (el.tagName.toUpperCase() === 'IMG' && name === 'src') {
          if (images && Object.prototype.hasOwnProperty.call(images, v)) {
            el.setAttribute('src', images[v]);
          } else {
            el.setAttribute('src', BLANK_IMG);
            blocked = true;
          }
        } else {
          el.removeAttribute(name);
        }
      }
      if (Object.keys(stash).length) el.setAttribute('data-skrib-orig', JSON.stringify(stash));
      if (blocked) el.setAttribute('data-skrib-blocked', '1');
    }
  }

  function restore(root) {
    for (const el of Array.from(root.querySelectorAll('[data-skrib-orig]'))) {
      let stash = {};
      try { stash = JSON.parse(el.getAttribute('data-skrib-orig')); } catch (e) { stash = {}; }
      for (const name of Object.keys(stash)) el.setAttribute(name, stash[name]);
      el.removeAttribute('data-skrib-orig');
    }
    for (const el of Array.from(root.querySelectorAll('*'))) {
      for (const a of Array.from(el.attributes)) {
        if (a.name.startsWith('data-skrib-')) el.removeAttribute(a.name);
      }
    }
    // decoration spans whose marker attribute was dropped by the engine (e.g. during insertHTML/paste):
    // unwrap only spans that carry nothing but our own decoration attributes
    for (const span of Array.from(root.querySelectorAll('span.skrib-link'))) {
      const ours = Array.from(span.attributes).every(a =>
        (a.name === 'class' && a.value === 'skrib-link') || (a.name === 'title' && a.value === 'Ctrl+click to open'));
      if (ours) unwrap(span);
    }
  }

  function unwrap(el) {
    const p = el.parentNode;
    if (!p) return;
    while (el.firstChild) p.insertBefore(el.firstChild, el);
    p.removeChild(el);
  }

  // ------------------------------------------------------------------ link decoration
  /** Match LinkParser's delimiters; ranges refer to the unmodified editable text. */
  function parseLinks(s) {
    const links = [];
    for (let i = 0; i < s.length - 3;) {
      let start = s.indexOf('[[', i);
      if (start < 0) break;
      if (s[start - 1] === '\\') { i = start + 2; continue; }
      while (s[start + 2] === '[') start++;
      let j = start + 2;
      i = j;
      for (; j < s.length - 1 && j - start - 2 <= 300; j++) {
        if (s[j] === '\n' || s[j] === '\r') break;
        if (s.startsWith('[[', j)) { i = j; break; }
        if (!s.startsWith(']]', j)) continue;
        i = j + 2;
        const inner = s.slice(start + 2, j);
        const lineSyntax = inner.startsWith('|line=');
        const split = lineSyntax ? inner.indexOf('|', 6) : -1;
        if (lineSyntax && split < 0) break;
        const bar = inner.indexOf('|', split + 1);
        const main = inner.slice(split + 1, bar < 0 ? inner.length : bar);
        const local = main.slice(main.indexOf(':') + 1);
        const hash = local.indexOf('#');
        const target = local.slice(0, hash < 0 ? local.length : hash).trim().replace(/^[\\/]+/, '').trim();
        if (lineSyntax && hash >= 0) break;
        if (!lineSyntax && !target && (hash < 0 || !local.slice(hash + 1).trim())) break;
        const ln = lineSyntax ? inner.slice(6, split).trim() : '';
        const valid = !lineSyntax || (/^[0-9]+$/.test(ln) && Number(ln) > 0 && Number(ln) <= 2147483647);
        const labelField = bar >= 0 ? inner.slice(bar + 1) : '';
        const label = lineSyntax ? labelField.replace(/^\s*label=/, '') : labelField;
        links.push({ start, end: i, inner, valid,
          labelStart: label.trim() ? j - label.trimStart().length : -1,
          labelEnd: j - label.length + label.trimEnd().length });
        break;
      }
    }
    return links;
  }

  function plainCode(line, fence) {
    if (line.trimStart().startsWith('```')) return { blocked: true, fence: !fence, spans: [] };
    const spans = [];
    if (!fence) {
      const rx = /`[^`\n]+`/g;
      for (let m; (m = rx.exec(line));) spans.push([m.index, rx.lastIndex]);
    }
    return { blocked: fence, fence, spans };
  }

  const LOGICAL_BLOCK = new Set(('ADDRESS ARTICLE ASIDE BLOCKQUOTE DD DETAILS DIALOG DIV DL DT FIGCAPTION FIGURE FOOTER FORM H1 H2 H3 H4 H5 H6 HEADER HR LI MAIN NAV OL P PRE SECTION SUMMARY TABLE TBODY TD TH THEAD TFOOT TR UL').split(' '));
  const LOGICAL_GROUP = new Set('DL OL TABLE TBODY THEAD TFOOT TR UL'.split(' '));

  function logicalLines() {
    if (!state.lines) state.lines = readLogicalLines();
    return state.lines;
  }

  function readLogicalLines() {
    if (state.kind === 'TEXT') {
      let start = 0;
      return text.value.split('\n').map(str => {
        const line = { str, start };
        start += str.length + 1;
        return line;
      });
    }
    const lines = [];
    let line = null;
    function ensure(anchor) {
      if (!line) { line = { str: '', runs: [], anchor }; lines.push(line); }
      return line;
    }
    function append(node, a, b, value, blocked) {
      const active = ensure(node);
      active.runs.push({ node, from: a, to: b, start: active.str.length, end: active.str.length + value.length, blocked });
      active.str += value;
    }
    function walk(node, preserve, hardLF, blocked) {
      if (node.nodeType === 3) {
        const s = node.nodeValue;
        if (preserve || hardLF) {
          const rx = preserve ? /\n|[^\n]+/g : /\n|[ \t\f]+|[^\n \t\f]+/g;
          for (let m; (m = rx.exec(s));) {
            if (m[0] === '\n') {
              const active = ensure(node);
              active.point = { node, offset: m.index };
              line = null;
              ensure(node).point = { node, offset: rx.lastIndex };
            }
            else if (!preserve && /^[ \t\f]/.test(m[0])) {
              if (line && line.str && !line.str.endsWith(' ')) append(node, m.index, rx.lastIndex, ' ', blocked);
            } else append(node, m.index, rx.lastIndex, m[0], blocked);
          }
        } else {
          const rx = /[ \t\r\n\f]+|[^ \t\r\n\f]+/g;
          for (let m; (m = rx.exec(s));) {
            if (!/^[ \t\r\n\f]/.test(m[0])) append(node, m.index, rx.lastIndex, m[0].replace(/\u00a0/g, ' '), blocked);
            else if (line && line.str && !line.str.endsWith(' ')) append(node, m.index, rx.lastIndex, ' ', blocked);
          }
        }
        return;
      }
      if (node.nodeType !== 1 || /^(SCRIPT|STYLE|TEMPLATE)$/.test(node.tagName) || node.hidden) return;
      const style = window.getComputedStyle(node);
      if (style.display === 'none' || style.visibility === 'hidden') return;
      const name = node.tagName.toUpperCase();
      if (name === 'BR') {
        ensure(node).br = node;
        line = null;
        ensure(node).afterBr = node;
        return;
      }
      const block = LOGICAL_BLOCK.has(name);
      if (block) line = null;
      const before = lines.length;
      const ws = style.whiteSpace;
      const keepSpaces = /^(pre|pre-wrap|break-spaces)$/.test(ws);
      const blockLinks = blocked || name === 'PRE' || name === 'CODE' || name === 'A';
      const children = Array.from(node.childNodes);
      const nonWhitespace = children.filter(n => n.nodeType === 1 || (n.nodeType === 3 && n.nodeValue.trim()));
      if ((block || node === doc) && nonWhitespace.length === 1 && nonWhitespace[0].nodeName === 'BR') {
        ensure(nonWhitespace[0]);
      } else {
        for (const child of children) walk(child, keepSpaces, ws === 'pre-line', blockLinks);
      }
      if (block) {
        if (before === lines.length && !LOGICAL_GROUP.has(name)) ensure(node);
        line = null;
      } else if (node === doc && !lines.length) ensure(doc);
    }
    walk(doc, false, false, false);
    return lines;
  }

  function prepareMirror() {
    const cs = window.getComputedStyle(text);
    const box = text.getBoundingClientRect();
    for (const p of ['fontFamily', 'fontSize', 'fontWeight', 'fontStyle', 'lineHeight', 'letterSpacing',
      'padding', 'border', 'boxSizing', 'whiteSpace', 'tabSize', 'overflowWrap', 'wordBreak',
      'direction', 'textAlign', 'unicodeBidi']) mirror.style[p] = cs[p];
    mirror.style.width = box.width + 'px';
    mirror.style.top = (box.top + window.scrollY - text.scrollTop) + 'px';
    mirror.style.left = (box.left + window.scrollX - text.scrollLeft) + 'px';
    if (!state.plain) {
      // WebKit measures offsets within a text node by walking its rendered lines.
      // Bound that work with chunks split only at real newlines, never at soft wraps.
      const lines = logicalLines();
      const chunks = [];
      const offsets = new WeakMap();
      const fragment = document.createDocumentFragment();
      for (let first = 0; first < lines.length;) {
        const block = document.createElement('div');
        const start = lines[first].start;
        const last = Math.min(first + 128, lines.length);
        const value = lines.slice(first, last).map(line => line.str).join('\n');
        const node = document.createTextNode(value + '\u200b');
        block.appendChild(node);
        fragment.appendChild(block);
        offsets.set(node, start);
        for (let i = first; i < last; i++) {
          lines[i].node = node;
          lines[i].offset = lines[i].start - start;
        }
        chunks.push({ start, node });
        first = last;
      }
      mirror.replaceChildren(fragment);
      state.plain = { chunks, offsets };
    }
    return state.plain;
  }

  function plainPoint(measured, offset) {
    const { chunks } = measured;
    let low = 0, high = chunks.length;
    while (low + 1 < high) {
      const mid = (low + high) >>> 1;
      if (chunks[mid].start <= offset) low = mid;
      else high = mid;
    }
    const { node, start } = chunks[low];
    return pointRange(node, offset - start);
  }

  function richRange(line, start, end) {
    const a = line.runs.find(r => start < r.end);
    const b = line.runs.find(r => end <= r.end) || line.runs[line.runs.length - 1];
    if (!a || !b) return null;
    const r = document.createRange();
    r.setStart(a.node, a.from + Math.max(0, start - a.start));
    r.setEnd(b.node, end >= b.end ? b.to : b.from + Math.max(0, end - b.start));
    return r;
  }

  function rangeFor(line, start, end, measured) {
    if (!measured) return richRange(line, start, end);
    const r = document.createRange();
    r.setStart(line.node, line.offset + start);
    r.setEnd(line.node, line.offset + end);
    return r;
  }

  function rectsFor(line, start, end, measured) {
    const raw = rangeFor(line, start, end, measured);
    const range = raw && projectRange(raw);
    let rects = range ? Array.from(range.getClientRects()) : [];
    if (!rects.length && line.anchor && start === end) {
      if (line.point) {
        const r = projectRange(pointRange(line.point.node, line.point.offset));
        rects = Array.from(r.getClientRects());
      }
      if (!rects.length) {
        const anchor = line.br || line.afterBr || line.anchor;
        const element = anchor.nodeType === 1 ? anchor : anchor.parentElement;
        const el = state.projection?.copies.get(element) || element;
        const box = el.getBoundingClientRect();
        const cs = window.getComputedStyle(el);
        const lh = parseFloat(cs.lineHeight) || parseFloat(cs.fontSize) * 1.2 || 18;
        const top = box.top + (line.afterBr && !line.br ? lh : parseFloat(cs.paddingTop) || 0);
        rects = [{ left: box.left + (parseFloat(cs.paddingLeft) || 0), top, width: 0, height: lh }];
      }
    }
    return rects.filter(r => r.height > 0).map(r => ({
      x: r.left + window.scrollX, y: r.top + window.scrollY,
      width: r.width, height: r.height
    }));
  }

  function paintRect(fragment, rect, css, minWidth) {
    const mark = document.createElement('div');
    mark.className = css;
    Object.assign(mark.style, { left: rect.x + 'px', top: rect.y + 'px',
      width: Math.max(rect.width, minWidth) + 'px', height: rect.height + 'px' });
    fragment.appendChild(mark);
  }

  function resetChrome() {
    state.formatKey = '';
    state.formatBookmark = null;
    state.reveal = state.linkEdit = null;
    state.revealPending = false;
    state.composing = false;
    state.links = [];
    state.mouse = null;
    state.keepCaretVisible = false;
    invalidateLayout();
    mirror.replaceChildren();
    decorations.textContent = '';
    gutter.textContent = '';
    hideSuggest();
  }

  function schedulePaint() {
    if (!state.paintFrame) state.paintFrame = requestAnimationFrame(() => { state.paintFrame = 0; paint(); });
  }

  function flushPaint() {
    if (!state.paintFrame) return;
    cancelAnimationFrame(state.paintFrame);
    state.paintFrame = 0;
    paint();
  }

  function invalidateLayout() {
    state.lines = state.plain = state.linkModel = state.emojis = state.htmlRows = null;
    clearProjection();
  }

  function linkRanges(lines, measured) {
    if (state.linkModel) return state.linkModel;
    const out = [];
    if (!(measured ? text.value : doc.textContent).includes('[[')) return state.linkModel = out;
    let fence = false;
    for (const line of lines) {
      const code = measured ? plainCode(line.str, fence) : null;
      if (code) {
        fence = code.fence;
        if (code.blocked) continue;
      }
      for (const link of parseLinks(line.str)) {
        if (code ? code.spans.some(([a, b]) => link.start < b && link.end > a)
          : line.runs.some(r => r.blocked && link.start < r.end && link.end > r.start)) continue;
        const range = rangeFor(line, link.start, link.end, measured);
        if (range) out.push({ link, line, range, rects: [] });
      }
    }
    return state.linkModel = out;
  }

  function editorElement() {
    return state.kind === 'TEXT' ? text : doc;
  }

  function clearProjection() {
    state.projection = null;
    preview.hidden = true;
    preview.replaceChildren();
    doc.classList.remove('skrib-projected');
    text.classList.remove('skrib-projected');
  }

  function pointRange(node, offset) {
    const range = document.createRange();
    range.setStart(node, offset);
    range.collapse(true);
    return range;
  }

  function editorCaret(measured) {
    if (state.kind === 'TEXT') {
      return text.selectionStart === text.selectionEnd ? plainPoint(measured, text.selectionStart) : null;
    }
    const sel = window.getSelection();
    return sel.rangeCount && sel.isCollapsed && doc.contains(sel.anchorNode) ? sel.getRangeAt(0) : null;
  }

  function containsCaret(range, caret) {
    return caret && range.isPointInRange(caret.startContainer, caret.startOffset)
      && (range.startContainer !== caret.startContainer || range.startOffset !== caret.startOffset)
      && (range.endContainer !== caret.startContainer || range.endOffset !== caret.startOffset);
  }

  function emojiRanges(measured) {
    if (state.emojis) return state.emojis;
    const ranges = state.emojis = new Map();
    if (!emojiSegmenter || !emojiStyle.test(measured ? text.value : doc.textContent)) return ranges;
    const nodes = measured ? measured.chunks.map(c => c.node)
      : new Set(logicalLines().flatMap(line => line.runs.map(run => run.node)));
    for (const node of nodes) {
      if (!emojiStyle.test(node.nodeValue)) continue;
      const items = [];
      for (const { segment, index } of emojiSegmenter.segment(node.nodeValue)) {
        if (!emojiStyle.test(segment) || segment.includes('\uFE0E')) continue;
        const key = Array.from(segment.includes('\u200D') ? segment : segment.replace(/\uFE0F/g, ''),
          cp => cp.codePointAt(0).toString(16)).join('-');
        if (!missingEmoji.has(key)) items.push({ start: index, end: index + segment.length, key });
      }
      if (items.length) ranges.set(node, items);
    }
    return ranges;
  }

  // Lay out a display copy, not a modified editing DOM: native selection, input and undo
  // continue to operate on the literal link. Map display text back to those original offsets.
  function projectLinks(measured, caret, enabled) {
    const compact = enabled ? state.links.filter(({ link, range }) =>
      link.valid && link.labelStart >= 0 && !containsCaret(range, caret)) : [];
    const existing = state.projection?.compact;
    if (enabled && existing && existing.length === compact.length && existing.every((item, i) => item === compact[i])) return;
    const emojis = enabled ? emojiRanges(measured) : null;
    if (!existing && !compact.length && !emojis?.size) return;
    clearProjection();
    state.htmlRows = null;
    for (const item of state.links) item.compact = false;
    if (!compact.length && !emojis?.size) return;
    const edits = new Map();
    for (const item of compact) {
      const { link, line } = item;
      item.compact = true;
      const runs = measured ? [{ node: line.node, start: 0, end: line.str.length,
        from: line.offset, to: line.offset + line.str.length }] : line.runs;
      for (const [start, end, css] of [
        [link.start, link.labelStart, 'skrib-elided'],
        [link.labelStart, link.labelEnd, 'skrib-compact-label'],
        [link.labelEnd, link.end, 'skrib-elided']
      ]) {
        for (const run of runs) {
          if (start >= run.end || end <= run.start) continue;
          if (!edits.has(run.node)) edits.set(run.node, []);
          const parts = edits.get(run.node);
          const from = run.from + Math.max(0, start - run.start);
          const to = end >= run.end ? run.to : run.from + end - run.start;
          const previous = parts[parts.length - 1];
          if (previous && previous[1] === from && previous[2] === css) previous[1] = to;
          else parts.push([from, to, css]);
        }
      }
    }
    const copy = measured ? document.createElement('div') : doc.cloneNode(true);
    if (measured) {
      copy.className = 'text';
      for (const child of mirror.children) copy.appendChild(child.cloneNode(true));
    } else {
      copy.removeAttribute('id');
      copy.removeAttribute('contenteditable');
      copy.removeAttribute('role');
    }
    const copies = new Map(), segments = new Map(), originals = new WeakMap();
    function mapNodes(raw, display) {
      originals.set(display, { raw, start: 0 });
      copies.set(raw, display);
      const icons = emojis?.get(raw) || [];
      if (edits.has(raw) || icons.length) {
        const parts = [];
        segments.set(raw, parts);
        const fragment = document.createDocumentFragment();
        let nextIcon = 0;
        function appendText(parent, start, end, hidden) {
          if (start >= end) return;
          const node = document.createTextNode(raw.nodeValue.slice(start, end));
          originals.set(node, { raw, start });
          parts.push({ node, start, end, hidden });
          parent.appendChild(node);
        }
        function append(start, end, css) {
          if (start === end) return;
          const hidden = css === 'skrib-elided';
          const parent = css ? document.createElement('span') : fragment;
          if (css) {
            parent.className = css;
            fragment.appendChild(parent);
          }
          while (nextIcon < icons.length && icons[nextIcon].start < end) {
            const icon = icons[nextIcon++];
            if (hidden || icon.start < start || icon.end > end) continue;
            appendText(parent, start, icon.start, false);
            const glyph = document.createElement('span');
            glyph.className = 'skrib-emoji';
            originals.set(glyph, { raw, start: icon.start, end: icon.end });
            parent.appendChild(glyph);
            appendText(glyph, icon.start, icon.end, false);
            const img = document.createElement('img');
            img.alt = '';
            img.loading = 'lazy';
            img.addEventListener('load', () => {
              glyph.classList.add('loaded');
              if (glyph.isConnected) layoutChanged();
            }, { once: true });
            img.addEventListener('error', () => {
              missingEmoji.add(icon.key);
              img.remove();
            }, { once: true });
            img.src = emojiArt + icon.key + '.png';
            glyph.appendChild(img);
            start = icon.end;
          }
          appendText(parent, start, end, hidden);
        }
        let start = 0;
        for (const [from, to, css] of edits.get(raw) || []) {
          append(start, from);
          append(from, to, css);
          start = to;
        }
        append(start, raw.length);
        display.replaceWith(fragment);
      } else {
        const children = Array.from(display.childNodes);
        Array.from(raw.childNodes).forEach((child, i) => mapNodes(child, children[i]));
      }
    }
    if (measured) mapNodes(mirror, copy);
    else mapNodes(doc, copy);
    for (const el of copy.querySelectorAll('a, area, button, input, select, textarea, summary, [tabindex], [contenteditable]')) {
      el.tabIndex = -1;
      el.removeAttribute('contenteditable');
    }
    state.projection = { copies, segments, originals, compact };
    preview.replaceChildren(copy);
    preview.hidden = false;
    editorElement().classList.add('skrib-projected');
  }

  function projectPoint(node, offset, end, visible = false) {
    const { copies, segments } = state.projection;
    const parts = segments.get(node);
    if (parts) {
      const candidates = parts.filter(p => offset >= p.start && offset <= p.end);
      let part = candidates.find(p => !p.hidden) || candidates[end ? 0 : candidates.length - 1];
      if (visible && part.hidden) {
        const next = parts.find(p => !p.hidden && p.start >= offset);
        part = next || parts.slice().reverse().find(p => !p.hidden && p.end <= offset) || part;
      }
      return [part.node, Math.max(0, Math.min(offset - part.start, part.end - part.start))];
    }
    if (node.nodeType === 1 && node.childNodes.length) {
      const child = node.childNodes[offset === node.childNodes.length ? offset - 1 : offset];
      if (segments.has(child)) return projectPoint(child, offset === node.childNodes.length ? child.length : 0, end, visible);
      const display = copies.get(child);
      return [display.parentNode, Array.prototype.indexOf.call(display.parentNode.childNodes, display)
        + (offset === node.childNodes.length ? 1 : 0)];
    }
    return [copies.get(node), offset];
  }

  function projectRange(range) {
    if (!state.projection) return range;
    const display = document.createRange();
    display.setStart(...projectPoint(range.startContainer, range.startOffset, false));
    display.setEnd(...projectPoint(range.endContainer, range.endOffset, true));
    return display;
  }

  function paint() {
    if (window.innerWidth < 2 || window.innerHeight < 2) return false;
    const measured = state.kind === 'TEXT' ? prepareMirror() : null;
    const lines = logicalLines();
    const fragment = document.createDocumentFragment();
    state.links = state.composing ? [] : linkRanges(lines, measured);
    const focused = document.activeElement === editorElement();
    const caret = focused && !state.composing ? editorCaret(measured) : null;
    projectLinks(measured, caret, !state.composing && (!!caret || !focused));
    for (const item of state.links) {
      const { link, line } = item;
      const start = item.compact ? link.labelStart : link.start;
      const end = item.compact ? link.labelEnd : link.end;
      const rects = item.rects = rectsFor(line, start, end, measured);
      if (!link.valid) continue;
      for (const rect of rects) paintRect(fragment, rect, 'skrib-link' + (item.compact ? ' skrib-compact-hit' : ''), 1);
      if (link.labelStart >= 0) {
        for (const rect of rectsFor(line, link.labelStart, link.labelEnd, measured)) {
          paintRect(fragment, rect, 'skrib-link-label' + (item.compact ? ' skrib-compact-hit' : ''), 1);
        }
      }
    }
    if (caret && state.editable && (state.projection || state.keepCaretVisible)) {
      const displayed = state.projection
        ? pointRange(...projectPoint(caret.startContainer, caret.startOffset, false, true)) : caret;
      const rect = displayed.getClientRects()[0];
      if (rect && rect.height) {
        if (state.projection) paintRect(fragment, {
          x: rect.left + window.scrollX, y: rect.top + window.scrollY, width: 1, height: rect.height
        }, 'skrib-caret', 1);
        if (state.keepCaretVisible && !state.revealPending) {
          if (rect.top < 0) window.scrollBy(0, rect.top - 18);
          else if (rect.bottom > window.innerHeight) window.scrollBy(0, rect.bottom - window.innerHeight + 18);
        }
      }
    }
    state.keepCaretVisible = false;
    let first = null;
    if (state.reveal) {
      for (const [i, a, b] of revealRanges(lines, state.reveal)) {
        let rects = rectsFor(lines[i], a, b, measured);
        if (!rects.length) {
          const item = state.links.find(({ compact, line, link }) => compact && line === lines[i]
            && a < link.end && b > link.start);
          if (item) rects = item.rects;
        }
        for (const rect of rects) {
          if (!first) first = rect;
          paintRect(fragment, a === b ? { ...rect, width: 0 } : rect, 'skrib-reveal', a === b ? 14 : 1);
        }
      }
    }
    decorations.replaceChildren(fragment);
    if (state.revealPending && first && window.innerWidth > 1 && window.innerHeight > 1) {
      window.scrollTo(window.scrollX, first.y - window.innerHeight / 3);
      state.revealPending = false;
    }
    paintLineNumbers();
    return !!first;
  }

  function lineNumberRow(line, i, measured) {
    const start = rangeFor(line, 0, 0, measured);
    const point = start && state.projection
      ? pointRange(...projectPoint(start.startContainer, start.startOffset, false, true)) : start;
    const rect = point?.getClientRects()[0];
    const row = rect?.height ? { y: rect.top + window.scrollY, height: rect.height }
      : rectsFor(line, 0, 0, measured)[0] || rectsFor(line, 0, line.str.length, measured)[0];
    return row && { ...row, number: i + 1 };
  }

  function paintLineNumbers() {
    if (!state.lines || !window.innerHeight) return;
    const { lines, plain } = state;
    const top = window.scrollY - 32, bottom = window.scrollY + window.innerHeight + 32;
    // Plain-text rows are ordered by position. In HTML, table cells and floats can
    // put later logical lines above earlier ones, so sort the cached layout first.
    let rows = state.htmlRows;
    if (!plain && !rows) {
      rows = state.htmlRows = lines.map((line, i) => lineNumberRow(line, i, null))
        .filter(Boolean).sort((a, b) => a.y - b.y);
    }
    const rowAt = plain ? i => lineNumberRow(lines[i], i, plain) : i => rows[i];
    const count = plain ? lines.length : rows.length;
    let low = 0, high = count;
    while (low < high) {
      const mid = (low + high) >>> 1;
      if (rowAt(mid).y < top) low = mid + 1;
      else high = mid;
    }
    const fragment = document.createDocumentFragment();
    for (let i = low; i < count; i++) {
      const { y, height, number } = rowAt(i);
      if (y > bottom) break;
      const mark = document.createElement('div');
      mark.className = 'skrib-line-number';
      mark.textContent = number;
      mark.style.top = y + 'px';
      mark.style.height = height + 'px';
      fragment.appendChild(mark);
    }
    gutter.replaceChildren(fragment);
  }

  function revealRanges(lines, { kind, value }) {
    if (kind === 'line') {
      const i = Number(value) - 1;
      return lines[i] ? [[i, 0, lines[i].str.length]] : [];
    }
    if (kind === 'heading') {
      const same = s => s.trim().localeCompare(value, undefined, { sensitivity: 'accent' }) === 0;
      const i = lines.findIndex(line => {
        if (state.kind === 'TEXT') {
          const m = /^\s{0,3}#{1,6}\s+(.+?)\s*#*\s*$/.exec(line.str);
          return m && same(m[1]);
        }
        const element = line.anchor.nodeType === 1 ? line.anchor : line.anchor.parentElement;
        const heading = element.closest('h1,h2,h3,h4,h5,h6');
        return heading && (same(heading.textContent) || same(heading.id));
      });
      return i < 0 ? [] : [[i, 0, lines[i].str.length]];
    }
    if (!value.trim()) return [];
    const body = lines.map(l => l.str).join('\n');
    const literal = value.trim().split(/\s+/).map(s => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).join('\\s+');
    const match = new RegExp(literal, 'iu').exec(body);
    if (!match) return [];
    const result = [];
    let base = 0;
    for (let i = 0; i < lines.length; i++) {
      const end = base + lines[i].str.length;
      if (end >= match.index && base < match.index + match[0].length) {
        result.push([i, Math.max(0, match.index - base), Math.min(end, match.index + match[0].length) - base]);
      }
      base = end + 1;
      if (base >= match.index + match[0].length) break;
    }
    return result;
  }

  function reveal(kind, value) {
    const request = { kind, value };
    const found = revealRanges(logicalLines(), request).length > 0;
    state.reveal = found ? request : null;
    state.revealPending = found;
    schedulePaint();
    return found;
  }

  function layoutChanged() {
    state.htmlRows = null;
    schedulePaint();
  }

  window.addEventListener('resize', layoutChanged);
  window.addEventListener('scroll', () => {
    if (!state.gutterFrame) state.gutterFrame = requestAnimationFrame(() => {
      state.gutterFrame = 0;
      if (!state.paintFrame) paintLineNumbers();
    });
  });
  text.addEventListener('scroll', schedulePaint);
  doc.addEventListener('load', layoutChanged, true);

  // ------------------------------------------------------------------ load / serialize
  function loadHtml(p) {
    resetChrome();
    state.kind = 'HTML';
    const content = p.content || '';
    const parsed = new DOMParser().parseFromString(content, 'text/html');
    const dt = /^\s*(<!doctype[^>]*>)/i.exec(content);
    state.meta = {
      hadHtml: /<html[\s>]/i.test(content),
      doctype: dt ? dt[1] : '',
      htmlAttrs: attrsOf(parsed.documentElement),
      bodyAttrs: attrsOf(parsed.body),
      head: '',
      pageColor: null
    };
    state.active = sanitize(parsed);
    state.meta.head = parsed.head ? parsed.head.innerHTML : '';
    neutralize(parsed.body, p.images || {});
    doc.innerHTML = '';
    doc.removeAttribute('style');
    doc.style.backgroundColor = parsed.body.style.backgroundColor;
    doc.style.color = parsed.body.style.color;
    updatePageInk();
    doc.dir = parsed.body.getAttribute('dir') || parsed.documentElement.getAttribute('dir') || 'auto';
    while (parsed.body.firstChild) doc.appendChild(document.adoptNode(parsed.body.firstChild));
    text.hidden = true;
    doc.hidden = false;
    setEditable(!state.active || !!p.allowActive);
    window.scrollTo(0, 0);
    words();
    schedulePaint();
    return JSON.stringify({ active: state.active });
  }

  function loadText(p) {
    resetChrome();
    state.kind = 'TEXT';
    state.active = false;
    doc.hidden = true;
    doc.innerHTML = '';
    text.hidden = false;
    text.value = p.content || '';
    setEditable(true);
    grow();
    window.scrollTo(0, 0);
    words();
    schedulePaint();
    return JSON.stringify({ active: false });
  }

  function serialize() {
    if (state.kind === 'TEXT') return text.value;
    const clone = doc.cloneNode(true);
    for (const s of Array.from(clone.querySelectorAll('span[data-skrib-deco]'))) unwrap(s);
    restore(clone);
    clone.normalize();
    const body = clone.innerHTML;
    const m = state.meta;
    if (!m.hadHtml && !m.pageColor) return m.doctype + body;
    let bodyAttrs = m.bodyAttrs;
    if (m.pageColor !== null) {
      const style = document.createElement('div').style;
      style.cssText = bodyAttrs.find(([name]) => name === 'style')?.[1] || '';
      style.backgroundColor = m.pageColor;
      bodyAttrs = bodyAttrs.filter(([name]) => name !== 'style');
      if (style.cssText) bodyAttrs.push(['style', style.cssText]);
    }
    return m.doctype + '<html' + attrString(m.htmlAttrs) + '><head>' + m.head + '</head><body'
      + attrString(bodyAttrs) + '>' + body + '</body></html>';
  }

  function updatePageInk() {
    const rgb = doc.style.backgroundColor.match(/^rgb\((\d+),\s*(\d+),\s*(\d+)\)$/);
    if (!rgb) {
      doc.style.removeProperty('--skrib-page-ink');
      return;
    }
    const [r, g, b] = rgb.slice(1).map(value => {
      const n = Number(value) / 255;
      return n <= 0.04045 ? n / 12.92 : ((n + 0.055) / 1.055) ** 2.4;
    });
    doc.style.setProperty('--skrib-page-ink', r * 0.2126 + g * 0.7152 + b * 0.0722 > 0.179 ? '#000' : '#fff');
  }

  function setEditable(on) {
    state.editable = on;
    if (state.kind === 'TEXT') text.readOnly = !on;
    else doc.contentEditable = on ? 'true' : 'false';
  }

  // ------------------------------------------------------------------ words / dirty
  function plainText() {
    return state.kind === 'TEXT' ? text.value : doc.innerText;
  }
  function words() {
    let n = 0;
    try {
      n = (plainText().match(/[\p{L}\p{N}][\p{L}\p{N}\p{M}'\u2019_-]*/gu) || []).length;
    } catch (e) {
      n = plainText().split(/\s+/).filter(Boolean).length;
    }
    send({ t: 'words', n: n });
  }
  function changed() {
    state.reveal = null;
    state.keepCaretVisible = !!state.projection;
    invalidateLayout();
    schedulePaint();
    send({ t: 'input' });
    scheduleFormatState();
    clearTimeout(state.wordsTimer);
    state.wordsTimer = setTimeout(words, 300);
  }
  function grow() {
    if (window.innerWidth < 2 || window.innerHeight < 2) return;
    text.style.height = 'auto';
    text.style.height = Math.max(text.scrollHeight, window.innerHeight) + 'px';
  }

  doc.addEventListener('input', () => {
    changed();
    if (!state.composing) checkSuggest();
  });
  text.addEventListener('input', () => {
    grow();
    changed();
    if (!state.composing) checkSuggest();
  });
  for (const el of [doc, text]) {
    el.addEventListener('compositionstart', () => { state.composing = true; hideSuggest(); paint(); });
    el.addEventListener('compositionend', () => {
      state.composing = false;
      schedulePaint();
      requestAnimationFrame(() => { if (!state.composing && document.activeElement === el) checkSuggest(); });
    });
    el.addEventListener('focus', schedulePaint);
    el.addEventListener('blur', () => { hideSuggest(); schedulePaint(); });
    el.addEventListener('keyup', () => { if (state.links.length || state.emojis?.size) schedulePaint(); });
  }
  text.addEventListener('select', schedulePaint);
  window.addEventListener('resize', () => { if (state.kind === 'TEXT') grow(); });

  // ------------------------------------------------------------------ commands
  function selectedText() {
    const sel = window.getSelection();
    return sel && sel.rangeCount ? sel.toString() : '';
  }

  function formatAt(node, baseSize) {
    const element = node.nodeType === Node.ELEMENT_NODE ? node : node.parentElement;
    const block = element.closest('h1,h2,h3,h4,h5,h6,blockquote,pre');
    const computed = getComputedStyle(element);
    const legacy = element.closest('font[size]');
    const size = legacy?.getAttribute('size');
    return {
      style: !block || !doc.contains(block) ? 'body'
        : /^H[456]$/.test(block.tagName) ? 'Heading ' + block.tagName[1] : block.localName,
      font: computed.fontFamily.split(',')[0].trim().replace(/^(['"])(.*)\1$/, '$2'),
      size: size && /^[1-7]$/.test(size) && computed.fontSize === getComputedStyle(legacy).fontSize
        ? size : computed.fontSize === baseSize ? '3' : computed.fontSize
    };
  }

  function formatInRange(range) {
    const baseSize = getComputedStyle(doc).fontSize;
    if (range.collapsed) return formatAt(range.startContainer, baseSize);

    const root = range.commonAncestorContainer;
    if (root.nodeType === Node.TEXT_NODE) return formatAt(root, baseSize);
    const walker = document.createTreeWalker(root, NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT, {
      acceptNode: node => range.intersectsNode(node) ? NodeFilter.FILTER_ACCEPT : NodeFilter.FILTER_REJECT
    });
    let result, parent;
    for (let node, visited = 0; (node = walker.nextNode());) {
      // Bound the work on Select All, even on a large uniformly formatted note.
      if (++visited > 2048) return { style: 'Selection', font: 'Selection', size: 'Selection' };
      if (node.nodeType !== Node.TEXT_NODE || node.parentElement === parent
          || (node === range.startContainer && range.startOffset === node.length)
          || (node === range.endContainer && range.endOffset === 0)
          || (node.parentElement === doc && !node.nodeValue.trim())) continue;
      parent = node.parentElement;
      const current = formatAt(node, baseSize);
      if (!result) result = current;
      else {
        for (const key of Object.keys(result)) if (result[key] !== current[key]) result[key] = 'Mixed';
        if (result.style === 'Mixed' && result.font === 'Mixed' && result.size === 'Mixed') break;
      }
    }
    return result || formatAt(range.startContainer, baseSize);
  }

  function scheduleFormatState() {
    if (state.kind !== 'HTML' || state.formatFrame) return;
    state.formatFrame = requestAnimationFrame(() => {
      state.formatFrame = 0;
      if (state.kind !== 'HTML') return;
      const sel = getSelection();
      if (!sel.rangeCount || !doc.contains(sel.anchorNode) || !doc.contains(sel.focusNode)) return;
      const format = formatInRange(sel.getRangeAt(0));
      const key = JSON.stringify(format);
      if (key !== state.formatKey) {
        state.formatKey = key;
        send({ t: 'format', ...format });
      }
    });
  }
  function html(s) {
    return document.execCommand('insertHTML', false, s);
  }

  function rememberFormattingSelection(requireText) {
    const sel = getSelection();
    if (!state.editable || state.kind !== 'HTML' || !sel.rangeCount
        || !doc.contains(sel.getRangeAt(0).commonAncestorContainer)
        || (requireText && !sel.toString())) return false;
    state.formatBookmark = sel.getRangeAt(0).cloneRange();
    return true;
  }

  function restoreFormattingSelection() {
    const range = state.formatBookmark;
    state.formatBookmark = null;
    if (!range || !doc.contains(range.commonAncestorContainer)) return false;
    doc.focus();
    const sel = getSelection();
    sel.removeAllRanges();
    sel.addRange(range);
    return true;
  }

  function customFontSize(value) {
    if (!/^[0-9]{1,3}$/.test(value) || +value < 1 || +value > 200) return 'Choose a font size from 1 to 200 pixels.';
    const sel = getSelection();
    if (!sel.rangeCount || !sel.toString()) return 'Select the text you want to resize first.';
    const range = sel.getRangeAt(0);
    if (!doc.contains(range.commonAncestorContainer)) return 'Select text inside the note.';
    const fragment = document.createElement('div');
    fragment.appendChild(range.cloneContents());
    const walker = document.createTreeWalker(fragment, NodeFilter.SHOW_TEXT);
    const runs = [];
    for (let node; (node = walker.nextNode());) runs.push(node);
    for (const node of runs) {
      const span = document.createElement('span');
      span.style.fontSize = +value + 'px';
      node.replaceWith(span);
      span.appendChild(node);
    }
    return html(fragment.innerHTML) ? null : 'Could not change the selected text size.';
  }

  function editorSelection(selector) {
    const sel = window.getSelection();
    if (!sel.rangeCount || !doc.contains(sel.anchorNode) || !doc.contains(sel.focusNode)) return null;
    const elementOf = node => node.nodeType === 1 ? node : node.parentElement;
    const start = elementOf(sel.anchorNode).closest(selector);
    return start && doc.contains(start) && elementOf(sel.focusNode).closest(selector) === start ? start : null;
  }

  function replaceElement(element, replacement) {
    const range = document.createRange();
    range.selectNode(element);
    const sel = window.getSelection();
    sel.removeAllRanges();
    sel.addRange(range);
    return replacement ? html(replacement.outerHTML) : document.execCommand('delete', false, null);
  }

  function lineSpacing(value) {
    if (!['1', '1.5', '2'].includes(value)) return 'Choose a supported line spacing.';
    const block = editorSelection('p, h1, h2, h3, h4, h5, h6, blockquote');
    if (!block) return 'Place the caret in a paragraph or heading to change its line spacing.';
    if (block.style.lineHeight === value) return null;
    const updated = block.cloneNode(true);
    updated.style.lineHeight = value;
    return replaceElement(block, updated) ? null : 'Could not change the line spacing.';
  }

  function editTable(name) {
    const cell = editorSelection('td, th');
    const table = cell?.closest('table');
    if (!table) return 'Place the caret inside a table to edit it.';
    if (name === 'TABLE_DELETE') return replaceElement(table, null) ? null : 'Could not delete the table.';
    const columns = table.rows[0].cells.length;
    if (Array.from(table.rows).some(row => row.cells.length !== columns
        || Array.from(row.cells).some(c => c.colSpan !== 1 || c.rowSpan !== 1))) {
      return 'Row and column editing requires a table without merged or uneven cells.';
    }
    if ((name === 'TABLE_DELETE_ROW' && table.rows.length === 1)
        || (name === 'TABLE_DELETE_COLUMN' && columns === 1)) return 'Use Delete table to remove its last row or column.';
    const updated = table.cloneNode(true);
    let rowIndex = cell.parentElement.rowIndex, columnIndex = cell.cellIndex;
    const row = updated.rows[rowIndex];
    const emptyCell = template => {
      const node = document.createElement(template.tagName);
      node.appendChild(document.createElement('br'));
      return node;
    };
    switch (name) {
      case 'TABLE_ROW_ABOVE':
      case 'TABLE_ROW_BELOW': {
        const newRow = document.createElement('tr');
        for (const c of row.cells) newRow.appendChild(emptyCell(c));
        if (name === 'TABLE_ROW_ABOVE') row.before(newRow);
        else { row.after(newRow); rowIndex++; }
        break;
      }
      case 'TABLE_COLUMN_LEFT':
      case 'TABLE_COLUMN_RIGHT':
        for (const r of updated.rows) {
          const current = r.cells[columnIndex];
          if (name === 'TABLE_COLUMN_LEFT') current.before(emptyCell(current));
          else current.after(emptyCell(current));
        }
        if (name === 'TABLE_COLUMN_RIGHT') columnIndex++;
        break;
      case 'TABLE_DELETE_ROW':
        row.remove();
        rowIndex = Math.min(rowIndex, updated.rows.length - 1);
        break;
      case 'TABLE_DELETE_COLUMN':
        for (const r of updated.rows) r.deleteCell(columnIndex);
        columnIndex = Math.min(columnIndex, columns - 2);
        break;
      default: return 'Unknown table command.';
    }
    const parent = table.parentNode;
    const index = Array.prototype.indexOf.call(parent.children, table);
    if (!replaceElement(table, updated)) return 'Could not update the table.';
    const actual = parent.children[index];
    if (actual?.tagName === 'TABLE') {
      const target = actual.rows[rowIndex]?.cells[columnIndex];
      if (target) window.getSelection().collapse(target, 0);
    }
    return null;
  }

  function cmd(name, value) {
    if (state.kind === 'TEXT') {
      if (name === 'UNDO' || name === 'REDO') {
        const before = text.value;
        text.focus();
        document.execCommand(name === 'UNDO' ? 'undo' : 'redo', false, null);
        if (text.value !== before) { grow(); changed(); }
      }
      return null;
    }
    if (!state.editable || state.composing) return null;
    if (name === 'PAGE_COLOR') {
      if (value !== '' && !COLOR_HEX.test(value)) return 'Choose a valid page color.';
      const previous = doc.style.backgroundColor;
      doc.style.backgroundColor = value;
      if (doc.style.backgroundColor !== previous) {
        state.meta.pageColor = value;
        updatePageInk();
        changed();
      }
      return null;
    }
    doc.focus();
    const before = doc.innerHTML;
    const seq = state.seq;
    const sel = selectedText();
    let message = null;
    switch (name) {
      case 'BOLD': document.execCommand('bold'); break;
      case 'ITALIC': document.execCommand('italic'); break;
      case 'UNDERLINE': document.execCommand('underline'); break;
      case 'STRIKE': document.execCommand('strikeThrough'); break;
      case 'H1': document.execCommand('formatBlock', false, '<h1>'); break;
      case 'H2': document.execCommand('formatBlock', false, '<h2>'); break;
      case 'H3': document.execCommand('formatBlock', false, '<h3>'); break;
      case 'PARAGRAPH': document.execCommand('formatBlock', false, '<p>'); break;
      case 'BULLET_LIST': document.execCommand('insertUnorderedList'); break;
      case 'NUMBERED_LIST': document.execCommand('insertOrderedList'); break;
      case 'QUOTE': document.execCommand('formatBlock', false, '<blockquote>'); break;
      case 'CODE_BLOCK': document.execCommand('formatBlock', false, '<pre>'); break;
      case 'HR': document.execCommand('insertHorizontalRule'); break;
      case 'UNDO': document.execCommand('undo'); break;
      case 'REDO': document.execCommand('redo'); break;
      case 'CLEAR_FORMAT': document.execCommand('removeFormat'); break;
      case 'INLINE_CODE':
        html('<code>' + (sel ? esc(sel) : 'code') + '</code>');
        break;
      case 'CHECKLIST': {
        const lines = (sel || '').split(/\r?\n/).filter(l => l.trim().length);
        const items = (lines.length ? lines : ['']).map(l => '<li data-checked="false">' + (l ? esc(l) : '<br>') + '</li>');
        html('<ul class="checklist">' + items.join('') + '</ul>');
        break;
      }
      case 'TABLE': {
        const dimensions = /^([0-9]{1,3})x([0-9]{1,2})$/.exec(value);
        const rows = Number(dimensions?.[1]), columns = Number(dimensions?.[2]);
        if (!(rows >= 1 && rows <= 100 && columns >= 1 && columns <= 30)) {
          message = 'Choose 1 to 100 rows and 1 to 30 columns.';
          break;
        }
        let t = '<table><thead><tr>';
        for (let c = 1; c <= columns; c++) t += '<th>Column ' + c + '</th>';
        t += '</tr></thead><tbody>' + ('<tr>' + '<td><br></td>'.repeat(columns) + '</tr>').repeat(rows - 1);
        if (!html(t + '</tbody></table><p><br></p>')) message = 'Could not insert the table.';
        break;
      }
      case 'CUSTOM_FONT_SIZE':
        message = customFontSize(value);
        break;
      case 'LINE_SPACING':
        message = lineSpacing(value);
        break;
      case 'TABLE_ROW_ABOVE': case 'TABLE_ROW_BELOW': case 'TABLE_COLUMN_LEFT': case 'TABLE_COLUMN_RIGHT':
      case 'TABLE_DELETE_ROW': case 'TABLE_DELETE_COLUMN': case 'TABLE_DELETE':
        message = editTable(name);
        break;
      default: {
        const action = RICH_FORMAT[name];
        if (!Object.hasOwn(RICH_FORMAT, name)) break;
        if ((name === 'TEXT_COLOR' || name === 'HIGHLIGHT_COLOR') && !COLOR_HEX.test(value)) {
          message = 'Choose a valid color.';
          break;
        }
        if (name === 'FONT_SIZE' && !/^[1-7]$/.test(value)) {
          message = 'Choose a supported font size.';
          break;
        }
        document.execCommand(action, false, value);
      }
    }
    if (doc.innerHTML !== before && state.seq === seq) changed();
    return message;
  }

  function createLink(url) {
    if (!state.editable || state.kind === 'TEXT') return;
    doc.focus();
    const before = doc.innerHTML;
    if (selectedText()) document.execCommand('createLink', false, url);
    else html('<a href="' + escAttr(url) + '">' + esc(url) + '</a>');
    if (doc.innerHTML !== before) changed();
  }

  function insertInternalLink(raw) {
    if (!state.editable) return;
    if (state.kind === 'TEXT') {
      text.focus();
      document.execCommand('insertText', false, raw);
      return;
    }
    doc.focus();
    document.execCommand('insertText', false, raw);
  }

  function appendInternalLink(raw) {
    if (!state.editable) return false;
    const seq = state.seq;
    let inserted;
    if (state.kind === 'TEXT') {
      text.focus();
      text.setSelectionRange(text.value.length, text.value.length);
      inserted = document.execCommand('insertText', false, (text.value ? '\n\n' : '') + raw);
    } else {
      doc.focus();
      const range = document.createRange();
      range.selectNodeContents(doc);
      range.collapse(false);
      const sel = window.getSelection();
      sel.removeAllRanges();
      sel.addRange(range);
      inserted = html('<p>' + esc(raw) + '</p>');
    }
    if (inserted && state.seq === seq) changed();
    return inserted;
  }

  function insertImage(rel, dataUri) {
    if (!state.editable || state.kind === 'TEXT') return;
    doc.focus();
    html('<img src="' + escAttr(dataUri) + '" data-skrib-orig="' + escAttr(JSON.stringify({ src: rel })) + '" alt="">');
    changed();
  }

  // ------------------------------------------------------------------ autocomplete
  function caretRect() {
    const sel = window.getSelection();
    if (!sel.rangeCount) return null;
    const r = projectRange(sel.getRangeAt(0)).cloneRange();
    const rect = r.getClientRects()[0];
    if (rect) return rect;
    if (r.startContainer.nodeType === 3 && r.startOffset > 0) {
      r.setStart(r.startContainer, r.startOffset - 1);
      const last = r.getClientRects()[0];
      if (last) return { left: last.right, top: last.top, bottom: last.bottom };
    }
    return null;
  }

  function textareaCaretRect() {
    return projectRange(plainPoint(prepareMirror(), text.selectionStart)).getBoundingClientRect();
  }

  function checkSuggest() {
    if (!state.editable || state.composing) return hideSuggest();
    let before, node;
    if (state.kind === 'TEXT') {
      if (text.selectionStart !== text.selectionEnd) return hideSuggest();
      before = text.value.slice(0, text.selectionStart);
      node = null;
    } else {
      const sel = window.getSelection();
      node = sel.anchorNode;
      if (!sel.rangeCount || !sel.isCollapsed || !node || node.nodeType !== 3 || !doc.contains(node)
        || inside(node, 'pre, code, a')) return hideSuggest();
      before = node.nodeValue.slice(0, sel.anchorOffset);
    }
    const m = /\[\[(?:(\|line=[ \t]*[0-9]+[ \t]*)$|((?:\|line=[ \t]*[0-9]+[ \t]*\|)?)([^\[\]|#\r\n]{0,80})$)/.exec(before);
    if (!m || before[m.index - 1] === '\\') return hideSuggest();
    if (state.kind === 'TEXT') {
      const lineStart = before.lastIndexOf('\n') + 1;
      let end = text.value.indexOf('\n', text.selectionStart);
      if (end < 0) end = text.value.length;
      const fence = before.slice(0, lineStart).split('\n').filter(l => l.trimStart().startsWith('```')).length % 2 !== 0;
      const code = plainCode(text.value.slice(lineStart, end), fence);
      if (code.blocked || code.spans.some(([a, b]) => m.index - lineStart < b && before.length - lineStart > a)) return hideSuggest();
    }
    if (suggestCurrent(state.suggest) && state.suggest.start === m.index) return;
    hideSuggest();
    state.suggest = {
      start: m.index, end: before.length, node,
      prefix: m[1] || m[2], needsPipe: !!m[1], q: m[3] || '',
      items: [], active: -1, req: ++state.suggestReq
    };
    send({ t: 'suggest', q: state.suggest.q, id: state.suggest.req });
  }

  function suggestCurrent(s) {
    if (!s || state.composing || !state.editable) return false;
    if (state.kind === 'TEXT') {
      return !s.node && text.selectionStart === s.end && text.selectionEnd === s.end
        && text.value.slice(s.start, s.end) === '[[' + s.prefix + s.q;
    }
    const sel = window.getSelection();
    return !!s.node && sel.isCollapsed && sel.anchorNode === s.node && sel.anchorOffset === s.end
      && s.node.nodeValue.slice(s.start, s.end) === '[[' + s.prefix + s.q;
  }

  function suggestions(id, items) {
    const s = state.suggest;
    if (!s || s.req !== id || !suggestCurrent(s)) return;
    s.items = items || [];
    s.active = s.items.length ? 0 : -1;
    renderSuggest();
  }

  function renderSuggest() {
    const s = state.suggest;
    sug.innerHTML = '';
    if (!s.items.length) {
      const d = document.createElement('div');
      d.className = 'empty';
      d.textContent = s.q ? 'No matching note - press ]] to keep "' + s.q + '"' : 'Type a note title';
      sug.appendChild(d);
    }
    s.items.forEach((title, i) => {
      const d = document.createElement('div');
      d.textContent = title;
      d.setAttribute('role', 'option');
      d.addEventListener('mousedown', e => e.preventDefault());
      d.addEventListener('click', () => accept(i));
      sug.appendChild(d);
    });
    sug.hidden = false;
    flushPaint();
    const r = (state.kind === 'TEXT' ? textareaCaretRect() : caretRect()) || { left: 30, top: 10, bottom: 30 };
    const cap = Math.max(24, Math.max(r.top, window.innerHeight - r.bottom) - 6);
    sug.style.maxHeight = Math.min(182, cap) + 'px';
    const top = r.bottom + sug.offsetHeight + 4 > window.innerHeight && r.top > window.innerHeight - r.bottom
      ? r.top - sug.offsetHeight - 2 : r.bottom + 2;
    sug.style.left = (window.scrollX + Math.max(4, Math.min(r.left, window.innerWidth - sug.offsetWidth - 4))) + 'px';
    sug.style.top = (window.scrollY + Math.max(4, top)) + 'px';
    updateActive();
  }

  function updateActive() {
    const s = state.suggest;
    const options = sug.querySelectorAll('[role=option]');
    options.forEach((el, i) => {
      el.classList.toggle('active', s.active === i);
      el.setAttribute('aria-selected', String(s.active === i));
    });
    const active = options[s.active];
    if (!active) return;
    const a = active.getBoundingClientRect(), box = sug.getBoundingClientRect();
    if (a.top < box.top + 1) sug.scrollTop -= box.top + 1 - a.top;
    else if (a.bottom > box.top + sug.clientHeight) sug.scrollTop += a.bottom - box.top - sug.clientHeight;
  }

  function hideSuggest() {
    state.suggest = null;
    sug.hidden = true;
  }

  function accept(i) {
    const s = state.suggest;
    if (!suggestCurrent(s) || !s.items[i]) return hideSuggest();
    const tail = (s.node ? s.node.nodeValue : text.value).slice(s.end);
    const closed = /^[^\[\]\r\n]{0,300}\]\]/.exec(tail);
    const close = closed || /^\]/.exec(tail);
    let suffix = '';
    if (closed) {
      const remainder = closed[0].slice(s.needsPipe && closed[0].startsWith('|') ? 1 : 0, -2);
      const bar = remainder.indexOf('|');
      const main = bar < 0 ? remainder : remainder.slice(0, bar);
      const hash = main.indexOf('#', main.indexOf(':') + 1);
      const suffixAt = hash < 0 ? bar : hash;
      if (suffixAt >= 0 && (!s.prefix || bar >= 0)) suffix = remainder.slice(s.prefix ? bar : suffixAt);
    }
    const value = s.prefix + (s.needsPipe ? '|' : '') + s.items[i] + suffix;
    const raw = '[[' + value + ']]';
    const end = s.end + (close ? close[0].length : 0);
    hideSuggest();
    if (state.kind === 'TEXT') {
      text.setSelectionRange(s.start, end);
    } else {
      const sel = window.getSelection();
      const r = document.createRange();
      r.setStart(s.node, s.start);
      r.setEnd(s.node, end);
      sel.removeAllRanges();
      sel.addRange(r);
    }
    document.execCommand('insertText', false, raw);
  }

  // ------------------------------------------------------------------ keys & clicks
  function hasHighlightedSuggestion() {
    const s = state.suggest;
    return state.editable && !state.composing && !!s && !sug.hidden && s.active >= 0 && suggestCurrent(s);
  }

  function suggestionKey(key) {
    const s = state.suggest;
    if (state.composing || !s) return false;
    if (key === 'Escape') {
      hideSuggest();
      return true;
    }
    if (!hasHighlightedSuggestion()) return false;
    if (key === 'ArrowDown' || key === 'ArrowUp') {
      s.active = (s.active + (key === 'ArrowDown' ? 1 : s.items.length - 1)) % s.items.length;
      updateActive();
    } else if (key === 'Enter' || key === 'Tab') {
      accept(s.active);
    } else {
      return false;
    }
    return true;
  }

  function onKey(e) {
    if (state.composing || e.isComposing || e.keyCode === 229) return;
    const ctrl = e.ctrlKey || e.metaKey;
    if (!ctrl && !e.altKey && !e.shiftKey && suggestionKey(e.key)) {
      e.preventDefault();
      return;
    }
    if (ctrl && e.key === 'Enter') {
      e.preventDefault();
      openLinkAtCaret();
      return;
    }
    if (ctrl && (e.key === 'k' || e.key === 'K')) {
      e.preventDefault();
      send({ t: 'cmd', c: 'LINK' });
      return;
    }
    if (state.kind === 'TEXT') return;
    if (ctrl && !e.altKey) {
      const k = e.key.toLowerCase();
      const map = { b: 'BOLD', i: 'ITALIC', u: 'UNDERLINE', z: e.shiftKey ? 'REDO' : 'UNDO', y: 'REDO' };
      if (map[k]) {
        e.preventDefault();
        cmd(map[k]);
        return;
      }
    }
    if (e.key === 'Tab' && !ctrl && !e.altKey && state.editable) {
      const sel = window.getSelection();
      const node = sel.rangeCount ? sel.anchorNode : null;
      const cell = node && (node.nodeType === 1 ? node : node.parentElement).closest('td, th');
      if (cell && doc.contains(cell)) {
        e.preventDefault();
        const cells = Array.from(cell.closest('table').querySelectorAll('td, th'));
        const next = cells[cells.indexOf(cell) + (e.shiftKey ? -1 : 1)];
        if (next) {
          const r = document.createRange();
          r.selectNodeContents(next);
          r.collapse(true);
          sel.removeAllRanges();
          sel.addRange(r);
        }
        return;
      }
      if (node && inside(node, 'li')) {
        e.preventDefault();
        const before = doc.innerHTML;
        document.execCommand(e.shiftKey ? 'outdent' : 'indent');
        if (doc.innerHTML !== before) changed();
      }
    }
  }

  function openLinkAtCaret() {
    const item = linkAtCaret();
    if (item) send({ t: 'link', target: item.link.inner });
  }

  function linkAtCaret() {
    if (state.composing) return null;
    flushPaint();
    if (state.kind === 'TEXT') {
      const offset = text.selectionStart;
      return state.links.find(({ link, line }) => offset >= line.start + link.start && offset < line.start + link.end);
    }
    const sel = window.getSelection();
    if (!sel.rangeCount || !sel.anchorNode || !doc.contains(sel.anchorNode)) return null;
    return state.links.find(({ range }) => range.isPointInRange(sel.anchorNode, sel.anchorOffset)
      && (range.endContainer !== sel.anchorNode || range.endOffset !== sel.anchorOffset));
  }

  function linkAtPoint(e) {
    if (state.composing) return null;
    flushPaint();
    const x = e.clientX + window.scrollX, y = e.clientY + window.scrollY;
    return state.links.find(({ rects }) => rects.some(r => x >= r.x && x < r.x + r.width && y >= r.y && y < r.y + r.height));
  }

  function followClick(e) {
    if (e.button !== 0 || (e.type === 'click' && e.detail > 1)) return;
    const item = e.type === 'dblclick' && sameMousePoint(state.mouse, e) && state.mouse.item
      || linkAtPoint(e);
    if (!item) return;
    e.preventDefault();
    send({ t: 'link', target: item.link.inner });
  }

  function sameMousePoint(mouse, e) {
    return mouse && Math.abs(mouse.x - e.clientX) <= 4 && Math.abs(mouse.y - e.clientY) <= 4;
  }

  function previewPoint(e) {
    if (!state.projection) return null;
    preview.style.pointerEvents = 'auto';
    const glyph = document.elementFromPoint(e.clientX, e.clientY)?.closest('.skrib-emoji.loaded');
    const point = document.caretRangeFromPoint(e.clientX, e.clientY);
    preview.style.pointerEvents = '';
    const icon = glyph && state.projection.originals.get(glyph);
    if (icon?.end !== undefined) {
      const { raw, start, end } = icon;
      const box = glyph.getBoundingClientRect();
      return { node: raw, offset: e.clientX < box.left + box.width / 2 ? start : end };
    }
    if (!point) return null;
    const original = state.projection.originals.get(point.startContainer);
    // Element boundary offsets can differ when a clone text node was split into spans.
    if (!original || original.raw.nodeType !== 3) return null;
    return { node: original.raw, offset: original.start + point.startOffset };
  }

  function editProjectedClick(e) {
    if (!state.editable || e.button !== 0 || e.detail > 1 || e.shiftKey) return;
    const mouse = sameMousePoint(state.mouse, e) ? state.mouse : null;
    const item = mouse ? mouse.item : linkAtPoint(e);
    const point = mouse?.point || previewPoint(e);
    if (!point && !item?.compact) return;
    const measured = state.kind === 'TEXT' ? state.plain : null;
    const raw = item?.compact && rangeFor(item.line, item.link.labelStart, item.link.labelEnd, measured);
    const at = raw && (!point || !raw.isPointInRange(point.node, point.offset))
      ? { node: raw.startContainer, offset: raw.startOffset } : point;
    editorElement().focus({ preventScroll: true });
    if (measured) {
      const offset = measured.offsets.get(at.node) + at.offset;
      text.setSelectionRange(offset, offset);
    }
    else {
      const sel = window.getSelection();
      sel.removeAllRanges();
      sel.addRange(pointRange(at.node, at.offset));
    }
    state.keepCaretVisible = true;
    schedulePaint();
  }

  function beginLinkEdit() {
    const item = linkAtCaret();
    if (state.kind === 'TEXT') {
      state.linkEdit = item ? [item.line.start + item.link.start, item.line.start + item.link.end]
        : [text.selectionStart, text.selectionEnd];
    } else {
      const sel = window.getSelection();
      state.linkEdit = item ? item.range.cloneRange()
        : sel.rangeCount && doc.contains(sel.getRangeAt(0).commonAncestorContainer) ? sel.getRangeAt(0).cloneRange() : null;
    }
    return item ? item.link.inner : '';
  }

  function finishLinkEdit(value, external) {
    const bookmark = state.linkEdit;
    state.linkEdit = null;
    if (!value || !state.editable) return;
    focusEditor();
    if (bookmark) {
      if (state.kind === 'TEXT') text.setSelectionRange(bookmark[0], bookmark[1]);
      else if (doc.contains(bookmark.commonAncestorContainer)) {
        const sel = window.getSelection();
        sel.removeAllRanges();
        sel.addRange(bookmark);
      }
    }
    if (external && state.kind === 'HTML') createLink(value);
    else insertInternalLink(value);
  }

  doc.addEventListener('keydown', onKey);
  text.addEventListener('keydown', onKey);
  document.addEventListener('selectionchange', () => {
    if (state.suggest && !suggestCurrent(state.suggest)) hideSuggest();
    if (state.links.length || state.emojis?.size) schedulePaint();
    scheduleFormatState();
  });
  for (const el of [doc, text]) {
    el.addEventListener('mousedown', e => {
      if (e.detail < 2 || !sameMousePoint(state.mouse, e)) {
        state.mouse = { x: e.clientX, y: e.clientY, item: linkAtPoint(e), point: previewPoint(e) };
      }
      if (state.reveal) { state.reveal = null; schedulePaint(); }
      hideSuggest();
    });
    el.addEventListener('dblclick', e => {
      if ((state.editable || el === text) && !(e.ctrlKey || e.metaKey)) followClick(e);
    });
  }

  doc.addEventListener('click', e => {
    const ctrl = e.ctrlKey || e.metaKey;
    const a = e.target.closest ? e.target.closest('a') : null;
    if (a && doc.contains(a)) {
      e.preventDefault();
      if (ctrl || !state.editable) {
        const href = a.getAttribute('href') || '';
        if (/^(https?:|mailto:)/i.test(href.trim())) send({ t: 'ext', url: href.trim() });
      }
      return;
    }
    const li = e.target.closest ? e.target.closest('ul.checklist > li') : null;
    if (li && doc.contains(li) && state.editable) {
      const rect = li.getBoundingClientRect();
      const fontPx = parseFloat(window.getComputedStyle(li).fontSize) || 15;
      const x = e.clientX - rect.left;
      if ((doc.dir === 'rtl' ? rect.right - e.clientX : x) < fontPx * 1.6) {
        li.setAttribute('data-checked', li.getAttribute('data-checked') === 'true' ? 'false' : 'true');
        changed();
        return;
      }
    }
    if (ctrl || !state.editable) followClick(e);
    else editProjectedClick(e);
  }, true);

  text.addEventListener('click', e => {
    if (e.ctrlKey || e.metaKey) followClick(e);
    else editProjectedClick(e);
  });

  function hasPasteLineBreaks(body) {
    let textBlock;
    function walk(node, block, keepBreaks) {
      if (node.nodeType === Node.TEXT_NODE) {
        if (keepBreaks && node.nodeValue.includes('\n')) return true;
        if (!node.nodeValue.trim()) return false;
        if (textBlock !== undefined && textBlock !== block) return true;
        textBlock = block;
        return false;
      }
      if (node.nodeType !== Node.ELEMENT_NODE || node.hidden || node.style?.display === 'none') return false;
      if (node.tagName === 'BR' || node.tagName === 'HR') return true;
      if (LOGICAL_BLOCK.has(node.tagName) || /^(block|flex|grid|list-item|table|flow-root)$/.test(node.style?.display)) {
        block = node;
      }
      if (node.style?.whiteSpace) keepBreaks = /^(pre|pre-wrap|pre-line|break-spaces)$/.test(node.style.whiteSpace);
      else if (node.tagName === 'PRE') keepBreaks = true;
      for (const child of node.childNodes) if (walk(child, block, keepBreaks)) return true;
      return false;
    }
    return walk(body, body, false);
  }

  function markdownPaste(plain) {
    let converted = false;
    const inline = str => {
      const links = /(?<!!)\[([^\][\n]+)\]\(((?:https?:\/\/|mailto:)[^\s<>()]+(?:\([^\s<>()]*\)[^\s<>()]*)*)\)/gi;
      let end = 0, out = '';
      for (const match of str.matchAll(links)) {
        out += esc(str.slice(end, match.index)) + '<a href="' + escAttr(match[2]) + '">' + esc(match[1]) + '</a>';
        end = match.index + match[0].length;
        converted = true;
      }
      return out + esc(str.slice(end));
    };
    const fences = /^ {0,3}(`{3,}|~{3,})[^\n]*\n([\s\S]*?)^ {0,3}\1[ \t]*(?=\n|$)/gm;
    let end = 0, out = '';
    for (const match of plain.matchAll(fences)) {
      out += inline(plain.slice(end, match.index)).replace(/\n/g, '<br>');
      // The fence's last newline separates the content from the closing delimiter.
      out += '<pre class="skrib-pasted-code"><code>' + esc(match[2].replace(/\n$/, '')) + '</code></pre>';
      end = match.index + match[0].length;
      if (plain[end] === '\n') end++;
      converted = true;
    }
    out += inline(plain.slice(end)).replace(/\n/g, '<br>');
    return converted ? out : null;
  }

  // Pasted HTML goes through the same sanitiser and resource neutraliser.
  doc.addEventListener('paste', e => {
    const cd = e.clipboardData;
    if (!cd || !state.editable) return;
    const h = cd.getData('text/html');
    const plain = cd.getData('text/plain').replace(/\r\n?/g, '\n');
    let rich;
    if (h) {
      rich = new DOMParser().parseFromString(h, 'text/html').body;
      sanitize(rich);
      for (const el of rich.querySelectorAll('meta, style, title, link')) el.remove();
      neutralize(rich, {});
    }
    const flat = rich && !hasPasteLineBreaks(rich);
    const markdown = (!rich || !rich.querySelector(':not(div, p, span, br)')) ? markdownPaste(plain) : null;
    if (!rich && markdown === null) return;
    e.preventDefault();
    const seq = state.seq;
    const inserted = markdown !== null ? html(markdown)
      : flat && plain.trim().includes('\n') ? document.execCommand('insertText', false, plain)
      : html(rich.innerHTML);
    if (inserted && state.seq === seq) changed();
  });

  // never navigate: forms, drops of files, and stray links
  document.addEventListener('submit', e => e.preventDefault(), true);
  for (const ev of ['dragover', 'drop']) {
    document.addEventListener(ev, e => {
      if (e.dataTransfer && Array.from(e.dataTransfer.types || []).indexOf('Files') >= 0) e.preventDefault();
    }, true);
  }
  document.addEventListener('click', e => {
    const a = e.target.closest ? e.target.closest('a') : null;
    if (a) e.preventDefault();
  });

  // ------------------------------------------------------------------ find / replace
  function fold(s) {
    let out = '';
    for (let i = 0; i < s.length; i++) {
      const c = s[i];
      const l = c.toLowerCase();
      out += l.length === 1 ? l : c;
    }
    return out;
  }

  function textModel() {
    if (state.kind === 'TEXT') return { str: text.value, nodes: null, starts: null };
    const walker = document.createTreeWalker(doc, NodeFilter.SHOW_TEXT, null);
    const nodes = [], starts = [];
    let str = '';
    for (let n = walker.nextNode(); n; n = walker.nextNode()) {
      nodes.push(n);
      starts.push(str.length);
      str += n.nodeValue;
    }
    return { str, nodes, starts };
  }

  function matches(model, q) {
    const out = [];
    if (!q) return out;
    const hay = fold(model.str), needle = fold(q);
    let i = hay.indexOf(needle);
    while (i >= 0) {
      out.push(i);
      i = hay.indexOf(needle, i + needle.length);
    }
    return out;
  }

  function locate(model, offset) {
    let lo = 0, hi = model.nodes.length - 1;
    while (lo < hi) {
      const mid = (lo + hi + 1) >> 1;
      if (model.starts[mid] <= offset) lo = mid; else hi = mid - 1;
    }
    return { node: model.nodes[lo], offset: offset - model.starts[lo] };
  }

  function selectMatch(model, start, len) {
    if (state.kind === 'TEXT') {
      text.focus();
      text.setSelectionRange(start, start + len);
      const line = text.value.slice(0, start).split('\n').length;
      const lh = parseFloat(window.getComputedStyle(text).lineHeight) || 20;
      const y = text.offsetTop + line * lh;
      if (y < window.scrollY + 20 || y > window.scrollY + window.innerHeight - 20) window.scrollTo(0, y - window.innerHeight / 3);
      return;
    }
    const a = locate(model, start), b = locate(model, start + len);
    const r = document.createRange();
    r.setStart(a.node, a.offset);
    r.setEnd(b.node, b.offset);
    const sel = window.getSelection();
    sel.removeAllRanges();
    sel.addRange(r);
    const rect = r.getBoundingClientRect();
    if (rect.top < 0 || rect.bottom > window.innerHeight) window.scrollBy(0, rect.top - window.innerHeight / 3);
  }

  /** dir: 0 = (re)start at first match, 1 = next, -1 = previous. */
  function find(q, dir) {
    const model = textModel();
    const ms = matches(model, q);
    if (q !== state.find.q) { state.find.q = q; state.find.index = 0; dir = 0; }
    if (!ms.length) { state.find.index = 0; return JSON.stringify({ count: 0, index: 0 }); }
    let idx = state.find.index;
    if (dir === 0 || idx === 0) idx = 1;
    else if (dir > 0) idx = idx % ms.length + 1;
    else idx = (idx + ms.length - 2) % ms.length + 1;
    if (idx > ms.length) idx = ms.length;
    state.find.index = idx;
    selectMatch(model, ms[idx - 1], q.length);
    return JSON.stringify({ count: ms.length, index: idx });
  }

  function insertTextAtSelection(repl) {
    if (state.kind === 'TEXT') {
      document.execCommand('insertText', false, repl);
      grow();
    } else {
      doc.focus();
      document.execCommand('insertText', false, repl);
    }
  }

  function replace(q, repl) {
    if (!state.editable || !q) return JSON.stringify({ count: 0, index: 0 });
    let model = textModel();
    let ms = matches(model, q);
    if (!ms.length) return JSON.stringify({ count: 0, index: 0 });
    const idx = Math.min(Math.max(state.find.index, 1), ms.length);
    selectMatch(model, ms[idx - 1], q.length);
    insertTextAtSelection(repl);
    changed();
    model = textModel();
    ms = matches(model, q);
    if (!ms.length) { state.find.index = 0; return JSON.stringify({ count: 0, index: 0 }); }
    state.find.index = Math.min(idx, ms.length);
    selectMatch(model, ms[state.find.index - 1], q.length);
    return JSON.stringify({ count: ms.length, index: state.find.index });
  }

  function replaceAll(q, repl) {
    if (!state.editable || !q) return JSON.stringify({ count: 0, index: 0, replaced: 0 });
    const model = textModel();
    const ms = matches(model, q);
    for (let i = ms.length - 1; i >= 0; i--) {
      selectMatch(state.kind === 'TEXT' ? model : textModel(), ms[i], q.length);
      insertTextAtSelection(repl);
    }
    if (ms.length) changed();
    state.find.index = 0;
    const left = matches(textModel(), q).length;
    return JSON.stringify({ count: left, index: 0, replaced: ms.length });
  }

  // ------------------------------------------------------------------ misc API
  function focusEditor() {
    const el = state.kind === 'TEXT' ? text : doc;
    el.focus();
    if (state.kind === 'HTML') {
      const sel = window.getSelection();
      if (!sel.rangeCount || !doc.contains(sel.anchorNode)) {
        const r = document.createRange();
        r.selectNodeContents(doc);
        r.collapse(false);
        sel.removeAllRanges();
        sel.addRange(r);
      }
    }
  }

  function scrollMetrics() {
    const max = Math.max(1, document.documentElement.scrollHeight - window.innerHeight);
    return { y: window.scrollY, max: max };
  }

  try { document.execCommand('defaultParagraphSeparator', false, 'p'); } catch (e) { /* older engines */ }

  window.Skrib = {
    loadHtml, loadText, serialize, cmd, createLink, insertInternalLink, appendInternalLink, insertImage, suggestions, reveal, beginLinkEdit, finishLinkEdit,
    rememberFormattingSelection, restoreFormattingSelection,
    find, replace, replaceAll, focus: focusEditor, words, setEditable: on => setEditable(!!on),
    setDark: on => document.documentElement.classList.toggle('dark', !!on),
    scrollBy: px => window.scrollBy(0, px),
    scrollFraction: () => { const m = scrollMetrics(); return Math.min(1, m.y / m.max); },
    atEnd: () => window.scrollY + window.innerHeight >= document.documentElement.scrollHeight - 2,
    wantsSuggestions: id => !!state.suggest && state.suggest.req === id && suggestCurrent(state.suggest),
    suggestionKey, hasHighlightedSuggestion,
    dismissSuggestions: () => { const open = !!state.suggest; hideSuggest(); return open; },
    hasSuggest: () => !sug.hidden
  };
})();

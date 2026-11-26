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
  const decorations = document.getElementById('skrib-decorations');
  const mirror = document.getElementById('skrib-measure');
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
    links: [], paintFrame: 0, reveal: null, revealPending: false, linkEdit: null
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
        const label = bar >= 0 ? inner.slice(bar + 1) : '';
        links.push({ start, end: i, inner, valid,
          labelStart: label.trim() ? start + 3 + bar + label.length - label.trimStart().length : -1,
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
    mirror.textContent = text.value + '\u200b';
    return mirror.firstChild;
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
    r.setStart(measured, line.start + start);
    r.setEnd(measured, line.start + end);
    return r;
  }

  function rectsFor(line, start, end, measured) {
    const range = rangeFor(line, start, end, measured);
    let rects = range ? Array.from(range.getClientRects()) : [];
    if (!rects.length && line.anchor) {
      if (line.point) {
        const r = document.createRange();
        r.setStart(line.point.node, line.point.offset);
        r.collapse(true);
        rects = Array.from(r.getClientRects());
      }
      if (!rects.length) {
        const anchor = line.br || line.afterBr || line.anchor;
        const el = anchor.nodeType === 1 ? anchor : anchor.parentElement;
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
    state.reveal = state.linkEdit = null;
    state.revealPending = false;
    state.composing = false;
    state.links = [];
    decorations.textContent = '';
    hideSuggest();
  }

  function schedulePaint() {
    if (!state.paintFrame) state.paintFrame = requestAnimationFrame(() => { state.paintFrame = 0; paint(); });
  }

  function linkRanges(lines, measured) {
    const out = [];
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
        if (range) out.push({ link, line, range, rects: rectsFor(line, link.start, link.end, measured) });
      }
    }
    return out;
  }

  function paint() {
    if (state.composing) return false;
    if (!state.reveal && !(state.kind === 'TEXT' ? text.value : doc.textContent).includes('[[')) {
      state.links = [];
      decorations.textContent = '';
      return false;
    }
    const measured = state.kind === 'TEXT' ? prepareMirror() : null;
    const lines = logicalLines();
    const fragment = document.createDocumentFragment();
    state.links = linkRanges(lines, measured);
    for (const { link, line, rects } of state.links) {
      if (!link.valid) continue;
      for (const rect of rects) paintRect(fragment, rect, 'skrib-link', 1);
      if (link.labelStart >= 0) {
        for (const rect of rectsFor(line, link.labelStart, link.labelEnd, measured)) {
          paintRect(fragment, rect, 'skrib-link-label', 1);
        }
      }
    }
    let first = null;
    if (state.reveal) {
      for (const [i, a, b] of revealRanges(lines, state.reveal)) {
        for (const rect of rectsFor(lines[i], a, b, measured)) {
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
    return !!first;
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

  window.addEventListener('resize', schedulePaint);
  text.addEventListener('scroll', schedulePaint);
  doc.addEventListener('load', schedulePaint, true);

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
      head: ''
    };
    state.active = sanitize(parsed);
    state.meta.head = parsed.head ? parsed.head.innerHTML : '';
    neutralize(parsed.body, p.images || {});
    doc.innerHTML = '';
    doc.removeAttribute('style');
    const bodyStyle = parsed.body.getAttribute('style');
    if (bodyStyle) doc.setAttribute('style', bodyStyle);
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
    text.readOnly = false;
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
    const m = state.meta || { hadHtml: false, doctype: '' };
    if (!m.hadHtml) return m.doctype + body;
    return m.doctype + '<html' + attrString(m.htmlAttrs) + '><head>' + m.head + '</head><body'
      + attrString(m.bodyAttrs) + '>' + body + '</body></html>';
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
    schedulePaint();
    send({ t: 'input' });
    clearTimeout(state.wordsTimer);
    state.wordsTimer = setTimeout(words, 300);
  }
  function grow() {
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
    el.addEventListener('compositionstart', () => { state.composing = true; hideSuggest(); });
    el.addEventListener('compositionend', () => {
      state.composing = false;
      schedulePaint();
      requestAnimationFrame(() => { if (!state.composing && document.activeElement === el) checkSuggest(); });
    });
    el.addEventListener('blur', hideSuggest);
  }
  window.addEventListener('resize', () => { if (state.kind === 'TEXT') grow(); });

  // ------------------------------------------------------------------ commands
  function selectedText() {
    const sel = window.getSelection();
    return sel && sel.rangeCount ? sel.toString() : '';
  }
  function html(s) {
    document.execCommand('insertHTML', false, s);
  }

  function cmd(name) {
    if (state.kind === 'TEXT') {
      if (name === 'UNDO' || name === 'REDO') {
        const before = text.value;
        text.focus();
        document.execCommand(name === 'UNDO' ? 'undo' : 'redo', false, null);
        if (text.value !== before) { grow(); changed(); }
      }
      return;
    }
    if (!state.editable) return;
    doc.focus();
    const before = doc.innerHTML;
    const sel = selectedText();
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
        let t = '<table><thead><tr><th>Column 1</th><th>Column 2</th><th>Column 3</th></tr></thead><tbody>';
        for (let r = 0; r < 2; r++) t += '<tr><td><br></td><td><br></td><td><br></td></tr>';
        html(t + '</tbody></table><p><br></p>');
        break;
      }
      default: break;
    }
    if (doc.innerHTML !== before) changed();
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
    const r = sel.getRangeAt(0).cloneRange();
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
    const n = prepareMirror();
    const r = document.createRange();
    r.setStart(n, text.selectionStart);
    r.collapse(true);
    return r.getBoundingClientRect();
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
    const m = /\[\[([^\[\]|#\r\n]{0,80})$/.exec(before);
    if (!m || before[m.index - 1] === '\\') return hideSuggest();
    if (state.kind === 'TEXT') {
      const lineStart = before.lastIndexOf('\n') + 1;
      let end = text.value.indexOf('\n', text.selectionStart);
      if (end < 0) end = text.value.length;
      const fence = before.slice(0, lineStart).split('\n').filter(l => l.trimStart().startsWith('```')).length % 2 !== 0;
      const code = plainCode(text.value.slice(lineStart, end), fence);
      if (code.blocked || code.spans.some(([a, b]) => m.index - lineStart < b && before.length - lineStart > a)) return hideSuggest();
    }
    if (suggestCurrent(state.suggest) && state.suggest.start === m.index && state.suggest.q === m[1]) return;
    hideSuggest();
    state.suggest = {
      start: m.index, end: before.length, node,
      q: m[1], items: [], active: -1, req: ++state.suggestReq
    };
    send({ t: 'suggest', q: m[1], id: state.suggest.req });
  }

  function suggestCurrent(s) {
    if (!s || state.composing || !state.editable) return false;
    if (state.kind === 'TEXT') {
      return !s.node && text.selectionStart === s.end && text.selectionEnd === s.end
        && text.value.slice(s.start, s.end) === '[[' + s.q;
    }
    const sel = window.getSelection();
    return !!s.node && sel.isCollapsed && sel.anchorNode === s.node && sel.anchorOffset === s.end
      && s.node.nodeValue.slice(s.start, s.end) === '[[' + s.q;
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
      d.addEventListener('click', () => accept(i, false));
      sug.appendChild(d);
    });
    sug.hidden = false;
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

  function accept(i, open) {
    const s = state.suggest;
    if (!suggestCurrent(s) || !s.items[i]) return hideSuggest();
    const tail = (s.node ? s.node.nodeValue : text.value).slice(s.end);
    const closed = /^[^\[\]\r\n]{0,300}\]\]/.exec(tail);
    const close = closed || /^\]/.exec(tail);
    let suffix = '';
    if (closed) {
      const remainder = closed[0].slice(0, -2);
      const bar = remainder.indexOf('|');
      const main = bar < 0 ? remainder : remainder.slice(0, bar);
      const hash = main.indexOf('#', main.indexOf(':') + 1);
      const suffixAt = hash < 0 ? bar : hash;
      if (suffixAt >= 0) suffix = remainder.slice(suffixAt);
    }
    const value = s.items[i] + suffix;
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
    if (document.execCommand('insertText', false, raw) && open) send({ t: 'link', target: value });
  }

  // ------------------------------------------------------------------ keys & clicks
  function onKey(e) {
    if (state.composing || e.isComposing || e.keyCode === 229) return;
    const s = state.suggest;
    const ctrl = e.ctrlKey || e.metaKey;
    if (s && e.key === 'Escape') {
      e.preventDefault();
      hideSuggest();
      return;
    }
    if (suggestCurrent(s) && !sug.hidden && s.active >= 0 && !ctrl && !e.altKey && !e.shiftKey) {
      if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
        s.active = (s.active + (e.key === 'ArrowDown' ? 1 : s.items.length - 1)) % s.items.length;
        updateActive();
        e.preventDefault();
        return;
      }
      if (e.key === 'Enter' || e.key === 'Tab') {
        e.preventDefault();
        accept(s.active, e.key === 'Enter');
        return;
      }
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
    if (state.paintFrame) paint();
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
    if (state.paintFrame) paint();
    const x = e.clientX + window.scrollX, y = e.clientY + window.scrollY;
    return state.links.find(({ rects }) => rects.some(r => x >= r.x && x < r.x + r.width && y >= r.y && y < r.y + r.height));
  }

  function followClick(e) {
    if (e.button !== 0 || (e.type === 'click' && e.detail > 1)) return;
    const item = linkAtPoint(e);
    if (!item) return;
    e.preventDefault();
    send({ t: 'link', target: item.link.inner });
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
  });
  for (const el of [doc, text]) {
    el.addEventListener('mousedown', () => {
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
  }, true);

  text.addEventListener('click', e => {
    if (e.ctrlKey || e.metaKey) followClick(e);
  });

  // pasted HTML goes through the same sanitiser and resource neutraliser
  doc.addEventListener('paste', e => {
    const cd = e.clipboardData;
    if (!cd || !state.editable) return;
    const h = cd.getData('text/html');
    if (!h) return;
    e.preventDefault();
    const d = new DOMParser().parseFromString(h, 'text/html');
    sanitize(d);
    for (const el of Array.from(d.body.querySelectorAll('meta, style, title, link'))) el.remove();
    neutralize(d.body, {});
    html(d.body.innerHTML);
    changed();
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
    loadHtml, loadText, serialize, cmd, createLink, insertInternalLink, insertImage, suggestions, reveal, beginLinkEdit, finishLinkEdit,
    find, replace, replaceAll, focus: focusEditor, words, setEditable: on => setEditable(!!on),
    setDark: on => document.documentElement.classList.toggle('dark', !!on),
    scrollBy: px => window.scrollBy(0, px),
    scrollFraction: () => { const m = scrollMetrics(); return Math.min(1, m.y / m.max); },
    atEnd: () => window.scrollY + window.innerHeight >= document.documentElement.scrollHeight - 2,
    wantsSuggestions: id => !!state.suggest && state.suggest.req === id && suggestCurrent(state.suggest),
    dismissSuggestions: () => { const open = !!state.suggest; hideSuggest(); return open; },
    hasSuggest: () => !sug.hidden
  };
})();

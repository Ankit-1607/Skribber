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
  const BLANK_IMG = 'data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7';
  const DANGEROUS_TAGS = new Set(['SCRIPT', 'IFRAME', 'OBJECT', 'EMBED', 'FRAME', 'FRAMESET', 'APPLET', 'BASE', 'PORTAL', 'NOSCRIPT']);
  const URL_ATTRS = new Set(['href', 'src', 'action', 'formaction', 'xlink:href', 'data', 'poster', 'background', 'lowsrc', 'dynsrc']);
  const RESOURCE_ATTRS = {
    IMG: ['src', 'srcset'], VIDEO: ['src', 'poster'], AUDIO: ['src'], SOURCE: ['src', 'srcset'], TRACK: ['src'],
    INPUT: ['src'], LINK: ['href'], IMAGE: ['href', 'xlink:href'], BODY: ['background'], TABLE: ['background'],
    TD: ['background'], TH: ['background'], TR: ['background']
  };
  const LINK_RE = /\[\[([^\[\]\n]+?)\]\]/g;

  const state = {
    kind: 'HTML', editable: true, active: false, composing: false, meta: null, seq: 0,
    suggest: null, suggestReq: 0, find: { q: '', index: 0 }, wordsTimer: 0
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
  /** Wrap [[...]] in decoration spans. Only at load time (before any undo history exists). */
  function decorate(root) {
    const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, null);
    const nodes = [];
    for (let n = walker.nextNode(); n; n = walker.nextNode()) {
      if (n.nodeValue.indexOf('[[') >= 0 && !inside(n, 'pre, code, a, span[data-skrib-deco]')) nodes.push(n);
    }
    for (const n of nodes) {
      const s = n.nodeValue;
      LINK_RE.lastIndex = 0;
      let m, last = 0;
      const frag = document.createDocumentFragment();
      while ((m = LINK_RE.exec(s)) !== null) {
        if (m.index > last) frag.appendChild(document.createTextNode(s.slice(last, m.index)));
        const span = document.createElement('span');
        span.className = 'skrib-link';
        span.setAttribute('data-skrib-deco', '1');
        span.title = 'Ctrl+click to open';
        span.textContent = m[0];
        frag.appendChild(span);
        last = m.index + m[0].length;
      }
      if (last === 0) continue;
      if (last < s.length) frag.appendChild(document.createTextNode(s.slice(last)));
      n.parentNode.replaceChild(frag, n);
    }
  }

  /** The raw target of the [[...]] around offset in string s, or null. */
  function linkInString(s, offset) {
    const open = s.lastIndexOf('[[', offset);
    if (open < 0) return null;
    const close = s.indexOf(']]', open + 2);
    if (close < 0 || offset > close + 2) return null;
    const inner = s.slice(open + 2, close);
    if (!inner || /[\[\]\n]/.test(inner)) return null;
    return inner;
  }

  // ------------------------------------------------------------------ load / serialize
  function loadHtml(p) {
    hideSuggest();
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
    decorate(doc);
    text.hidden = true;
    doc.hidden = false;
    setEditable(!state.active || !!p.allowActive);
    window.scrollTo(0, 0);
    words();
    return JSON.stringify({ active: state.active });
  }

  function loadText(p) {
    hideSuggest();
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
    el.addEventListener('compositionend', () => { state.composing = false; });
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
      grow();
      changed();
      return;
    }
    doc.focus();
    // plain text (not a decorated span): insertHTML would make WebKit copy the decoration's computed
    // style into the saved markup. New links are shown undecorated until the note is reopened.
    document.execCommand('insertText', false, raw);
    changed();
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
    let rect = r.getClientRects()[0];
    if (!rect) {
      const span = document.createElement('span');
      span.textContent = '\u200b';
      r.insertNode(span);
      rect = span.getBoundingClientRect();
      span.remove();
    }
    return rect;
  }

  function textareaCaretRect() {
    const mirror = document.createElement('div');
    const cs = window.getComputedStyle(text);
    for (const p of ['fontFamily', 'fontSize', 'lineHeight', 'paddingLeft', 'paddingTop', 'paddingRight', 'width', 'whiteSpace', 'tabSize', 'boxSizing', 'overflowWrap']) {
      mirror.style[p] = cs[p];
    }
    mirror.style.position = 'absolute';
    mirror.style.visibility = 'hidden';
    mirror.style.top = text.offsetTop + 'px';
    mirror.style.left = text.offsetLeft + 'px';
    mirror.textContent = text.value.slice(0, text.selectionStart);
    const mark = document.createElement('span');
    mark.textContent = '\u200b';
    mirror.appendChild(mark);
    document.body.appendChild(mirror);
    const rect = mark.getBoundingClientRect();
    mirror.remove();
    return rect;
  }

  function checkSuggest() {
    let before, rect;
    if (state.kind === 'TEXT') {
      if (text.selectionStart !== text.selectionEnd) return hideSuggest();
      before = text.value.slice(0, text.selectionStart);
    } else {
      const sel = window.getSelection();
      if (!sel.rangeCount || !sel.isCollapsed || !sel.anchorNode || sel.anchorNode.nodeType !== 3) return hideSuggest();
      before = sel.anchorNode.nodeValue.slice(0, sel.anchorOffset);
    }
    const m = /\[\[([^\[\]|\n]{0,80})$/.exec(before);
    if (!m) return hideSuggest();
    rect = state.kind === 'TEXT' ? textareaCaretRect() : caretRect();
    state.suggest = {
      start: before.length - m[0].length,
      node: state.kind === 'TEXT' ? null : window.getSelection().anchorNode,
      q: m[1], items: [], active: 0, req: ++state.suggestReq, rect: rect
    };
    send({ t: 'suggest', q: m[1], id: state.suggest.req });
  }

  function suggestions(id, items) {
    const s = state.suggest;
    if (!s || s.req !== id) return;
    s.items = items || [];
    s.active = 0;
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
      if (i === s.active) d.className = 'active';
      d.addEventListener('mousedown', e => { e.preventDefault(); accept(i); });
      sug.appendChild(d);
    });
    const r = s.rect || { left: 30, bottom: 30 };
    sug.style.left = Math.max(4, r.left + window.scrollX) + 'px';
    sug.style.top = (r.bottom + window.scrollY + 2) + 'px';
    sug.hidden = false;
  }

  function hideSuggest() {
    state.suggest = null;
    sug.hidden = true;
  }

  function accept(i) {
    const s = state.suggest;
    if (!s || !s.items[i]) return hideSuggest();
    const raw = '[[' + s.items[i] + ']]';
    if (state.kind === 'TEXT') {
      const end = text.selectionStart;
      text.setSelectionRange(s.start, end);
      document.execCommand('insertText', false, raw);
      grow();
    } else {
      const sel = window.getSelection();
      const r = document.createRange();
      r.setStart(s.node, Math.min(s.start, s.node.nodeValue.length));
      r.setEnd(sel.anchorNode, sel.anchorOffset);
      sel.removeAllRanges();
      sel.addRange(r);
      document.execCommand('insertText', false, raw);
    }
    hideSuggest();
    changed();
  }

  // ------------------------------------------------------------------ keys & clicks
  function onKey(e) {
    const s = state.suggest;
    if (s && !sug.hidden) {
      if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
        if (s.items.length) {
          s.active = (s.active + (e.key === 'ArrowDown' ? 1 : s.items.length - 1)) % s.items.length;
          renderSuggest();
        }
        e.preventDefault();
        return;
      }
      if ((e.key === 'Enter' || e.key === 'Tab') && s.items.length) {
        e.preventDefault();
        accept(s.active);
        return;
      }
      if (e.key === 'Escape') {
        e.preventDefault();
        hideSuggest();
        return;
      }
    }
    const ctrl = e.ctrlKey || e.metaKey;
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
    if (state.kind === 'TEXT') {
      const raw = linkInString(text.value, text.selectionStart);
      if (raw) send({ t: 'link', target: raw });
      return;
    }
    const sel = window.getSelection();
    if (!sel.rangeCount || !sel.anchorNode || sel.anchorNode.nodeType !== 3) return;
    const raw = linkInString(sel.anchorNode.nodeValue, sel.anchorOffset);
    if (raw) send({ t: 'link', target: raw });
  }

  doc.addEventListener('keydown', onKey);
  text.addEventListener('keydown', onKey);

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
    if (ctrl || !state.editable) {
      const pos = document.caretRangeFromPoint ? document.caretRangeFromPoint(e.clientX, e.clientY) : null;
      if (pos && pos.startContainer.nodeType === 3) {
        const raw = linkInString(pos.startContainer.nodeValue, pos.startOffset);
        if (raw) {
          e.preventDefault();
          send({ t: 'link', target: raw });
        }
      }
    }
  }, true);

  text.addEventListener('click', e => {
    if (e.ctrlKey || e.metaKey) {
      const raw = linkInString(text.value, text.selectionStart);
      if (raw) send({ t: 'link', target: raw });
    }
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
    loadHtml, loadText, serialize, cmd, createLink, insertInternalLink, insertImage, suggestions,
    find, replace, replaceAll, focus: focusEditor, words, setEditable: on => setEditable(!!on),
    setDark: on => document.documentElement.classList.toggle('dark', !!on),
    scrollBy: px => window.scrollBy(0, px),
    scrollFraction: () => { const m = scrollMetrics(); return Math.min(1, m.y / m.max); },
    atEnd: () => window.scrollY + window.innerHeight >= document.documentElement.scrollHeight - 2,
    hasSuggest: () => !sug.hidden
  };
})();

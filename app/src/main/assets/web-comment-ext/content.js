/* global browser */
(() => {
  'use strict';

  if (window.__hermesWebCommentLoaded) {
    return;
  }
  window.__hermesWebCommentLoaded = true;

  const NATIVE_APP = 'hermesWebComment';
  const BLUE = '#2F80ED';
  const BLUE_FILL = 'rgba(47, 128, 237, 0.14)';
  const MARKER_SIZE = 22;
  const HTML_BUDGET = 600;
  const MAX_TEXT = 80;
  const MAX_CSS_VALUE = 80;

  const CSS_KEYS = [
    'color',
    'background-color',
    'font-size',
    'font-family',
    'font-weight',
    'line-height',
    'letter-spacing',
    'text-align',
    'display',
    'position',
    'width',
    'height',
    'max-width',
    'padding',
    'margin',
    'border',
    'border-radius',
    'box-shadow',
    'opacity',
    'overflow',
    'z-index',
    'transform',
    'flex-direction',
    'gap',
    'grid-template-columns',
    'justify-content',
    'align-items',
  ];

  // Official Hermes secret-field redaction kit (mirrors desktop preview-secret.ts)
  const SECRET_NAME_RE = /key|token|secret|password|passwd|pwd|auth|session|credential|one-time-code|otp|csrf|xsrf|cookie/i;
  const INLINE_SECRET_RE = /(?:bearer\s+[A-Za-z0-9._~+/=-]{8,}|(?:sk|pk|rk|ghp|gho|ghu|ghs|xoxb|xoxp|AIza)[A-Za-z0-9_-]{10,}|-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z ]*PRIVATE KEY-----)/gi;

  const seenPasswordBoxes = new WeakSet();

  function looksSecret(value) {
    return Boolean(value) && SECRET_NAME_RE.test(String(value).toLowerCase());
  }

  function wasPasswordBox(node) {
    if (!node || node.nodeType !== 1) return false;
    const tag = node.tagName.toLowerCase();
    const type = (node.getAttribute('type') || '').toLowerCase();
    if (tag === 'input' && type === 'password') {
      seenPasswordBoxes.add(node);
      return true;
    }
    return seenPasswordBoxes.has(node);
  }

  function isSecretControl(node) {
    if (!node || node.nodeType !== 1) return false;
    const tag = node.tagName.toLowerCase();
    const type = (node.getAttribute('type') || '').toLowerCase();
    if (
      wasPasswordBox(node) ||
      (tag === 'input' && type === 'hidden') ||
      node.hasAttribute('data-secret') ||
      looksSecret(node.getAttribute('autocomplete') || '')
    ) {
      return true;
    }
    if (tag === 'input' || tag === 'textarea' || tag === 'select') {
      return looksSecret(node.getAttribute('name') || '') || looksSecret(node.id || '');
    }
    return false;
  }

  function flatText(text) {
    return String(text || '').replace(/\s+/g, ' ').trim().toLowerCase();
  }

  function controlHeld(node) {
    const val = node && typeof node.value === 'string' ? node.value : (node && node.textContent) || '';
    return flatText(val);
  }

  function echoesSecret(node, text) {
    if (!isSecretControl(node)) return false;
    const held = controlHeld(node);
    return Boolean(held) && flatText(text).indexOf(held) !== -1;
  }

  function repeatsHeld(held, text) {
    if (!held || !held.length) return false;
    const said = flatText(text);
    return held.some((item) => item && said.indexOf(item) !== -1);
  }

  function buildSecretTies(doc) {
    const reach = 256;
    const spaces = /[ \t\n\f\r]+/;
    const marked = new Map();
    const guarded = new Set();

    function note(target, field) {
      if (!target || target === field) return;
      const list = marked.get(target);
      if (!list) {
        marked.set(target, [field]);
      } else if (list.indexOf(field) === -1) {
        list.push(field);
      }
    }

    function inspectCandidate(node) {
      if (!node || Object.prototype.toString.call(node) === '[object HTMLFormElement]') return;
      const tag = node.tagName.toLowerCase();
      const type = (node.getAttribute('type') || '').toLowerCase();
      const password =
        wasPasswordBox(node) ||
        node.hasAttribute('data-secret') ||
        looksSecret(node.getAttribute('autocomplete') || '');
      if (!password || (tag === 'input' && type === 'hidden') || guarded.has(node) || !controlHeld(node)) {
        return;
      }
      guarded.add(node);
      if (node.labels) {
        for (const label of node.labels) note(label, node);
      }
      note(node.closest('label'), node);
      for (const attr of ['aria-labelledby', 'aria-describedby']) {
        const ids = (node.getAttribute(attr) || '').split(spaces);
        for (const id of ids) {
          if (id) note(doc.getElementById(id), node);
        }
      }
      let fs = node.closest('fieldset');
      while (fs) {
        note(fs.querySelector(':scope > legend'), node);
        fs = fs.parentElement ? fs.parentElement.closest('fieldset') : null;
      }
    }

    for (const sel of ['input', '[data-secret]', '[autocomplete]']) {
      doc.querySelectorAll(sel).forEach(inspectCandidate);
    }
    if (guarded.size > 0) {
      doc.querySelectorAll('output[for]').forEach((out) => {
        const ids = (out.getAttribute('for') || '').split(spaces);
        for (const id of ids) {
          const field = id ? doc.getElementById(id) : null;
          if (field && guarded.has(field)) note(out, field);
        }
      });
    }

    return function tiedFor(node) {
      if (!marked.size || !node) return [];
      const fields = [];
      let cur = node;
      for (let step = 0; cur && step < reach; step++, cur = cur.parentElement) {
        const list = marked.get(cur);
        if (list) {
          for (const field of list) {
            if (fields.indexOf(field) === -1) fields.push(field);
          }
        }
      }
      return fields.map(controlHeld).filter(Boolean);
    };
  }

  function clearControlValue(node) {
    const tag = node.tagName.toLowerCase();
    if (tag === 'input' || tag === 'select') {
      node.value = '[redacted]';
      node.setAttribute('value', '[redacted]');
    }
    if (tag === 'textarea') {
      node.value = '[redacted]';
      node.textContent = '[redacted]';
    }
    if (tag !== 'input' && tag !== 'textarea') {
      node.textContent = tag === 'select' ? '' : '[redacted]';
    }
  }

  function redactClone(el) {
    let clone;
    try {
      clone = el.cloneNode(true);
    } catch (_e) {
      return null;
    }
    const originals = [el];
    const clones = [clone];
    const liveNested = el.querySelectorAll('*');
    const cloneNested = clone.querySelectorAll('*');
    for (let i = 0; i < cloneNested.length; i++) {
      originals.push(liveNested[i]);
      clones.push(cloneNested[i]);
    }
    const tied = buildSecretTies(document);

    for (let i = 0; i < clones.length; i++) {
      const node = clones[i];
      const live = originals[i];
      const held = tied(live);
      const attrs = node.getAttributeNames ? node.getAttributeNames() : [];
      for (const name of attrs) {
        const val = node.getAttribute(name) || '';
        if (looksSecret(name) || echoesSecret(live, val) || repeatsHeld(held, val) || INLINE_SECRET_RE.test(val)) {
          INLINE_SECRET_RE.lastIndex = 0;
          node.setAttribute(name, '[redacted]');
        }
      }
      if (isSecretControl(live)) {
        clearControlValue(node);
      }
    }

    for (let i = clones.length - 1; i >= 0; i--) {
      const held = tied(originals[i]);
      if (held.length && repeatsHeld(held, clones[i].textContent || '')) {
        const walker = document.createTreeWalker(clones[i], NodeFilter.SHOW_TEXT);
        let txt = walker.nextNode();
        while (txt) {
          txt.nodeValue = '';
          txt = walker.nextNode();
        }
        clones[i].insertBefore(document.createTextNode('[redacted]'), clones[i].firstChild);
      }
    }
    return clone;
  }

  function cssEscape(value) {
    if (window.CSS && typeof window.CSS.escape === 'function') {
      return window.CSS.escape(value);
    }
    return String(value).replace(/([^\w-])/g, '\\$1');
  }

  function cssSelector(el) {
    const parts = [];
    let node = el;
    while (node && node.nodeType === 1 && parts.length < 5) {
      const tag = node.tagName.toLowerCase();
      if (node.id) {
        parts.unshift('#' + cssEscape(node.id));
        break;
      }
      const cls = (node.getAttribute('class') || '')
        .trim()
        .split(/\s+/)
        .filter(Boolean)
        .slice(0, 2)
        .map((n) => '.' + cssEscape(n))
        .join('');
      let sel = tag + cls;
      const parent = node.parentElement;
      if (parent) {
        const same = Array.from(parent.children).filter((c) => c.tagName === node.tagName);
        if (same.length > 1) {
          sel += ':nth-of-type(' + (same.indexOf(node) + 1) + ')';
        }
      }
      parts.unshift(sel);
      node = parent;
      if (node && (node === document.documentElement || tag === 'body')) break;
    }
    return parts.join('>');
  }

  function fullDomPath(el) {
    const parts = [];
    let node = el;
    while (node && node.nodeType === 1 && parts.length < 12) {
      const tag = node.tagName.toLowerCase();
      if (tag === 'html') break;
      let seg = tag;
      if (node.id) {
        seg += '#' + cssEscape(node.id);
      } else {
        const firstClass = (node.getAttribute('class') || '').trim().split(/\s+/).filter(Boolean)[0];
        if (firstClass) seg += '.' + cssEscape(firstClass);
      }
      const parent = node.parentElement;
      if (parent && !node.id) {
        const same = Array.from(parent.children).filter((c) => c.tagName === node.tagName);
        if (same.length > 1) {
          seg += ':nth-of-type(' + (same.indexOf(node) + 1) + ')';
        }
      }
      parts.unshift(seg);
      node = parent;
    }
    return parts.join(' > ');
  }

  function readComputedCss(el) {
    const computed = window.getComputedStyle ? window.getComputedStyle(el) : null;
    const out = {};
    if (!computed) return out;
    for (const key of CSS_KEYS) {
      const raw = computed.getPropertyValue(key).trim();
      if (!raw || raw === 'normal' || raw === 'none' || raw === 'auto' || raw === '0px') continue;
      out[key] = raw.length > MAX_CSS_VALUE ? raw.slice(0, MAX_CSS_VALUE - 1) + '\u2026' : raw;
    }
    return out;
  }

  function sanitizeInlineSecrets(text) {
    return String(text || '').replace(INLINE_SECRET_RE, '[redacted]');
  }

  function identityOf(el) {
    const clone = redactClone(el);
    let rawHtml = clone ? clone.outerHTML || '' : '';
    rawHtml = sanitizeInlineSecrets(rawHtml.replace(/\s+/g, ' ').trim());
    if (rawHtml.length > HTML_BUDGET) {
      rawHtml = rawHtml.slice(0, HTML_BUDGET - 1) + '\u2026';
    }
    let rawText = ((clone || el).textContent || '').replace(/\s+/g, ' ').trim();
    rawText = sanitizeInlineSecrets(rawText);
    if (rawText.length > MAX_TEXT) {
      rawText = rawText.slice(0, MAX_TEXT - 1) + '\u2026';
    }
    return {
      tag: el.tagName.toLowerCase(),
      selector: cssSelector(el),
      domPath: fullDomPath(el),
      html: rawHtml,
      text: rawText,
      css: readComputedCss(el),
      id: el.id || '',
      role: el.getAttribute('role') || '',
      wasPassword: wasPasswordBox(el),
    };
  }

  function viewportInfo() {
    const scrolling = document.scrollingElement || document.documentElement;
    return {
      width: window.innerWidth || document.documentElement.clientWidth || 0,
      height: window.innerHeight || document.documentElement.clientHeight || 0,
      scrollX: window.scrollX != null ? window.scrollX : (scrolling ? scrolling.scrollLeft : 0),
      scrollY: window.scrollY != null ? window.scrollY : (scrolling ? scrolling.scrollTop : 0),
      devicePixelRatio: window.devicePixelRatio || 1,
    };
  }

  function rectOf(el) {
    const r = el.getBoundingClientRect();
    return { x: r.left, y: r.top, width: r.width, height: r.height };
  }

  function toPageRect(r) {
    const vp = viewportInfo();
    return { x: r.x + vp.scrollX, y: r.y + vp.scrollY, width: r.width, height: r.height };
  }

  function toViewRect(pageRect) {
    const vp = viewportInfo();
    return { x: pageRect.x - vp.scrollX, y: pageRect.y - vp.scrollY, width: pageRect.width, height: pageRect.height };
  }

  // In-page Shadow DOM chrome for clean capture rendering (matches desktop blue badges)
  let port = null;
  let active = false;
  let tool = 'ELEMENT_TAP';
  let host = null;
  let shadow = null;
  let pinsLayer = null;
  let draftBox = null;
  let selectedEl = null;
  let livePins = [];
  let liveDraft = null;
  let rafId = 0;

  function setStyles(el, props) {
    for (const k of Object.keys(props)) {
      el.style.setProperty(k, props[k]);
    }
  }

  function placeEl(el, r) {
    setStyles(el, {
      left: r.x + 'px',
      top: r.y + 'px',
      width: Math.max(1, r.width) + 'px',
      height: Math.max(1, r.height) + 'px',
    });
  }

  function paintOutline(el) {
    setStyles(el, {
      position: 'fixed',
      'box-sizing': 'border-box',
      border: '2px solid ' + BLUE,
      'border-radius': '4px',
      background: BLUE_FILL,
      'box-shadow': '0 0 0 1px ' + BLUE + ', 0 8px 24px rgba(15, 23, 42, 0.18)',
      'pointer-events': 'none',
    });
  }

  function makeMarker(num) {
    const mark = document.createElement('div');
    mark.setAttribute('data-annotate-marker', String(num));
    mark.textContent = String(num);
    setStyles(mark, {
      position: 'absolute',
      left: (-MARKER_SIZE / 2) + 'px',
      top: (-MARKER_SIZE / 2) + 'px',
      width: MARKER_SIZE + 'px',
      height: MARKER_SIZE + 'px',
      'border-radius': '999px',
      background: BLUE,
      border: '2px solid #fff',
      color: '#fff',
      display: 'flex',
      'align-items': 'center',
      'justify-content': 'center',
      'font-family': 'sans-serif',
      'font-size': '11px',
      'font-weight': '700',
      'line-height': '1',
      'box-shadow': '0 2px 8px rgba(15, 23, 42, 0.28)',
      'pointer-events': 'none',
    });
    return mark;
  }

  function ensureOverlay() {
    if (host && shadow && pinsLayer && draftBox) return;
    document.querySelectorAll('hermes-annotate').forEach((n) => n.remove());
    host = document.createElement('hermes-annotate');
    host.setAttribute('aria-hidden', 'true');
    setStyles(host, {
      position: 'fixed',
      inset: '0',
      width: '100%',
      height: '100%',
      'pointer-events': 'none',
      'z-index': '2147483000',
      display: 'block',
    });
    shadow = host.attachShadow({ mode: 'open' });
    pinsLayer = document.createElement('div');
    setStyles(pinsLayer, { position: 'fixed', inset: '0', 'pointer-events': 'none' });
    draftBox = document.createElement('div');
    paintOutline(draftBox);
    setStyles(draftBox, { display: 'none' });
    shadow.appendChild(pinsLayer);
    shadow.appendChild(draftBox);
    document.documentElement.appendChild(host);
  }

  function teardownOverlay() {
    if (rafId) {
      window.cancelAnimationFrame(rafId);
      rafId = 0;
    }
    if (host) {
      host.remove();
      host = null;
      shadow = null;
      pinsLayer = null;
      draftBox = null;
    }
    livePins = [];
    liveDraft = null;
    selectedEl = null;
  }

  function relocate() {
    if (!host || !host.isConnected) return;
    const pinPositions = [];
    for (const pin of livePins) {
      if (pin.el && pin.el.isConnected) {
        pin.page = toPageRect(rectOf(pin.el));
      }
      const vr = pin.el && pin.el.isConnected ? rectOf(pin.el) : toViewRect(pin.page);
      placeEl(pin.wrap, vr);
      pinPositions.push({ number: pin.number, rect: vr, pageRect: pin.page });
    }
    if (liveDraft && draftBox && draftBox.style.display !== 'none') {
      if (liveDraft.el && liveDraft.el.isConnected) {
        liveDraft.page = toPageRect(rectOf(liveDraft.el));
      }
      const vr = liveDraft.el && liveDraft.el.isConnected ? rectOf(liveDraft.el) : toViewRect(liveDraft.page);
      placeEl(draftBox, vr);
    }
    post({
      type: 'reposition',
      viewport: viewportInfo(),
      pins: pinPositions,
    });
  }

  function hitTestAt(x, y) {
    if (host) host.style.setProperty('pointer-events', 'none');
    const hit = document.elementFromPoint(x, y);
    if (!hit || hit === host || hit === document.documentElement || hit === document.body) {
      return null;
    }
    return hit;
  }

  function inspectPoint(x, y) {
    const hit = hitTestAt(x, y);
    if (!hit) {
      post({ type: 'pick-miss', x, y, viewport: viewportInfo() });
      return;
    }
    selectedEl = hit;
    const r = rectOf(hit);
    const pr = toPageRect(r);
    liveDraft = { el: hit, page: pr };
    post({
      type: 'pick-element',
      rect: r,
      pageRect: pr,
      identity: identityOf(hit),
      viewport: viewportInfo(),
      pageTitle: document.title || '',
      pageUrl: window.location.href || '',
    });
  }

  function inspectRect(rect) {
    const cx = rect.x + rect.width / 2;
    const cy = rect.y + rect.height / 2;
    const hit = hitTestAt(cx, cy);
    const pr = toPageRect(rect);
    let identity = null;
    if (hit) {
      const hr = rectOf(hit);
      const areaRatio = (hr.width * hr.height) / Math.max(1, rect.width * rect.height);
      if (areaRatio >= 0.35 && areaRatio <= 2.8) {
        selectedEl = hit;
        identity = identityOf(hit);
      }
    }
    liveDraft = { el: null, page: pr };
    post({
      type: 'pick-area',
      rect,
      pageRect: pr,
      identity,
      viewport: viewportInfo(),
      pageTitle: document.title || '',
      pageUrl: window.location.href || '',
    });
  }

  function selectParent() {
    if (!selectedEl) return;
    const parent = selectedEl.parentElement;
    if (!parent || parent === document.documentElement || parent === document.body) return;
    selectedEl = parent;
    const r = rectOf(parent);
    const pr = toPageRect(r);
    liveDraft = { el: parent, page: pr };
    post({
      type: 'pick-element',
      fromParent: true,
      rect: r,
      pageRect: pr,
      identity: identityOf(parent),
      viewport: viewportInfo(),
      pageTitle: document.title || '',
      pageUrl: window.location.href || '',
    });
  }

  function showPins(pins) {
    ensureOverlay();
    if (!pinsLayer) return;
    pinsLayer.replaceChildren();
    livePins = [];
    for (const pin of pins || []) {
      let el = null;
      if (pin.selector) {
        try {
          el = document.querySelector(pin.selector);
        } catch (_e) {
          el = null;
        }
      }
      const page = el ? toPageRect(rectOf(el)) : (pin.pageRect || toPageRect(pin.rect));
      const wrap = document.createElement('div');
      wrap.setAttribute('data-annotate-pin', String(pin.number));
      paintOutline(wrap);
      placeEl(wrap, el ? rectOf(el) : toViewRect(page));
      wrap.appendChild(makeMarker(pin.number));
      pinsLayer.appendChild(wrap);
      livePins.push({ el, number: pin.number, page, wrap });
    }
  }

  function showDraft(rect, num) {
    ensureOverlay();
    if (!draftBox) return;
    draftBox.replaceChildren(makeMarker(num));
    setStyles(draftBox, { display: 'block' });
    placeEl(draftBox, rect);
    liveDraft = { el: selectedEl, page: toPageRect(rect) };
  }

  function hideDraft() {
    liveDraft = null;
    if (draftBox) setStyles(draftBox, { display: 'none' });
  }

  function afterTwoFrames(cb) {
    window.requestAnimationFrame(() => window.requestAnimationFrame(cb));
  }

  function beginCapture(requestId) {
    ensureOverlay();
    if (pinsLayer) setStyles(pinsLayer, { display: 'none' });
    afterTwoFrames(() => {
      post({ type: 'capture-ready', requestId, viewport: viewportInfo() });
    });
  }

  function endCapture() {
    if (pinsLayer) setStyles(pinsLayer, { display: 'block' });
  }

  function post(payload) {
    try {
      if (port) {
        port.postMessage(payload);
      } else if (typeof browser !== 'undefined' && browser.runtime && browser.runtime.sendNativeMessage) {
        browser.runtime.sendNativeMessage(NATIVE_APP, payload).catch(() => {});
      }
    } catch (_e) {
      // Ignore disconnected port during navigation/teardown.
    }
  }

  function handleCommand(msg) {
    if (!msg || typeof msg !== 'object') return;
    switch (msg.type) {
      case 'set-mode':
        active = Boolean(msg.enabled);
        if (active) {
          ensureOverlay();
        } else {
          teardownOverlay();
        }
        post({ type: 'mode-ack', enabled: active, viewport: viewportInfo() });
        break;
      case 'set-tool':
        tool = String(msg.tool || 'ELEMENT_TAP');
        break;
      case 'inspect-point':
        inspectPoint(Number(msg.x || 0), Number(msg.y || 0));
        break;
      case 'inspect-rect':
        inspectRect({
          x: Number(msg.x || 0),
          y: Number(msg.y || 0),
          width: Math.max(8, Number(msg.width || 0)),
          height: Math.max(8, Number(msg.height || 0)),
        });
        break;
      case 'select-parent':
        selectParent();
        break;
      case 'sync-pins':
        showPins(msg.pins || []);
        break;
      case 'show-draft':
        showDraft(msg.rect, Number(msg.number || 1));
        break;
      case 'hide-draft':
        hideDraft();
        break;
      case 'begin-capture':
        beginCapture(String(msg.requestId || ''));
        break;
      case 'end-capture':
        endCapture();
        break;
      case 'restore-scroll':
        window.scrollTo(Number(msg.x || 0), Number(msg.y || 0));
        relocate();
        break;
      case 'query-scroll':
        post({
          type: 'scroll-changed',
          viewport: viewportInfo(),
          pageTitle: document.title || '',
          pageUrl: window.location.href || '',
        });
        break;
      default:
        break;
    }
  }

  let scrollTimer = 0;
  function onScrollOrResize() {
    if (active) relocate();
    if (scrollTimer) return;
    scrollTimer = window.setTimeout(() => {
      scrollTimer = 0;
      post({
        type: 'scroll-changed',
        viewport: viewportInfo(),
        pageTitle: document.title || '',
        pageUrl: window.location.href || '',
      });
    }, 120);
  }

  window.addEventListener('scroll', onScrollOrResize, { passive: true, capture: true });
  window.addEventListener('resize', onScrollOrResize, { passive: true });
  if (window.visualViewport) {
    window.visualViewport.addEventListener('scroll', onScrollOrResize, { passive: true });
    window.visualViewport.addEventListener('resize', onScrollOrResize, { passive: true });
  }

  // Track dynamically revealed password inputs even before comment mode starts.
  document.addEventListener(
    'focusin',
    (e) => {
      if (e.target && e.target.nodeType === 1) {
        wasPasswordBox(e.target);
      }
    },
    true,
  );
  document.querySelectorAll('input[type="password"]').forEach(wasPasswordBox);

  function connectNative() {
    if (typeof browser === 'undefined' || !browser.runtime || !browser.runtime.connectNative) {
      return;
    }
    try {
      port = browser.runtime.connectNative(NATIVE_APP);
      port.onMessage.addListener(handleCommand);
      port.onDisconnect.addListener(() => {
        port = null;
      });
      post({
        type: 'ready',
        viewport: viewportInfo(),
        pageTitle: document.title || '',
        pageUrl: window.location.href || '',
      });
    } catch (_e) {
      port = null;
    }
  }

  connectNative();
})();

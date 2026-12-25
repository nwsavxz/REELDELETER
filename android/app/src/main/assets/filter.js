(() => {
  'use strict';
  if (window.__rdInstalled) return;
  window.__rdInstalled = true;

  const cfg = (typeof RD_CONFIG === 'object' && RD_CONFIG) || {};
  // Test hook: the page can't set this, because it lives in the isolated world.
  const nav = window.__rdNav || {
    back: () => history.back(),
    replace: (u) => location.replace(u),
  };
  const log = (...a) => { if (cfg.debug) console.log('[reel-deleter]', ...a); };
  const HIDE = 'data-rd-hidden';

  // ---- path helpers -------------------------------------------------------
  const norm = (p) => (p.length > 1 && p.endsWith('/')) ? p.slice(0, -1) : p;
  const under = (p, base) => p === base || p.startsWith(base + '/');
  const pathOf = (href) => {
    try {
      const u = new URL(href, location.href);
      return u.host === location.host ? norm(u.pathname) : null;
    } catch (e) { return null; }
  };

  // ---- what counts as a Reels / Explore page ------------------------------
  const isReelsTab = (p) => p === '/reels' || /^\/[^/]+\/reels$/.test(p);
  const isExploreTab = (p) => p === '/explore';
  const isSingleReel = (p) => /^\/reels?\/[^/]+$/.test(p);
  const isBlocked = (p) => {
    if (cfg.blockReels &&
        (under(p, '/reels') || p.startsWith('/reel/') || /^\/[^/]+\/reels(\/|$)/.test(p))) return true;
    if (cfg.hideExplore && under(p, '/explore')) return true;
    return false;
  };

  // ---- layer 1: CSS, so tabs are hidden as early as possible ---------------
  const css = [];
  if (cfg.hideReelsTab) {
    css.push('a[href="/reels/"],a[href="/reels"],a[href$="/reels/"]{display:none!important}');
  }
  if (cfg.hideExplore) {
    css.push('a[href="/explore/"],a[href="/explore"]{display:none!important}');
  }
  css.push('[' + HIDE + ']{display:none!important}');
  if (cfg.customCSS) css.push(String(cfg.customCSS));

  let styleEl = null;
  const ensureStyle = () => {
    if (styleEl && styleEl.isConnected) return;
    styleEl = document.createElement('style');
    styleEl.id = 'rd-style';
    styleEl.textContent = css.join('\n');
    (document.head || document.documentElement).appendChild(styleEl);
  };

  // ---- layer 2: hide the whole tab item, not just the link inside it -------
  const hide = (el) => {
    el.setAttribute(HIDE, '');
    el.style.setProperty('display', 'none', 'important'); // survives a page CSP
  };
  const hideTabItem = (a) => {
    let el = a;
    // Climb while the parent holds no other links, so the item's wrapper goes
    // too and no empty gap is left in the bar. Capped at 5 levels.
    for (let i = 0; i < 5; i++) {
      const parent = el.parentElement;
      if (!parent || parent === document.body || parent === document.documentElement) break;
      if (parent.querySelectorAll('a[href]').length > 1) break;
      el = parent;
    }
    hide(el);
    log('hid tab item', a.getAttribute('href'));
  };
  const scan = () => {
    if (!cfg.hideReelsTab && !cfg.hideExplore) return;
    const links = document.querySelectorAll('a[href*="/reels"], a[href*="/explore"]');
    for (const a of links) {
      if (a.hasAttribute(HIDE) || a.closest('[' + HIDE + ']')) continue;
      const p = pathOf(a.getAttribute('href'));
      if (p === null) continue;
      if ((cfg.hideReelsTab && isReelsTab(p)) || (cfg.hideExplore && isExploreTab(p))) hideTabItem(a);
    }
  };

  // ---- layer 3: stop navigation to blocked pages ---------------------------
  let allowed = null;      // a Reel opened on purpose from a DM
  let cooldownUntil = 0;
  let redirects = [];
  // Where we were before this page, so a reel opened from a chat can be recognised.
  let lastPath = (document.referrer && pathOf(document.referrer)) || '';

  document.addEventListener('click', (e) => {
    const a = e.target && e.target.closest ? e.target.closest('a[href]') : null;
    if (!a) return;
    const p = pathOf(a.getAttribute('href'));
    if (p === null || !isBlocked(p)) return;
    if (cfg.allowDMReels && isSingleReel(p) && under(norm(location.pathname), '/direct')) {
      allowed = { path: p, arrived: false, at: Date.now() };
      return;
    }
    e.preventDefault();
    e.stopPropagation();
    e.stopImmediatePropagation();
    log('blocked click', p);
  }, true);

  const guardRoute = () => {
    const p = norm(location.pathname);
    if (cfg.allowDMReels && p !== lastPath && isSingleReel(p) && under(lastPath, '/direct')) {
      allowed = { path: p, arrived: true, at: Date.now() };
    }
    lastPath = p;
    if (allowed) {
      if (p === allowed.path) allowed.arrived = true;
      else if (allowed.arrived || Date.now() - allowed.at > 5000) allowed = null;
    }
    if (!isBlocked(p) || (allowed && p === allowed.path)) return;
    const now = Date.now();
    if (now < cooldownUntil) return;
    cooldownUntil = now + 800;
    redirects = redirects.filter((t) => now - t < 4000);
    redirects.push(now);
    log('blocked route', p);
    if (redirects.length > 2 || history.length <= 1) nav.replace('/');
    else nav.back();
  };

  // ---- layer 4: a reel can be watched, but not swiped to the next one -------
  const isTall = (v) => {
    const r = v.getBoundingClientRect();
    return r.height >= innerHeight * 0.5 && r.bottom > 0 && r.top < innerHeight;
  };
  const scrollerOf = (el) => {
    for (; el && el !== document.body && el !== document.documentElement; el = el.parentElement) {
      if (/(auto|scroll)/.test(getComputedStyle(el).overflowY) &&
          el.scrollHeight > el.clientHeight + 1) return el;
    }
    return null;
  };
  const inSnapPager = (v) => {
    for (let el = v.parentElement; el; el = el.parentElement) {
      if (/^(y|block|both)/.test(getComputedStyle(el).scrollSnapType || '')) return true;
    }
    return false;
  };
  const reelOpen = () => {
    const p = norm(location.pathname);
    if (isSingleReel(p)) return true;
    const tall = Array.from(document.querySelectorAll('video')).filter(isTall);
    // In a chat the viewer can open on top without the address changing.
    return tall.length > 0 && (under(p, '/direct') || tall.some(inSnapPager));
  };
  // Comments and other lists without a video in them still scroll.
  const mustLock = (target) => {
    if (!cfg.lockReelScroll || !reelOpen()) return false;
    const s = scrollerOf(target && target.nodeType === 1 ? target : null);
    return !s || !!s.querySelector('video');
  };
  const stop = (e) => {
    if (e.cancelable) e.preventDefault();
    e.stopImmediatePropagation();
  };
  let touch = null;
  const early = { capture: true, passive: false };
  window.addEventListener('touchstart', (e) => {
    const t = e.touches[0];
    touch = e.touches.length === 1
      ? { x: t.clientX, y: t.clientY, vertical: null, lock: mustLock(e.target) } : null;
  }, early);
  window.addEventListener('touchmove', (e) => {
    if (!touch || !touch.lock || e.touches.length !== 1) return;
    const dx = Math.abs(e.touches[0].clientX - touch.x);
    const dy = Math.abs(e.touches[0].clientY - touch.y);
    if (touch.vertical === null && dx + dy > 3) touch.vertical = dy >= dx;
    if (touch.vertical) stop(e);
  }, early);
  window.addEventListener('pointermove', (e) => {
    if (touch && touch.lock && touch.vertical) e.stopImmediatePropagation();
  }, early);
  window.addEventListener('wheel', (e) => { if (mustLock(e.target)) stop(e); }, early);
  window.addEventListener('keydown', (e) => {
    if (/^(ArrowUp|ArrowDown|PageUp|PageDown)$/.test(e.key) &&
        !(e.target.closest && e.target.closest('input,textarea,[contenteditable]')) &&
        mustLock(e.target)) stop(e);
  }, early);

  // ---- wiring ---------------------------------------------------------------
  let timer = 0;
  const tick = () => { timer = 0; ensureStyle(); scan(); guardRoute(); };
  const schedule = () => { if (!timer) timer = setTimeout(tick, 120); };

  ensureStyle();
  guardRoute(); // a deep link to a blocked page leaves before it paints
  new MutationObserver(schedule).observe(document, { childList: true, subtree: true });
  window.addEventListener('popstate', schedule);
  window.addEventListener('hashchange', schedule);
  setInterval(guardRoute, 500);
  schedule();
})();

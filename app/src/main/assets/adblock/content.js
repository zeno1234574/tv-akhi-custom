/*
 * Ad blocker content script for the WebView engine. Injected at document start into every frame.
 * Gets the cosmetic filters and scriptlets of the frame from the app (window.TVBroAdblock, WebViewAdBlock.kt):
 *   { css: "...", generic: bool, procedural: ["selector", ...], scriptlets: [["name", "arg", ...], ...] }
 * Scriptlets: a uBlock Origin compatible subset (set-constant, abort-on-property-read, abort-current-script,
 * no-setTimeout-if, no-window-open-if, json-prune, ...) plus "tvakhi-shield" for streaming sites (StreamSiteShield.kt).
 */
(function () {
    'use strict';
    const bridge = window.TVBroAdblock;
    if (!bridge || window.__tvakhiAdblock) return;
    try { Object.defineProperty(window, '__tvakhiAdblock', { value: true }); } catch (e) { return; }

    let topUrl = location.href;
    try {
        if (window.top !== window) {
            const ao = location.ancestorOrigins;
            topUrl = ao && ao.length ? ao[ao.length - 1] + '/' : document.referrer || location.href;
        }
    } catch (e) { }

    let data;
    try { data = JSON.parse(bridge.getPageData(location.href, topUrl)); } catch (e) { return; }
    if (!data) return;

    const nativeSetTimeout = window.setTimeout.bind(window);
    const NativeMutationObserver = window.MutationObserver;

    // ------------------------------------------------------------------------------------------------ helpers

    function toRegex(pattern, flags) {
        if (pattern === undefined || pattern === null || pattern === '') return null;
        const m = /^\/(.+)\/([gimsu]*)$/.exec(pattern);
        if (m) { try { return new RegExp(m[1], m[2]); } catch (e) { return /\b\B/; } }
        return new RegExp(pattern.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), flags || '');
    }

    /** "needle", "!needle" (negated) or "" (anything) */
    function matcher(needle) {
        if (!needle) return () => true;
        let neg = false;
        if (needle.startsWith('!')) { neg = true; needle = needle.slice(1); }
        const re = toRegex(needle);
        return s => (re ? re.test(String(s)) : true) !== neg;
    }

    function onReady(fn) {
        if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', fn, { once: true });
        else fn();
    }

    // re-runs fn after DOM changes, at most every 400 ms and in idle time: style changes are not watched
    // (sites change them all the time while scrolling) and a busy page is not checked again and again
    const idle = window.requestIdleCallback ? (f => window.requestIdleCallback(f, { timeout: 500 })) : (f => nativeSetTimeout(f, 0));
    function runAndObserve(fn) {
        let timer;
        let last = 0;
        const run = () => { timer = undefined; last = Date.now(); try { fn(); } catch (e) { } };
        run();
        onReady(run);
        const later = () => { idle(run); };
        const start = () => {
            new NativeMutationObserver(() => {
                if (timer === undefined) timer = nativeSetTimeout(later, Math.max(100, 400 - (Date.now() - last)));
            }).observe(document, { childList: true, subtree: true, attributes: true, attributeFilter: ['class', 'id'] });
        };
        if (document.documentElement) start(); else onReady(start);
    }

    function addStyle(css) {
        if (!css) return;
        const put = () => {
            const style = document.createElement('style');
            style.textContent = css;
            (document.head || document.documentElement).appendChild(style);
            return style;
        };
        if (document.documentElement) {
            let style = put();
            //pages sometimes rebuild <head>: put it back
            onReady(() => { if (!style.isConnected) style = put(); });
        } else onReady(put);
    }

    function resolveChain(root, chain) {
        let owner = root;
        const parts = chain.split('.');
        for (let i = 0; i < parts.length - 1; i++) {
            if (owner === undefined || owner === null) return null;
            owner = owner[parts[i]];
        }
        if (owner === undefined || owner === null) return null;
        return { owner, prop: parts[parts.length - 1] };
    }

    const magic = String.fromCharCode(Date.now() % 26 + 97) + Math.floor(Math.random() * 982451653 + 982451653).toString(36);
    const throwMagic = () => { throw new ReferenceError(magic); };
    window.addEventListener('error', e => { if (typeof e.message === 'string' && e.message.includes(magic)) e.preventDefault(); }, true);

    function constantValue(v) {
        switch (v) {
            case 'undefined': return undefined;
            case 'false': return false;
            case 'true': return true;
            case 'null': return null;
            case "''": case '': case 'emptyStr': return '';
            case 'noopFunc': return function () { };
            case 'trueFunc': return function () { return true; };
            case 'falseFunc': return function () { return false; };
            case 'emptyArr': case '[]': return [];
            case 'emptyObj': case '{}': return {};
            case 'noopCallbackFunc': return function () { return function () { }; };
            case 'throwFunc': return function () { throw new Error(); };
            case 'resolvedPromise': return Promise.resolve();
            case 'yes': return 'yes';
            case 'no': return 'no';
        }
        if (/^-?\d+(\.\d+)?$/.test(v)) return Number(v);
        if (/^'.*'$/.test(v) || /^".*"$/.test(v)) return v.slice(1, -1);
        return undefined;
    }

    function trapChain(chain, onGet, onSet) {
        //defines a getter/setter on the last property of chain, waiting for the owners to exist
        const parts = chain.split('.');
        const trap = (owner, i) => {
            const prop = parts[i];
            if (i === parts.length - 1) {
                try {
                    let value = owner[prop];
                    Object.defineProperty(owner, prop, {
                        configurable: true,
                        get() { return onGet ? onGet(value) : value; },
                        set(v) { if (onSet) value = onSet(v); else value = v; }
                    });
                } catch (e) { }
                return;
            }
            let inner = owner[prop];
            if (inner instanceof Object) { trap(inner, i + 1); return; }
            try {
                Object.defineProperty(owner, prop, {
                    configurable: true,
                    get() { return inner; },
                    set(v) { inner = v; if (v instanceof Object) trap(v, i + 1); }
                });
            } catch (e) { }
        };
        trap(window, 0);
    }

    // --------------------------------------------------------------------------------------------- scriptlets

    const scriptlets = {};
    const alias = (names, fn) => names.forEach(n => { scriptlets[n] = fn; });

    alias(['set-constant', 'set', 'trusted-set-constant', 'trusted-set'], (chain, value) => {
        if (!chain) return;
        const v = constantValue(value);
        trapChain(chain, () => v, () => v);
    });

    alias(['abort-on-property-read', 'aopr'], chain => {
        if (!chain) return;
        trapChain(chain, throwMagic, v => v);
    });

    alias(['abort-on-property-write', 'aopw'], chain => {
        if (!chain) return;
        const r = resolveChain(window, chain);
        try {
            Object.defineProperty(r ? r.owner : window, r ? r.prop : chain, { configurable: true, get() { return undefined; }, set: throwMagic });
        } catch (e) { }
    });

    alias(['abort-current-script', 'acs', 'abort-current-inline-script', 'acis'], (chain, needle) => {
        if (!chain) return;
        const match = matcher(needle);
        const thisScript = document.currentScript;
        const check = () => {
            const s = document.currentScript;
            if (s instanceof HTMLScriptElement && s !== thisScript) {
                const text = s.src || s.textContent;
                if (match(text)) throwMagic();
            }
        };
        trapChain(chain, v => { check(); return v; }, v => { check(); return v; });
    });

    alias(['abort-on-stack-trace', 'aost'], (chain, needle) => {
        if (!chain) return;
        const match = matcher(needle);
        const check = () => { const stack = new Error().stack || ''; if (match(stack)) throwMagic(); };
        trapChain(chain, v => { check(); return v; }, v => { check(); return v; });
    });

    alias(['addEventListener-defuser', 'aeld', 'prevent-addEventListener'], (type, needle) => {
        const matchType = matcher(type);
        const matchHandler = matcher(needle);
        const orig = EventTarget.prototype.addEventListener;
        EventTarget.prototype.addEventListener = function (t, handler, ...rest) {
            try {
                if (matchType(t) && matchHandler(handler ? String(handler) : '')) return;
            } catch (e) { }
            return orig.call(this, t, handler, ...rest);
        };
    });

    const timerDefuser = (setter) => (needle, delay) => {
        const match = matcher(needle);
        let delayMatch = () => true;
        if (delay) {
            const neg = delay.startsWith('!');
            const d = parseInt(neg ? delay.slice(1) : delay, 10);
            delayMatch = x => (x === d) !== neg;
        }
        const orig = window[setter];
        window[setter] = function (fn, ms, ...rest) {
            if (match(String(fn)) && delayMatch(ms)) return orig.call(window, function () { }, ms);
            return orig.call(window, fn, ms, ...rest);
        };
    };
    alias(['no-setTimeout-if', 'nostif', 'setTimeout-defuser', 'prevent-setTimeout'], timerDefuser('setTimeout'));
    alias(['no-setInterval-if', 'nosiif', 'setInterval-defuser', 'prevent-setInterval'], timerDefuser('setInterval'));

    const booster = setter => (needle, delay, boost) => {
        const match = matcher(needle || '');
        const d = delay ? parseInt(delay, 10) : 1000;
        let b = boost ? parseFloat(boost) : 0.05;
        if (!(b >= 0.001 && b <= 50)) b = 0.05;
        const orig = window[setter];
        window[setter] = function (fn, ms, ...rest) {
            if ((delay === '*' || ms === d) && match(String(fn))) ms = ms * b;
            return orig.call(window, fn, ms, ...rest);
        };
    };
    alias(['nano-setInterval-booster', 'nano-sib'], booster('setInterval'));
    alias(['nano-setTimeout-booster', 'nano-stb'], booster('setTimeout'));

    alias(['no-window-open-if', 'nowoif', 'window.open-defuser', 'prevent-window-open'], (needle) => {
        const match = matcher(needle || '');
        const orig = window.open;
        window.open = function (url, ...rest) {
            if (match(url ? String(url) : '')) return fakeWindow();
            return orig.call(window, url, ...rest);
        };
    });

    function fakeWindow() {
        const noop = () => { };
        return new Proxy({ closed: false, close: noop, focus: noop, blur: noop, postMessage: noop, document: { write: noop, close: noop } },
            { get: (t, p) => (p in t ? t[p] : noop), set: () => true });
    }

    function fetchOrXhrMatch(props) {
        //"key:value key2:value2" or a plain needle for the url
        const conds = [];
        for (const part of (props || '').split(/\s+/)) {
            if (!part) continue;
            const i = part.indexOf(':');
            if (i > 0 && /^[a-z]+$/i.test(part.slice(0, i))) conds.push([part.slice(0, i), matcher(part.slice(i + 1))]);
            else conds.push(['url', matcher(part)]);
        }
        return details => conds.length > 0 && conds.every(([k, m]) => m(details[k] === undefined ? '' : details[k]));
    }

    alias(['no-fetch-if', 'prevent-fetch'], (props) => {
        if (props === undefined) return;
        const test = fetchOrXhrMatch(props);
        const orig = window.fetch;
        window.fetch = function (resource, init) {
            try {
                const url = resource instanceof Request ? resource.url : String(resource);
                const method = (init && init.method) || (resource instanceof Request ? resource.method : 'GET');
                if (props === '' || test({ url, method })) {
                    return Promise.resolve(new Response('', { status: 200, statusText: 'OK' }));
                }
            } catch (e) { }
            return orig.apply(this, arguments);
        };
    });

    alias(['no-xhr-if', 'prevent-xhr'], (props) => {
        if (props === undefined) return;
        const test = fetchOrXhrMatch(props);
        const open = XMLHttpRequest.prototype.open;
        const send = XMLHttpRequest.prototype.send;
        const blocked = new WeakSet();
        XMLHttpRequest.prototype.open = function (method, url, ...rest) {
            if (props === '' || test({ url: String(url), method })) blocked.add(this);
            return open.call(this, method, url, ...rest);
        };
        XMLHttpRequest.prototype.send = function () {
            if (!blocked.has(this)) return send.apply(this, arguments);
            const xhr = this;
            try {
                Object.defineProperty(xhr, 'readyState', { value: 4 });
                Object.defineProperty(xhr, 'status', { value: 200 });
                Object.defineProperty(xhr, 'responseText', { value: '' });
                Object.defineProperty(xhr, 'response', { value: '' });
            } catch (e) { }
            nativeSetTimeout(() => {
                xhr.dispatchEvent(new Event('readystatechange'));
                xhr.dispatchEvent(new Event('load'));
                xhr.dispatchEvent(new Event('loadend'));
            }, 1);
        };
    });

    alias(['remove-attr', 'ra'], (attrs, selector) => {
        if (!attrs) return;
        const names = attrs.split(/\s*\|\s*/);
        const sel = selector || names.map(a => `[${CSS.escape(a)}]`).join(',');
        runAndObserve(() => {
            for (const el of document.querySelectorAll(sel)) for (const a of names) el.removeAttribute(a);
        });
    });

    alias(['remove-class', 'rc'], (classes, selector) => {
        if (!classes) return;
        const names = classes.split(/\s*\|\s*/);
        const sel = selector || names.map(c => '.' + CSS.escape(c)).join(',');
        runAndObserve(() => {
            for (const el of document.querySelectorAll(sel)) el.classList.remove(...names);
        });
    });

    alias(['remove-node-text', 'rmnt', 'trusted-replace-node-text', 'replace-node-text', 'rpnt', 'trusted-rpnt'], function (nodeName, needle, replacement) {
        if (!nodeName || !needle) return;
        const matchName = matcher(nodeName.startsWith('/') ? nodeName : '/^' + nodeName.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '$/i');
        const re = toRegex(needle);
        const replacing = arguments.length > 2 && typeof replacement === 'string' && this !== 'remove';
        const handle = node => {
            if (!matchName(node.nodeName)) return;
            const text = node.textContent;
            if (!re.test(text)) return;
            if (replacing) node.textContent = text.replace(re, replacement);
            else node.textContent = '';
        };
        const walk = root => {
            if (!root) return;
            const it = document.createTreeWalker(root, NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT);
            let n;
            while ((n = it.nextNode())) handle(n);
        };
        if (document.documentElement) walk(document.documentElement);
        new NativeMutationObserver(muts => {
            for (const m of muts) for (const n of m.addedNodes) { handle(n); if (n.nodeType === 1) walk(n); }
        }).observe(document, { childList: true, subtree: true });
    });

    alias(['json-prune', 'json-prune-fetch-response', 'json-prune-xhr-response'], (props, required) => {
        if (!props) return;
        const paths = props.split(/\s+/).filter(Boolean);
        const needed = (required || '').split(/\s+/).filter(Boolean);
        const has = (obj, path) => {
            let o = obj;
            for (const p of path.split('.')) {
                if (o === null || typeof o !== 'object') return false;
                if (p === '[]' || p === '*') return true;
                if (!(p in o)) return false;
                o = o[p];
            }
            return true;
        };
        const prune = (obj, path) => {
            const parts = path.split('.');
            const go = (o, i) => {
                if (o === null || typeof o !== 'object') return;
                const p = parts[i];
                if (p === '[]' || p === '*') {
                    for (const k of Object.keys(o)) go(o[k], i + 1);
                    return;
                }
                if (i === parts.length - 1) { delete o[p]; return; }
                go(o[p], i + 1);
            };
            go(obj, 0);
        };
        const apply = obj => {
            if (obj && typeof obj === 'object' && needed.every(n => has(obj, n))) for (const p of paths) prune(obj, p);
            return obj;
        };
        const parse = JSON.parse;
        JSON.parse = function () { return apply(parse.apply(this, arguments)); };
        const json = Response.prototype.json;
        Response.prototype.json = function () { return json.call(this).then(apply); };
    });

    alias(['noeval', 'silent-noeval'], () => { window.eval = function () { }; });
    alias(['noeval-if', 'prevent-eval-if'], needle => {
        const match = matcher(needle);
        const orig = window.eval;
        window.eval = new Proxy(orig, { apply(t, self, args) { if (match(String(args[0]))) return; return Reflect.apply(t, self, args); } });
    });

    alias(['nowebrtc'], () => {
        const Fake = function () { this.close = () => { }; this.createDataChannel = () => ({}); };
        window.RTCPeerConnection = Fake;
        window.webkitRTCPeerConnection = Fake;
    });

    const cookieSetter = trusted => (name, value, path) => {
        if (!name) return;
        let v = value;
        if (!trusted) {
            const allowed = ['true', 'false', 'yes', 'no', 'y', 'n', 'ok', 'on', 'off', 'accept', 'accepted', 'reject',
                'rejected', 'allow', 'allowed', 'deny', 'denied', 'necessary', 'required', 'essential', 'hide', 'hidden', ''];
            if (!allowed.includes(String(v).toLowerCase()) && !/^\d{1,5}$/.test(v)) return;
        }
        if (v === '$now$') v = Date.now();
        document.cookie = `${encodeURIComponent(name)}=${encodeURIComponent(v)}; path=${path === 'none' ? '' : (path || '/')}; max-age=31536000`;
    };
    alias(['set-cookie'], cookieSetter(false));
    alias(['trusted-set-cookie'], cookieSetter(true));

    alias(['remove-cookie', 'cookie-remover'], needle => {
        const match = matcher(needle);
        const remove = () => {
            for (const c of document.cookie.split(';')) {
                const name = c.split('=')[0].trim();
                if (!name || !match(name)) continue;
                document.cookie = `${name}=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/`;
                document.cookie = `${name}=; expires=Thu, 01 Jan 1970 00:00:00 GMT`;
            }
        };
        remove();
        window.addEventListener('beforeunload', remove);
    });

    const storageSetter = (kind, trusted) => (key, value) => {
        if (!key) return;
        try {
            const st = window[kind];
            if (value === '$remove$') { st.removeItem(key); return; }
            let v = value;
            if (!trusted) {
                const c = constantValue(value);
                if (value !== 'emptyStr' && c === undefined && !/^\d+$/.test(value) && !['true', 'false', 'yes', 'no', 'on', 'off', 'accept', 'accepted', 'reject', 'rejected'].includes(value)) return;
                v = value === 'emptyStr' ? '' : value;
            }
            if (v === '$now$') v = String(Date.now());
            st.setItem(key, v);
        } catch (e) { }
    };
    alias(['set-local-storage-item'], storageSetter('localStorage', false));
    alias(['trusted-set-local-storage-item'], storageSetter('localStorage', true));
    alias(['set-session-storage-item'], storageSetter('sessionStorage', false));
    alias(['trusted-set-session-storage-item'], storageSetter('sessionStorage', true));

    alias(['trusted-click-element'], (selectors, extraMatch, delay) => {
        if (!selectors) return;
        const list = selectors.split(/\s*,\s*/).filter(Boolean);
        let i = 0;
        const wait = parseInt(delay, 10) || 0;
        const deadline = Date.now() + 10000;
        const step = () => {
            if (i >= list.length || Date.now() > deadline) return;
            const el = document.querySelector(list[i]);
            if (el) { try { el.click(); } catch (e) { } i++; }
            nativeSetTimeout(step, el ? Math.max(wait, 50) : 200);
        };
        onReady(() => nativeSetTimeout(step, wait));
    });

    alias(['href-sanitizer'], (selector, source) => {
        if (!selector) return;
        runAndObserve(() => {
            for (const a of document.querySelectorAll(selector)) {
                let url = null;
                if (!source || source === 'text') url = a.textContent.trim();
                else if (source.startsWith('[') && source.endsWith(']')) url = a.getAttribute(source.slice(1, -1));
                else if (source.startsWith('?')) { try { url = new URL(a.href).searchParams.get(source.slice(1)); } catch (e) { } }
                if (url && /^https?:\/\//.test(url)) a.setAttribute('href', url);
            }
        });
    });

    alias(['nobab', 'bab-defuser', 'nofab', 'fuckadblock.js-3.2.0', 'nobab2'], () => { });

    /* Streaming sites (aniworld.to and its video hosters): the player opens ad pop-ups on the first clicks and
       sends the page to ads. window.open() gives a dummy window, links to other sites open nothing, and the
       invisible layers over the player that catch the clicks are removed. */
    alias(['tvakhi-shield'], () => {
        window.open = function () { return fakeWindow(); };
        try { Object.defineProperty(window, 'open', { value: window.open, writable: false, configurable: false }); } catch (e) { }
        const site = h => h.split('.').slice(-2).join('.');
        const here = site(location.hostname);
        const foreignNewWindow = a => {
            if (!a || !a.href) return false;
            let u;
            try { u = new URL(a.href, location.href); } catch (e) { return false; }
            if (!/^https?:$/.test(u.protocol)) return false;
            const target = (a.getAttribute('target') || '').toLowerCase();
            return site(u.hostname) !== here && (target === '_blank' || target === '_new' || window.top !== window);
        };
        const onClick = e => {
            const a = e.target && e.target.closest ? e.target.closest('a[href]') : null;
            if (foreignNewWindow(a)) { e.preventDefault(); e.stopImmediatePropagation(); }
        };
        window.addEventListener('click', onClick, true);
        window.addEventListener('auxclick', onClick, true);
        //forms that post to ad sites in a new window
        document.addEventListener('submit', e => {
            const f = e.target;
            if (f && f.target && f.target !== '_self') {
                try { if (site(new URL(f.action, location.href).hostname) !== here) { e.preventDefault(); e.stopImmediatePropagation(); } } catch (x) { }
            }
        }, true);
        //invisible full-size layers over the video that catch the first click for an ad
        const removeClickTraps = () => {
            const vw = window.innerWidth, vh = window.innerHeight;
            for (const el of document.querySelectorAll('body > div, body > a, body > span, body > iframe')) {
                const cs = getComputedStyle(el);
                if (cs.position !== 'fixed' && cs.position !== 'absolute') continue;
                const z = parseInt(cs.zIndex, 10);
                if (!(z > 1000)) continue;
                const r = el.getBoundingClientRect();
                if (r.width < vw * 0.6 || r.height < vh * 0.6) continue;
                const transparent = parseFloat(cs.opacity) < 0.1 || ((cs.backgroundColor === 'rgba(0, 0, 0, 0)' || cs.backgroundColor === 'transparent') &&
                    !el.querySelector('video, img, canvas') && el.textContent.trim().length === 0);
                if (transparent && !el.querySelector('video')) el.remove();
            }
        };
        onReady(() => { removeClickTraps(); nativeSetTimeout(removeClickTraps, 1500); nativeSetTimeout(removeClickTraps, 4000); });
        document.addEventListener('click', () => nativeSetTimeout(removeClickTraps, 50), true);
    });

    for (const item of data.scriptlets) {
        const fn = scriptlets[item[0]];
        if (!fn) continue;
        try { fn.apply(null, item.slice(1)); } catch (e) { }
    }

    // ------------------------------------------------------------------------------------------- cosmetic: css

    addStyle(data.css);

    // ------------------------------------------------------------------------------- cosmetic: procedural

    /* procedural selector: "css" + operators (:has-text(), :upward(), :xpath(), :matches-css(), :min-text-length(),
       :matches-path(), :not(...), :has(...) with operators inside) + an action (:remove(), :style(), :remove-attr(),
       :remove-class()) */
    function splitTopLevel(s) {
        //returns [{css}|{op, arg}] tokens of a procedural selector
        const ops = ['has-text', 'contains', '-abp-contains', 'upward', 'nth-ancestor', 'xpath', 'matches-css',
            'matches-css-before', 'matches-css-after', 'min-text-length', 'matches-path', 'matches-attr', 'matches-prop',
            'watch-attr', 'remove', 'remove-attr', 'remove-class', 'style', 'others', 'shadow', 'not', 'has', 'if',
            'if-not', '-abp-has', 'matches-media'];
        const out = [];
        let css = '';
        let i = 0;
        while (i < s.length) {
            if (s[i] === ':' ) {
                const m = /^:([a-z-]+)\(/.exec(s.slice(i));
                if (m && ops.includes(m[1])) {
                    //find the matching parenthesis
                    let depth = 0, j = i + m[0].length - 1, quote = null;
                    for (; j < s.length; j++) {
                        const c = s[j];
                        if (quote) { if (c === '\\') { j++; continue; } if (c === quote) quote = null; continue; }
                        if (c === '"' || c === "'") { quote = c; continue; }
                        if (c === '(') depth++;
                        else if (c === ')') { depth--; if (depth === 0) break; }
                    }
                    const arg = s.slice(i + m[0].length, j);
                    const name = m[1];
                    //:has() and :not() without operators inside are plain CSS
                    if ((name === 'has' || name === 'not') && !ops.some(o => o !== 'has' && o !== 'not' && arg.includes(':' + o + '('))) {
                        css += s.slice(i, j + 1);
                    } else {
                        if (css.trim() || out.length === 0) out.push({ css: css.trim() });
                        css = '';
                        out.push({ op: name, arg });
                    }
                    i = j + 1;
                    continue;
                }
            }
            css += s[i];
            i++;
        }
        if (css.trim()) out.push({ css: css.trim() });
        return out;
    }

    function textMatcher(arg) {
        const re = toRegex(arg.replace(/^["']|["']$/g, ''));
        return t => re.test(t);
    }

    function applyOp(nodes, op, arg) {
        const out = [];
        switch (op) {
            case 'has-text': case 'contains': case '-abp-contains': {
                const m = textMatcher(arg);
                for (const n of nodes) if (m(n.textContent)) out.push(n);
                return out;
            }
            case 'min-text-length': {
                const len = parseInt(arg, 10);
                for (const n of nodes) if (n.textContent.length >= len) out.push(n);
                return out;
            }
            case 'upward': case 'nth-ancestor': {
                const num = parseInt(arg, 10);
                for (const n of nodes) {
                    let p = null;
                    if (!isNaN(num) && String(num) === arg.trim()) {
                        p = n;
                        for (let k = 0; k < num && p; k++) p = p.parentElement;
                    } else {
                        p = n.parentElement ? n.parentElement.closest(arg) : null;
                    }
                    if (p) out.push(p);
                }
                return out;
            }
            case 'xpath': {
                for (const n of nodes) {
                    try {
                        const r = document.evaluate(arg, n, null, XPathResult.ORDERED_NODE_SNAPSHOT_TYPE, null);
                        for (let k = 0; k < r.snapshotLength; k++) { const x = r.snapshotItem(k); if (x.nodeType === 1) out.push(x); }
                    } catch (e) { }
                }
                return out;
            }
            case 'matches-css': case 'matches-css-before': case 'matches-css-after': {
                const pseudo = op === 'matches-css' ? null : (op.endsWith('before') ? '::before' : '::after');
                const i = arg.indexOf(':');
                if (i < 0) return out;
                const prop = arg.slice(0, i).trim();
                const m = textMatcher(arg.slice(i + 1).trim());
                for (const n of nodes) if (m(getComputedStyle(n, pseudo)[prop] || getComputedStyle(n, pseudo).getPropertyValue(prop))) out.push(n);
                return out;
            }
            case 'matches-path': {
                const m = matcher(arg);
                return m(location.pathname + location.search) ? nodes : out;
            }
            case 'matches-attr': {
                const parts = arg.replace(/^["']|["']$/g, '').split('=');
                const name = matcher(parts[0].replace(/^["']|["']$/g, ''));
                const val = parts.length > 1 ? matcher(parts.slice(1).join('=').replace(/^["']|["']$/g, '')) : () => true;
                for (const n of nodes) for (const a of n.attributes) if (name(a.name) && val(a.value)) { out.push(n); break; }
                return out;
            }
            case 'has': case 'if': case '-abp-has': {
                const sub = compileProcedural(arg.trim().startsWith('>') ? ':scope ' + arg.trim() : arg);
                for (const n of nodes) if (runProcedural(sub, [n]).length) out.push(n);
                return out;
            }
            case 'not': case 'if-not': {
                const sub = compileProcedural(arg);
                for (const n of nodes) if (!runProcedural(sub, [n], true).includes(n) && runProcedural(sub, [n]).length === 0) out.push(n);
                return out;
            }
            case 'watch-attr': case 'others': case 'shadow': case 'matches-media': case 'matches-prop':
                return nodes;
        }
        return nodes;
    }

    function compileProcedural(selector) {
        const tokens = splitTopLevel(selector);
        let action = null;
        while (tokens.length && ['remove', 'remove-attr', 'remove-class', 'style'].includes(tokens[tokens.length - 1].op)) {
            action = tokens.pop();
        }
        return { tokens, action };
    }

    function runProcedural(compiled, roots, self) {
        let nodes = null;
        for (const t of compiled.tokens) {
            if (t.css !== undefined) {
                if (nodes === null) {
                    nodes = [];
                    for (const r of roots) {
                        if (!t.css) { nodes.push(r === document ? document.documentElement : r); continue; }
                        let sel = t.css;
                        if (r !== document && /^[>+~]/.test(sel)) sel = ':scope ' + sel;
                        try {
                            if (self && r.matches && r.matches(sel)) nodes.push(r);
                            for (const n of r.querySelectorAll(sel)) nodes.push(n);
                        } catch (e) { return []; }
                    }
                } else {
                    //css after an operator: descendants of the nodes so far
                    const next = [];
                    let sel = t.css;
                    const rel = /^[>+~]/.test(sel);
                    for (const n of nodes) {
                        try {
                            if (rel && sel[0] === '+') { const s = n.nextElementSibling; if (s && s.matches(sel.slice(1).trim())) next.push(s); }
                            else if (rel && sel[0] === '~') { let s = n.nextElementSibling; while (s) { if (s.matches(sel.slice(1).trim())) next.push(s); s = s.nextElementSibling; } }
                            else for (const x of n.querySelectorAll(rel ? ':scope ' + sel : sel)) next.push(x);
                        } catch (e) { return []; }
                    }
                    nodes = next;
                }
            } else {
                if (nodes === null) nodes = roots.map(r => r === document ? document.documentElement : r);
                nodes = applyOp(nodes, t.op, t.arg);
            }
            if (!nodes.length) return [];
        }
        return nodes ? Array.from(new Set(nodes)) : [];
    }

    if (data.procedural && data.procedural.length) {
        const compiled = [];
        for (const s of data.procedural) { try { compiled.push(compileProcedural(s)); } catch (e) { } }
        const hidden = new WeakSet();
        runAndObserve(() => {
            for (const c of compiled) {
                for (const el of runProcedural(c, [document])) {
                    const a = c.action;
                    if (!a) {
                        if (!hidden.has(el)) { hidden.add(el); el.style.setProperty('display', 'none', 'important'); }
                    } else if (a.op === 'remove') el.remove();
                    else if (a.op === 'remove-attr') { for (const n of a.arg.replace(/^["']|["']$/g, '').split('|')) el.removeAttribute(n.trim()); }
                    else if (a.op === 'remove-class') { for (const n of a.arg.replace(/^["']|["']$/g, '').split('|')) el.classList.remove(n.trim()); }
                    else if (a.op === 'style') {
                        for (const d of a.arg.split(';')) {
                            const i = d.indexOf(':');
                            if (i > 0) el.style.setProperty(d.slice(0, i).trim(), d.slice(i + 1).replace('!important', '').trim(), 'important');
                        }
                    }
                }
            }
        });
    }

    // -------------------------------------------------------------------------- cosmetic: generic by id/class

    if (data.generic) {
        const seen = new Set();
        let pending = [];
        let timer;
        let style = null;
        const flush = () => {
            timer = undefined;
            if (!pending.length) return;
            const keys = pending;
            pending = [];
            let css;
            try { css = bridge.getGenericCss(location.href, JSON.stringify(keys)); } catch (e) { return; }
            if (!css) return;
            //a new small style element: growing one big sheet makes the page re-read all of it each time
            style = document.createElement('style');
            style.textContent = css;
            (document.head || document.documentElement).appendChild(style);
        };
        const collect = el => {
            if (el.nodeType !== 1) return;
            const id = el.id;
            if (id && typeof id === 'string') { const k = '#' + id; if (!seen.has(k)) { seen.add(k); pending.push(k); } }
            const cl = el.classList;
            if (cl) for (let i = 0; i < cl.length; i++) { const k = '.' + cl[i]; if (!seen.has(k)) { seen.add(k); pending.push(k); } }
        };
        const scan = root => {
            collect(root);
            if (root.querySelectorAll) for (const el of root.querySelectorAll('[id],[class]')) collect(el);
        };
        const schedule = () => { if (timer === undefined && pending.length) timer = nativeSetTimeout(flush, 150); };
        const start = () => {
            scan(document.documentElement);
            flush();
            new NativeMutationObserver(muts => {
                for (const m of muts) {
                    if (m.type === 'attributes') collect(m.target);
                    else for (const n of m.addedNodes) if (n.nodeType === 1) scan(n);
                }
                schedule();
            }).observe(document, { childList: true, subtree: true, attributes: true, attributeFilter: ['id', 'class'] });
        };
        if (document.documentElement) start(); else onReady(start);
        onReady(() => { scan(document.documentElement); flush(); });
    }
})();

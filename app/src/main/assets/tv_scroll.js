/*
 * Remote-control scrolling for the WebView build (injected at document start into every frame).
 *
 * The app calls window.__tvakhiScroll(x, y, dx, dy, smooth) in the top frame when the page itself
 * can't be scrolled by the WebView (the page scrolls inside a box, or the root has overflow:hidden).
 * x, y, dx, dy are physical screen pixels of the WebView. It scrolls the box under the cursor, or the
 * page, or the biggest scrollable box, and returns true if something scrolled. A cursor over a big
 * iframe (a player page, an embedded site) passes the scroll on to that frame.
 */
(function () {
    'use strict';
    if (window.__tvakhiScrollInstalled) return;
    window.__tvakhiScrollInstalled = true;

    let lastBox = null;

    function canScroll(el, dx, dy) {
        if (!el || el.nodeType !== 1) return false;
        const root = el === document.scrollingElement || el === document.documentElement || el === document.body;
        if (dy) {
            if (el.scrollHeight <= el.clientHeight + 1) return false;
            if (!root) {
                const o = getComputedStyle(el).overflowY;
                if (o !== 'auto' && o !== 'scroll' && o !== 'overlay') return false;
            }
            return dy > 0 ? el.scrollTop + el.clientHeight < el.scrollHeight - 1 : el.scrollTop > 0;
        }
        if (dx) {
            if (el.scrollWidth <= el.clientWidth + 1) return false;
            if (!root) {
                const o = getComputedStyle(el).overflowX;
                if (o !== 'auto' && o !== 'scroll' && o !== 'overlay') return false;
            }
            return dx > 0 ? el.scrollLeft + el.clientWidth < el.scrollWidth - 1 : el.scrollLeft > 0;
        }
        return false;
    }

    function rootScroller() {
        return document.scrollingElement || document.documentElement;
    }

    /** the biggest visible scrollable box of the page (app-like layouts that scroll a <main> or a <div>) */
    function biggestBox(dx, dy) {
        if (lastBox && lastBox.isConnected && canScroll(lastBox, dx, dy)) return lastBox;
        let best = null, bestArea = 0;
        const all = document.body ? document.body.getElementsByTagName('*') : [];
        const n = Math.min(all.length, 4000);
        for (let i = 0; i < n; i++) {
            const el = all[i];
            if (el.scrollHeight <= el.clientHeight + 1 && el.scrollWidth <= el.clientWidth + 1) continue;
            const area = el.clientWidth * el.clientHeight;
            if (area <= bestArea || area < innerWidth * innerHeight * 0.15) continue;
            if (!canScroll(el, dx, dy)) continue;
            best = el;
            bestArea = area;
        }
        lastBox = best;
        return best;
    }

    function doScroll(el, dx, dy, smooth) {
        const behavior = smooth ? 'smooth' : 'instant';
        try {
            if (el === rootScroller() || el === document.body) window.scrollBy({ left: dx, top: dy, behavior: behavior });
            else el.scrollBy({ left: dx, top: dy, behavior: behavior });
        } catch (e) {
            if (el === rootScroller()) window.scrollBy(dx, dy);
            else { el.scrollLeft += dx; el.scrollTop += dy; }
        }
        return true;
    }

    /** cx, cy, dx, dy in CSS pixels of this frame */
    function scrollAt(cx, cy, dx, dy, smooth) {
        const hit = document.elementFromPoint(cx, cy);
        if (hit && (hit.tagName === 'IFRAME' || hit.tagName === 'FRAME') && hit.contentWindow) {
            const r = hit.getBoundingClientRect();
            //only big frames: a small ad or widget frame should not steal the page scroll
            if (r.width * r.height > innerWidth * innerHeight * 0.4) {
                try {
                    hit.contentWindow.postMessage({ __tvakhiScroll: [cx - r.left - hit.clientLeft, cy - r.top - hit.clientTop, dx, dy, !!smooth] }, '*');
                    return true;
                } catch (e) { }
            }
        }
        for (let el = hit; el && el !== document.documentElement && el !== document.body; el = el.parentElement) {
            if (canScroll(el, dx, dy)) return doScroll(el, dx, dy, smooth);
        }
        //the page itself, also when the site locked it with overflow:hidden for a cookie dialog we hid
        const root = rootScroller();
        if (canScroll(root, dx, dy) || (document.body && canScroll(document.body, dx, dy))) return doScroll(root, dx, dy, smooth);
        const box = biggestBox(dx, dy);
        if (box) return doScroll(box, dx, dy, smooth);
        return false;
    }

    window.addEventListener('message', e => {
        const d = e.data;
        if (!d || typeof d !== 'object' || !Array.isArray(d.__tvakhiScroll)) return;
        const a = d.__tvakhiScroll;
        try { scrollAt(+a[0], +a[1], +a[2], +a[3], !!a[4]); } catch (err) { }
    });

    if (window.top === window) {
        Object.defineProperty(window, '__tvakhiScroll', {
            value: function (x, y, dx, dy, smooth) {
                try {
                    const vv = window.visualViewport;
                    const scale = (window.devicePixelRatio || 1) * (vv ? vv.scale : 1);
                    const cx = (vv ? vv.offsetLeft : 0) + x / scale;
                    const cy = (vv ? vv.offsetTop : 0) + y / scale;
                    return scrollAt(cx, cy, dx / scale, dy / scale, smooth);
                } catch (e) {
                    return false;
                }
            },
            configurable: false, enumerable: false, writable: false
        });
    }
})();

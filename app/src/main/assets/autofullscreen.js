/*
 * Videos fill the screen. Injected at document start into every frame (WebViewEx).
 * When a video starts playing it goes to real fullscreen. That isn't allowed for players in a frame of another site
 * without "allowfullscreen" (aniworld.to and its video hosters), or without a recent click in the frame: then the video
 * fills the screen in the page instead ("pseudo fullscreen"). Each frame asks its parent to stretch the frame element
 * over the whole window, up to the main page, which tells the app (TVBro.onPseudoFullscreen). Back ends it
 * (window.__tvakhiExitFs, called by the app in the main frame).
 */
(function () {
    'use strict';
    if (window.__tvakhiAutoFs) return;
    try { Object.defineProperty(window, '__tvakhiAutoFs', { value: true }); } catch (e) { return; }

    const app = window.TVBro;
    const MSG = '__tvakhiFs';
    const STYLE_ID = '__tvakhi_fs_style';
    const isTop = window.top === window;
    let active = false;
    let fsFrame = null; //the child frame element stretched over this window
    let fsVideo = null; //the video of this frame that fills the screen

    function enabled() {
        try { return !app || !app.isAutoFullscreenVideoEnabled || app.isAutoFullscreenVideoEnabled(); } catch (e) { return true; }
    }

    function ensureStyle() {
        if (document.getElementById(STYLE_ID)) return;
        const st = document.createElement('style');
        st.id = STYLE_ID;
        st.textContent =
            '.__tvakhi_fs_target{position:fixed!important;left:0!important;top:0!important;right:0!important;bottom:0!important;' +
            'width:100vw!important;height:100vh!important;max-width:none!important;max-height:none!important;min-width:0!important;' +
            'min-height:0!important;margin:0!important;padding:0!important;border:0!important;z-index:2147483647!important;' +
            'background:#000!important;transform:none!important;visibility:visible!important;opacity:1!important;display:block!important}' +
            'video.__tvakhi_fs_target{object-fit:contain!important}' +
            '.__tvakhi_fs_ancestor{transform:none!important;filter:none!important;contain:none!important;will-change:auto!important;' +
            'perspective:none!important;overflow:visible!important;z-index:2147483647!important}' +
            'html.__tvakhi_fs_page,html.__tvakhi_fs_page body{overflow:hidden!important}';
        (document.head || document.documentElement).appendChild(st);
    }

    function stretch(el) {
        ensureStyle();
        document.documentElement.classList.add('__tvakhi_fs_page');
        el.classList.add('__tvakhi_fs_target');
        //ancestors with a transform or a filter would keep a fixed element inside them
        for (let p = el.parentElement; p && p !== document.body && p !== document.documentElement; p = p.parentElement) {
            p.classList.add('__tvakhi_fs_ancestor');
        }
    }

    function unstretch() {
        document.documentElement.classList.remove('__tvakhi_fs_page');
        for (const el of document.querySelectorAll('.__tvakhi_fs_target')) el.classList.remove('__tvakhi_fs_target');
        for (const el of document.querySelectorAll('.__tvakhi_fs_ancestor')) el.classList.remove('__tvakhi_fs_ancestor');
    }

    function setActive(on) {
        active = on;
        if (isTop && app && app.onPseudoFullscreen) { try { app.onPseudoFullscreen(on); } catch (e) { } }
    }

    function enterPseudo(video) {
        fsVideo = video;
        stretch(video);
        if (video.hasAttribute('controls') === false) video.setAttribute('data-tvakhi-nocontrols', '1');
        if (isTop) setActive(true);
        else window.parent.postMessage({ [MSG]: 'enter' }, '*');
    }

    function exitPseudo() {
        unstretch();
        fsVideo = null;
        const child = fsFrame;
        fsFrame = null;
        if (child && child.contentWindow) { try { child.contentWindow.postMessage({ [MSG]: 'exit' }, '*'); } catch (e) { } }
        if (active) setActive(false);
    }

    window.addEventListener('message', e => {
        const d = e.data;
        if (!d || typeof d !== 'object' || !d[MSG]) return;
        if (d[MSG] === 'enter') {
            //a child frame's video fills the screen: stretch that frame here, then ask the parent
            let frame = null;
            for (const f of document.querySelectorAll('iframe, frame')) {
                if (f.contentWindow === e.source) { frame = f; break; }
            }
            if (!frame) return;
            fsFrame = frame;
            stretch(frame);
            if (isTop) setActive(true);
            else window.parent.postMessage({ [MSG]: 'enter' }, '*');
        } else if (d[MSG] === 'exit' && e.source === window.parent) {
            exitPseudo();
        }
    });

    //the app calls this in the main frame on Back
    if (isTop) {
        window.__tvakhiExitFs = function () {
            const was = active;
            exitPseudo();
            return was;
        };
    }

    function bigEnough(v) {
        const r = v.getBoundingClientRect();
        return (r.width >= 160 && r.height >= 90) || v.videoWidth >= 320;
    }

    const handled = new WeakSet();
    document.addEventListener('play', e => {
        const v = e.target;
        if (!(v instanceof HTMLVideoElement) || handled.has(v) || !enabled()) return;
        if (document.fullscreenElement || document.webkitFullscreenElement || fsVideo) return;
        //short clips (previews, ads) don't count
        if (isFinite(v.duration) && v.duration > 0 && v.duration < 45) return;
        if (!bigEnough(v) || v.muted && v.autoplay && !(navigator.userActivation && navigator.userActivation.hasBeenActive)) return;
        handled.add(v);
        const target = v;
        const fallback = () => { if (!document.fullscreenElement && !document.webkitFullscreenElement) enterPseudo(target); };
        try {
            const req = target.requestFullscreen || target.webkitRequestFullscreen;
            if (!req) { fallback(); return; }
            const p = req.call(target);
            if (p && p.catch) p.catch(fallback);
            //old WebViews: no promise and no error, check later
            setTimeout(() => { if (!document.fullscreenElement && !document.webkitFullscreenElement && !fsVideo) fallback(); }, 800);
        } catch (err) {
            fallback();
        }
    }, true);

    //the video of the pseudo fullscreen ended or was removed: back to the page
    document.addEventListener('ended', e => {
        if (fsVideo && e.target === fsVideo) {
            if (isTop) exitPseudo(); else { unstretch(); fsVideo = null; }
        }
    }, true);
})();

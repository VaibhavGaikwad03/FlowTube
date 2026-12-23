const youtubeOrigins = new Set(["https://m.youtube.com", "https://www.youtube.com"]);
const videoId = /^[A-Za-z0-9_-]{11}$/;
const videoPath = /^\/(?:shorts|live)\/[A-Za-z0-9_-]{11}\/?$/;
const bridge = "youtubeControls";
const selectors = {
    player: "#movie_player",
    video: "#movie_player video",
    play: ".ytp-large-play-button",
    next: '.ytp-next-button, .player-controls-next-button, #navigation-button-down button, button[aria-label="Next video"]',
    previous: '.ytp-prev-button, .player-controls-previous-button, #navigation-button-up button, button[aria-label="Previous video"]',
    shorts: "ytm-shorts-container, ytm-shorts, #shorts-container, #shorts-inner-container",
    suggestions: "ytm-compact-video-renderer a[href], ytm-video-with-context-renderer a[href], #related a[href]",
};

function findPlayer() {
    return document.querySelector(selectors.player) ?? document.querySelector("video");
}

function isVideoPage(url) {
    return (url.pathname === "/watch" && videoId.test(new URLSearchParams(url.search).get("v") ?? "")) ||
        videoPath.test(url.pathname);
}

let keepPlayerVisible = false;

if (location.origin === "https://m.youtube.com") {
    // YouTube may unload a hidden player. Gecko and the controls still see the actual document state.
    const contentDocument = document.wrappedJSObject;
    const contentWindow = window.wrappedJSObject;
    const preservePlayback = () => keepPlayerVisible && isVideoPage(location);
    Object.defineProperties(contentDocument, {
        hidden: {
            configurable: true,
            get: exportFunction(() => !preservePlayback() && document.hidden, contentWindow),
        },
        visibilityState: {
            configurable: true,
            get: exportFunction(() => preservePlayback() ? "visible" : document.visibilityState, contentWindow),
        },
    });
    window.addEventListener("visibilitychange", (event) => {
        if (document.hidden && preservePlayback()) event.stopImmediatePropagation();
    }, true);
}

function canMinimize(url) {
    return isVideoPage(url) && !url.pathname.startsWith("/shorts/");
}

async function send(message) {
    try {
        return await browser.runtime.sendNativeMessage(bridge, { ...message, pageUrl: location.href });
    } catch {
        console.warn("FlowTube: the native video bridge did not respond.");
        return false;
    }
}

function minimize(player, request) {
    if (!canMinimize(location)) return;
    const message = { action: "minimize" };
    if (request !== undefined) message.request = request;
    if (player) {
        const video = player instanceof HTMLVideoElement ? player : player.querySelector("video");
        if (!video || video.readyState < HTMLMediaElement.HAVE_CURRENT_DATA || (video.paused && video.currentTime === 0)) {
            const { left, right, top, bottom } = player.getBoundingClientRect();
            message.preview = {
                left: left / innerWidth,
                top: top / innerHeight,
                right: right / innerWidth,
                bottom: bottom / innerHeight,
            };
        }
    }
    void send(message);
}

function scrollShorts(next) {
    if (!location.pathname.startsWith("/shorts/")) return false;
    const sections = document.querySelectorAll(selectors.shorts);
    for (const section of sections) {
        const available = next ? section.scrollHeight - section.clientHeight - section.scrollTop : section.scrollTop;
        if (available > section.clientHeight / 2 && section.clientHeight > 0 &&
            /^(auto|scroll)$/.test(getComputedStyle(section).overflowY)) {
            section.scrollBy({ top: section.clientHeight * (next ? 1 : -1) });
            return true;
        }
    }
    return false;
}

function skipVideo(next) {
    const control = Array.from(document.querySelectorAll(next ? selectors.next : selectors.previous)).find((button) =>
        !button.disabled && button.getAttribute("aria-disabled") !== "true" && button.getClientRects().length);
    if (control) {
        control.click();
        return { handled: true };
    }
    if (scrollShorts(next)) return { handled: true };
    if (next) {
        const currentId = new URL(location.href).searchParams.get("v");
        const suggestions = document.querySelectorAll(selectors.suggestions);
        for (const link of suggestions) {
            const url = new URL(link.href);
            const id = url.searchParams.get("v");
            if (youtubeOrigins.has(url.origin) && url.pathname === "/watch" && videoId.test(id ?? "") && id !== currentId) {
                return { nextUrl: url.href };
            }
        }
    }
    return { handled: false };
}

let cancelPlay = null;

function playVideo(pageUrl) {
    cancelPlay?.();
    return new Promise((resolve) => {
        let poll;
        let clicked = false;
        const finish = (handled) => {
            if (cancelPlay !== cancel) return;
            clearTimeout(timeout);
            clearTimeout(poll);
            cancelPlay = null;
            resolve(handled);
        };
        const cancel = () => finish(false);
        const timeout = setTimeout(cancel, 7500);
        cancelPlay = cancel;

        const tryPlay = () => {
            if (location.href !== pageUrl) {
                cancel();
                return;
            }
            const video = document.querySelector(selectors.video) ?? document.querySelector("video");
            if (video && !video.paused) {
                finish(true);
                return;
            }
            if (video?.currentSrc || video?.srcObject) {
                video.play().then(() => finish(true), cancel);
                return;
            }
            const play = document.querySelector(selectors.play);
            if (!clicked && play?.getClientRects().length) {
                clicked = true;
                play.click();
            }
            poll = setTimeout(tryPlay, 250);
        };
        tryPlay();
    });
}

let controlsPort = null;
let reconnectTimer;
let connectFailures = 0;
let activeDocument = true;

async function receiveCommand(port, { action, request }) {
    if (!Number.isSafeInteger(request) || !isVideoPage(location)) return;
    const pageUrl = location.href;
    let result;
    switch (action) {
        case "minimize":
            minimize(findPlayer(), request);
            return;
        case "play":
            result = { handled: await playVideo(pageUrl) };
            break;
        case "next":
        case "previous":
            result = skipVideo(action === "next");
            break;
        default:
            return;
    }
    if (controlsPort === port) {
        try {
            port.postMessage({ ...result, request, pageUrl });
        } catch {
            console.warn("FlowTube: the playback control port closed.");
        }
    }
}

function scheduleReconnect() {
    if (!activeDocument || connectFailures >= 3) return;
    reconnectTimer = setTimeout(connectControls, 250 * (2 ** connectFailures++));
}

function connectControls() {
    if (!activeDocument || controlsPort) return;
    try {
        const port = browser.runtime.connectNative(bridge);
        controlsPort = port;
        port.onMessage.addListener((message) => {
            if (controlsPort !== port) return;
            connectFailures = 0;
            if (message.action === "backgroundVisibility") {
                keepPlayerVisible = message.enabled === true;
            } else {
                void receiveCommand(port, message);
            }
        });
        port.onDisconnect.addListener(() => {
            if (controlsPort !== port) return;
            controlsPort = null;
            keepPlayerVisible = false;
            cancelPlay?.();
            scheduleReconnect();
        });
    } catch {
        scheduleReconnect();
    }
}

connectControls();

// Leave the original document in place before YouTube's SPA handles the click.
window.addEventListener("click", (event) => {
    if (!event.isTrusted || event.defaultPrevented || event.button !== 0 ||
        event.ctrlKey || event.metaKey || event.shiftKey || event.altKey ||
        isVideoPage(location)) {
        return;
    }
    const link = event.target instanceof Element && event.target.closest("a[href]");
    if (!link || link.hasAttribute("download") || (link.target && link.target !== "_self")) {
        return;
    }
    const url = new URL(link.href);
    if (!youtubeOrigins.has(url.origin) || !isVideoPage(url)) {
        return;
    }
    event.preventDefault();
    event.stopImmediatePropagation();
    const source = location.href;
    const deadline = Date.now() + 1500;
    const useWebNavigation = () => {
        if (linkFallback !== fallback) return;
        linkFallback = null;
        if (activeDocument && location.href === source && document.visibilityState === "visible") location.assign(url.href);
    };
    clearTimeout(linkFallback);
    const fallback = setTimeout(useWebNavigation, 1500);
    linkFallback = fallback;
    send({ action: "openVideo", url: url.href, deadline }).then((handled) => {
        clearTimeout(fallback);
        if (!handled) useWebNavigation();
        else if (linkFallback === fallback) linkFallback = null;
    });
}, true);

if (isVideoPage(location)) {
    const pageUrl = location.href;
    send({ action: "startPlayback" }).then((start) => {
        if (start && activeDocument && location.href === pageUrl) void playVideo(pageUrl);
    });
}

const homeRefreshDistance = 80;
let drag = null;
let refreshingHome = false;
let gestureTimer;
let linkFallback;

function canRefreshHome(target) {
    if (refreshingHome || location.pathname !== "/" || document.fullscreenElement || window.scrollY > 0) {
        return false;
    }
    for (let element = target; element; element = element.parentElement) {
        if (element.scrollTop > 0) return false;
    }
    return true;
}

function showHomeRefreshPull(pull) {
    if (!drag.indicator) {
        drag.indicator = document.createElement("div");
        drag.indicator.setAttribute("aria-hidden", "true");
        Object.assign(drag.indicator.style, {
            position: "fixed",
            left: "50%",
            zIndex: "2147483647",
            pointerEvents: "none",
            boxSizing: "border-box",
            width: "32px",
            height: "32px",
            borderRadius: "50%",
            backgroundColor: "#10181b",
            border: "3px solid #254550",
            borderTopColor: "#00e5ff",
        });
        document.documentElement.append(drag.indicator);
    }
    const distance = Math.max(0, Math.min(pull, homeRefreshDistance));
    const indicator = drag.indicator;
    indicator.style.top = `${12 + distance / 2}px`;
    indicator.style.transform = `translateX(-50%) rotate(${distance * 4}deg)`;
    indicator.style.opacity = String(Math.min(1, distance / 32));
}

function cancelDrag() {
    drag?.indicator?.remove();
    drag = null;
}

window.addEventListener("touchstart", (event) => {
    cancelDrag();
    if (!event.isTrusted || event.touches.length !== 1 || document.fullscreenElement ||
        !(event.target instanceof Element) || event.target.closest("input, [role='slider']")) {
        return;
    }
    const touch = event.touches[0];
    if (canRefreshHome(event.target) &&
        !event.target.closest("textarea, select, [contenteditable], dialog, [role='dialog']")) {
        drag = { x: touch.clientX, y: touch.clientY, refreshTarget: event.target, claimed: false };
        return;
    }
    if (!canMinimize(location) || !matchMedia("(orientation: portrait)").matches || event.target.closest("a")) {
        return;
    }
    for (const player of document.querySelectorAll("#movie_player, video")) {
        const { left, right, top, bottom } = player.getBoundingClientRect();
        if (touch.clientX > left && touch.clientX < right &&
            touch.clientY > top && touch.clientY < bottom) {
            drag = { x: touch.clientX, y: touch.clientY, player, claimed: false };
            break;
        }
    }
}, { capture: true, passive: true });

window.addEventListener("touchmove", (event) => {
    if (!drag || event.touches.length !== 1 ||
        !(drag.refreshTarget ? canRefreshHome(drag.refreshTarget) : canMinimize(location))) {
        cancelDrag();
        return;
    }
    const touch = event.touches[0];
    const y = touch.clientY - drag.y;
    const x = Math.abs(touch.clientX - drag.x);
    if (y > 12 && y > x * 1.5) drag.claimed = true;
    if (!drag.claimed && (y < -12 || x > 12)) {
        cancelDrag();
        return;
    }
    if (drag.claimed) {
        if (event.cancelable) event.preventDefault();
        if (drag.refreshTarget) showHomeRefreshPull(y);
    }
}, { capture: true, passive: false });

window.addEventListener("touchend", (event) => {
    const started = drag;
    if (!started?.claimed || event.changedTouches.length !== 1) {
        cancelDrag();
        return;
    }
    const touch = event.changedTouches[0];
    const y = touch.clientY - started.y;
    const x = Math.abs(touch.clientX - started.x);
    if (started.refreshTarget) {
        if (y >= homeRefreshDistance && y > x * 1.5 && canRefreshHome(started.refreshTarget)) {
            showHomeRefreshPull(homeRefreshDistance);
            started.indicator.animate([
                { transform: "translateX(-50%) rotate(0deg)" },
                { transform: "translateX(-50%) rotate(360deg)" },
            ], { duration: 650, iterations: Infinity });
            refreshingHome = true;
            drag = null;
            setTimeout(() => {
                started.indicator.remove();
                refreshingHome = false;
            }, 4000);
            location.reload();
        } else {
            cancelDrag();
        }
        return;
    }
    drag = null;
    if (y >= 64 && y > x * 1.5) {
        const pageUrl = location.href;
        // Let YouTube finish the touch and release its temporary 2× speed before we hide the player.
        clearTimeout(gestureTimer);
        gestureTimer = setTimeout(() => {
            if (location.href === pageUrl && started.player.isConnected) minimize(started.player);
        }, 0);
    }
}, { capture: true, passive: true });

window.addEventListener("touchcancel", cancelDrag, { capture: true, passive: true });

window.addEventListener("pagehide", () => {
    activeDocument = false;
    keepPlayerVisible = false;
    cancelDrag();
    cancelPlay?.();
    clearTimeout(reconnectTimer);
    clearTimeout(gestureTimer);
    clearTimeout(linkFallback);
    linkFallback = null;
    // Leave the refresh timer armed to remove its indicator after a bfcache restore.
    const port = controlsPort;
    controlsPort = null;
    port?.disconnect();
});

window.addEventListener("pageshow", () => {
    activeDocument = true;
    connectFailures = 0;
    clearTimeout(reconnectTimer);
    connectControls();
});

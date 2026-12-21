const youtubeOrigins = new Set(["https://m.youtube.com", "https://www.youtube.com"]);
const videoId = /^[A-Za-z0-9_-]{11}$/;
const videoPath = /^\/(?:shorts|live)\/[A-Za-z0-9_-]{11}\/?$/;

function isVideoPage(url) {
    return url.pathname === "/watch" || videoPath.test(url.pathname);
}

function canMinimize(url) {
    return isVideoPage(url) && !url.pathname.startsWith("/shorts/");
}

function send(message) {
    return browser.runtime.sendNativeMessage("youtubeControls", message);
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
    send(message).catch(() => {});
}

function scrollShorts(next) {
    if (!location.pathname.startsWith("/shorts/")) return false;
    const sections = document.querySelectorAll("ytm-shorts-container, ytm-shorts, #shorts-container, #shorts-inner-container");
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
    const selector = next
        ? '.ytp-next-button, .player-controls-next-button, #navigation-button-down button, button[aria-label="Next video"]'
        : '.ytp-prev-button, .player-controls-previous-button, #navigation-button-up button, button[aria-label="Previous video"]';
    const control = [...document.querySelectorAll(selector)].find((button) =>
        !button.disabled && button.getAttribute("aria-disabled") !== "true" && button.getClientRects().length);
    if (control) {
        control.click();
        return;
    }
    if (scrollShorts(next)) return;
    if (next) {
        const currentId = new URL(location.href).searchParams.get("v");
        const suggestions = document.querySelectorAll('ytm-compact-video-renderer a[href], ytm-video-with-context-renderer a[href], #related a[href]');
        for (const link of suggestions) {
            const url = new URL(link.href);
            const id = url.searchParams.get("v");
            if (youtubeOrigins.has(url.origin) && url.pathname === "/watch" && videoId.test(id ?? "") && id !== currentId) {
                send({ action: "nextVideo", url: url.href }).catch(() => {});
                break;
            }
        }
    } else {
        send({ action: "previousVideo" }).catch(() => {});
    }
}

function playVideo() {
    const video = document.querySelector("#movie_player video") ?? document.querySelector("video");
    const resume = () => video?.play().catch(() => {});
    if (video?.currentSrc || video?.srcObject) {
        resume();
        return true;
    }
    const play = document.querySelector(".ytp-large-play-button");
    if (!play?.getClientRects().length) return false;
    // The initial YouTube click prepares the source. Play it once a frame is available.
    video?.addEventListener("loadeddata", () => setTimeout(resume, 0), { once: true });
    play.click();
    return true;
}

const controlsPort = browser.runtime.connectNative("youtubeControls");
controlsPort.onMessage.addListener(({ action, request }) => {
    if (!isVideoPage(location)) return;
    switch (action) {
        case "minimize":
            minimize(document.querySelector("#movie_player") ?? document.querySelector("video"), request);
            break;
        case "play":
            playVideo();
            break;
        case "next":
        case "previous":
            skipVideo(action === "next");
            break;
    }
});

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
    if (!youtubeOrigins.has(url.origin) || !isVideoPage(url) ||
        (url.pathname === "/watch" && !videoId.test(url.searchParams.get("v") ?? ""))) {
        return;
    }
    event.preventDefault();
    event.stopImmediatePropagation();
    const openInPage = () => {
        if (document.visibilityState === "visible") location.assign(url.href);
    };
    send({ action: "openVideo", url: url.href }).then((handled) => {
        if (!handled) openInPage();
    }, openInPage);
}, true);

// The user tapped a video link, but YouTube loaded it as a fresh document.
if (isVideoPage(location)) {
    send({ action: "startPlayback" }).then((start) => {
        if (!start) return;
        const videoUrl = location.href;
        const tryPlay = () => {
            if (location.href !== videoUrl || [...document.querySelectorAll("video")].some((video) => !video.paused)) {
                return true;
            }
            return playVideo();
        };
        if (tryPlay()) return;
        const observer = new MutationObserver(() => {
            if (tryPlay()) observer.disconnect();
        });
        observer.observe(document, { childList: true, subtree: true, attributes: true, attributeFilter: ["class", "style"] });
        setTimeout(() => observer.disconnect(), 8000);
    }).catch(() => {});
}

const homeRefreshDistance = 80;
let drag = null;
let refreshingHome = false;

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
            location.reload();
        } else {
            cancelDrag();
        }
        return;
    }
    drag = null;
    if (y >= 64 && y > x * 1.5) {
        // Let YouTube finish the touch and release its temporary 2× speed before we hide the player.
        setTimeout(() => {
            if (started.player.isConnected) minimize(started.player);
        }, 0);
    }
}, { capture: true, passive: true });

window.addEventListener("touchcancel", cancelDrag, { capture: true, passive: true });

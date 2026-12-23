const assert = require("node:assert/strict");
const fs = require("node:fs");
const test = require("node:test");
const vm = require("node:vm");
const { URL, URLSearchParams } = require("node:url");

const source = fs.readFileSync(require("node:path").join(
    __dirname, "../../main/assets/youtube-controls/controls.js",
), "utf8");
const home = "https://m.youtube.com/";
const watch = home + "watch?v=aqz-KE-bpKQ";

function fixture({ url = watch, send = () => Promise.resolve(false), video = null, suggestions = [] } = {}) {
    const listeners = new Map();
    const timers = new Map();
    const ports = [];
    const navigations = [];
    const pageDocument = {};
    let nextTimer = 0;
    let hidden = false;
    const location = {
        set href(value) {
            const parsed = new URL(value);
            this.url = parsed;
            this.pathname = parsed.pathname;
            this.search = parsed.search;
        },
        get href() { return this.url.href; },
        get origin() { return this.url.origin; },
        assign(value) { navigations.push(value); },
    };
    location.href = url;
    class Element {}
    const context = {
        URL, URLSearchParams, Element, location,
        console: { warn() {} },
        setTimeout(fn, delay) {
            timers.set(++nextTimer, { fn, delay });
            return nextTimer;
        },
        clearTimeout(id) { timers.delete(id); },
        exportFunction: (fn) => fn,
        window: { wrappedJSObject: {}, addEventListener(name, handler) { listeners.set(name, handler); } },
        document: {
            wrappedJSObject: pageDocument,
            get hidden() { return hidden; },
            get visibilityState() { return hidden ? "hidden" : "visible"; },
            querySelector(selector) { return selector.includes("video") ? video : null; },
            querySelectorAll(selector) { return selector.includes("#related") ? suggestions : []; },
        },
        browser: {
            runtime: {
                sendNativeMessage: (_, message) => send(message),
                connectNative() {
                    const port = {
                        messages: [],
                        postMessage(message) { this.messages.push(message); },
                        onMessage: { addListener(handler) { port.receive = handler; } },
                        onDisconnect: { addListener(handler) { port.disconnect = handler; } },
                    };
                    ports.push(port);
                    return port;
                },
            },
        },
    };
    vm.runInNewContext(source, context);
    return {
        ports, navigations, location, pageDocument,
        fire(name) { listeners.get(name)(); },
        setHidden(value) {
            hidden = value;
            let stopped = false;
            listeners.get("visibilitychange")?.({ stopImmediatePropagation() { stopped = true; } });
            return stopped;
        },
        runTimer(delay) {
            const [id, { fn }] = [...timers].find(([, timer]) => timer.delay === delay);
            timers.delete(id);
            fn();
        },
        hasTimer(delay) { return [...timers.values()].some((timer) => timer.delay === delay); },
        click(href) {
            const link = { href, target: "", hasAttribute: () => false };
            const target = Object.assign(new Element(), { closest: () => link });
            listeners.get("click")({
                button: 0, isTrusted: true, target, preventDefault() {}, stopImmediatePropagation() {},
            });
        },
    };
}

const tick = () => new Promise(setImmediate);

test("only a mobile player authorized by native playback ignores document hiding", () => {
    const page = fixture();
    assert.equal(page.setHidden(true), false);
    assert.equal(page.pageDocument.hidden, true);
    assert.equal(page.pageDocument.visibilityState, "hidden");

    page.ports[0].receive({ action: "backgroundVisibility", enabled: true });
    assert.equal(page.setHidden(false), false);
    assert.equal(page.setHidden(true), true);
    assert.equal(page.pageDocument.hidden, false);
    assert.equal(page.pageDocument.visibilityState, "visible");

    page.location.href = home;
    assert.equal(page.setHidden(true), false);
    assert.equal(page.pageDocument.visibilityState, "hidden");
    page.location.href = watch;
    page.ports[0].receive({ action: "backgroundVisibility", enabled: false });
    assert.equal(page.setHidden(true), false);
    assert.equal(page.pageDocument.hidden, true);

    page.ports[0].receive({ action: "backgroundVisibility", enabled: true });
    page.ports[0].disconnect();
    assert.equal(page.pageDocument.visibilityState, "hidden");
    page.runTimer(250);
    page.ports[0].receive({ action: "backgroundVisibility", enabled: true });
    assert.equal(page.setHidden(true), false);

    const desktop = fixture({ url: "https://www.youtube.com/watch?v=aqz-KE-bpKQ" });
    desktop.ports[0].receive({ action: "backgroundVisibility", enabled: true });
    assert.equal(desktop.setHidden(true), false);
    assert.equal(desktop.pageDocument.visibilityState, undefined);
});

test("a lost port reconnects with a bounded retry budget and only one listener after page restore", () => {
    const page = fixture();
    for (const [index, delay] of [250, 500, 1000].entries()) {
        page.ports[index].disconnect();
        page.runTimer(delay);
    }
    page.ports[3].disconnect();
    assert.equal(page.hasTimer(2000), false);
    page.fire("pagehide");
    page.fire("pageshow");
    page.fire("pageshow");
    assert.equal(page.ports.length, 5);
});

test("a late command completion cannot acknowledge on a replacement port", async () => {
    let finishPlay;
    const page = fixture({
        video: { paused: true, currentSrc: "media", play: () => new Promise((resolve) => { finishPlay = resolve; }) },
    });
    page.ports[0].receive({ action: "play", request: 7 });
    page.ports[0].disconnect();
    page.runTimer(250);
    finishPlay();
    await tick();
    assert.equal(page.ports[0].messages.length, 0);
    assert.equal(page.ports[1].messages.length, 0);
});

test("next suggestions return only a different YouTube video and acknowledge the request", async () => {
    const next = home + "watch?v=eRsGyueVLvQ";
    const page = fixture({ suggestions: [
        { href: "https://untrusted.test/watch?v=eRsGyueVLvQ" }, { href: watch }, { href: next },
    ] });
    page.ports[0].receive({ action: "next", request: 17 });
    await tick();
    const [reply] = page.ports[0].messages;
    assert.equal(reply.nextUrl, next);
    assert.equal(reply.pageUrl, watch);
    assert.equal(reply.request, 17);
});

test("a timed-out click falls back once and cannot also fall back on a late rejection", async () => {
    let reply;
    const page = fixture({ url: home, send: () => new Promise((resolve) => { reply = resolve; }) });
    page.click(watch);
    page.runTimer(1500);
    reply(false);
    await tick();
    assert.deepEqual(page.navigations, [watch]);
});

test("a click that outlives its page cannot navigate the new page", async () => {
    let reply;
    const page = fixture({ url: home, send: () => new Promise((resolve) => { reply = resolve; }) });
    page.click(watch);
    page.location.href = home + "results?search_query=test";
    reply(false);
    await tick();
    assert.deepEqual(page.navigations, []);
});

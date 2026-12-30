// Runs the page script in a node:vm context with a stubbed document, storage and fetch.
import { readFileSync } from "node:fs";
import vm from "node:vm";

const SOURCE = readFileSync(new URL("../../main/resources/static/app.js", import.meta.url), "utf8");

export const SUPABASE = "https://s.supabase.co";
export const A = "11111111-1111-4111-8111-111111111111";
export const B = "22222222-2222-4222-8222-222222222222";
export const NEXT = "/pronunciation-fixes/next";
export const REVIEW = "/pronunciation-fixes/1/review";
export const DOWN = "the server could not be reached";
export const UNREAD = "the page could not read the answer";
export const OTHER_ACCOUNT = "another account signed in on this browser. Reload the page.";

export const session = (changes) =>
  ({ account: A, accessToken: "a", refreshToken: "r", expiresAt: Date.now() + 3600_000, ...changes });
export const expired = (changes) => session({ expiresAt: 0, ...changes });
// The same account after another tab renewed it.
export const newer = () => session({ accessToken: "b", refreshToken: "newer" });
export const theirs = (changes) => ({ ...newer(), account: B, ...changes });

export const ME = [200, { role: "volunteer" }];
export const NO_SENTENCES = [200, []];
export const ONE_SENTENCE = [200, [{ index: 1, text: "av" }]];
export const FRESH = [200, { access_token: "a2", refresh_token: "r2", expires_in: 3600, user: { id: A } }];
export const suggestion = (id, written, say) => [200, { id, written, say, sayKind: "respelling", note: null }];
export const FIRST = suggestion("1", "av", "aw");

const HIDDEN_AT_START = ["sign-in", "fix", "who", "review"];

function fakeElement(id, log, find) {
  let text = "";
  let hidden = HIDDEN_AT_START.includes(id);
  return {
    listeners: {},
    value: "",
    get textContent() { return text; },
    set textContent(value) {
      text = String(value);
      if (id === "status") log.push(`say:${text}`);
    },
    get hidden() { return hidden; },
    set hidden(value) {
      hidden = value;
      if (id === "sign-in" && !value) log.push("sign-in");
    },
    addEventListener(type, listener) { this.listeners[type] = listener; },
    setAttribute() {},
    focus() {},
    contains: () => false,
    closest: () => find(`${id}-parent`),
    play: async () => {},
  };
}

function fakeElements(log) {
  const elements = new Map();
  const find = (id) => {
    if (!elements.has(id)) elements.set(id, fakeElement(id, log, find));
    return elements.get(id);
  };
  return find;
}

const fakeDocument = (element, routes) => ({
  getElementById: element,
  querySelector: (selector) => {
    const name = /^meta\[name="(.+)"\]$/.exec(selector)?.[1];
    const meta = routes.meta ?? { "supabase-url": SUPABASE, "supabase-publishable-key": "k" };
    return name in meta ? { content: meta[name] } : null;
  },
});

function fakeStorage(initial) {
  let saved = initial === null ? null : JSON.stringify(initial);
  return {
    getItem: () => saved,
    setItem: (_, value) => { saved = value; },
    removeItem: () => { saved = null; },
  };
}

// Errors come from the page's realm, so that instanceof works in the page as in a browser.
function answer(context, result) {
  const PageTypeError = vm.runInContext("TypeError", context);
  if (result === "offline") throw new PageTypeError("fetch failed");
  const [status, body] = result;
  const read = async (value) => {
    if (body === "cut") throw new PageTypeError("network error");
    return value();
  };
  const reply = {
    status,
    ok: status >= 200 && status < 300,
    json: () => read(() => (typeof body === "string" ? vm.runInContext("JSON.parse", context)(body) : body)),
    blob: () => read(() => ({})),
    clone: () => reply,
  };
  return reply;
}

function browser(routes, stored) {
  const log = [];
  const errors = [];
  const calls = [];
  const element = fakeElements(log);
  const storage = fakeStorage(stored);
  const context = vm.createContext({
    console: { error: (error) => errors.push(error) },
    document: fakeDocument(element, routes),
    localStorage: storage,
    location: { hash: "", pathname: "/", origin: "http://x" },
    history: { replaceState() {} },
    URLSearchParams,
    URL: { createObjectURL: () => "blob:x", revokeObjectURL() {} },
    fetch: async (url, init) => {
      calls.push([url, init]);
      let result = routes[url.startsWith(`${SUPABASE}/`) ? "supabase" : url];
      if (typeof result === "function") result = await result();
      return answer(context, result);
    },
  });
  return { routes, log, errors, calls, element, storage, context };
}

const submitSuggestion = (form) => form.listeners.submit({
  preventDefault() {},
  target: { reset: () => { form.wasReset = true; } },
});

/**
 * A route is "offline", a function returning a route, or [status, body]. A string body is parsed as JSON by the page,
 * and the body "cut" breaks off while the page reads it.
 */
export function page(routes, stored = session()) {
  const { storage, ...parts } = browser(routes, stored);
  const { element, calls, context } = parts;
  return {
    ...parts,
    run: () => vm.runInContext(`(async () => {${SOURCE}\n})()`, context),
    store: (value) => (value === null ? storage.removeItem() : storage.setItem("", JSON.stringify(value))),
    stored: () => JSON.parse(storage.getItem()),
    status: () => element("status").textContent,
    signInShown: () => !element("sign-in").hidden,
    press: (id) => element(id).listeners.click(),
    submit: () => submitSuggestion(element("suggest-form")),
    wasReset: () => element("suggest-form").wasReset ?? false,
    sent: (path) => calls.filter(([url]) => url === path).length,
    ownRequests: () => calls.filter(([url]) => !url.startsWith(`${SUPABASE}/`)).map(([url]) => url),
  };
}

export async function load(routes, stored, hash) {
  const p = page(routes, stored);
  if (hash) p.context.location.hash = hash;
  await p.run();
  return p;
}

/** A signed-in page with one suggestion waiting and none shown. */
export const ready = () => load({ "/me": ME, "/listening/sentences": NO_SENTENCES, [NEXT]: FIRST });

/** A signed-in page with one sentence, after "next" showed the suggestion. */
export async function reviewing() {
  const p = await load({ "/me": ME, "/listening/sentences": ONE_SENTENCE, [NEXT]: FIRST });
  await p.press("next");
  return p;
}

export const tick = () => new Promise(setImmediate);

/** A route that stays pending until the test releases it. */
export function held() {
  const releases = [];
  return {
    route: () => new Promise((resolve) => { releases.push(resolve); }),
    release: (result) => releases.forEach((release) => release(result)),
  };
}

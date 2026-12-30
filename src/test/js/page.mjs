// Runs the page script in a node:vm context with a stubbed document, storage and fetch.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { afterEach } from "node:test";
import vm from "node:vm";

const SOURCE = readFileSync(new URL("../../main/resources/static/app.js", import.meta.url), "utf8");
const STORE = "werger.session";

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

export const HIDDEN_AT_START = [
  "sign-in", "fix", "listen", "retry", "words", "suggest", "review", "account", "delete-confirm", "who", "sign-out",
  "hand-rules", "hand-rules-empty",
];

// The page catches a failed fetch, so only a hook can fail the test that made an unstubbed request.
const unstubbed = [];
afterEach(() => assert.deepEqual(unstubbed.splice(0), [], "requests without a route"));

function textProperty(id, log) {
  let text = "";
  return {
    get: () => text,
    set: (value) => {
      text = String(value);
      if (id === "status") log.push(`say:${text}`);
    },
  };
}

function hiddenProperty(id, log) {
  let hidden = HIDDEN_AT_START.includes(id);
  return {
    get: () => hidden,
    set: (value) => {
      hidden = value;
      if (id === "sign-in" && !value) log.push("sign-in");
    },
  };
}

function fakeElement(id, log, find, focus) {
  const element = {
    listeners: {},
    value: "",
    attributes: {},
    children: [],
    addEventListener(type, listener) { this.listeners[type] = listener; },
    setAttribute(name, value) { this.attributes[name] = value; },
    append(...added) {
      for (const child of added) child.parent = this;
      this.children.push(...added);
    },
    remove() { this.parent.children.splice(this.parent.children.indexOf(this), 1); },
    focus() { focus.last = this; },
    contains(node) { return node === this || this.children.some((child) => child.contains(node)); },
    closest: () => find(`${id}-parent`),
    play: async () => {},
  };
  return Object.defineProperties(element, { textContent: textProperty(id, log), hidden: hiddenProperty(id, log) });
}

function fakeElements(log, focus) {
  const elements = new Map();
  const find = (id) => {
    if (!elements.has(id)) elements.set(id, fakeElement(id, log, find, focus));
    return elements.get(id);
  };
  return find;
}

const fakeDocument = (element, routes, create, focus) => ({
  get activeElement() { return focus.last; },
  set activeElement(element) { focus.last = element; },
  getElementById: element,
  createElement: create,
  querySelector: (selector) => {
    const name = /^meta\[name="(.+)"\]$/.exec(selector)?.[1];
    const meta = routes.meta ?? { "supabase-url": SUPABASE, "supabase-publishable-key": "k" };
    return name in meta ? { content: meta[name] } : null;
  },
});

function fakeStorage(initial) {
  const items = new Map(initial === null ? [] : [[STORE, JSON.stringify(initial)]]);
  return {
    getItem: (key) => items.get(key) ?? null,
    setItem: (key, value) => { items.set(key, value); },
    removeItem: (key) => { items.delete(key); },
  };
}

// Errors come from the page's realm, so that instanceof works in the page as in a browser.
const pageTypeError = (context, message) => new (vm.runInContext("TypeError", context))(message);

// As in a browser, a body is read at most once.
function bodyOf(context, body) {
  let used = false;
  const assertUnread = () => {
    if (used) throw pageTypeError(context, "body already read");
  };
  const read = async (value) => {
    assertUnread();
    used = true;
    if (body === "cut") throw pageTypeError(context, "network error");
    return value();
  };
  return { assertUnread, read };
}

const parsed = (context, body) => (typeof body === "string" ? vm.runInContext("JSON.parse", context)(body) : body);

function reply(context, status, body) {
  const { assertUnread, read } = bodyOf(context, body);
  return {
    status,
    ok: status >= 200 && status < 300,
    json: () => read(() => parsed(context, body)),
    blob: () => read(() => ({})),
    clone: () => {
      assertUnread();
      return reply(context, status, body);
    },
  };
}

function routeFor(routes, url) {
  const key = url.startsWith(`${SUPABASE}/`) ? "supabase" : url;
  if (!Object.hasOwn(routes, key)) unstubbed.push(url);
  return routes[key];
}

const fakeFetch = (routes, calls, context) => async (url, init) => {
  calls.push([url, init]);
  let result = routeFor(routes, url);
  if (typeof result === "function") result = await result();
  if (result === "offline") throw pageTypeError(context, "fetch failed");
  return reply(context, ...result);
};

const pageGlobals = (element, create, routes, storage, errors, focus) => ({
  console: { error: (error) => errors.push(error) },
  document: fakeDocument(element, routes, create, focus),
  localStorage: storage,
  location: { hash: "", pathname: "/", origin: "http://x" },
  history: { replaceState() {} },
  URLSearchParams,
  URL: { createObjectURL: () => "blob:x", revokeObjectURL() {} },
});

function browser(routes, stored) {
  const log = [];
  const errors = [];
  const calls = [];
  const focus = {};
  const element = fakeElements(log, focus);
  const create = (tag) => fakeElement(tag, log, element, focus);
  const storage = fakeStorage(stored);
  const context = vm.createContext(pageGlobals(element, create, routes, storage, errors, focus));
  context.fetch = fakeFetch(routes, calls, context);
  return { routes, log, errors, calls, element, storage, context, focused: () => focus.last };
}

const savedSession = (storage) => ({
  store: (value) => (value === null ? storage.removeItem(STORE) : storage.setItem(STORE, JSON.stringify(value))),
  stored: () => JSON.parse(storage.getItem(STORE)),
});

const submitSuggestion = (form) => form.listeners.submit({
  preventDefault() {},
  target: { reset: () => { form.wasReset = true; } },
});

const controls = (element) => ({
  status: () => element("status").textContent,
  signInShown: () => !element("sign-in").hidden,
  press: (id) => element(id).listeners.click(),
  submit: () => submitSuggestion(element("suggest-form")),
  wasReset: () => element("suggest-form").wasReset ?? false,
});

const requests = (calls) => ({
  sent: (path) => calls.filter(([url]) => url === path).length,
  ownRequests: () => calls.filter(([url]) => !url.startsWith(`${SUPABASE}/`)).map(([url]) => url),
});

/**
 * A route is "offline", a function returning a route, or [status, body]. A string body is parsed as JSON by the page,
 * and the body "cut" breaks off while the page reads it.
 */
export function page(routes, stored = session()) {
  const { storage, ...parts } = browser(routes, stored);
  return {
    ...parts,
    run: () => vm.runInContext(`(async () => {${SOURCE}\n})()`, parts.context),
    ...savedSession(storage),
    ...controls(parts.element),
    ...requests(parts.calls),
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

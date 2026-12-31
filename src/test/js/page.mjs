// Runs the page script in a node:vm context with a stubbed document, storage and fetch.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { afterEach } from "node:test";
import vm from "node:vm";
import * as volunteerModule from "../../main/resources/static/volunteer.js";

// Node links volunteer.js itself; a vm context has no modules, so the import line goes and the loader is stubbed.
const SOURCE = readFileSync(new URL("../../main/resources/static/app.js", import.meta.url), "utf8")
  .replace(/^import \{[^}]*\} from "\.\/volunteer\.js";$/m, "")
  .replace(/\bimport\((?=")/g, "importModule(");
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
  "hand-rules", "hand-rules-empty", "language", "sounds", "spelling", "review-entries", "language-current",
  "module-missing", "terms-step", "terms-close", "terms-change", "language-step", "language-change",
  "voice-step", "voice-form", "voice-none", "accent-notice",
  "sound-content", "spelling-content", "audio-note", "check-note", "table-problem", "sound-none", "sound-cancel",
  "sound-problem", "spelling-cancel", "spelling-problem", "sound-changes", "spelling-changes", "said-filled",
  "entry-speakers-only", "entry-next", "entry-under-review", "entry-consonant", "invite", "invite-manual", "notices",
];

// A signed-in page asks for these; a test about the first visit or the entries replaces them.
const FIRST_VISIT = {
  "/volunteer/terms": [204, ""], "/languages": [200, []],
  "/languages/kmr/entries": [200, []], "/languages/zza/entries": [200, []],
};

// Stands in for eDeng's module: every sound is one the voice has.
const fakeEdeng = {
  default: async () => {},
  map_to: (phonemes) => JSON.stringify({ phonemes: JSON.parse(phonemes), approximate: [] }),
};

// The page catches a failed fetch, so only a hook can fail the test that made an unstubbed request.
const unstubbed = [];
afterEach(() => assert.deepEqual(unstubbed.splice(0), [], "requests without a route"));

// As in a browser, the text of an element is that of its children, and setting it removes them.
function textProperty(id, log, children) {
  let text = "";
  return {
    get: () => (children.length ? children.map((child) => child.textContent).join("") : text),
    set: (value) => {
      children.length = 0;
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

const MARKUP = readFileSync(new URL("../../main/resources/page/index.html", import.meta.url), "utf8");
const VOID_TAGS = new Set(["input", "meta", "link", "br"]);

/** Of each element with an id in the page, the id of the nearest element around it that has one. */
function markupParents() {
  const [parents, open] = [new Map(), []];
  for (const [, closing, tag, attributes] of MARKUP.matchAll(/<(\/?)([a-z][a-z0-9]*)((?:[^>"]|"[^"]*")*)>/g)) {
    if (closing) {
      open.pop();
      continue;
    }
    const id = /\sid="([^"]+)"/.exec(attributes)?.[1];
    if (id) parents.set(id, open.findLast(Boolean));
    if (!VOID_TAGS.has(tag)) open.push(id);
  }
  return parents;
}

const MARKUP_PARENTS = markupParents();

/** Whether the element or one around it is hidden; what a script appended is around it before the markup. */
function concealed(element, find) {
  if (element.hidden) return true;
  const around = element.parent ?? (MARKUP_PARENTS.get(element.id) && find(MARKUP_PARENTS.get(element.id)));
  return Boolean(around) && concealed(around, find);
}

function fakeElement(id, log, find, focus) {
  const element = {
    id,
    listeners: {},
    value: "",
    attributes: {},
    children: [],
    addEventListener(type, listener) { this.listeners[type] = listener; },
    setAttribute(name, value) { this.attributes[name] = value; },
    append(...added) {
      const nodes = added.map((child) => (typeof child === "string" ? textNode(child) : child));
      for (const child of nodes) child.parent = this;
      this.children.push(...nodes);
    },
    remove() { this.parent.children.splice(this.parent.children.indexOf(this), 1); },
    replaceChildren(...added) {
      this.children.length = 0;
      this.append(...added);
    },
    removeAttribute(name) {
      delete this.attributes[name];
      delete this[name];
    },
    pause() { this.paused = true; },
    select() { this.selected = true; },
    load() {},
    focus() { if (!concealed(this, find)) focus.last = this; },
    contains(node) { return node === this || this.children.some((child) => child.contains(node)); },
    closest: () => find(`${id}-parent`),
    play: async () => {},
  };
  const textContent = textProperty(id, log, element.children);
  return Object.defineProperties(element, { textContent, hidden: hiddenProperty(id, log) });
}

const textNode = (textContent) => ({ textContent, children: [], listeners: {}, contains: () => false });

// The elements of the page that the page asks whether they hold the focus.
const PANELS = {
  "entry-under-review": ["entry-title", "entry-listen", "entry-comment", "entry-approve", "entry-reject"],
};

function fakeElements(log, focus) {
  const elements = new Map();
  const find = (id) => {
    if (!elements.has(id)) {
      elements.set(id, fakeElement(id, log, find, focus));
      elements.get(id).append(...(PANELS[id] ?? []).map(find));
    }
    return elements.get(id);
  };
  return find;
}

// The fake page makes any element it is asked for, so only a hook can fail a lookup that the real page cannot answer.
const PAGE_IDS = new Set(MARKUP.matchAll(/\sid="([^"]+)"/g).map(([, id]) => id));
const unknownIds = new Set();
afterEach(() => {
  const unknown = [...unknownIds];
  unknownIds.clear();
  assert.deepEqual(unknown, [], "ids that page/index.html does not have");
});

const lookUp = (element) => (id) => {
  if (!PAGE_IDS.has(id)) unknownIds.add(id);
  return element(id);
};

const fakeDocument = (element, routes, create, focus) => ({
  get activeElement() { return focus.last; },
  set activeElement(element) { focus.last = element; },
  getElementById: lookUp(element),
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
    text: () => read(() => body),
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
  if (typeof result === "function") result = await result(init);
  if (result === "offline") throw pageTypeError(context, "fetch failed");
  return reply(context, ...listing(url, result));
};

// Keeps the feature's instance, so that a test can ask it what a later slice would.
const recording = (made) => ({
  ...volunteerModule,
  createVolunteer: (deps) => {
    made.volunteer = volunteerModule.createVolunteer(deps);
    return made.volunteer;
  },
});

const pageLocation = () => ({ hash: "", search: "", pathname: "/", origin: "http://x" });

const pageUrl = (revoked) => ({ createObjectURL: () => "blob:x", revokeObjectURL: (url) => revoked.push(url) });

const pageGlobals = (parts) => {
  const { element, create, routes, storage, errors, focus, addresses, revoked, edeng, clipboard, made } = parts;
  return {
    ...recording(made),
    importModule: async (path) => edeng(path),
    console: { error: (error) => errors.push(error) },
    document: fakeDocument(element, routes, create, focus),
    localStorage: storage,
    location: pageLocation(),
    history: { replaceState: (state, title, address) => addresses.push(address) },
    URLSearchParams,
    setTimeout: (done) => setImmediate(done),
    URL: pageUrl(revoked),
    navigator: { clipboard },
  };
};

// Lets a route give only the listed voices; the server answers them inside an object.
const listing = (url, [status, body]) =>
  url.endsWith("/base-voices") && Array.isArray(body) ? [status, { voices: body }] : [status, body];

function browser(given, stored, { edeng = () => fakeEdeng, clipboard = { writeText: async () => {} } }) {
  const routes = { ...FIRST_VISIT, ...given };
  const [log, errors, calls, addresses, revoked, focus, made] = [[], [], [], [], [], {}, {}];
  const element = fakeElements(log, focus);
  const create = (tag) => fakeElement(tag, log, element, focus);
  const storage = fakeStorage(stored);
  const parts = { element, create, routes, storage, errors, focus, addresses, revoked, edeng, clipboard, made };
  const context = vm.createContext(pageGlobals(parts));
  context.fetch = fakeFetch(routes, calls, context);
  return { routes, log, errors, calls, element, storage, context, addresses, revoked, made, focused: () => focus.last };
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
  send: (form) => element(form).listeners.submit({ preventDefault() {} }),
  change: (id, value) => {
    element(id).value = value;
    return element(id).listeners.change?.();
  },
});

const requests = (calls) => ({
  sent: (path) => calls.filter(([url]) => url === path).length,
  ownRequests: () => calls.filter(([url]) => !url.startsWith(`${SUPABASE}/`)).map(([url]) => url),
});

/**
 * A route is "offline", a function returning a route, or [status, body]. A string body is parsed as JSON by the page,
 * and the body "cut" breaks off while the page reads it.
 */
export function page(routes, stored = session(), options = {}) {
  const { storage, ...parts } = browser(routes, stored, options);
  return {
    storage,
    ...parts,
    run: () => vm.runInContext(`(async () => {${SOURCE}\n})()`, parts.context),
    ...savedSession(storage),
    ...controls(parts.element),
    ...requests(parts.calls),
  };
}

export async function load(routes, stored, hash, options) {
  const p = page(routes, stored, options);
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

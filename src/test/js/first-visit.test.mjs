import assert from "node:assert/strict";
import { test } from "node:test";
import { A, DOWN, ME, NO_SENTENCES, held, load, newer, page, tick } from "./page.mjs";
import { soundEntry, spellingEntry } from "./entries.mjs";

const KEY = `werger.language.${A}`;
const TERMS = "/volunteer/terms";
const VOICES = "/languages/zza/base-voices";
const CHOICE = "/languages/zza/base-voice";
const SPEECH = "/languages/zza/speech";
const ENTRIES = "/languages/zza/entries";
const ACCEPTED = [200, { sources: "my family", credit: "none", creditText: null }];
const LANGUAGES = [200, [
  { code: "kmr", name: "Kurmanji", speaker: false },
  { code: "zza", name: "Zazaki", speaker: true },
]];
const voice = (key, selected, soundSet = ["a", "m", "i"]) =>
  ({ key, language: "tr", soundSet, shared: 2, total: 3, selected });
const VOICE_LIST = [200, [voice("first", true), voice("second", false)]];

const visit = (changes, options) =>
  load({ "/me": ME, "/listening/sentences": NO_SENTENCES, [TERMS]: ACCEPTED, "/languages": LANGUAGES,
    [VOICES]: VOICE_LIST, ...changes }, undefined, undefined, options);

/** A page where the volunteer chose Zazaki. */
async function chosen(changes, options) {
  const p = await visit(changes, options);
  p.element("language-choice").value = "zza";
  await p.send("language-form");
  return p;
}

const shown = (p) => ["terms-step", "language-step", "voice-step"].filter((id) => !p.element(id).hidden);
const rows = (p) => p.element("voice-list").children;
const radio = (p, at) => rows(p)[at].children[0].children[0];
const rowText = (p, at) => rows(p)[at].children[0].children[1].textContent;
const listen = (p, at) => rows(p)[at].children[1];
const sentBody = (p, path, method) =>
  JSON.parse(p.calls.filter(([url, init]) => url === path && init.method === method).at(-1)[1].body);
const count = (p, path, method) => p.calls.filter(([url, init]) => url === path && init.method === method).length;

test("asks a new volunteer for the terms first", async () => {
  const p = await visit({ [TERMS]: [204, ""] });
  assert.deepEqual(shown(p), ["terms-step"]);
  assert.equal(p.element("language").hidden, false);
  assert.deepEqual(p.log, []);
});

const entryFormsShown = (p) => ["sound-content", "spelling-content"].filter((id) => !p.element(id).hidden);

test("keeps the entry forms of a remembered language closed until the terms are saved", async () => {
  const p = page({ "/me": ME, "/listening/sentences": NO_SENTENCES, [TERMS]: [204, ""], "/languages": LANGUAGES,
    [VOICES]: VOICE_LIST });
  p.storage.setItem(KEY, "zza");
  await p.run();
  assert.deepEqual(entryFormsShown(p), []);
  assert.equal(p.element("language-current").hidden, false);
  await p.send("terms-form");
  assert.deepEqual(entryFormsShown(p), ["sound-content", "spelling-content"]);
});

test("keeps the entry forms open while accepted terms are changed", async () => {
  const p = await chosen({ [TERMS]: (init) => (init.method === "PUT" ? [204, ""] : ACCEPTED) });
  p.press("terms-change");
  assert.deepEqual(entryFormsShown(p), ["sound-content", "spelling-content"]);
  await p.send("terms-form");
  assert.deepEqual(entryFormsShown(p), ["sound-content", "spelling-content"]);
  assert.equal(p.sent(ENTRIES), 1);
});

test("saves the terms and goes on to the language", async () => {
  const p = await visit({ [TERMS]: (init) => (init.method === "PUT" ? [204, ""] : [204, ""]) });
  p.element("sources").value = "  my family ";
  p.element("credit").value = "alias";
  p.element("credit-text").value = "Zîn";
  await p.send("terms-form");
  assert.deepEqual(sentBody(p, TERMS, "PUT"), { sources: "  my family ", credit: "alias", creditText: "Zîn" });
  assert.deepEqual(shown(p), ["language-step"]);
  assert.equal(p.status(), "Terms saved.");
});

test("asks for a name only when the credit uses one", async () => {
  const p = await visit({ [TERMS]: [204, ""] });
  for (const [credit, hidden] of [["named", false], ["none", true], ["alias", false]]) {
    p.change("credit", credit);
    assert.equal(p.element("credit-name").hidden, hidden, credit);
    assert.equal(p.element("credit-text").required, !hidden, credit);
  }
});

test("sends no name when the volunteer wants no credit", async () => {
  const p = await visit({ [TERMS]: [204, ""] });
  p.element("sources").value = "x";
  p.element("credit").value = "none";
  p.element("credit-text").value = "left over";
  await p.send("terms-form");
  assert.equal(sentBody(p, TERMS, "PUT").creditText, null);
});

for (const [name, answer, message] of [
  ["refuses them", [422, { detail: "name your sources" }],
    "Not saved: name your sources. Change the terms and save them again."],
  ["answers 500", [500, { detail: "database is down" }],
    "It is not clear if it was saved: database is down. You can try again."],
  ["cannot be reached", "offline", `It is not clear if it was saved: ${DOWN}. You can try again.`],
]) {
  test(`stays on the terms when the server ${name}`, async () => {
    const p = await visit({ [TERMS]: [204, ""] });
    p.routes[TERMS] = answer;
    await p.send("terms-form");
    assert.equal(p.status(), message);
    assert.deepEqual(shown(p), ["terms-step"]);
  });
}

test("shows the accepted terms again on request", async () => {
  const p = await visit({ [TERMS]: [200, { sources: "my family", credit: "named", creditText: "Zîn" }] });
  assert.deepEqual(shown(p), ["language-step"]);
  p.press("terms-change");
  assert.deepEqual(shown(p), ["terms-step"]);
  assert.equal(p.element("sources").value, "my family");
  assert.equal(p.element("credit").value, "named");
  assert.equal(p.element("credit-text").value, "Zîn");
  assert.equal(p.element("credit-name").hidden, false);
  p.press("terms-close");
  assert.deepEqual(shown(p), ["language-step"]);
});

test("lists the languages the volunteer speaks first", async () => {
  const p = await visit();
  const options = p.element("language-choice").children;
  assert.deepEqual(options.map((option) => option.value), ["zza", "kmr"]);
  assert.equal(options[0].textContent, "Zazaki (zza), you speak it");
  assert.equal(options[1].textContent, "Kurmanji (kmr)");
});

test("remembers the chosen language for this account", async () => {
  const p = await chosen();
  assert.equal(p.storage.getItem(KEY), "zza");
  assert.deepEqual(shown(p), ["voice-step"]);
  assert.equal(p.element("language-current").textContent, "Your language: Zazaki (zza)");
  p.press("language-change");
  assert.deepEqual(shown(p), ["language-step"]);
});

test("lets each language name set its own direction", async () => {
  const p = await chosen();
  const [name] = p.element("language-current").children.filter((child) => child.attributes);
  assert.deepEqual([name.id, name.textContent, name.attributes.dir], ["bdi", "Zazaki", "auto"]);
  const options = p.element("language-choice").children;
  assert.deepEqual(options.map((option) => option.attributes.dir), ["auto", "auto"]);
});

test("goes to the remembered language without asking", async () => {
  const p = await visit({}, {});
  p.storage.setItem(KEY, "zza");
  await p.run();
  assert.deepEqual(shown(p), ["voice-step"]);
});

test("ignores a remembered language that the list lacks", async () => {
  const p = await visit();
  p.storage.setItem(KEY, "xxx");
  await p.run();
  assert.deepEqual(shown(p), ["language-step"]);
});

test("adds a language and chooses it", async () => {
  const p = await visit({ "/languages": (init) => (init.method === "POST" ? [201, {}] : LANGUAGES) });
  p.element("new-code").value = "zza";
  p.element("new-name").value = "Zazaki";
  await p.send("add-language-form");
  assert.deepEqual(sentBody(p, "/languages", "POST"), { code: "zza", name: "Zazaki" });
  assert.equal(p.storage.getItem(KEY), "zza");
  assert.deepEqual(shown(p), ["voice-step"]);
  assert.equal(p.status(), "Added Zazaki.");
});

test("keeps a language that was chosen while another one was added", async () => {
  const slow = held();
  const p = await visit({ "/languages": (init) => (init.method === "POST" ? slow.route() : LANGUAGES),
    "/languages/kmr/base-voices": VOICE_LIST, "/languages/kmr/entries": [200, []] });
  p.element("new-code").value = "zza";
  p.element("new-name").value = "Zazaki";
  const adding = p.send("add-language-form");
  await tick();
  p.element("language-choice").value = "kmr";
  await p.send("language-form");
  slow.release([201, {}]);
  await adding;
  assert.equal(p.storage.getItem(KEY), "kmr");
  assert.equal(p.element("language-choice").value, "kmr");
  assert.equal(p.element("new-code").value, "");
  assert.equal(p.status(), "Added Zazaki.");
});

test("names what to do when the code is already in use", async () => {
  const p = await visit({ "/languages": (init) => (init.method === "POST"
    ? [409, { error: "language-exists", detail: "this code is already in use" }] : LANGUAGES) });
  await p.send("add-language-form");
  assert.equal(p.status(), "Not saved: this code is already in use. Choose it in the list, or use another code.");
});

test("lists each voice with its language and shared sounds and marks the selected one", async () => {
  const p = await chosen();
  assert.equal(rowText(p, 0), "first: tr voice, shares 2 of 3 sounds");
  assert.equal(radio(p, 0).checked, true);
  assert.equal(radio(p, 1).checked, false);
  assert.equal(listen(p, 1).attributes["aria-label"], "Listen to second");
  assert.equal(p.element("accent-notice").hidden, false);
  assert.equal(p.element("voice-form").hidden, false);
});

test("says what an empty voice list means", async () => {
  const p = await chosen({ [VOICES]: [200, []] });
  assert.equal(p.element("voice-none").textContent,
    "No voice is installed, so there is no audio. You can still enter and save your sounds and spellings.");
  assert.equal(p.element("voice-none").hidden, false);
  assert.equal(p.element("voice-form").hidden, true);
  assert.equal(p.element("accent-notice").hidden, true);
});

test("says what a list without a selected voice means", async () => {
  const p = await chosen({ [VOICES]: [200, [voice("first", false)]] });
  assert.equal(p.element("voice-none").textContent, "No voice is chosen for this language yet. Choose one below.");
});

const unavailable = (...voices) => [200, { voices, unavailable: "gone" }];
const GONE = "The chosen voice gone cannot be loaded now. The choice is kept. Choosing another voice replaces it.";

for (const [name, voices] of [["a list without it", [voice("first", false)]], ["an empty list", []]]) {
  test(`names the stored voice that cannot be loaded, with ${name}`, async () => {
    const p = await chosen({ [VOICES]: unavailable(...voices) });
    assert.equal(p.element("voice-none").textContent, GONE);
    assert.equal(p.element("voice-none").hidden, false);
    assert.equal(p.element("audio-note").textContent,
      "Listening is not available: the chosen voice cannot be loaded now. Your entries can still be saved.");
  });
}

for (const [name, answer] of [
  ["the server stores", [204, ""]],
  ["holds for this visit only", [403, { error: "not-a-speaker", detail: "only a speaker may do this" }]],
]) {
  test(`stops naming the unloadable voice after a choice that ${name}`, async () => {
    const p = await chosen({ [VOICES]: unavailable(voice("first", false)), [CHOICE]: answer });
    radio(p, 0).checked = true;
    await p.send("voice-form");
    assert.equal(p.element("voice-none").hidden, true);
    assert.equal(p.element("audio-note").hidden, true);
  });
}

/** A page whose choice of the first voice waits for `release` while the list `again` is loaded for the language. */
async function choiceDuringReload(again) {
  const slow = held();
  const p = await chosen({ [VOICES]: unavailable(voice("first", false)), [CHOICE]: slow.route,
    "/languages/kmr/base-voices": [200, []], "/languages/kmr/entries": [200, []] });
  radio(p, 0).checked = true;
  const pending = p.send("voice-form");
  await tick();
  await switchLanguage(p, "kmr");
  p.routes[VOICES] = again;
  const switched = switchLanguage(p, "zza");
  await tick();
  const release = async () => {
    slow.release([204, ""]);
    await pending;
  };
  return { p, switched, release };
}

for (const [name, again] of [
  ["", unavailable()],
  [" and selects another", [200, [voice("second", true)]]],
]) {
  test(`names the voice just stored when the list loaded again does not have it${name}`, async () => {
    const { p, switched, release } = await choiceDuringReload(again);
    await switched;
    await release();
    assert.equal(p.element("voice-none").textContent, GONE.replace("gone", "first"));
    assert.equal(p.element("voice-none").hidden, false);
  });
}

test("does not call the voice just stored unloadable while the list still loads", async () => {
  const list = held();
  const { p, switched, release } = await choiceDuringReload(list.route);
  await release();
  assert.equal(p.element("voice-none").hidden, true);
  p.element("spelling-sounds").value = "q";
  await p.element("spelling-listen").listeners.click();
  assert.match(p.status(), /^No audio: /);
  assert.doesNotMatch(p.status(), /cannot be loaded/);
  list.release([200, { voices: [voice("first", true)] }]);
  await switched;
  assert.equal(p.element("voice-none").hidden, true);
  assert.equal(p.element("audio-note").hidden, true);
});

test("says why the voices are missing", async () => {
  const p = await chosen({ [VOICES]: [503, { detail: "the engine is off" }] });
  assert.equal(p.status(), "Voices not loaded: the engine is off. Reload the page to try again.");
});

test("stores the voice the volunteer picks", async () => {
  const p = await chosen({ [CHOICE]: [204, ""] });
  radio(p, 0).checked = false;
  radio(p, 1).checked = true;
  await p.send("voice-form");
  assert.deepEqual(sentBody(p, CHOICE, "PUT"), { key: "second" });
  assert.equal(p.status(), "Voice second chosen.");
  assert.equal(p.made.volunteer.voice().key, "second");
});

test("uses the choice for this visit when the volunteer is no speaker yet", async () => {
  const p = await chosen({ [CHOICE]: [403, { error: "not-a-speaker", detail: "only a speaker may do this" }] });
  radio(p, 0).checked = false;
  radio(p, 1).checked = true;
  await p.send("voice-form");
  assert.equal(p.status(), "Voice second is used for this visit only: only a speaker may do this. "
    + "To store it, ask a speaker of this language for an invitation link.");
  assert.equal(p.made.volunteer.voice().key, "second");
  p.press("language-change");
  await p.send("language-form");
  assert.equal(radio(p, 1).checked, true);
});

for (const [name, answer] of [
  ["the server stores", [204, ""]],
  ["holds for this visit only", [403, { error: "not-a-speaker", detail: "only a speaker may do this" }]],
]) {
  test(`stops saying that no voice is chosen after a choice that ${name}`, async () => {
    const p = await chosen({ [VOICES]: [200, [voice("first", false)]], [CHOICE]: answer });
    assert.equal(p.element("voice-none").hidden, false);
    radio(p, 0).checked = true;
    await p.send("voice-form");
    assert.equal(p.element("voice-none").hidden, true);
  });
}

test("keeps saying that no voice is chosen after a choice the server refuses", async () => {
  const p = await chosen({ [VOICES]: [200, [voice("first", false)]], [CHOICE]: [422, { detail: "unknown voice" }] });
  radio(p, 0).checked = true;
  await p.send("voice-form");
  assert.equal(p.element("voice-none").hidden, false);
});

/** Puts the focus on `id`, a control inside `step`, as the page's markup nests them. */
function focusInside(p, step, id) {
  p.element(step).append(p.element(id));
  p.element(id).focus();
}

const assertFocus = (p, id) => {
  assert.equal(p.focused(), p.element(id));
  assert.equal(p.element(id).attributes.tabindex, "-1");
};

test("moves the focus from the saved terms to the next step", async () => {
  const p = await visit({ [TERMS]: [204, ""] });
  focusInside(p, "terms-step", "terms-save");
  await p.send("terms-form");
  assertFocus(p, "language-legend");
});

test("moves the focus to the terms on request, and back when they close", async () => {
  const p = await visit();
  p.element("terms-change").focus();
  p.press("terms-change");
  assertFocus(p, "terms-legend");
  focusInside(p, "terms-step", "terms-close");
  p.press("terms-close");
  assertFocus(p, "language-legend");
});

test("moves the focus to the voices after a language choice, and back on request", async () => {
  const p = await visit();
  focusInside(p, "language-step", "language-choice");
  await p.send("language-form");
  assertFocus(p, "voice-legend");
  p.element("language-change").focus();
  p.press("language-change");
  assertFocus(p, "language-legend");
});

test("moves the focus to the voices after an added language", async () => {
  const p = await visit({ "/languages": (init) => (init.method === "POST" ? [201, {}] : LANGUAGES) });
  p.element("new-code").value = "zza";
  focusInside(p, "add-language-form", "language-add");
  await p.send("add-language-form");
  assertFocus(p, "voice-legend");
});

test("leaves the focus on a control that stays", async () => {
  const p = await visit({ [TERMS]: [204, ""] });
  p.element("sign-out").focus();
  await p.send("terms-form");
  assert.equal(p.focused(), p.element("sign-out"));
});

const TWO_SOUNDS = [200, [
  soundEntry("1", "x", { status: "approved" }),
  spellingEntry("2", "yx", ["ˈy", "x"]),
  soundEntry("3", "z", { status: "rejected" }),
]];

test("names no missing sound when the volunteer signed out as the audio started", async () => {
  const edeng = () => ({
    default: async () => {},
    map_to: (phonemes) => {
      if (phonemes === '["x"]') throw "no features for x";
      return JSON.stringify({ phonemes: JSON.parse(phonemes), approximate: [] });
    },
  });
  const p = await chosen({ [ENTRIES]: TWO_SOUNDS, [SPEECH]: [200, ""] }, { edeng });
  let start;
  p.element("player").play = () => new Promise((resolve) => {
    start = resolve;
  });
  const pending = listen(p, 0).listeners.click();
  await tick();
  p.press("sign-out");
  start();
  await pending;
  assert.equal(p.status(), "Signed out.");
});

test("plays the language's own sounds in the listened voice and stores nothing", async () => {
  const p = await chosen({ [ENTRIES]: TWO_SOUNDS, [SPEECH]: [200, ""] });
  await listen(p, 1).listeners.click();
  assert.deepEqual(sentBody(p, SPEECH, "POST"), { phonemes: ["x", " ", "y"], voice: "second" });
  assert.equal(count(p, CHOICE, "PUT"), 0);
  assert.equal(p.element("player").src, "blob:x");
});

test("plays a, m and i when the language has no sounds", async () => {
  const p = await chosen({ [ENTRIES]: [200, []], [SPEECH]: [200, ""] });
  await listen(p, 0).listeners.click();
  assert.deepEqual(sentBody(p, SPEECH, "POST").phonemes, ["a", " ", "m", " ", "i"]);
});

test("names a sound that has no nearest sound", async () => {
  const edeng = () => ({
    default: async () => {},
    map_to: (phonemes) => {
      if (phonemes === '["x"]') throw "no features for x";
      return JSON.stringify({ phonemes: JSON.parse(phonemes), approximate: [] });
    },
  });
  const p = await chosen({ [ENTRIES]: TWO_SOUNDS, [SPEECH]: [200, ""] }, { edeng });
  await listen(p, 0).listeners.click();
  assert.deepEqual(sentBody(p, SPEECH, "POST").phonemes, ["y"]);
  assert.equal(p.status(), "Not played: no features for x.");
});

test("says so when the sound module does not load, and still saves", async () => {
  const edeng = () => { throw new Error("download failed"); };
  const p = await chosen({ [CHOICE]: [204, ""], [ENTRIES]: [200, []] }, { edeng });
  assert.equal(p.element("module-missing").hidden, false);
  await listen(p, 0).listeners.click();
  assert.equal(p.status(), "No audio: the sound module did not load. Reload the page to try again.");
  await p.send("voice-form");
  assert.equal(p.status(), "Voice first chosen.");
});

const MODULE_NOTICE = "Listening to voices, sounds and spellings and checking your entries are not available: "
  + "the sound module did not load. Your entries can still be saved. Reload the page to try again.";

/** A module load that ends when the test says so. */
function slowModule() {
  const slow = {};
  slow.edeng = () => new Promise((resolve, reject) => Object.assign(slow, { resolve, reject }));
  return slow;
}

test("keeps what the page said when the module fails to load late, and adds the notice", async () => {
  const slow = slowModule();
  const p = page({ "/me": ME, "/listening/sentences": NO_SENTENCES, [TERMS]: ACCEPTED, "/languages": LANGUAGES },
    undefined, { edeng: slow.edeng });
  const running = p.run();
  await tick();
  p.element("status").textContent = "Invitation accepted.";
  slow.reject(new Error("download failed"));
  await running;
  assert.equal(p.status(), `Invitation accepted. ${MODULE_NOTICE}`);
  assert.equal(p.element("module-missing").textContent, MODULE_NOTICE);
  assert.equal(p.element("module-missing").hidden, false);
});

test("asks for nothing when the module arrives for Listen after sign-out", async () => {
  const slow = slowModule();
  const p = page({ "/me": ME, "/listening/sentences": NO_SENTENCES, [TERMS]: ACCEPTED, "/languages": LANGUAGES,
    [VOICES]: VOICE_LIST }, undefined, { edeng: slow.edeng });
  const running = p.run();
  await tick();
  p.element("language-choice").value = "zza";
  await p.send("language-form");
  // The tables load the entries when the language is chosen.
  const asked = p.sent(ENTRIES);
  const pending = listen(p, 0).listeners.click();
  await tick();
  p.press("sign-out");
  slow.resolve({ default: async () => {}, map_to: () => "{}" });
  await Promise.all([pending, running]);
  assert.equal(p.status(), "Signed out.");
  assert.equal(p.sent(ENTRIES), asked);
  assert.equal(p.element("module-missing").hidden, true);
});

test("says that the language was added when the list then fails to load", async () => {
  const p = await visit();
  p.routes["/languages"] = (init) => (init.method === "POST" ? [201, {}] : [500, { detail: "database is down" }]);
  p.element("new-code").value = "zza";
  p.element("new-name").value = "Zazaki";
  await p.send("add-language-form");
  assert.equal(p.status(), "Added Zazaki. Languages not loaded: database is down. Reload the page to try again.");
});

test("clears the language line at sign-out", async () => {
  const p = await chosen();
  p.press("sign-out");
  assert.equal(p.element("language-current").textContent, "");
});

async function switchLanguage(p, code) {
  p.press("language-change");
  p.element("language-choice").value = code;
  await p.send("language-form");
}

for (const [name, answer, message] of [
  ["refused", [422, { detail: "unknown voice" }], "Not saved: unknown voice. Choose that language to try again."],
  ["unclear", [500, { detail: "database is down" }],
    "It is not clear if it was saved: database is down. You can try again."],
]) {
  test(`says that a voice choice was ${name} after the volunteer changed the language`, async () => {
    const slow = held();
    const p = await chosen({ [CHOICE]: slow.route, "/languages/kmr/base-voices": [200, []] });
    radio(p, 0).checked = true;
    const pending = p.send("voice-form");
    await tick();
    await switchLanguage(p, "kmr");
    slow.release(answer);
    await pending;
    assert.equal(p.status(), `Voice first for Zazaki: ${message}`);
  });
}

test("isolates a right-to-left language name in the message of a refused voice choice", async () => {
  const slow = held();
  const languages = [200, [LANGUAGES[1][0], { code: "zza", name: "کوردی", speaker: true }]];
  const p = await chosen({ "/languages": languages, [CHOICE]: slow.route, "/languages/kmr/base-voices": [200, []] });
  radio(p, 0).checked = true;
  const pending = p.send("voice-form");
  await tick();
  await switchLanguage(p, "kmr");
  slow.release([422, { detail: "unknown voice" }]);
  await pending;
  assert.equal(p.status(),
    "Voice first for \u2068کوردی\u2069: Not saved: unknown voice. Choose that language to try again.");
});

const OTHERS = { "/languages/kmr/base-voices": [200, []], "/languages/kmr/entries": [200, []] };
const THREE = [200, [voice("first", true), voice("second", false), voice("third", false)]];
const choose = (p, at) => [0, 1, 2].forEach((each) => {
  if (rows(p)[each]) radio(p, each).checked = each === at;
});
const checked = (p) => rows(p).map((row, at) => radio(p, at).checked);

/** Saves the second voice, goes to Kurmanji and back, and only then lets the save end. */
async function savedAfterReturn(meanwhile = () => {}, answer = [204, ""]) {
  const slow = held();
  const p = await chosen({ [CHOICE]: slow.route, [VOICES]: THREE, ...OTHERS });
  choose(p, 1);
  const pending = p.send("voice-form");
  await tick();
  await switchLanguage(p, "kmr");
  await switchLanguage(p, "zza");
  meanwhile(p);
  slow.release(answer);
  await pending;
  return p;
}

test("moves the radio to a voice that is refused for this visit after the volunteer came back", async () => {
  const p = await savedAfterReturn(undefined, [403, { error: "not-a-speaker", detail: "no" }]);
  assert.deepEqual(checked(p), [false, true, false]);
  assert.match(p.status(), /^Voice second is used for this visit only: no\./);
});

test("keeps the saved voice checked when the list asked for before the save arrives after it", async () => {
  const [save, list] = [held(), held()];
  const p = await chosen({ [CHOICE]: save.route, [VOICES]: THREE, ...OTHERS });
  choose(p, 1);
  const pending = p.send("voice-form");
  await tick();
  await switchLanguage(p, "kmr");
  p.routes[VOICES] = list.route;
  const back = switchLanguage(p, "zza");
  await tick();
  save.release([204, ""]);
  await pending;
  list.release(THREE);
  await back;
  await tick();
  assert.deepEqual(checked(p), [false, true, false]);
});

/** Leaves Zazaki and comes back to a list in which the server has the third voice selected. */
async function returnToLaterChoice(p) {
  p.routes[VOICES] = [200, [voice("first", false), voice("second", false), voice("third", true)]];
  await switchLanguage(p, "kmr");
  await switchLanguage(p, "zza");
}

test("lets a voice list asked for after the save was answered choose the voice", async () => {
  const p = await savedAfterReturn();
  await returnToLaterChoice(p);
  assert.deepEqual(checked(p), [false, false, true]);
  assert.equal(p.made.volunteer.voice().key, "third");
});

test("holds a voice that was refused after a return for the whole visit", async () => {
  const p = await savedAfterReturn(undefined, [403, { error: "not-a-speaker", detail: "no" }]);
  await returnToLaterChoice(p);
  assert.deepEqual(checked(p), [false, true, false]);
  assert.equal(p.made.volunteer.voice().key, "second");
});

/** Clicks the two Listen buttons in the given order while the module loads, then lets it load. */
async function listenedWhileLoading(order) {
  const slow = slowModule();
  const p = page({ "/me": ME, "/listening/sentences": NO_SENTENCES, [TERMS]: ACCEPTED, "/languages": LANGUAGES,
    [VOICES]: VOICE_LIST, [ENTRIES]: [200, []], [SPEECH]: [200, ""] }, undefined, { edeng: slow.edeng });
  const running = p.run();
  await tick();
  p.element("language-choice").value = "zza";
  await p.send("language-form");
  p.element("spelling-sounds").value = "q";
  const clicks = {
    form: () => p.element("spelling-listen").listeners.click(),
    voice: () => listen(p, 1).listeners.click(),
  };
  const pending = order.map((name) => clicks[name]());
  await tick();
  slow.resolve({ default: async () => {},
    map_to: (sounds) => JSON.stringify({ phonemes: JSON.parse(sounds).flat(), approximate: [] }) });
  await Promise.all([...pending, running]);
  await tick();
  return p.calls.filter(([url]) => url === SPEECH).map(([, init]) => JSON.parse(init.body).voice);
}

test("plays a voice preview that is clicked after a form's Listen while the module loads", async () => {
  assert.deepEqual(await listenedWhileLoading(["form", "voice"]), ["first", "second"]);
});

test("plays only the form's Listen when it is clicked after a voice preview while the module loads", async () => {
  assert.deepEqual(await listenedWhileLoading(["voice", "form"]), ["first"]);
});

test("checks the voice that was saved while the volunteer left the language and came back", async () => {
  const p = await savedAfterReturn();
  assert.deepEqual(checked(p), [false, true, false]);
  assert.equal(p.made.volunteer.voice().key, "second");
});

test("leaves a newer choice of a voice checked when an earlier save ends", async () => {
  const p = await savedAfterReturn((page) => choose(page, 2));
  assert.deepEqual(checked(p), [false, false, true]);
  assert.equal(p.made.volunteer.voice().key, "second");
});

test("drops a visit-only voice when a later choice is stored after the language was left", async () => {
  const slow = held();
  const p = await chosen({ [CHOICE]: [403, { error: "not-a-speaker", detail: "no" }], ...OTHERS });
  choose(p, 1);
  await p.send("voice-form");
  p.routes[CHOICE] = slow.route;
  choose(p, 0);
  const pending = p.send("voice-form");
  await tick();
  await switchLanguage(p, "kmr");
  slow.release([204, ""]);
  await pending;
  await switchLanguage(p, "zza");
  assert.equal(p.made.volunteer.voice().key, "first");
});

/** Starts to add Zazaki; `finish` lets the server answer. */
async function adding(options) {
  const slow = held();
  const p = await visit({ "/languages": (init) => (init.method === "POST" ? slow.route() : LANGUAGES),
    "/languages/kmr/base-voices": VOICE_LIST, "/languages/kmr/entries": [200, []], ...options });
  p.element("new-code").value = "zza";
  p.element("new-name").value = "Zazaki";
  const pending = p.send("add-language-form");
  await tick();
  return { p, finish: async () => {
    slow.release([201, {}]);
    await pending;
  } };
}

test("keeps the next language that is typed while one is added", async () => {
  const { p, finish } = await adding();
  p.element("new-code").value = "diq";
  p.element("new-name").value = "Dimli";
  await finish();
  assert.equal(p.element("new-code").value, "diq");
  assert.equal(p.element("new-name").value, "Dimli");
});

test("keeps a language chosen during an add although the language step is open again", async () => {
  const { p, finish } = await adding();
  p.element("language-choice").value = "kmr";
  await p.send("language-form");
  p.press("language-change");
  await finish();
  assert.equal(p.storage.getItem(KEY), "kmr");
});

test("never brings the missing-voice notice back while the voices load again", async () => {
  const slow = held();
  const p = await chosen({ [CHOICE]: slow.route });
  radio(p, 0).checked = true;
  const pending = p.send("voice-form");
  await tick();
  p.routes[VOICES] = held().route;
  p.press("language-change");
  p.send("language-form");
  await tick();
  slow.release([204, ""]);
  await pending;
  assert.equal(p.element("voice-none").hidden, true);
});

test("loads eDeng's module from the vendor folder", async () => {
  const paths = [];
  const edeng = (path) => {
    paths.push(path);
    return { default: async () => {} };
  };
  await visit({}, { edeng });
  assert.deepEqual(paths, ["./vendor/edeng_wasm.js"]);
});

test("tells a later slice the language, and that it is gone at sign-out", async () => {
  const p = await visit();
  const seen = [];
  p.made.volunteer.onLanguageChange((code) => seen.push(code));
  await p.send("language-form");
  assert.equal(p.made.volunteer.language(), "zza");
  p.press("sign-out");
  assert.deepEqual(seen, ["zza", undefined]);
  assert.equal(p.made.volunteer.language(), undefined);
  assert.equal(p.made.volunteer.voice(), undefined);
});

test("leaves nothing of the volunteer on the page after sign-out", async () => {
  const p = await chosen({ [TERMS]: [200, { sources: "my family", credit: "named", creditText: "Zîn" }] });
  p.press("sign-out");
  assert.deepEqual(shown(p), []);
  assert.equal(p.element("sources").value, "");
  assert.equal(p.element("credit-text").value, "");
  assert.equal(p.element("voice-list").children.length, 0);
  assert.equal(p.element("language-choice").children.length, 0);
  for (const id of ["language", "sounds", "spelling", "review-entries", "language-current", "accent-notice"]) {
    assert.equal(p.element(id).hidden, true, id);
  }
});

test("drops voices that arrive for a language the volunteer left", async () => {
  const slow = held();
  const p = await visit({ [VOICES]: slow.route, "/languages/kmr/base-voices": [200, []] });
  const first = p.send("language-form");
  await tick();
  p.element("language-choice").value = "kmr";
  await p.send("language-form");
  slow.release(VOICE_LIST);
  await first;
  assert.equal(p.element("voice-list").children.length, 0);
});

// Each request of the first visit, started and left unanswered until the sign-in form is back.
for (const [name, path, start, late] of [
  ["the terms", TERMS, (p) => p.send("terms-form"), [204, ""]],
  ["an added language", "/languages", (p) => p.send("add-language-form"), [201, {}]],
  ["the voices", VOICES, (p) => p.send("language-form"), VOICE_LIST],
  ["a voice choice", CHOICE, (p) => p.send("voice-form"), [204, ""]],
  ["the sounds to play", ENTRIES, (p) => listen(p, 0).listeners.click(), [200, []]],
  ["the speech", SPEECH, (p) => listen(p, 0).listeners.click(), [200, ""]],
]) {
  for (const [how, leave] of [
    ["a sign-out", (p) => p.press("sign-out")],
    ["a refused sign-in", (p) => {
      p.routes["/pronunciation-fixes"] = [401, { detail: "expired" }];
      return p.submit();
    }],
  ]) {
    test(`ignores a late answer for ${name} after ${how}`, async () => {
      const p = await visit({ [ENTRIES]: [200, []] });
      if (!["the voices", "the terms", "an added language"].includes(name)) await p.send("language-form");
      const slow = held();
      p.routes[path] = slow.route;
      const pending = start(p);
      await tick();
      await leave(p);
      const said = p.status();
      slow.release(late);
      await pending;
      await tick();
      assert.equal(p.status(), said);
      assert.deepEqual(shown(p), []);
      assert.equal(p.element("voice-list").children.length, 0);
      assert.equal(p.element("player").src, undefined);
    });
  }
}

/** Brings the sign-in form back without the sign-out button. */
const refusedSignIn = (p) => {
  p.routes["/pronunciation-fixes"] = [401, { detail: "expired" }];
  return p.submit();
};

for (const [name, path, late] of [["terms", TERMS, ACCEPTED], ["languages", "/languages", LANGUAGES]]) {
  for (const [how, leave] of [
    ["a sign-out", (p) => {
      p.press("sign-out");
      p.store(newer());
    }],
    ["a refused sign-in", refusedSignIn],
  ]) {
    test(`ignores the ${name} that arrive after ${how}`, async () => {
      const slow = held();
      const p = await visit();
      p.routes[path] = slow.route;
      const running = p.run();
      await tick();
      await leave(p);
      slow.release(late);
      await running;
      assert.deepEqual(shown(p), []);
    });
  }
}

test("says nothing about a module that fails to load after a refused sign-in", async () => {
  let fail;
  const edeng = () => new Promise((resolve, reject) => {
    fail = reject;
  });
  const p = page({ "/me": ME, "/listening/sentences": NO_SENTENCES, [TERMS]: ACCEPTED,
    "/languages": LANGUAGES }, undefined, { edeng });
  const running = p.run();
  await tick();
  await refusedSignIn(p);
  const said = p.status();
  fail(new Error("download failed"));
  await running;
  assert.equal(p.element("module-missing").hidden, true);
  assert.equal(p.status(), said);
});

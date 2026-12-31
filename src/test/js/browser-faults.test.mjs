// Faults that a check in a real browser found: short consonants, the first spelling, messages, voice counts.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import * as wasm from "../../main/resources/static/vendor/edeng_wasm.js";
import { createAudio } from "../../main/resources/static/volunteer-audio.js";
import { sentence } from "../../main/resources/static/volunteer-text.js";
import {
  ENTRIES, RENDER, SPEECH, buttons, edengWith, fill, named, rendered, rowsOf, sent, settle, soundEntry,
  spellingEntry, text, type, voice, zazaki,
} from "./entries.mjs";
import { held } from "./page.mjs";

const VOICES = "/languages/zza/base-voices";
const NEXT_ENTRY = `${ENTRIES}/next`;
// The page lists by name and chooses the first, so Zazaki stays first.
const TWO_LANGUAGES = [200, [
  { code: "zza", name: "Zazaki", speaker: true }, { code: "kmr", name: "Zzz", speaker: true },
]];
const PAGE_FILE = readFileSync(new URL("../../main/resources/page/index.html", import.meta.url), "utf8");

/** A module whose voice may lack sounds; `a` has `ɐ` as its nearest sound. */
const nearA = edengWith({
  map_to: (phonemes, soundSet) => {
    const [sound] = JSON.parse(phonemes);
    const set = JSON.parse(soundSet);
    if (set.includes(sound)) return JSON.stringify({ phonemes: [sound], approximate: [] });
    if (sound === "a" && set.includes("ɐ")) return JSON.stringify({ phonemes: ["ɐ"], approximate: [["a", "ɐ"]] });
    throw `no sound near ${sound}`;
  },
  nearest: (symbol, set) => set,
});

const S = soundEntry("1", "s");
const A = soundEntry("2", "a", { soundClass: "VOWEL" });
const Q = soundEntry("3", "q");

const hearing = (soundSet, entries, changes) =>
  zazaki({ [VOICES]: [200, [voice("first", soundSet)]], ...changes }, { edeng: nearA, entries });

async function listenTo(p, kind, label) {
  await named(p, kind, `Listen to ${label}`).listeners.click();
  await settle();
  return sent(p, SPEECH).at(-1)?.phonemes;
}

for (const [name, set, expected] of [
  ["between two a sounds", ["a", "s"], ["a", "s", "a"]],
  ["between the nearest sounds of a", ["ɐ", "s"], ["ɐ", "s", "ɐ"]],
  ["alone in a voice with nothing near a", ["s"], ["s"]],
]) {
  test(`plays a consonant of the table ${name}`, async () => {
    const p = await hearing(set, [S]);
    assert.deepEqual(await listenTo(p, "sound", "s"), expected);
    assert.doesNotMatch(text(p.element("sound-rows")), /approximate|No audio|ɐ/);
    assert.equal(p.status(), "");
  });
}

test("plays a vowel alone", async () => {
  const p = await hearing(["a", "s"], [A]);
  assert.deepEqual(await listenTo(p, "sound", "a"), ["a"]);
});

test("keeps the reason of a consonant that the voice lacks", async () => {
  const p = await hearing(["s"], [Q]);
  const listen = named(p, "sound", "Listen to q");
  assert.equal(listen.attributes["aria-disabled"], "true");
  await listen.listeners.click();
  assert.equal(p.status(), "No audio for q: no sound near q.");
  assert.deepEqual(sent(p, SPEECH), []);
});

test("plays a spelling as it is", async () => {
  const p = await hearing(["a", "s"], [S, spellingEntry("4", "s", ["s"])]);
  assert.deepEqual(await listenTo(p, "spelling", "s"), ["s"]);
});

for (const [soundClass, expected] of [["CONSONANT", ["a", "s", "a"]], ["VOWEL", ["s"]]]) {
  test(`plays a candidate of a ${soundClass.toLowerCase()} search as that class after the field changed`, async () => {
    const p = await hearing(["s", "a"], []);
    fill(p, { "sound-class": soundClass });
    await p.press("sound-pick");
    await settle();
    fill(p, { "sound-class": soundClass === "VOWEL" ? "CONSONANT" : "VOWEL" });
    const listen = buttons(p.element("sound-candidates"))
      .find((each) => each.attributes["aria-label"] === "Listen to s");
    await listen.listeners.click();
    assert.deepEqual(sent(p, SPEECH).at(-1).phonemes, expected);
  });
}

for (const [entry, expected, hidden] of [[S, ["a", "s", "a"], false], [A, ["a"], true]]) {
  test(`plays ${entry.symbol} in the review and says how`, async () => {
    const p = await hearing(["a", "s"], [entry], { [NEXT_ENTRY]: [200, { id: entry.id }] });
    await p.press("entry-next");
    await settle();
    assert.equal(p.element("entry-consonant").hidden, hidden);
    await p.press("entry-listen");
    await settle();
    assert.deepEqual(sent(p, SPEECH).at(-1).phonemes, expected);
  });
}

const CONSONANT_NOTES = ["table-consonants", "pick-consonants", "entry-consonant"];

for (const [set, hidden] of [[["s"], true], [["a", "s"], false], [["ɐ", "s"], false]]) {
  test(`${hidden ? "does not claim" : "says"} that a voice with ${set} plays consonants between two a`, async () => {
    const p = await hearing(set, [S], { [NEXT_ENTRY]: [200, { id: S.id }] });
    await p.press("entry-next");
    await settle();
    assert.deepEqual(CONSONANT_NOTES.map((id) => p.element(id).hidden), CONSONANT_NOTES.map(() => hidden));
  });
}

for (const [state, list] of [["failed to load", () => [500, {}]], ["are still loading", held().route]]) {
  for (const [set, hidden, expected] of [[["s"], true, ["s"]], [["a", "s"], false, ["a", "s", "a"]]]) {
    test(`says how a voice with ${set} plays a picked consonant while the entries ${state}`, async () => {
      const p = await hearing(set, [], { [ENTRIES]: list });
      fill(p, { "sound-class": "CONSONANT" });
      await p.press("sound-pick");
      await settle();
      await buttons(p.element("sound-candidates"))
        .find((each) => each.attributes["aria-label"] === "Listen to s").listeners.click();
      assert.deepEqual(sent(p, SPEECH).at(-1).phonemes, expected);
      const notes = ["table-consonants", "pick-consonants"].map((id) => p.element(id).hidden);
      assert.deepEqual(notes, [hidden, hidden]);
    });
  }
}

test("says near the candidates and the Sounds table why a consonant is played between vowels", () => {
  const said = 'Consonants are played between two "a" sounds, because a consonant alone is too short to hear.';
  const sounds = PAGE_FILE.slice(PAGE_FILE.indexOf('id="sounds"'), PAGE_FILE.indexOf('id="spelling"'));
  assert.equal(sounds.replace(/\s+/g, " ").split(said).length - 1, 2);
});

// The first spelling of a language.

/** Reads a word letter by letter with the pack's rules, as eDeng does. */
function strictly(pack, word) {
  const rules = [...pack.matchAll(/^match = "(.*)"$/gm)].map(([, match]) => match);
  const unknown = [...word].find((letter) => !rules.includes(letter));
  if (unknown) throw `the pack has no rule that reads \`${unknown}\``;
  return [...word].join(" ");
}

/** The entries of a language to which `s` is saved; `saved` runs once the server has it. */
function saving(saved = () => {}) {
  const list = [];
  return (init) => {
    if (init?.method !== "POST") return [200, [...list]];
    list.push(S);
    saved();
    return [201, {}];
  };
}

async function saveSound(p) {
  await type(p, "sound",
    { "sound-letters": "s", "sound-symbol": "s", "sound-class": "CONSONANT", "sound-example": "sas" });
  await p.send("sound-form");
  await settle();
}

async function firstSpelling(changes, edeng = edengWith({ phonemize: strictly })) {
  const p = await zazaki({ [ENTRIES]: saving(), ...changes }, { edeng });
  await saveSound(p);
  return p;
}

const example = (p) => p.element("spelling-example").value;
const WHY = 'The example word "sas" needs letters that have no spelling yet, so the example field now holds the '
  + 'letters "s".';

test("puts the letters in place of an example word that eDeng cannot read, and says why", async () => {
  const p = await firstSpelling();
  assert.equal(example(p), "s");
  assert.equal(p.element("spelling-said").value, "s");
  assert.equal(p.element("spelling-problem").hidden, true);
  assert.ok(p.status().includes(WHY), p.status());
  await p.send("spelling-form");
  await settle();
  assert.equal(sent(p, ENTRIES).at(-1).exampleWritten, "s");
});

/** Saves the sound and holds the check that follows it, until `release` is called. */
async function heldCheck(changes) {
  let release;
  const gate = new Promise((resolve) => { release = resolve; });
  let waiting = false;
  const p = await zazaki({
    "/languages": TWO_LANGUAGES,
    "/languages/kmr/base-voices": [200, []],
    [ENTRIES]: saving(() => { waiting = true; }),
    [RENDER]: async (init) => {
      if (waiting) await gate;
      return rendered(init);
    },
    ...changes,
  }, { edeng: edengWith({ phonemize: strictly }) });
  // The send ends only when the check does.
  await type(p, "sound",
    { "sound-letters": "s", "sound-symbol": "s", "sound-class": "CONSONANT", "sound-example": "sas" });
  const sending = p.send("sound-form");
  await settle();
  assert.equal(example(p), "sas");
  return { p, release: async () => { release(); await sending; await settle(); } };
}

test("never replaces an example that the volunteer typed during the check", async () => {
  const { p, release } = await heldCheck();
  fill(p, { "spelling-example": "sasa" });
  p.element("spelling-form").listeners.input({ target: p.element("spelling-example") });
  await release();
  assert.equal(example(p), "sasa");
  assert.doesNotMatch(p.status(), /now holds the letters/);
});

test("leaves the form alone when sign-out comes during the check", async () => {
  const { p, release } = await heldCheck({ supabase: [204, ""] });
  await p.press("sign-out");
  await release();
  assert.equal(example(p), "");
  assert.doesNotMatch(p.status(), /now holds the letters/);
});

test("leaves the form alone when the language changes during the check", async () => {
  const { p, release } = await heldCheck();
  fill(p, { "language-choice": "kmr" });
  await p.send("language-form");
  await release();
  assert.equal(example(p), "");
  assert.doesNotMatch(p.status(), /now holds the letters/);
});

// The filled word has no reading here, so the page asks for one and sends the typed one.
async function savesOnlyWithAReading(p) {
  const posts = () => sent(p, ENTRIES).length;
  const before = posts();
  await p.send("spelling-form");
  await settle();
  assert.equal(p.status(), FILL_SAID);
  assert.equal(posts(), before);
  await sendSpelling(p, { "spelling-said": "s a s" });
  assert.equal(posts(), before + 1);
}

test("keeps the filled word when the render is not available", async () => {
  const p = await firstSpelling({ [RENDER]: [503, {}] });
  assert.equal(example(p), "sas");
  assert.equal(p.element("check-note").hidden, false);
  await savesOnlyWithAReading(p);
});

test("keeps the filled word when the module is not available", async () => {
  const p = await firstSpelling({}, () => { throw new Error("no module"); });
  assert.equal(example(p), "sas");
  await savesOnlyWithAReading(p);
});

test("keeps the refusal of a typed word and names the way out", async () => {
  const p = await firstSpelling();
  await type(p, "spelling", { "spelling-said": "", "spelling-example": "sas" });
  assert.equal(example(p), "sas");
  assert.equal(p.element("spelling-problem").textContent, "The pack has no rule that reads `a`. Use an example word "
    + "whose letters all have a spelling. Until the other letters have one, use the letters of this spelling as the "
    + "example.");
});

// The fake page does no native validation, so the markup is checked: `required` would stop the submit event.
test("lets the page refuse an empty reading itself", () => {
  const [field] = PAGE_FILE.match(/<input id="spelling-said"[^>]*>/);
  assert.match(field, /aria-required="true"/);
  assert.doesNotMatch(field, /(?<!aria-)required/);
});

const SPELLING = { "spelling-letters": "s", "spelling-sounds": "s", "spelling-example": "sasha", "spelling-said": "" };
const FILL_SAID = 'Not sent: Fill in "How the example word sounds", because the page cannot read the example word now.';

async function sendSpelling(p, fields = SPELLING) {
  await type(p, "spelling", fields);
  await p.send("spelling-form");
  await settle();
}

test("refuses an unreadable word in its own words and goes to the example word", async () => {
  const p = await zazaki({}, { entries: [S], edeng: edengWith({ phonemize: strictly }) });
  await sendSpelling(p);
  assert.match(p.status(), /^Not sent: The pack has no rule that reads `a`\. /);
  assert.equal(p.focused(), p.element("spelling-example"));
  assert.deepEqual(sent(p, ENTRIES), []);
});

// The form of a kind with its Save button focused, as a press of it leaves the page.
async function pressSave(p, kind, fields) {
  await type(p, kind, fields);
  p.element(`${kind}-save`).focus();
  await p.send(`${kind}-form`);
  await settle();
}

const MISREAD = [{ rule: "s", word: "sa", expected: "s a", got: "s", fired: true }];
const misreading = edengWith({
  check_examples: (pack) => (pack.includes('match = "s"') ? JSON.stringify(MISREAD) : "[]"),
});
const NEW_SOUND = { "sound-symbol": "s", "sound-class": "CONSONANT", "sound-example": "sa" };
const notTaken = [422, { error: "invalid-entry", entry: 0, detail: "that will not do" }];
const emptyPack = [200, "[inventory]\nvowels = []\nconsonants = []"];

for (const [refusal, kind, fields, options, changes, field] of [
  ["a spelling for its example word", "spelling", { ...SPELLING, "spelling-example": "sa", "spelling-said": "s a" },
    { entries: [S], edeng: misreading }, {}, "spelling-example"],
  ["a sound for its example word", "sound", NEW_SOUND, {}, { [RENDER]: notTaken }, "sound-example"],
  ["a sound for its symbol", "sound", NEW_SOUND, {}, { [RENDER]: emptyPack }, "sound-symbol"],
  ["a spelling for its letters", "spelling", { ...SPELLING, "spelling-said": "s" }, { entries: [S] },
    { [RENDER]: emptyPack }, "spelling-letters"],
]) {
  test(`goes from Save to the field at fault when it refuses ${refusal}`, async () => {
    const p = await zazaki(changes, options);
    await pressSave(p, kind, fields);
    assert.match(p.status(), /^Not sent: /);
    assert.equal(p.focused(), p.element(field));
    assert.deepEqual(sent(p, ENTRIES), []);
  });
}

for (const [refused, renderAnswer, fields, options] of [
  ["form", notTaken, NEW_SOUND, {}],
  ["empty reading", [503, {}], SPELLING, { entries: [S] }],
]) {
  test(`leaves the focus where the volunteer went while the ${refused} was checked`, async () => {
    const slow = held();
    const kind = fields === SPELLING ? "spelling" : "sound";
    const p = await zazaki({ [RENDER]: slow.route }, options);
    fill(p, fields);
    p.element(`${kind}-save`).focus();
    const saving = p.send(`${kind}-form`);
    await settle();
    p.element("try-word").focus();
    // Later renders answer at once.
    p.routes[RENDER] = renderAnswer;
    slow.release(renderAnswer);
    await saving;
    await settle();
    assert.match(p.status(), /^Not sent: /);
    assert.equal(p.focused(), p.element("try-word"));
  });
}

for (const [missing, changes, edeng] of [
  ["module", {}, () => { throw new Error("no module"); }],
  ["render", { [RENDER]: [503, {}] }, edengWith()],
]) {
  test(`asks for the reading when the ${missing} is not available, and sends it once typed`, async () => {
    const p = await zazaki({ [ENTRIES]: saving(), ...changes }, { edeng });
    await sendSpelling(p);
    assert.equal(p.status(), FILL_SAID);
    assert.equal(p.focused(), p.element("spelling-said"));
    assert.deepEqual(sent(p, ENTRIES), []);
    await sendSpelling(p, { ...SPELLING, "spelling-said": "s a" });
    assert.deepEqual(sent(p, ENTRIES).at(-1).exampleSaid, ["s", "a"]);
  });
}

// The offer is for the check that follows the filling.

/** Sends a check that nobody typed for. */
async function checkAgain(p) {
  await p.press("sound-cancel");
  await settle();
}

test("keeps the example once the filled word was read, also if a later check cannot read it", async () => {
  let lost = false;
  const phonemize = (pack, word) => {
    if (lost && word !== "s") throw "the pack has no rule that reads `a`";
    return [...word].join(" ");
  };
  const p = await firstSpelling({}, edengWith({ phonemize }));
  lost = true;
  await checkAgain(p);
  assert.equal(example(p), "sas");
  assert.equal(p.element("spelling-said").value, "");
});

test("still replaces the example when the first check after filling got no answer", async () => {
  let down = true;
  const p = await firstSpelling({ [RENDER]: (init) => (down ? [503, {}] : rendered(init)) });
  down = false;
  await checkAgain(p);
  assert.equal(example(p), "s");
});

wasm.initSync({
  module: readFileSync(new URL("../../main/resources/static/vendor/edeng_wasm_bg.wasm", import.meta.url)),
});

/** A pack as the server renders it for sounds and spellings of consonants. */
function realPack({ entries }) {
  const sounds = entries.filter((entry) => entry.kind === "sound").map((entry) => entry.symbol);
  const spellings = entries.filter((entry) => entry.kind === "spelling");
  return [
    "schema = 1", 'min_engine = "0.2.0-alpha.1"', 'language = "zza"', "inventory_version = 1",
    'licence = "CC0-1.0"', 'source = "my family"', "[inventory]", "vowels = []",
    `consonants = ${JSON.stringify(sounds)}`, "[fold]",
    `alphabet = ${JSON.stringify(spellings.map((entry) => entry.letters).join(""))}`, "map = {}",
    "[[pass]]", 'type = "letters"',
    ...spellings.flatMap((entry) => ["[[pass.rule]]", `match = ${JSON.stringify(entry.letters)}`,
      `sounds = ${JSON.stringify(entry.sounds.join(""))}`,
      `examples = ${JSON.stringify([[entry.letters, entry.sounds.join("")]])}`]),
  ].join("\n");
}

test("fills a first spelling that eDeng's released module can read", async () => {
  const p = await firstSpelling({ [RENDER]: (init) => [200, realPack(JSON.parse(init.body))] },
    () => ({ ...wasm, default: async () => {} }));
  assert.equal(example(p), "s");
  assert.equal(p.element("spelling-said").value, "s");
  assert.ok(p.status().includes(WHY), p.status());
  assert.deepEqual(p.errors, []);
});

// Message text.

test("writes a message as a sentence and leaves quoted text and symbols alone", () => {
  assert.equal(sentence("the pack has no rule that reads `a`"), "The pack has no rule that reads `a`.");
  assert.equal(sentence("blank word."), "Blank word.");
  assert.equal(sentence("`a` is unknown"), "`a` is unknown.");
  assert.equal(sentence('"a" is read "a"'), '"a" is read "a".');
  assert.equal(sentence("ʃ has no features"), "ʃ has no features.");
  assert.equal(sentence("eDeng cannot take it."), "eDeng cannot take it.");
  assert.equal(sentence("Choose another one?"), "Choose another one?");
});

test("starts the first refusal with Not sent although a check of the typing is still due", async () => {
  const check = () => JSON.stringify([{ rule: null, message: "broken" }]);
  const p = await zazaki({}, { edeng: edengWith({ check: (pack) => (pack.includes('"s"') ? check() : "[]") }) });
  const due = [];
  p.context.setTimeout = (done) => due.push(done);
  fill(p, { "sound-symbol": "s", "sound-example": "sa", "sound-class": "CONSONANT" });
  const typing = p.element("sound-form").listeners.input({ target: p.element("sound-example") });
  await p.send("sound-form");
  await settle();
  assert.equal(p.status(), "Not sent: Broken.");
  due.forEach((done) => done());
  await typing;
  await settle();
  assert.equal(p.status(), "Not sent: Broken.");
});

// The rows of such a consonant are muted before they get here, so the player is called directly.
test("plays nothing for a consonant that the voice lacks, not the two a alone", async () => {
  const said = [];
  const audio = createAudio({
    state: { code: "zza", visit: new Map(), selected: "first", voices: [voice("first", ["a"])] },
    say: (message) => said.push(message),
    soundModule: async () => nearA(),
    signOutCheck: () => () => false,
  });
  await audio.speak([["q"]], true);
  assert.equal(said.at(-1), "No audio: no sound near q.");
});

// The voice list.

test("reads the voices once at the start and again only for a Sound", async () => {
  const list = [S];
  const entries = (init) => {
    if (init?.method !== "POST") return [200, [...list]];
    list.push(spellingEntry("4", "s", ["s"]));
    return [201, {}];
  };
  const p = await counting([S], { [ENTRIES]: entries });
  await type(p, "spelling",
    { "spelling-letters": "s", "spelling-sounds": "s", "spelling-example": "s", "spelling-said": "s" });
  await p.send("spelling-form");
  await settle();
  assert.equal(list.length, 2);
  assert.equal(p.sent(VOICES), 1);
});

test("keeps the old list when the count is refused", async () => {
  const p = await counting();
  p.routes[VOICES] = [500, counted(9)[1]];
  await saveSound(p);
  assert.match(labels(p)[0], /shares 0 of 0 sounds/);
});

test("drops an older count that arrives after a newer one", async () => {
  const p = await counting([], { [ENTRIES]: saving() });
  const slow = held();
  p.routes[VOICES] = slow.route;
  await saveSound(p);
  p.routes[VOICES] = counted(7);
  await saveSound(p);
  slow.release(counted(5));
  await settle();
  assert.match(labels(p)[0], /shares 7 of 7 sounds/);
});

test("does not put a count of the old language on the voices of the new one", async () => {
  const p = await counting([], { "/languages/kmr/base-voices": counted(3) });
  const slow = held();
  p.routes[VOICES] = slow.route;
  await saveSound(p);
  fill(p, { "language-choice": "kmr" });
  await p.send("language-form");
  await settle();
  slow.release(counted(5));
  await settle();
  assert.match(labels(p)[0], /shares 3 of 3 sounds/);
});

const counted = (shared) => [200, [
  { ...voice("first", ["a", "s"]), shared, total: shared }, { ...voice("second", ["a"]), shared: 0, total: shared,
    selected: false },
]];
const items = (p) => p.element("voice-list").children.map((line) => line.children[0].children);
const labels = (p) => items(p).map(([, label]) => label.textContent);
const radios = (p) => items(p).map(([radio]) => radio);

/** A page whose voices share `shared` sounds, with the second voice chosen but not saved. */
async function counting(entries = [], changes = {}) {
  const p = await zazaki({
    "/languages": TWO_LANGUAGES,
    "/languages/kmr/base-voices": [200, []],
    [VOICES]: counted(0),
    [ENTRIES]: saving(),
    ...changes,
  }, { entries, edeng: edengWith() });
  const [first, second] = radios(p);
  Object.assign(first, { checked: false });
  Object.assign(second, { checked: true });
  second.focus();
  return p;
}

test("counts the sounds again after a Sound is saved, and leaves focus and choice", async () => {
  const p = await counting();
  const [, second] = radios(p);
  p.routes[VOICES] = counted(1);
  await saveSound(p);
  assert.match(labels(p)[0], /shares 1 of 1 sounds/);
  assert.equal(radios(p)[1], second);
  assert.equal(second.checked, true);
  assert.equal(p.focused(), second);
});

test("keeps the old list and says nothing when the count fails", async () => {
  const p = await counting();
  p.routes[VOICES] = [500, {}];
  await saveSound(p);
  assert.match(labels(p)[0], /shares 0 of 0 sounds/);
  assert.match(p.status(), /^Saved the sound\./);
  assert.doesNotMatch(p.status(), /Voices/);
});

const MINE = soundEntry("1", "s", { mine: true });
const changed = (entry) => () => [200, entry.done ? entry.after : [entry.before]];

for (const [what, before, after, path, act] of [
  ["changed", MINE, [soundEntry("1", "z", { mine: true })], `${ENTRIES}/1`, async (p) => {
    await named(p, "sound", "Change s").listeners.click();
    fill(p, { "sound-symbol": "z" });
    await p.send("sound-form");
  }],
  ["withdrawn", MINE, [], `${ENTRIES}/1`, async (p) => {
    await named(p, "sound", "Withdraw s").listeners.click();
    await named(p, "sound", "Yes, withdraw s").listeners.click();
  }],
  ...["approve", "reject"].map((verdict) => [`${verdict}d`, S, [], `${ENTRIES}/1/review`, async (p) => {
    await p.press("entry-next");
    await settle();
    await p.press(`entry-${verdict}`);
  }]),
  ["confirmed", S, [{ ...S, status: "one_speaker" }], `${ENTRIES}/1/override`, async (p) => {
    await named(p, "sound", "Confirm s alone").listeners.click();
    await named(p, "sound", "Yes, confirm s alone").listeners.click();
  }],
]) {
  test(`counts the sounds again after a Sound is ${what}`, async () => {
    const entry = { before, after, done: false };
    const answer = () => {
      entry.done = true;
      return [what === "changed" ? 201 : 204, ""];
    };
    const role = what === "confirmed" ? "maintainer" : "volunteer";
    const p = await zazaki(
      { [VOICES]: counted(1), [ENTRIES]: changed(entry), [path]: answer, [NEXT_ENTRY]: [200, { id: "1" }],
        "/hand-rules": [200, []] },
      { entries: [before], edeng: edengWith(), role });
    p.routes[VOICES] = counted(7);
    await act(p);
    await settle();
    assert.match(labels(p)[0], /shares 7 of 7 sounds/);
  });
}

for (const [how, leave] of [
  ["sign-out", (p) => p.press("sign-out")],
  ["a change of language", (p) => {
    fill(p, { "language-choice": "kmr" });
    return p.send("language-form");
  }],
]) {
  test(`drops a count that arrives after ${how}`, async () => {
    const p = await counting([], { supabase: [204, ""] });
    const slow = held();
    p.routes[VOICES] = slow.route;
    await saveSound(p);
    const [[, label]] = items(p);
    await leave(p);
    await settle();
    slow.release(counted(5));
    await settle();
    assert.match(label.textContent, /shares 0 of 0 sounds/);
    assert.equal(rowsOf(p, "sound").length, 0);
  });
}

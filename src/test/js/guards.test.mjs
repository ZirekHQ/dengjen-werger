// Each test fails when the behaviour it names is taken out of the page.
import assert from "node:assert/strict";
import { test } from "node:test";
import {
  ENTRIES, RENDER, SPEECH, edengWith, fill, named, packOf, rendered, rowsOf, sent, settle, soundEntry, spellingEntry,
  text, type, voice, zazaki,
} from "./entries.mjs";
import { held, tick } from "./page.mjs";
import { createAudio } from "../../main/resources/static/volunteer-audio.js";
import { checkRows } from "../../main/resources/static/volunteer-check.js";
import { sendForm } from "../../main/resources/static/volunteer-forms.js";
import { createPicker } from "../../main/resources/static/volunteer-pick.js";

const S = soundEntry("1", "s", { mine: true });
const SPELLING = { "spelling-letters": "x", "spelling-sounds": "s", "spelling-example": "as", "spelling-said": "a s" };
const KMR = { "/languages/kmr/base-voices": [200, [voice("first", ["a"])]], "/languages/kmr/entries": [200, []] };
const changeLanguage = async (p) => {
  p.element("language-choice").value = "kmr";
  await p.send("language-form");
};
const renderedEntries = (p) => p.calls.filter(([url]) => url === RENDER).map(([, init]) => JSON.parse(init.body).entries);

test("puts the focus back on the same button after a redraw", async () => {
  const p = await zazaki({}, { entries: [S] });
  const before = named(p, "sound", "Listen to s");
  before.focus();
  await type(p, "sound", { "sound-note": "n" });
  assert.notEqual(named(p, "sound", "Listen to s"), before);
  assert.equal(p.focused(), named(p, "sound", "Listen to s"));
});

for (const [how, leave] of [["a sign-out", (p) => p.press("sign-out")], ["a change of language", changeLanguage]]) {
  test(`sends nothing when ${how} comes during the check of a save`, async () => {
    const slow = held();
    const p = await zazaki(KMR, { entries: [S] });
    p.routes[RENDER] = slow.route;
    fill(p, SPELLING);
    const pending = p.send("spelling-form");
    await tick();
    await leave(p);
    slow.release([200, ""]);
    await pending;
    assert.deepEqual(sent(p, ENTRIES), []);
    assert.doesNotMatch(p.status(), /Nothing was sent/);
  });
}

test("sends no render before the pause after the last key press ends", async () => {
  const p = await zazaki({}, { entries: [S] });
  const before = p.sent(RENDER);
  const pauses = [];
  p.context.setTimeout = (done) => pauses.push(done);
  fill(p, { "sound-symbol": "z", "sound-example": "za" });
  const input = () => p.element("sound-form").listeners.input({ target: p.element("sound-symbol") });
  const both = [input(), input()];
  pauses[0]();
  await settle();
  assert.equal(p.sent(RENDER), before);
  pauses[1]();
  await Promise.all(both);
  assert.equal(p.sent(RENDER), before + 1);
});

test("says nothing about a save whose answer arrives after sign-out", async () => {
  const slow = held();
  const p = await zazaki({}, { entries: [S] });
  p.routes[ENTRIES] = slow.route;
  fill(p, SPELLING);
  const pending = p.send("spelling-form");
  await settle();
  p.press("sign-out");
  slow.release([201, {}]);
  await pending;
  assert.doesNotMatch(p.status(), /Saved/);
});

// Sign-out also clears the language today, so only the modules themselves can show that they guard it.
const signedOutLater = () => {
  const session = { over: false };
  session.check = () => () => session.over;
  return session;
};

test("sends no sounds to the voice when sign-out comes while the module arrives", async () => {
  const session = signedOutLater();
  const played = [];
  const audio = createAudio({
    $: () => ({}), say: () => {}, signOutCheck: session.check, play: async (...args) => played.push(args),
    state: { code: "zza", voices: [voice("first", ["a"])], selected: "first", visit: new Map() },
    soundModule: async () => ({ map_to: (sounds) => `{"phonemes":${sounds},"approximate":[]}` }),
  });
  const pending = audio.speak([["a"]]);
  session.over = true;
  await pending;
  assert.deepEqual(played, []);
});

test("offers no sounds when sign-out comes before the module answers", async () => {
  const session = signedOutLater();
  const said = [];
  const listeners = {};
  const element = (id) => ({ addEventListener: (type, listener) => { listeners[id] = listener; } });
  createPicker({
    $: element, say: (message) => said.push(message), signOutCheck: session.check, busy: (id, action) => action(),
    state: { code: "zza", voices: [], visit: new Map() }, soundModule: async () => ({}),
  });
  const pending = listeners["sound-pick"]();
  session.over = true;
  await pending;
  assert.deepEqual(said, []);
});

test("sends no save when sign-out comes during the check", async () => {
  const session = signedOutLater();
  const posted = [];
  const fields = new Map();
  const ctx = {
    $: (id) => fields.get(id) ?? fields.set(id, { value: "" }).get(id), say: () => {},
    signOutCheck: session.check, send: async (...args) => posted.push(args), focused: () => undefined,
  };
  const book = { code: "zza", editing: {}, checked: async () => { session.over = true; return {}; } };
  await sendForm(ctx, book, "sound");
  assert.deepEqual(posted, []);
});

test("drops the entries of the language that was left while they loaded", async () => {
  const slow = held();
  const p = await zazaki({ ...KMR, [ENTRIES]: slow.route });
  await changeLanguage(p);
  slow.release([200, [S]]);
  await settle();
  assert.equal(rowsOf(p, "sound").length, 0);
});

test("offers no sounds when the language changes before the module answers", async () => {
  const p = await zazaki({ ...KMR }, { edeng: edengWith({ nearest: () => '["a"]' }) });
  const pending = p.press("sound-pick");
  await changeLanguage(p);
  await pending;
  await settle();
  assert.equal(p.element("sound-candidates").children.length, 0);
  assert.doesNotMatch(p.status(), /base voice/);
});

test("plays no audio that arrives after a change of language", async () => {
  const slow = held();
  const p = await zazaki({ ...KMR, [SPEECH]: slow.route }, { entries: [S] });
  const pending = named(p, "sound", "Listen to s").listeners.click();
  await settle();
  await changeLanguage(p);
  slow.release([200, ""]);
  await pending;
  assert.equal(p.element("player").src, undefined);
});

test("plays no audio of a voice that was replaced while it loaded", async () => {
  const slow = held();
  const voices = [voice("first", ["a", "s"]), { ...voice("second", ["a", "s"]), selected: false }];
  const p = await zazaki({ [SPEECH]: slow.route, "/languages/zza/base-voices": [200, voices],
    "/languages/zza/base-voice": [204, ""] }, { entries: [S] });
  const pending = named(p, "sound", "Listen to s").listeners.click();
  await settle();
  const [first, second] = p.element("voice-list").children.map((row) => row.children[0].children[0]);
  first.checked = false;
  second.checked = true;
  await p.send("voice-form");
  assert.equal(p.status(), "Voice second chosen.");
  slow.release([200, ""]);
  await pending;
  assert.equal(p.element("player").src, undefined);
});

test("plays no preview that would replace a row playback started later", async () => {
  const slow = held();
  const p = await zazaki({ [SPEECH]: [200, ""] }, { entries: [S] });
  p.routes[ENTRIES] = slow.route;
  const preview = p.element("voice-list").children[0].children[1].listeners.click();
  await settle();
  await named(p, "sound", "Listen to s").listeners.click();
  slow.release([200, [S]]);
  await preview;
  assert.equal(p.sent(SPEECH), 1);
});

test("stops after ten rounds and says that there are more problems", async () => {
  const letters = [..."bcdfghjklmn"];
  const check = (pack) => JSON.stringify(letters.filter((letter) => pack.includes(`match = "${letter}"`)).slice(0, 1)
    .map((rule) => ({ rule, message: "bad" })));
  const entries = [S, ...letters.map((letter, at) => spellingEntry(`${at + 2}`, letter, ["s"]))];
  const p = await zazaki({}, { edeng: edengWith({ check }), entries });
  assert.match(p.element("table-problem").textContent, /too many problems/);
});

test("renders the draft in place of another spelling of its letters", async () => {
  const p = await zazaki({}, { entries: [S, spellingEntry("2", "x", ["s"])] });
  await type(p, "spelling", { ...SPELLING, "spelling-letters": "X" });
  assert.deepEqual(renderedEntries(p).at(-1).filter((e) => e.kind === "spelling").map((e) => e.letters), ["X"]);
});

test("puts a rule's problem under each row with its letters", async () => {
  const check = (pack) => JSON.stringify(pack.includes('match = "x"') ? [{ rule: "x", message: "bad" }] : []);
  const entries = [S, spellingEntry("2", "x", ["s"]), spellingEntry("3", "X", ["s"])];
  const p = await zazaki({}, { edeng: edengWith({ check }), entries });
  assert.deepEqual(rowsOf(p, "spelling").filter((row) => row.children.length === 1).map(text), ["Bad.", "Bad."]);
});

test("says that another spelling with the same letters is used", async () => {
  const onlyFirst = (init) => {
    const { entries } = JSON.parse(init.body);
    return [200, packOf({ entries: entries.filter((e) => e.letters !== "x" || e.exampleWritten === "x") })];
  };
  const entries = [S, spellingEntry("2", "x", ["s"]), spellingEntry("3", "x", ["s", "s"], { exampleWritten: "xx" })];
  const p = await zazaki({ [RENDER]: onlyFirst }, { entries });
  assert.match(text(rowsOf(p, "spelling").at(-1)), /Another spelling with the same letters/);
});

test("puts a refused entry under its row also after other rows were removed", async () => {
  const check = (pack) => JSON.stringify(pack.includes('match = "x"') ? [{ rule: "x", message: "bad" }] : []);
  const refuseY = (init) => {
    const { entries } = JSON.parse(init.body);
    const at = entries.findIndex((e) => e.letters === "y");
    return at >= 0 && !entries.some((e) => e.letters === "x")
      ? [422, { error: "invalid-entry", entry: at, detail: "blank word" }] : rendered(init);
  };
  const entries = [S, spellingEntry("2", "x", ["s"]), spellingEntry("3", "y", ["s"])];
  const p = await zazaki({ [RENDER]: refuseY }, { edeng: edengWith({ check }), entries });
  const problems = rowsOf(p, "spelling").map(text);
  assert.equal(problems.length, 4);
  assert.deepEqual([problems[1], problems[3]], ["Bad.", "Blank word."]);
});

test("says that it is not clear whether an entry was withdrawn", async () => {
  const p = await zazaki({ [`${ENTRIES}/1`]: [500, { detail: "boom" }] }, { entries: [S] });
  await named(p, "sound", "Withdraw s").listeners.click();
  await named(p, "sound", "Yes, withdraw s").listeners.click();
  assert.match(p.status(), /^It is not clear if it was withdrawn: boom\. Check the table/);
});

test("drops the candidates when vowel or consonant changes", async () => {
  const p = await zazaki({}, { edeng: edengWith({ nearest: () => '["a"]' }) });
  await p.press("sound-pick");
  await settle();
  p.element("sound-class").listeners.input();
  assert.equal(p.element("sound-candidates").children.length, 0);
});

test("draws the rows again when the voices arrive", async () => {
  const slow = held();
  const pending = zazaki({ "/languages/zza/base-voices": slow.route }, { entries: [S] });
  await settle();
  slow.release([200, [voice("first", ["s"])]]);
  const p = await pending;
  assert.equal(named(p, "sound", "Listen to s").attributes["aria-disabled"], "false");
});

test("says to remove stress marks that the rules do not produce", async () => {
  const check_examples = () => JSON.stringify([{ rule: "x", word: "as", expected: "ˈa s", got: "a s", fired: true }]);
  const p = await zazaki({}, { edeng: edengWith({ check_examples }), entries: [S] });
  await type(p, "spelling", { ...SPELLING, "spelling-said": "ˈa s" });
  assert.match(p.element("spelling-problem").textContent, /Remove the stress marks \(ˈ ˌ\) from the reading/);
  assert.equal(p.element("spelling-said").value, "ˈa s");
});

const spellingRow = (id, letters, exampleWritten) =>
  ({ id, form: { kind: "spelling", letters, sounds: [letters], exampleWritten, exampleSaid: [letters] } });

/** A pack that holds the spelling `s` and lacks `x`, with one failure of the rule `s`. */
async function problemsOfS(word) {
  const failure = { rule: "s", word, expected: "a", got: "b", fired: true };
  const tools = {
    render: async () => ({ pack: 'match = "s"\nsounds = "s"' }),
    edeng: { check: () => "[]", check_examples: () => JSON.stringify([failure]), phonemize: () => "s x" },
  };
  const { problems } = await checkRows([spellingRow("1", "s", "sx"), spellingRow("2", "x", "x")], tools);
  return problems.get("1");
}

test("does not count a row as failed for the example word of another", async () => {
  assert.deepEqual(await problemsOfS("other"), ['"other" is read "b", not "a".']);
});

for (const [name, word] of [["its own example word", "sx"], ["no word", undefined]]) {
  test(`counts a row as failed for a failure with ${name}`, async () => {
    assert.deepEqual(await problemsOfS(word), ['The example cannot be read until the spelling "x" is corrected.']);
  });
}

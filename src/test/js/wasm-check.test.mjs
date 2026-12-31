// Runs the tables and the draft check with eDeng's released module on a pack that PackFile rendered.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import * as edeng from "../../main/resources/static/vendor/edeng_wasm.js";
import { checkRows } from "../../main/resources/static/volunteer-check.js";
import {
  ENTRIES as SAVE, RENDER, named, rowsOf, sent, settle, soundEntry, spellingEntry, text, type, voice, zazaki,
} from "./entries.mjs";

edeng.initSync({
  module: readFileSync(new URL("../../main/resources/static/vendor/edeng_wasm_bg.wasm", import.meta.url)),
});

// VolunteerPageFixtureTest keeps this file equal to what PackFile renders.
const PACK = readFileSync(new URL("../resources/pack/volunteer-page.toml", import.meta.url), "utf8");
const ENTRIES = [
  soundEntry("1", "a", { soundClass: "VOWEL", exampleWord: "a" }),
  soundEntry("2", "t", { exampleWord: "ta" }),
  soundEntry("3", "ʃ", { exampleWord: "şa" }),
  spellingEntry("4", "a", ["a"]),
  spellingEntry("5", "t", ["t"]),
  spellingEntry("6", "ş", ["ʃ"], { exampleWritten: "şa", exampleSaid: ["ʃ", "a"] }),
];
const module = () => ({ ...edeng, default: async () => {} });
const RULE = (match, sounds, said) =>
  `\n[[pass.rule]]\nmatch = "${match}"\nsounds = "${sounds}"\nexamples = [["${match}", "${said}"]]\n`;

/** The server's answer: the fixture, with a bad rule while the request holds the spelling `b`. */
const render = (init) => [200,
  JSON.parse(init.body).entries.some((entry) => entry.letters === "b") ? PACK + RULE("b", "t", "a") : PACK];

const problemRows = (p) => rowsOf(p, "spelling").filter((row) => row.children.length === 1).map(text);
// A voice that has every sound, so that no row carries a note about an approximation.
const VOICES = { "/languages/zza/base-voices": [200, [voice("first", ["a", "t", "ʃ"])]], [RENDER]: render };

test("finds no problem in the pack that PackFile renders", async () => {
  const p = await zazaki(VOICES,{ edeng: module, entries: ENTRIES });
  assert.deepEqual(problemRows(p), []);
  assert.equal(p.element("table-problem").hidden, true);
  assert.equal(p.element("check-note").hidden, true);
  assert.equal(text(rowsOf(p, "spelling")[2].children[2]), edeng.phonemize(PACK, "şa"));
  assert.deepEqual(p.errors, []);
});

test("blames only the bad row between two good ones", async () => {
  const entries = [...ENTRIES.slice(0, 4), spellingEntry("7", "b", ["t"], { exampleSaid: ["a"] }),
    ...ENTRIES.slice(4)];
  const p = await zazaki(VOICES,{ edeng: module, entries });
  const rows = rowsOf(p, "spelling");
  assert.equal(problemRows(p).length, 1);
  assert.match(text(rows[2]), /"b" is read/);
  assert.equal(text(rows.at(-1).children[2]), edeng.phonemize(PACK, "şa"));
});

/** The fixture with the request's inventory and alphabet and one rule for each of its spellings. */
const fromRequest = (init) => {
  const { entries } = JSON.parse(init.body);
  const sounds = (soundClass) =>
    JSON.stringify(entries.filter((entry) => entry.soundClass === soundClass).map((entry) => entry.symbol));
  const spellings = entries.filter((entry) => entry.kind === "spelling");
  const alphabet = [...new Set(spellings.flatMap((entry) => [...entry.letters.toLowerCase()]))].join("");
  const head = PACK.split("[[pass.rule]]")[0]
    .replace(/^vowels = .*$/m, `vowels = ${sounds("VOWEL")}`)
    .replace(/^consonants = .*$/m, `consonants = ${sounds("CONSONANT")}`)
    .replace(/^alphabet = .*$/m, `alphabet = ${JSON.stringify(alphabet)}`);
  return [200, head + spellings
    .map((entry) => RULE_OF(entry.exampleWritten, entry.letters, entry.sounds.join(""), entry.exampleSaid.join("")))
    .join("")];
};
const RULE_OF = (word, match, sounds, said) =>
  `\n[[pass.rule]]\nmatch = "${match}"\nsounds = "${sounds}"\nexamples = [["${word}", "${said}"]]\n`;

const SOUNDS = ENTRIES.slice(0, 3);
const spelt = (id, letters, sound, word, said, changes) =>
  spellingEntry(id, letters, [sound], { exampleWritten: word, exampleSaid: said, ...changes });
const A = spelt("4", "a", "a", "a", ["a"]);
// Both examples use the letter `a`.
const USERS = [spelt("5", "t", "t", "ta", ["t", "a"]), ENTRIES[5]];
const listens = (p) => ["Listen to t", "Listen to ş"]
  .map((label) => named(p, "spelling", label).attributes["aria-disabled"]);
/** A page with these entries, on which a save succeeds. */
const saving = (entries) => zazaki({ ...VOICES, [RENDER]: fromRequest,
  [SAVE]: (init) => (init.method === undefined ? [200, entries] : [201, {}]) }, { edeng: module });

test("blames only the wrong reading although other examples use its letter", async () => {
  const entries = [...SOUNDS, spelt("4", "a", "a", "a", ["t"]), ...USERS];
  const p = await saving(entries);
  assert.equal(problemRows(p).length, 1);
  assert.match(problemRows(p)[0], /"a" is read "a", not "t"/);
  assert.deepEqual(listens(p), ["false", "false"]);
});

test("says at the form which words a draft changes, and still sends it", async () => {
  const p = await saving([...SOUNDS, A, ...USERS]);
  await type(p, "spelling",
    { "spelling-letters": "a", "spelling-sounds": "t", "spelling-example": "a", "spelling-said": "t" });
  assert.equal(p.element("spelling-changes").textContent, 'This changes how "ta", "şa" are read.');
  assert.deepEqual(problemRows(p), []);
  assert.deepEqual(listens(p), ["false", "false"]);
  await p.send("spelling-form");
  await settle();
  assert.equal(sent(p, SAVE).length, 1);
});

test("does not send a draft whose own example fails", async () => {
  const p = await saving([...SOUNDS, A, ...USERS]);
  await type(p, "spelling",
    { "spelling-letters": "a", "spelling-sounds": "a", "spelling-example": "a", "spelling-said": "t" });
  await p.send("spelling-form");
  await settle();
  assert.deepEqual(sent(p, SAVE), []);
  assert.match(p.status(), /^Not sent: "a" is read "a", not "t"/);
});

/** Like `fromRequest`, and like /packs/render it leaves out a spelling of a sound that is not listed. */
const leavingOut = (init) => {
  const { entries } = JSON.parse(init.body);
  const listed = entries.filter((entry) => entry.kind === "sound").map((entry) => entry.symbol);
  const known = entries.filter((entry) => entry.kind !== "spelling" || entry.sounds.every((s) => listed.includes(s)));
  return fromRequest({ body: JSON.stringify({ entries: known }) });
};
const LEFT_OUT = spelt("7", "s", "x", "a", ["a"]);
const T = spelt("5", "t", "t", "ta", ["t", "a"]);
const CANNOT_READ = 'The example cannot be read until the spelling "s" is corrected.';
const pageLeavingOut = (entries) => zazaki({ ...VOICES, [RENDER]: leavingOut,
  [SAVE]: (init) => (init.method === undefined ? [200, entries] : [201, {}]) }, { edeng: module });

test("says that a stored example cannot be read while the server leaves out a spelling it needs", async () => {
  const p = await pageLeavingOut([...SOUNDS, A, spelt("5", "t", "t", "tas", ["t", "a", "ʃ"]), LEFT_OUT]);
  assert.equal(problemRows(p).length, 2);
  assert.match(problemRows(p)[0], new RegExp(CANNOT_READ));
  assert.doesNotMatch(problemRows(p).join(" "), /is read/);
});

for (const [how, said] of [["a typed reading", "t a ʃ"], ["no typed reading", ""]]) {
  test(`does not send a draft with ${how} whose example needs a left-out spelling`, async () => {
    const p = await pageLeavingOut([...SOUNDS, A, LEFT_OUT]);
    await type(p, "spelling",
      { "spelling-letters": "t", "spelling-sounds": "t", "spelling-example": "tas", "spelling-said": said });
    assert.equal(p.element("spelling-problem").textContent, CANNOT_READ);
    await p.send("spelling-form");
    await settle();
    assert.deepEqual(sent(p, SAVE), []);
    assert.equal(p.status(), `Not sent: ${CANNOT_READ}`);
  });
}

test("reads an example whose left-out letters belong to a longer spelling of the pack", async () => {
  const p = await pageLeavingOut([...SOUNDS, A, T, spelt("8", "as", "a", "tas", ["t", "a"]), LEFT_OUT]);
  assert.equal(problemRows(p).length, 1);
  assert.doesNotMatch(problemRows(p)[0], /cannot be read/);
});

const WALK_SOUNDS = [...SOUNDS, soundEntry("s", "s", { exampleWord: "sa" }),
  soundEntry("h", "h", { exampleWord: "ha" }), soundEntry("i", "i", { soundClass: "VOWEL", exampleWord: "i" })];
const WALK_VOICES = {
  ...VOICES, "/languages/zza/base-voices": [200, [voice("first", ["a", "t", "ʃ", "s", "h", "i"])]],
};
const walkPage = (entries) => zazaki({ ...WALK_VOICES, [RENDER]: leavingOut,
  [SAVE]: (init) => (init.method === undefined ? [200, entries] : [201, {}]) }, { edeng: module });
const rule = (letters, sound, word, said) => spelt(`w-${letters}`, letters, sound, word, said.split(" "));
// The server leaves these out, because nobody listed the sound `x`.
const gone = (letters) => rule(letters, "x", "a", "a");
const S = rule("s", "s", "sa", "s a");
const H = rule("h", "h", "ha", "h a");
const names = (letters) => new RegExp(`cannot be read until the spelling "${letters}" is corrected`);

const WALKS = [
  ["that shorter spellings read", [S, H, A], rule("t", "t", "tsha", "t s h a"), gone("sh"), null],
  ["expected as the left-out spelling reads it", [S, H, A], rule("t", "t", "tsha", "t ʃ a"), gone("sh"), names("sh")],
  ["where the longest spelling leaves a left-out letter", [A, rule("as", "a", "as", "a")],
    rule("ta", "t", "tas", "t a"), gone("s"), names("s")],
  ["where a left-out spelling starts before the unread letter", [A], rule("t", "t", "tsa", "t a"), gone("ts"),
    names("ts")],
  ["in capitals with a letter that no held spelling reads", [A], rule("t", "t", "TSA", "t a"), gone("s"), names("s")],
  ["written with a combining mark", [S, A], rule("t", "t", "ts\u0327a", "t ʃ a"), gone("ş"), names("ş")],
  ["whose marked letter no held spelling reads", [A], rule("t", "t", "tşa", "t a"), gone("ş"), names("ş")],
  ["that the longer of two spellings reads", [rule("ab", "t", "ab", "t")],
    rule("abb", "a", "abb", "a"), gone("b"), null],
  ["that the longer spelling reads differently", [rule("ab", "t", "ab", "t")],
    rule("abb", "a", "abb", "t"), gone("b"), /"abb" is read "a", not "t"/],
  ["in capitals with a mark that eDeng drops", [S, A], rule("t", "t", "TS\u0327A", "t s a"), gone("ş"), null],
  ["whose marked letter eDeng reads without the mark", [S, A], rule("t", "t", "tşa", "t ʃ a"), gone("ş"), names("ş")],
  ["with a dotted capital I that eDeng reads as i", [A, rule("t", "t", "ta", "t a"), rule("i", "i", "i", "i")],
    rule("s", "s", "sİta", "s i t a"), gone("İ"), null],
  ["with a zero width non-joiner inside a spelling", [rule("sh", "ʃ", "sha", "ʃ a"), A],
    rule("t", "t", "ts\u200Cha", "t ʃ a"), gone("s"), null],
];

for (const [what, held, row, left, problem] of WALKS) {
  test(`judges a stored example ${what}`, async () => {
    const p = await walkPage([...WALK_SOUNDS, ...held, row, left]);
    const told = problemRows(p).join(" ");
    assert.equal(problemRows(p).length, problem ? 2 : 1, told);
    assert.match(told, problem ?? /./);
    assert.equal(/is read/.test(told), Boolean(problem?.source.includes("is read")), told);
  });

  test(`judges a draft example ${what}`, async () => {
    const p = await walkPage([...WALK_SOUNDS, ...held, left]);
    await type(p, "spelling", { "spelling-letters": row.letters, "spelling-sounds": row.sounds.join(" "),
      "spelling-example": row.exampleWritten, "spelling-said": row.exampleSaid.join(" ") });
    await p.send("spelling-form");
    await settle();
    assert.equal(sent(p, SAVE).length, problem ? 0 : 1, p.status());
    assert.match(p.element("spelling-problem").textContent, problem ?? /^$/);
  });
}

for (const [what, held, row, left] of WALKS.filter(([, , , , problem]) => !problem)) {
  test(`fills the reading of a draft example ${what}`, async () => {
    const p = await walkPage([...WALK_SOUNDS, ...held, left]);
    await type(p, "spelling", { "spelling-letters": row.letters, "spelling-sounds": row.sounds.join(" "),
      "spelling-example": row.exampleWritten });
    assert.equal(p.element("spelling-said").value.replaceAll(" ", ""), row.exampleSaid.join(""));
    await p.send("spelling-form");
    await settle();
    assert.equal(sent(p, SAVE).length, 1, p.status());
  });
}

test("says that a word with an unread letter cannot be read although its example passes", async () => {
  const rows = [...WALK_SOUNDS, A, rule("t", "t", "tsa", "t a"), gone("s")].map((form) => ({ id: form.id, form }));
  const [, pack] = leavingOut({ body: JSON.stringify({ entries: rows.map((row) => row.form) }) });
  assert.deepEqual(JSON.parse(edeng.check_examples(pack)), []);
  const report = await checkRows(rows, { render: async () => ({ pack }), edeng });
  assert.match(report.problems.get("w-t").join(" "), names("s"));
});

test("asks eDeng to read no example while the pack lacks no spelling", async () => {
  const asked = [];
  const counting = { ...edeng, phonemize: (pack, word) => asked.push(word) && edeng.phonemize(pack, word) };
  const rows = ENTRIES.map((form) => ({ id: form.id, form }));
  const report = await checkRows(rows, { render: async () => ({ pack: PACK }), edeng: counting });
  assert.deepEqual([...report.problems], []);
  assert.deepEqual(asked, []);
});

test("does not list a word as changed by a left-out draft when its shorter spellings read it", async () => {
  const p = await walkPage([...WALK_SOUNDS, S, H, A, rule("t", "t", "tsha", "t s h a")]);
  await type(p, "spelling",
    { "spelling-letters": "sh", "spelling-sounds": "x", "spelling-example": "sha", "spelling-said": "ʃ a" });
  assert.equal(p.element("spelling-changes").textContent, "");
  assert.equal(problemRows(p).length, 0);
});

test("fills the reading with eDeng's own answer", async () => {
  const p = await zazaki({ [RENDER]: render }, { edeng: module, entries: ENTRIES });
  await type(p, "spelling", { "spelling-letters": "ş", "spelling-sounds": "ʃ", "spelling-example": "şat" });
  assert.equal(p.element("spelling-said").value, edeng.phonemize(PACK, "şat"));
});

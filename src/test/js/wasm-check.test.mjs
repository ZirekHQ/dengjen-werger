// Runs the tables and the draft check with eDeng's released module on a pack that PackFile rendered.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import * as edeng from "../../main/resources/static/vendor/edeng_wasm.js";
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

/** The fixture's inventory with one rule for each spelling of the request. */
const fromRequest = (init) => [200, PACK.split("[[pass.rule]]")[0] + JSON.parse(init.body).entries
  .filter((entry) => entry.kind === "spelling")
  .map((entry) => RULE_OF(entry.exampleWritten, entry.letters, entry.sounds.join(""), entry.exampleSaid.join("")))
  .join("")];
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

test("fills the reading with eDeng's own answer", async () => {
  const p = await zazaki({ [RENDER]: render }, { edeng: module, entries: ENTRIES });
  await type(p, "spelling", { "spelling-letters": "ş", "spelling-sounds": "ʃ", "spelling-example": "şat" });
  assert.equal(p.element("spelling-said").value, edeng.phonemize(PACK, "şat"));
});

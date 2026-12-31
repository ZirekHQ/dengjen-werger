// Runs the tables and the draft check with eDeng's released module on a pack that PackFile rendered.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import * as edeng from "../../main/resources/static/vendor/edeng_wasm.js";
import { RENDER, rowsOf, soundEntry, spellingEntry, text, type, voice, zazaki } from "./entries.mjs";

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

test("fills the reading with eDeng's own answer", async () => {
  const p = await zazaki({ [RENDER]: render }, { edeng: module, entries: ENTRIES });
  await type(p, "spelling", { "spelling-letters": "ş", "spelling-sounds": "ʃ", "spelling-example": "şat" });
  assert.equal(p.element("spelling-said").value, edeng.phonemize(PACK, "şat"));
});

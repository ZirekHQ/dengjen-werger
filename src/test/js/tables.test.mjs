import assert from "node:assert/strict";
import { test } from "node:test";
import {
  ENTRIES, SPEECH, buttons, cells, edengWith, named, rowsOf, sent, settle, soundEntry, spellingEntry, text, zazaki,
} from "./entries.mjs";
import { held } from "./page.mjs";

const SH = soundEntry("1", "ʃ", { exampleWord: "şa", note: "as in shoe", status: "approved" });
const A = soundEntry("2", "a", { soundClass: "VOWEL", exampleWord: "av", status: "landed", oneSpeaker: true });
const SPELLS_SH = spellingEntry("3", "ş", ["ʃ"], { exampleWritten: "şa", exampleSaid: ["ˈʃ", "a"] });

const columns = (row) => cells(row).map(text);

test("shows the letters, the sounds like, the sounds text and the status of each entry", async () => {
  const p = await zazaki({}, { entries: [SH, A, SPELLS_SH] });
  const [sh, a] = rowsOf(p, "sound");
  assert.deepEqual(columns(sh).slice(0, 3), ["ş", "as in shoe", "ʃ"]);
  assert.equal(columns(sh)[4], "approved");
  assert.deepEqual(columns(a).slice(0, 3), ["a", "av", "a"]);
  assert.equal(text(cells(a)[4].children[0]), "in eDeng, one speaker");
  assert.equal(cells(sh)[0].attributes.lang, "zza");
  const [spelling] = rowsOf(p, "spelling");
  assert.deepEqual(columns(spelling).slice(0, 3), ["ş", "şa", "ş a"]);
  assert.equal(p.element("sound-content").hidden, false);
});

for (const [changes, words] of [
  [{ status: "pending_review" }, "waiting for a second speaker"],
  [{ status: "one_speaker" }, "one speaker"],
  [{ status: "rejected" }, "rejected by a speaker"],
  [{ status: "approved", waitingForMaintainer: true }, "approved, a maintainer still has to add the rule by hand"],
]) {
  test(`says "${words}"`, async () => {
    const p = await zazaki({}, { entries: [soundEntry("1", "s", changes)] });
    assert.equal(columns(rowsOf(p, "sound")[0])[4], words);
  });
}

test("offers to change and withdraw only an own entry to a volunteer", async () => {
  const p = await zazaki({}, { entries: [soundEntry("1", "s"), soundEntry("2", "m", { mine: true })] });
  const labels = buttons(p.element("sound-rows")).map((button) => button.attributes["aria-label"]);
  assert.deepEqual(labels, ["Listen to s", "Listen to m", "Change m", "Withdraw m"]);
});

test("offers to change any entry to a maintainer, and never to withdraw a landed one", async () => {
  const p = await zazaki({ "/hand-rules": [200, []] },
    { role: "maintainer", entries: [soundEntry("1", "s", { status: "landed" })] });
  const labels = buttons(p.element("sound-rows")).map((button) => button.attributes["aria-label"]);
  assert.deepEqual(labels, ["Listen to s", "Change s"]);
});

test("plays a row's sound in the chosen voice", async () => {
  const p = await zazaki({}, { entries: [SPELLS_SH, SH] });
  await named(p, "spelling", "Listen to ş").listeners.click();
  assert.deepEqual(sent(p, SPEECH), [{ phonemes: ["ş", "a"], voice: "first" }]);
});

test("strips stress marks and keeps the words apart", async () => {
  const edeng = edengWith({ phonemize: () => "ˈt a | ˌt a" });
  const p = await zazaki({}, { edeng, entries: [spellingEntry("1", "ta", ["t"]), soundEntry("2", "t")] });
  await named(p, "spelling", "Listen to ta").listeners.click();
  assert.deepEqual(sent(p, SPEECH)[0].phonemes, ["t", "a", " ", "t", "a"]);
});

const nearest = (list) => {
  const [sound] = JSON.parse(list);
  if (sound === "q") throw "no nearest sound for q";
  return JSON.stringify(sound === "ʃ" ? { phonemes: ["s"], approximate: [["ʃ", "s"]] }
    : { phonemes: [sound], approximate: [] });
};

test("says in words what a voice replaces, under the row", async () => {
  const p = await zazaki({}, { edeng: edengWith({ map_to: nearest }), entries: [SH] });
  const [row, notes] = rowsOf(p, "sound");
  assert.equal(text(notes), "approximate: ʃ plays as s");
  assert.equal(named(p, "sound", "Listen to ʃ").attributes["aria-describedby"], "notes-1");
  assert.equal(cells(notes)[0].id, "notes-1");
  assert.equal(cells(row).length, 5);
});

test("names a symbol without a nearest sound and disables that row's audio only", async () => {
  const entries = [soundEntry("1", "q"), soundEntry("2", "s")];
  const p = await zazaki({}, { edeng: edengWith({ map_to: nearest }), entries });
  const mute = named(p, "sound", "Listen to q");
  assert.equal(mute.attributes["aria-disabled"], "true");
  assert.equal(named(p, "sound", "Listen to s").attributes["aria-disabled"], "false");
  assert.match(text(rowsOf(p, "sound")[1]), /no nearest sound for q/);
  await mute.listeners.click();
  assert.equal(p.status(), "No audio for q: no nearest sound for q.");
  assert.deepEqual(sent(p, SPEECH), []);
});

test("says once near the table that the engine does not answer", async () => {
  const p = await zazaki({ [SPEECH]: [503, { detail: "the voice is not available right now" }] }, { entries: [SH] });
  await named(p, "sound", "Listen to ʃ").listeners.click();
  assert.match(p.element("audio-note").textContent, /the voice engine does not answer/);
  assert.equal(p.element("audio-note").hidden, false);
});

test("says why Listen does nothing when no voice is installed", async () => {
  const p = await zazaki({ "/languages/zza/base-voices": [200, []] }, { entries: [SH] });
  assert.match(p.element("audio-note").textContent, /no voice is installed/);
  const listen = named(p, "sound", "Listen to ʃ");
  assert.equal(listen.attributes["aria-disabled"], "true");
  await listen.listeners.click();
  assert.equal(p.status(), "No audio: no voice is installed.");
});

test("says why Listen does nothing when the chosen voice cannot be loaded", async () => {
  const p = await zazaki({ "/languages/zza/base-voices": [200, { voices: [], unavailable: "gone" }] },
    { entries: [SH] });
  await named(p, "sound", "Listen to ʃ").listeners.click();
  assert.equal(p.status(), "No audio: the chosen voice cannot be loaded now.");
});

test("keeps the focus on the same button through a redraw", async () => {
  const p = await zazaki({}, { entries: [soundEntry("1", "s", { mine: true })] });
  named(p, "sound", "Withdraw s").focus();
  await named(p, "sound", "Withdraw s").listeners.click();
  const keep = named(p, "sound", "Keep s");
  keep.focus();
  await keep.listeners.click();
  assert.equal(p.focused(), named(p, "sound", "Withdraw s"));
});

test("asks once before it withdraws", async () => {
  const mine = soundEntry("1", "s", { mine: true });
  const p = await zazaki({ [`${ENTRIES}/1`]: [204, ""] }, { entries: [mine] });
  await named(p, "sound", "Withdraw s").listeners.click();
  assert.equal(p.sent(`${ENTRIES}/1`), 0);
  await named(p, "sound", "Yes, withdraw s").listeners.click();
  await settle();
  assert.equal(p.sent(`${ENTRIES}/1`), 1);
  assert.equal(p.status(), "Withdrawn: s.");
});

test("says that nothing was withdrawn when the pack cannot be checked", async () => {
  const mine = soundEntry("1", "s", { mine: true });
  const refusal = [503, { error: "pack-unchecked", detail: "the pack cannot be checked" }];
  const p = await zazaki({ [`${ENTRIES}/1`]: refusal }, { entries: [mine] });
  await named(p, "sound", "Withdraw s").listeners.click();
  await named(p, "sound", "Yes, withdraw s").listeners.click();
  assert.equal(p.status(), "Not withdrawn: the pack cannot be checked. Nothing was changed. Try again later.");
});

test("names the entry that has the line of a left-out one", async () => {
  const leftOutFor = { letters: "<b>kk</b>", exampleWritten: "ka" };
  const p = await zazaki({}, { entries: [SH, spellingEntry("3", "k", ["ʃ"], { leftOutFor })] });
  const [, notes] = rowsOf(p, "spelling");
  assert.equal(text(notes), "Left out of eDeng: it takes one line for this entry and for “<b>kk</b>” as in “ka”, "
    + "and that entry was chosen for the line.");
});

test("isolates a right-to-left entry that has the line of a left-out one", async () => {
  const leftOutFor = { letters: "ش", exampleWritten: "شا" };
  const p = await zazaki({}, { entries: [SH, spellingEntry("3", "k", ["ʃ"], { leftOutFor })] });
  const [, notes] = rowsOf(p, "spelling");
  assert.match(text(notes), /for “\u2068ش\u2069” as in “\u2068شا\u2069”, and/);
});

test("says what to do when a hand-edited file of eDeng still holds the entry", async () => {
  const mine = soundEntry("1", "s", { mine: true });
  const refusal = [409, { error: "held-by-hand", detail: "eDeng still holds it" }];
  const p = await zazaki({ [`${ENTRIES}/1`]: refusal }, { entries: [mine] });
  await named(p, "sound", "Withdraw s").listeners.click();
  await named(p, "sound", "Yes, withdraw s").listeners.click();
  assert.equal(p.status(),
    "Not withdrawn: eDeng still holds it. Ask a maintainer to take it out of eDeng, then withdraw it again.");
});

test("reads a typed word and plays it", async () => {
  const p = await zazaki({}, { entries: [SPELLS_SH, SH] });
  p.element("try-word").value = "şa";
  await p.send("try-form");
  assert.equal(p.element("try-sounds").textContent, "ş a");
  assert.deepEqual(sent(p, SPEECH).at(-1).phonemes, ["ş", "a"]);
});

test("keeps the reading of a newer word when the audio of an older one arrives", async () => {
  const slow = held();
  const p = await zazaki({ [SPEECH]: slow.route },
    { edeng: edengWith({ map_to: nearest }), entries: [SPELLS_SH, SH] });
  p.element("try-word").value = "ʃ";
  const older = p.send("try-form");
  await settle();
  p.element("try-word").value = "s";
  const newer = p.send("try-form");
  await settle();
  slow.release([200, ""]);
  await Promise.all([older, newer]);
  assert.equal(p.element("try-sounds").textContent, "s");
});

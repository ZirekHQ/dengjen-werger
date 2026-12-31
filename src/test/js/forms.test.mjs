import assert from "node:assert/strict";
import { test } from "node:test";
import {
  ENTRIES, RENDER, edengWith, fill, named, rendered, sent, settle, soundEntry, spellingEntry, type, voice, zazaki,
} from "./entries.mjs";
import { held, tick } from "./page.mjs";

const SOUNDS = [soundEntry("1", "a", { soundClass: "VOWEL", exampleWord: "av" }), soundEntry("2", "s")];
const SPELLING = { "spelling-letters": "s", "spelling-sounds": "s", "spelling-example": "as" };
const SOUND = { "sound-letters": "ş", "sound-example": "şa", "sound-symbol": "ʃ" };

/** Answers a GET with the entries and any other request with `answer`. */
const entriesRoute = (answer, entries = SOUNDS) => (init) => (init.method === undefined ? [200, entries] : answer);
const submit = async (p, kind) => {
  await p.send(`${kind}-form`);
  await settle();
};
const problem = (p, kind) => p.element(`${kind}-problem`).textContent;

test("fills the reading of the example word and saves the spelling", async () => {
  const p = await zazaki({ [ENTRIES]: entriesRoute([201, {}]) });
  await type(p, "spelling", SPELLING);
  assert.equal(p.element("spelling-said").value, "a s");
  await submit(p, "spelling");
  assert.deepEqual(sent(p, ENTRIES), [{ kind: "spelling", letters: "s", sounds: ["s"], exampleWritten: "as",
    exampleSaid: ["a", "s"], note: null }]);
  assert.equal(p.status(), "Saved. Your spelling now waits for a second speaker.");
  assert.equal(p.element("spelling-letters").value, "");
});

test("keeps the reading that the volunteer corrected", async () => {
  const p = await zazaki({}, { entries: SOUNDS });
  await type(p, "spelling", SPELLING);
  await type(p, "spelling", { "spelling-said": "ˈa s" });
  await type(p, "spelling", { "spelling-note": "like sun" });
  assert.equal(p.element("spelling-said").value, "ˈa s");
});

test("offers the spelling form the letter of a new sound", async () => {
  const p = await zazaki({ [ENTRIES]: entriesRoute([201, {}]) });
  await type(p, "sound", SOUND);
  await submit(p, "sound");
  assert.equal(p.element("spelling-letters").value, "ş");
  assert.equal(p.element("spelling-sounds").value, "ʃ");
  assert.equal(p.element("spelling-example").value, "şa");
  assert.match(p.status(), /A pack needs a spelling before it can be read/);
});

for (const id of ["spelling-letters", "spelling-sounds", "spelling-example", "spelling-said"]) {
  test(`offers nothing over a value typed in ${id}`, async () => {
    const p = await zazaki({ [ENTRIES]: entriesRoute([201, {}]) });
    p.element(id).value = "m";
    await type(p, "sound", SOUND);
    await submit(p, "sound");
    const typed = { "spelling-letters": "", "spelling-sounds": "", "spelling-example": "", "spelling-said": "",
      [id]: "m" };
    for (const [field, value] of Object.entries(typed)) assert.equal(p.element(field).value, value, field);
    assert.equal(p.status(), "Saved. Your sound now waits for a second speaker.");
  });
}

test("changes an own entry in place", async () => {
  const mine = soundEntry("2", "s", { mine: true });
  const p = await zazaki({ [`${ENTRIES}/2`]: [201, {}] }, { entries: [mine] });
  await named(p, "sound", "Change s").listeners.click();
  assert.equal(p.element("sound-symbol").value, "s");
  assert.equal(p.element("sound-cancel").hidden, false);
  await type(p, "sound", { "sound-symbol": "z" });
  await submit(p, "sound");
  assert.equal(sent(p, `${ENTRIES}/2`, "PUT")[0].symbol, "z");
  assert.equal(p.element("sound-cancel").hidden, true);
});

for (const [error, status, next] of [
  ["conflict", 409, "change the one that holds this"],
  ["key-taken", 409, "Change or withdraw the entry that holds it first"],
  ["rejected-by-speaker", 409, "Ask a maintainer"],
  ["pack-unchecked", 503, "Nothing was changed. Try again later."],
  ["terms-missing", 403, "Use Change your terms"],
  ["not-a-speaker", 403, "invitation link"],
]) {
  test(`explains a refusal ${error} and what to do next`, async () => {
    const p = await zazaki({ [ENTRIES]: entriesRoute([status, { error, detail: "the server's words" }]) });
    await type(p, "sound", SOUND);
    await submit(p, "sound");
    assert.ok(p.status().startsWith("Not saved: the server's words. "), p.status());
    assert.ok(p.status().includes(next), p.status());
    assert.equal(p.element("sound-symbol").value, "ʃ");
  });
}

/** eDeng that refuses the rule of these letters, as long as the pack holds it. */
const refusing = (letters) => edengWith({
  check: (pack) => JSON.stringify(pack.includes(`match = "${letters}"`) ? [{ rule: letters, message: "bad" }] : []),
});

test("puts a problem under its row and goes on with the other rows", async () => {
  const entries = [...SOUNDS, spellingEntry("3", "a", ["a"]), spellingEntry("4", "x", ["s"]),
    spellingEntry("5", "s", ["s"])];
  const p = await zazaki({}, { edeng: refusing("x"), entries });
  const rows = p.element("spelling-rows").children;
  assert.equal(rows.length, 4);
  assert.equal(rows[2].children[0].children[0].textContent, "Bad.");
  assert.equal(named(p, "spelling", "Listen to s").attributes["aria-disabled"], "false");
  assert.equal(named(p, "spelling", "Listen to x").attributes["aria-disabled"], "true");
});

test("does not send a row with a problem of its own", async () => {
  const p = await zazaki({}, { edeng: refusing("s"), entries: SOUNDS });
  await type(p, "spelling", { ...SPELLING, "spelling-said": "a s" });
  assert.equal(problem(p, "spelling"), "Bad.");
  await submit(p, "spelling");
  assert.equal(p.status(), "Not sent: Bad.");
  assert.deepEqual(sent(p, ENTRIES), []);
});

test("blames the form's row for an unnamed problem when the pack is fine without it", async () => {
  const check = (pack) => JSON.stringify(pack.includes('match = "s"') ? [{ rule: null, message: "broken" }] : []);
  const p = await zazaki({}, { edeng: edengWith({ check }), entries: SOUNDS });
  await type(p, "spelling", SPELLING);
  assert.equal(problem(p, "spelling"), "Broken.");
  assert.equal(p.element("table-problem").hidden, true);
});

test("shows an unnamed problem above the table when no form row explains it", async () => {
  const check = () => JSON.stringify([{ rule: null, message: "broken" }]);
  const p = await zazaki({}, { edeng: edengWith({ check }), entries: SOUNDS });
  assert.equal(p.element("table-problem").textContent, "Broken.");
});

test("says which row the server's pack leaves out", async () => {
  const p = await zazaki({}, { entries: [spellingEntry("3", "x", ["q"])] });
  const rows = p.element("spelling-rows").children;
  assert.match(rows[1].children[0].children[0].textContent, /left out/);
});

test("puts an entry that the server refuses to render under its row", async () => {
  const refuse = (init) => (JSON.parse(init.body).entries.length > 1
    ? [422, { error: "invalid-entry", entry: 1, detail: "blank word" }] : rendered(init));
  const p = await zazaki({ [RENDER]: refuse }, { entries: SOUNDS });
  assert.equal(p.element("sound-rows").children[2].children[0].children[0].textContent, "Blank word.");
});

test("names a letter of the example word that no spelling reads", async () => {
  const phonemize = () => {
    throw "the pack has no rule that reads `q`";
  };
  const p = await zazaki({}, { edeng: edengWith({ phonemize }), entries: SOUNDS });
  await type(p, "spelling", { ...SPELLING, "spelling-example": "qs" });
  assert.match(problem(p, "spelling"), /reads `q`\. Use an example word whose letters all have a spelling/);
});

test("sends no render for content that did not change", async () => {
  const p = await zazaki({}, { entries: SOUNDS });
  await type(p, "sound", SOUND);
  const before = p.sent(RENDER);
  await type(p, "sound", SOUND);
  assert.equal(p.sent(RENDER), before);
});

test("never lets a late check overwrite a newer one", async () => {
  const slow = held();
  const p = await zazaki({}, { edeng: refusing("x"), entries: SOUNDS });
  p.routes[RENDER] = slow.route;
  fill(p, { ...SPELLING, "spelling-letters": "x", "spelling-said": "a s" });
  const older = p.element("spelling-form").listeners.input({ target: p.element("spelling-said") });
  await tick();
  p.routes[RENDER] = rendered;
  await type(p, "spelling", { "spelling-letters": "s" });
  slow.release([200, 'match = "x"']);
  await older;
  await settle();
  assert.equal(problem(p, "spelling"), "");
});

for (const [how, leave] of [
  ["a sign-out", (p) => p.press("sign-out")],
  ["a change of language", (p) => {
    p.element("language-choice").value = "kmr";
    return p.send("language-form");
  }],
]) {
  test(`drops a check that ends after ${how}`, async () => {
    const slow = held();
    const p = await zazaki({ "/languages/kmr/base-voices": [200, [voice("first", ["a"])]],
      "/languages/kmr/entries": [200, []] }, { edeng: refusing("s"), entries: SOUNDS });
    p.routes[RENDER] = slow.route;
    fill(p, { ...SPELLING, "spelling-said": "a s" });
    const pending = p.element("spelling-form").listeners.input({ target: p.element("spelling-said") });
    await tick();
    await leave(p);
    const renders = p.sent(RENDER);
    slow.release([200, 'match = "s"']);
    await pending;
    await settle();
    assert.equal(p.sent(RENDER), renders);
    assert.equal(problem(p, "spelling"), "");
    assert.equal(p.element("spelling-letters").value, "");
  });
}

test("says that the check is not available and still saves", async () => {
  const p = await zazaki({ [ENTRIES]: entriesRoute([201, {}]), [RENDER]: [503, { detail: "down" }] });
  assert.equal(p.element("check-note").hidden, false);
  await type(p, "spelling", { ...SPELLING, "spelling-said": "a s" });
  await submit(p, "spelling");
  assert.equal(sent(p, ENTRIES).length, 1);
});

test("saves with neither the module nor the engine", async () => {
  const edeng = () => {
    throw new Error("download failed");
  };
  const p = await zazaki({ [ENTRIES]: entriesRoute([201, {}]), "/languages/zza/base-voices": [200, []] }, { edeng });
  await type(p, "spelling", { ...SPELLING, "spelling-said": "a s" });
  await submit(p, "spelling");
  assert.equal(sent(p, ENTRIES).length, 1);
  assert.equal(p.sent(RENDER), 0);
  assert.equal(p.status(), "Saved. Your spelling now waits for a second speaker.");
});

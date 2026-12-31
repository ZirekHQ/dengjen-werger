import assert from "node:assert/strict";
import { test } from "node:test";
import { ENTRIES, edengWith, sent, settle, soundEntry, type, zazaki } from "./entries.mjs";
import { ME, NEXT, ONE_SENTENCE, held, load, suggestion } from "./page.mjs";

const SOUNDS = [soundEntry("1", "a", { soundClass: "VOWEL", exampleWord: "av" }), soundEntry("2", "s")];
const FORMS = {
  sound: { "sound-letters": "ş", "sound-example": "şa", "sound-symbol": "ʃ" },
  spelling: { "spelling-letters": "s", "spelling-sounds": "s", "spelling-example": "as" },
};

/** Saves a filled form that the server refuses for `field`. */
async function refused(kind, field) {
  const detail = `${field} must not hold an invisible mark`;
  const answer = [422, { error: "direction-mark", detail, field }];
  const p = await zazaki({ [ENTRIES]: (init) => (init.method === undefined ? [200, SOUNDS] : answer) });
  await type(p, kind, FORMS[kind]);
  await p.send(`${kind}-form`);
  await settle();
  return { p, detail };
}

for (const [kind, field, id] of [
  ["sound", "symbol", "sound-symbol"], ["sound", "exampleWord", "sound-example"],
  ["sound", "note", "sound-note"], ["spelling", "letters", "spelling-letters"],
  ["spelling", "sounds", "spelling-sounds"], ["spelling", "exampleWritten", "spelling-example"],
  ["spelling", "exampleSaid", "spelling-said"], ["spelling", "note", "spelling-note"],
]) {
  test(`a ${kind} refused for its ${field} says so at the form and focuses ${id}`, async () => {
    const { p, detail } = await refused(kind, field);
    assert.equal(p.element(`${kind}-problem`).textContent, `${detail[0].toUpperCase()}${detail.slice(1)}.`);
    assert.equal(p.element(`${kind}-problem`).hidden, false);
    assert.equal(p.focused(), p.element(id));
  });
}

test("a refusal of a form that changed since Save does not blame the new text", async () => {
  const slow = held();
  const p = await zazaki({ [ENTRIES]: (init) => (init.method === undefined ? [200, SOUNDS] : slow.route()) });
  await type(p, "sound", FORMS.sound);
  const saving = p.send("sound-form");
  await settle();
  await type(p, "sound", { "sound-example": "şev" });
  const before = p.element("sound-problem").textContent;
  slow.release([422, { error: "direction-mark", detail: "exampleWord must not hold a mark", field: "exampleWord" }]);
  await saving;
  await settle();
  assert.match(p.status(), /^Not saved: exampleWord must not hold a mark\./);
  assert.equal(p.element("sound-problem").textContent, before);
  assert.notEqual(p.focused(), p.element("sound-example"));
});

const MARK = "\u202E";
const BLAMING = { check: () => JSON.stringify([{ message: "sound s is not in the inventory" }]) };
const UNREADABLE = { phonemize: () => { throw new Error("no rule matches the word"); } };

/** Types a filled form with `changes`, and saves it. */
async function saved(kind, changes, edeng) {
  const p = await zazaki({}, { entries: SOUNDS, edeng: edengWith(edeng) });
  await type(p, kind, { ...FORMS[kind], ...changes });
  const shown = p.element(`${kind}-problem`).textContent;
  await p.send(`${kind}-form`);
  await settle();
  return { p, shown };
}

for (const [kind, id, name] of [
  ["sound", "sound-symbol", "symbol"], ["sound", "sound-example", "example word"],
  ["spelling", "spelling-letters", "letters"], ["spelling", "spelling-sounds", "sounds"],
  ["spelling", "spelling-example", "example word as written"],
]) {
  for (const [eDeng, edeng] of [["is content", {}], ["finds a fault", BLAMING], ["cannot read the word", UNREADABLE]]) {
    test(`a direction mark in ${id} is named while typing and at Save when eDeng ${eDeng}`, async () => {
      const { p, shown } = await saved(kind, { [id]: `${FORMS[kind][id]}${MARK}` }, edeng);
      const message = `The ${name} must not hold an invisible character that changes text direction.`;
      assert.equal(shown, message);
      assert.equal(p.element(`${kind}-problem`).textContent, message);
      assert.equal(p.element("status").textContent, `Not sent: ${message}`);
      assert.equal(p.focused(), p.element(id));
      assert.deepEqual(sent(p, ENTRIES), []);
    });
  }
}

test("a direction mark in a typed reading is named at that field", async () => {
  const p = await zazaki({}, { entries: SOUNDS });
  await type(p, "spelling", FORMS.spelling);
  p.element("spelling-said").value = `a s${MARK}`;
  await p.element("spelling-form").listeners.input({ target: p.element("spelling-said") });
  await settle();
  await p.send("spelling-form");
  await settle();
  assert.match(p.element("spelling-problem").textContent, /^The sound of the example word must not hold an invisible/);
  assert.equal(p.focused(), p.element("spelling-said"));
  assert.deepEqual(sent(p, ENTRIES), []);
});

for (const [kind, id, name] of [
  ["sound", "sound-example", "example word"], ["spelling", "spelling-example", "example word as written"],
]) {
  test(`an email address in ${id} is named and focused there`, async () => {
    const { p } = await saved(kind, { [id]: "ana@example.org" });
    assert.equal(p.element(`${kind}-problem`).textContent, `The ${name} must not hold an email address.`);
    assert.equal(p.focused(), p.element(id));
    assert.deepEqual(sent(p, ENTRIES), []);
  });
}

test("an address with a no-break space before its at sign is one for the page too, as it is for the server", async () => {
  const { p } = await saved("spelling", { "spelling-example": "ana\u00A0@example.org" });
  assert.equal(p.element("spelling-problem").textContent, "The example word as written must not hold an email address.");
  assert.deepEqual(sent(p, ENTRIES), []);
});

test("an at sign without a domain is no email address", async () => {
  const { p } = await saved("sound", { "sound-example": "a@s" });
  assert.equal(sent(p, ENTRIES).length, 1);
});

test("phonemes in a suggestion are not marked as Kurmanji, and a respelling after them is", async () => {
  const phonemes = suggestion("1", "av", "aw");
  phonemes[1].sayKind = "phonemes";
  const answers = [phonemes, suggestion("2", "nan", "nahn")];
  const p = await load({ "/me": ME, "/listening/sentences": ONE_SENTENCE, [NEXT]: () => answers.shift() });
  await p.press("next");
  assert.equal(p.element("fix-say").attributes.lang, undefined);
  await p.press("next");
  assert.equal(p.element("fix-say").attributes.lang, "ku");
});

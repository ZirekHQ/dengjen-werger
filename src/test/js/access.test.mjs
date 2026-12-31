// Keyboard and screen reader: where the focus goes, what is announced, and in which language.
import assert from "node:assert/strict";
import { test } from "node:test";
import { ENTRIES, SPEECH, edengWith, named, settle, soundEntry, spellingEntry, type, voice, zazaki } from "./entries.mjs";
import { held, tick } from "./page.mjs";

const MINE = soundEntry("1", "s", { mine: true });
const KMR = {
  "/languages/kmr/base-voices": [200, [voice("first", ["a", "s", "t"])]], "/languages/kmr/entries": [200, []],
};
const changeLanguage = async (p) => {
  p.element("language-choice").value = "kmr";
  await p.send("language-form");
  await settle();
};

test("asks before a withdrawal where the keyboard is, and says the question", async () => {
  const p = await zazaki({}, { entries: [MINE] });
  named(p, "sound", "Withdraw s").focus();
  await named(p, "sound", "Withdraw s").listeners.click();
  assert.equal(p.focused(), named(p, "sound", "Yes, withdraw s"));
  assert.equal(p.status(), "Withdraw s? Choose Yes, withdraw it, or Keep it.");
  await named(p, "sound", "Keep s").listeners.click();
  assert.equal(p.focused(), named(p, "sound", "Withdraw s"));
});

test("sends one withdrawal for two presses", async () => {
  const slow = held();
  const p = await zazaki({ [`${ENTRIES}/1`]: slow.route }, { entries: [MINE] });
  await named(p, "sound", "Withdraw s").listeners.click();
  const first = named(p, "sound", "Yes, withdraw s").listeners.click();
  await tick();
  const yes = named(p, "sound", "Yes, withdraw s");
  assert.equal(yes.attributes["aria-disabled"], "true");
  const second = yes.listeners.click();
  await tick();
  slow.release([204, ""]);
  await Promise.all([first, second]);
  assert.equal(p.sent(`${ENTRIES}/1`), 1);
});

for (const [kind, first] of [["sound", "sound-letters"], ["spelling", "spelling-letters"]]) {
  test(`puts the focus in the ${kind} form after Cancel`, async () => {
    const entry = kind === "sound" ? MINE : spellingEntry("1", "s", ["s"], { mine: true });
    const p = await zazaki({}, { entries: [entry] });
    await named(p, kind, "Change s").listeners.click();
    p.element(`${kind}-cancel`).focus();
    await p.press(`${kind}-cancel`);
    assert.equal(p.focused(), p.element(first));
  });
}

const INPUTS = ["sound-letters", "sound-example", "spelling-letters", "spelling-example", "try-word"];
const languages = (p) => INPUTS.map((id) => `${p.element(id).attributes.lang} ${p.element(id).attributes.dir}`);

test("marks the inputs with the language, and follows a change of language", async () => {
  const p = await zazaki(KMR);
  assert.deepEqual(languages(p), INPUTS.map(() => "zza auto"));
  await changeLanguage(p);
  assert.deepEqual(languages(p), INPUTS.map(() => "kmr auto"));
});

test("announces a new problem of the form's row once", async () => {
  const check = (pack) => JSON.stringify(pack.includes('match = "x"') ? [{ rule: "x", message: "bad" }] : []);
  const p = await zazaki({}, { edeng: edengWith({ check }), entries: [soundEntry("1", "s")] });
  const fields = { "spelling-letters": "x", "spelling-sounds": "s", "spelling-example": "as", "spelling-said": "a s" };
  await type(p, "spelling", fields);
  await type(p, "spelling", { "spelling-note": "n" });
  assert.deepEqual(p.log.filter((line) => line === "say:Bad."), ["say:Bad."]);
});

test("clears a tried word at a change of language and drops its late audio", async () => {
  const slow = held();
  const p = await zazaki({ ...KMR, [SPEECH]: slow.route },
    { entries: [spellingEntry("1", "s", ["s"]), soundEntry("2", "s")] });
  p.element("try-word").value = "s";
  const pending = p.send("try-form");
  await settle();
  await changeLanguage(p);
  slow.release([200, ""]);
  await pending;
  assert.equal(p.element("try-word").value, "");
  assert.equal(p.element("try-sounds").textContent, "");
  assert.equal(p.element("player").src, undefined);
});

test("plays nothing when the language changes while the module arrives", async () => {
  const p = await zazaki(KMR, { entries: [soundEntry("1", "s")] });
  const listen = named(p, "sound", "Listen to s").listeners.click();
  await changeLanguage(p);
  await listen;
  await settle();
  assert.equal(p.sent("/languages/kmr/speech"), 0);
  assert.doesNotMatch(p.status(), /No audio/);
});

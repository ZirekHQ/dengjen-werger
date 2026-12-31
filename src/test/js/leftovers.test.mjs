// Messages and states of the tables and forms that are easy to get wrong.
import assert from "node:assert/strict";
import { test } from "node:test";
import {
  ENTRIES, RENDER, SPEECH, edengWith, named, rowsOf, sent, settle, soundEntry, spellingEntry, text,
  type, zazaki,
} from "./entries.mjs";
import { held } from "./page.mjs";

const SOUND = soundEntry("1", "s", { mine: true });
const SPELLING = spellingEntry("2", "s", ["s"], { exampleWritten: "sa", exampleSaid: ["s", "a"], mine: true });
const VOWEL = soundEntry("3", "a", { soundClass: "VOWEL" });
const FIELDS = { "spelling-letters": "x", "spelling-sounds": "s", "spelling-example": "xa" };

const notes = (p, kind) => rowsOf(p, kind).filter((row) => row.children.length === 1).map(text);
const failing = (rule, word) => edengWith({
  check_examples: () => JSON.stringify([{ rule, word, expected: "a", got: "b", fired: true }]),
});

test("blames only the spelling whose example fails among two with the same letters", async () => {
  const twin = (id, example) =>
    spellingEntry(id, "s", ["s"], { exampleWritten: example, exampleSaid: ["s", "a"] });
  const p = await zazaki({}, { entries: [SOUND, VOWEL, twin("4", "sa"), twin("5", "as")],
    edeng: failing("s", "as") });
  assert.equal(notes(p, "spelling").length, 1);
  const [good, bad] = [rowsOf(p, "spelling")[0], rowsOf(p, "spelling")[1]];
  assert.equal(text(good.children[2]), "s a");
  assert.equal(text(bad.children[2]), "no reading");
});

const tryWord = async (p, word) => {
  p.element("try-word").value = word;
  await p.send("try-form");
};

test("blames no twin that the pack lacks for a failure that names no example of a row", async () => {
  const twin = (id, sounds) => spellingEntry(id, "s", sounds, { exampleWritten: "sa", exampleSaid: ["s", "a"] });
  const p = await zazaki({}, { entries: [SOUND, VOWEL, twin("4", ["s"]), twin("5", ["q"])],
    edeng: failing("s", "zz") });
  assert.equal(notes(p, "spelling").filter((note) => note.includes('is read "')).length, 1);
});

test("says that the check stopped when there are more bad rows than rounds", async () => {
  const bad = Array.from({ length: 11 }, (_, at) => spellingEntry(`b${at}`, `x${at}`, ["s"]));
  const check = (pack) => {
    const rule = /match = "(x\d+)"/.exec(pack)?.[1];
    return JSON.stringify(rule ? [{ rule, message: "bad" }] : []);
  };
  const p = await zazaki({}, { entries: [SOUND, ...bad], edeng: edengWith({ check }) });
  await tryWord(p, "sa");
  assert.match(p.status(), /^No reading: the check stopped at the problems shown/);
});

test("says why nothing reads a word without the module", async () => {
  const p = await zazaki({}, { entries: [SOUND, SPELLING], edeng: () => { throw new Error("gone"); } });
  await tryWord(p, "sa");
  assert.match(p.status(), /^No reading: the sound module did not load/);
});

test("says why nothing reads a word without the check", async () => {
  const p = await zazaki({ [RENDER]: [500, {}] }, { entries: [SOUND, SPELLING] });
  await tryWord(p, "sa");
  assert.match(p.status(), /^No reading: the check of your entries is not available/);
});

test("says that a word is too long to play, and sends nothing", async () => {
  const p = await zazaki({}, { entries: [SOUND, SPELLING] });
  await tryWord(p, "s".repeat(301));
  assert.equal(p.status(), "No audio: the word is too long to play. Try a shorter one.");
  assert.equal(p.sent(SPEECH), 0);
  await tryWord(p, "s".repeat(300));
  assert.equal(p.sent(SPEECH), 1);
});

const REFILL = 'Clear the field "How the example word sounds" to have it filled in again.';

test("says how to fill a kept reading again after the sounds changed", async () => {
  const eden = failing("s", "sa");
  const p = await zazaki({}, { entries: [SOUND, VOWEL, SPELLING], edeng: eden });
  await named(p, "spelling", "Change s").listeners.click();
  await type(p, "spelling", { "spelling-note": "n" });
  assert.doesNotMatch(p.element("spelling-problem").textContent, /Clear the field/);
  await type(p, "spelling", { "spelling-sounds": "a" });
  assert.match(p.element("spelling-problem").textContent, new RegExp(REFILL));
});

test("gives no advice about the kept reading while the sounds hold a direction mark", async () => {
  const p = await zazaki({}, { entries: [SOUND, VOWEL, SPELLING] });
  await named(p, "spelling", "Change s").listeners.click();
  await type(p, "spelling", { "spelling-sounds": "s\u200F" });
  assert.equal(p.element("spelling-problem").textContent,
    "The sounds must not hold an invisible character that changes text direction.");
});

test("says that the reading is filled in only with the module", async () => {
  assert.equal((await zazaki({})).element("said-filled").hidden, false);
  const without = await zazaki({}, { edeng: () => { throw new Error("gone"); } });
  assert.equal(without.element("said-filled").hidden, true);
});

test("leaves change mode when the entry under change is withdrawn", async () => {
  const p = await zazaki({ [`${ENTRIES}/1`]: [204, ""] }, { entries: [SOUND] });
  await named(p, "sound", "Change s").listeners.click();
  await named(p, "sound", "Withdraw s").listeners.click();
  await named(p, "sound", "Yes, withdraw s").listeners.click();
  await settle();
  assert.equal(p.element("sound-cancel").hidden, true);
  assert.equal(p.element("sound-symbol").value, "");
});

test("disables Listen on a row without a reading, and says why", async () => {
  const unread = spellingEntry("2", "s", ["s"], { exampleSaid: [], status: "rejected" });
  const p = await zazaki({}, { entries: [SOUND, unread] });
  const listen = named(p, "spelling", "Listen to s");
  assert.equal(listen.attributes["aria-disabled"], "true");
  await listen.listeners.click();
  assert.equal(p.status(), "No audio for s: this entry has no reading.");
});

const replacing = edengWith({
  map_to: (phonemes) => JSON.stringify({ phonemes: ["s"], approximate: [["ʃ", "s"]] }),
});

test("shows what the form's Listen replaced, until the form changes", async () => {
  const p = await zazaki({}, { entries: [SOUND], edeng: replacing });
  p.element("spelling-sounds").value = "ʃ";
  await p.press("spelling-listen");
  assert.equal(p.element("spelling-approximate").textContent, "approximate: ʃ plays as s");
  await type(p, "spelling", { "spelling-sounds": "ʃ a" });
  assert.equal(p.element("spelling-approximate").textContent, "");
});

test("drops the replaced sounds of a Listen that the form has left behind", async () => {
  const slow = held();
  const p = await zazaki({ [SPEECH]: slow.route }, { entries: [SOUND], edeng: replacing });
  p.element("spelling-sounds").value = "ʃ";
  const pressed = p.press("spelling-listen");
  await settle();
  p.element("spelling-sounds").value = "a";
  slow.release([200, ""]);
  await pressed;
  assert.equal(p.element("spelling-approximate").textContent, "");
});

const badX = edengWith({
  check: (pack) => JSON.stringify(pack.includes('match = "x"') ? [{ rule: "x", message: "bad" }] : []),
});

test("says a problem of the form's row that a reload brings", async () => {
  let lists = 0;
  const Y = spellingEntry("9", "y", ["s"]);
  const check = (pack) => JSON.stringify(pack.includes('match = "x"') && pack.includes('match = "y"')
    ? [{ rule: "x", message: "bad now" }] : []);
  const p = await zazaki({
    [ENTRIES]: (init) => {
      if (init.method === "POST") return [409, { error: "conflict", detail: "held" }];
      return [200, lists++ ? [SOUND, Y] : [SOUND]];
    },
  }, { edeng: edengWith({ check }) });
  await type(p, "spelling", { ...FIELDS, "spelling-said": "s a" });
  await p.send("spelling-form");
  await settle();
  assert.match(p.status(), /^Not saved: held\..* Bad now\.$/);
});

test("says a new problem that appears without typing, after what was just said", async () => {
  let lists = 0;
  const p = await zazaki({
    [ENTRIES]: (init) => (init.method === "POST" ? [201, {}] : [200, lists++ ? [VOWEL, SOUND] : [VOWEL]]),
  }, { edeng: badX });
  await type(p, "sound", { "sound-letters": "x", "sound-example": "xa", "sound-symbol": "s" });
  await p.send("sound-form");
  await settle();
  assert.match(p.status(), /^Saved the sound\..* Check it and save it\. Bad\./);
});

test("says the same problem again at the next Change", async () => {
  const X = spellingEntry("9", "x", ["s"], { mine: true });
  const p = await zazaki({}, { entries: [SOUND, X], edeng: badX });
  for (let turn = 0; turn < 2; turn++) {
    await named(p, "spelling", "Change x").listeners.click();
    await settle();
    assert.equal(p.status(), "Bad.");
    p.element("status").textContent = "";
    await p.press("spelling-cancel");
    await settle();
  }
});

test("moves the focus off Cancel when a late save hides it", async () => {
  const slow = held();
  const p = await zazaki({ [`${ENTRIES}/1`]: slow.route }, { entries: [SOUND] });
  await named(p, "sound", "Change s").listeners.click();
  const saving = p.send("sound-form");
  await settle();
  p.element("sound-note").value = "typed during the save";
  p.element("sound-cancel").focus();
  slow.release([201, {}]);
  await saving;
  await settle();
  assert.equal(p.element("sound-cancel").hidden, true);
  assert.equal(p.focused(), p.element("sound-letters"));
});

const unreadable = edengWith({
  phonemize: (pack, word) => {
    if (word.includes("q")) throw "cannot read q";
    return [...word].join(" ");
  },
});
const UNREAD_Q = "Cannot read q. Use an example word whose letters all have a spelling. Until the other letters have "
  + "one, use the letters of this spelling as the example.";

test("refuses a draft whose example eDeng cannot read although the reading is typed", async () => {
  const p = await zazaki({ [ENTRIES]: [200, [SOUND]] }, { edeng: unreadable, entries: [SOUND] });
  await type(p, "spelling", { "spelling-letters": "s", "spelling-sounds": "s", "spelling-example": "sq",
    "spelling-said": "s a" });
  assert.equal(p.element("spelling-problem").textContent, UNREAD_Q);
  await p.send("spelling-form");
  await settle();
  assert.equal(p.status(), `Not sent: ${UNREAD_Q}`);
  assert.equal(sent(p, ENTRIES).length, 0);
});

test("shows under a stored row why eDeng cannot read its example", async () => {
  const stored = spellingEntry("2", "s", ["s"], { exampleWritten: "sq", exampleSaid: ["s"] });
  const p = await zazaki({}, { entries: [SOUND, stored], edeng: unreadable });
  assert.deepEqual(notes(p, "spelling"), [UNREAD_Q]);
  assert.equal(named(p, "spelling", "Listen to s").attributes["aria-disabled"], "true");
});

const WITHDRAWALS = [
  { kind: "sound", entry: SOUND, field: "sound-note" },
  { kind: "spelling", entry: SPELLING, field: "spelling-note" },
];

/** Confirms the withdrawal of the entry under s, and leaves its answer pending. */
async function withdrawing({ kind, entry }, { change = true } = {}) {
  const slow = held();
  const p = await zazaki({ [`${ENTRIES}/${entry.id}`]: slow.route }, { entries: [SOUND, SPELLING] });
  if (change) await named(p, kind, "Change s").listeners.click();
  await named(p, kind, "Withdraw s").listeners.click();
  const pressed = named(p, kind, "Yes, withdraw s").listeners.click();
  await settle();
  const answer = async () => {
    slow.release([204, ""]);
    await pressed;
    await settle();
  };
  return { p, answer };
}

for (const withdrawal of WITHDRAWALS) {
  const { kind, field } = withdrawal;

  test(`keeps what was typed into the ${kind} form during a withdrawal, as a new entry`, async () => {
    const { p, answer } = await withdrawing(withdrawal);
    await type(p, kind, { [field]: "typed meanwhile" });
    p.element(`${kind}-cancel`).focus();
    await answer();
    assert.equal(p.element(field).value, "typed meanwhile");
    assert.equal(p.element(`${kind}-cancel`).hidden, true);
    assert.equal(p.focused(), p.element(`${kind}-letters`));
    p.routes[ENTRIES] = (init) => (init.method === "POST" ? [201, {}] : [200, []]);
    await p.send(`${kind}-form`);
    await settle();
    assert.equal(sent(p, ENTRIES).at(-1).note, "typed meanwhile");
  });

  test(`clears the untouched ${kind} form when its entry is withdrawn`, async () => {
    const { p, answer } = await withdrawing(withdrawal);
    await answer();
    assert.equal(p.element(`${kind}-example`).value, "");
    assert.equal(p.element(`${kind}-cancel`).hidden, true);
  });

  test(`keeps the ${kind} form that Change filled after its withdrawal was sent`, async () => {
    const { p, answer } = await withdrawing(withdrawal, { change: false });
    await named(p, kind, "Change s").listeners.click();
    const filled = p.element(`${kind}-example`).value;
    await answer();
    assert.equal(p.element(`${kind}-example`).value, filled);
    assert.equal(p.element(`${kind}-cancel`).hidden, true);
  });
}

// Faults that the review of the whole page found: silence, false reasons, lost focus, lost text.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import {
  ENTRIES, RENDER, buttons, edengWith, fill, named, rowsOf, sent, settle, soundEntry, spellingEntry, type, voice,
  zazaki,
} from "./entries.mjs";
import { held } from "./page.mjs";

const VOICES = "/languages/zza/base-voices";
const NEXT = `${ENTRIES}/next`;
const PAGE_FILE = readFileSync(new URL("../../main/resources/page/index.html", import.meta.url), "utf8");
const S = soundEntry("1", "s");
const MARKED = soundEntry("2", "a", { soundClass: "VOWEL", oneSpeaker: true, status: "one_speaker" });
const SPELLING = { "spelling-letters": "s", "spelling-sounds": "s", "spelling-example": "s", "spelling-said": "s" };
const tag = (id) => PAGE_FILE.match(new RegExp(`<\\w+[^>]*\\sid="${id}"[^>]*>`))[0];

async function press(p, id) {
  p.element(id).focus();
  await p.press(id);
  await settle();
}

async function send(p, kind, fields) {
  await type(p, kind, fields);
  await p.send(`${kind}-form`);
  await settle();
}

async function choose(p, label) {
  await buttons(p.element("sound-candidates")).find((each) => each.attributes["aria-label"] === label)
    .listeners.click();
  await settle();
}

// Pick by ear.

const SOUND_SET = ["a", "b", "c", "d", "e", "f", "g"];
const picking = (changes = {}) => zazaki({ [VOICES]: [200, [voice("first", SOUND_SET)]], ...changes },
  { edeng: edengWith({ nearest: (symbol, set) => set }) });

test("says how many sounds are listed and where", async () => {
  const p = await picking();
  await press(p, "sound-pick");
  assert.equal(p.status(), '5 sounds listed below the button "Pick the sound by ear".');
  await press(p, "sound-none");
  assert.equal(p.status(), '2 more sounds, 6 to 7 of 7, listed above the button "None of these".');
});

test("keeps the list between the two buttons that the messages name", () => {
  const at = ['id="sound-pick"', 'id="sound-candidates"', 'id="sound-none"'].map((id) => PAGE_FILE.indexOf(id));
  assert.deepEqual(at, [...at].sort((one, other) => one - other));
});

test("says which sound was chosen", async () => {
  const p = await picking();
  await press(p, "sound-pick");
  await choose(p, "This one: c");
  assert.equal(p.status(), "Chosen: c.");
});

test("keeps the choice in front of what the check then finds", async () => {
  const p = await picking({ [RENDER]: [422, { error: "invalid-entry", entry: 0, detail: "that will not do" }] });
  fill(p, { "sound-example": "ca" });
  await press(p, "sound-pick");
  await choose(p, "This one: c");
  assert.match(p.status(), /^Chosen: c\. .*that will not do/i);
});

// Entries that are not loaded.

const unlisted = (init) => (init?.method === "POST" ? [201, {}] : [500, {}]);

test("saves a spelling when the entries could not be loaded, and gives no reason of its own", async () => {
  const p = await zazaki({ [ENTRIES]: unlisted });
  assert.match(p.status(), /^Entries not loaded/);
  await send(p, "spelling", SPELLING);
  assert.equal(sent(p, ENTRIES).length, 1);
  assert.equal(p.element("spelling-problem").hidden, true);
});

test("saves a spelling while the entries are still on their way", async () => {
  const slow = held();
  const p = await zazaki({ [ENTRIES]: (init) => (init?.method === "POST" ? [201, {}] : slow.route()) });
  // Neither promise settles before the held list answers.
  const typing = type(p, "spelling", SPELLING);
  await settle();
  const saving = p.send("spelling-form");
  await settle();
  assert.equal(sent(p, ENTRIES).length, 1);
  slow.release([200, []]);
  await Promise.all([typing, saving]);
});

test("saves a spelling when a later load of the entries failed", async () => {
  let reads = 0;
  const list = (init) => {
    if (init?.method === "POST") return [201, {}];
    return reads++ ? [500, {}] : [200, []];
  };
  const p = await zazaki({ [ENTRIES]: list });
  await send(p, "sound", { "sound-symbol": "s", "sound-class": "CONSONANT", "sound-example": "sa" });
  await send(p, "spelling", SPELLING);
  assert.equal(sent(p, ENTRIES).length, 2);
});

test("does not send an empty reading when the entries could not be loaded", async () => {
  const p = await zazaki({ [ENTRIES]: unlisted });
  await send(p, "spelling", { ...SPELLING, "spelling-said": "" });
  assert.deepEqual(sent(p, ENTRIES), []);
  assert.match(p.status(), /^Not sent: Fill in "How the example word sounds"/);
});

test("does not tell a volunteer to add a spelling when the entries could not be loaded", async () => {
  const p = await zazaki({ [ENTRIES]: unlisted });
  fill(p, { "try-word": "sa" });
  await p.send("try-form");
  assert.equal(p.status(), "No reading: your entries are not loaded. Reload the page to try again.");
});

const STILL_LOADING = "No reading: your entries are still loading. Try again in a moment.";

test("still asks to wait when an older load of the entries answers during a newer one", async () => {
  const loads = [];
  const p = await zazaki({ [ENTRIES]: () => new Promise((answer) => { loads.push(answer); }) });
  await p.send("language-form");
  await settle();
  assert.equal(loads.length, 2);
  loads[0]([200, []]);
  await settle();
  fill(p, { "try-word": "sa" });
  await p.send("try-form");
  assert.equal(p.status(), STILL_LOADING);
});

for (const [what, path] of [["list", ENTRIES], ["first check", RENDER]]) {
  test(`asks to wait, not to reload, while the ${what} of the entries is on its way`, async () => {
    const slow = held();
    const p = await zazaki({ [path]: slow.route }, { entries: [S] });
    fill(p, { "try-word": "sa" });
    await p.send("try-form");
    assert.equal(p.status(), STILL_LOADING);
  });
}

test("blames no typed form for sounds when the entries could not be loaded", async () => {
  const p = await zazaki({ [ENTRIES]: unlisted });
  await type(p, "spelling", SPELLING);
  assert.equal(p.element("spelling-problem").hidden, true);
});

test("keeps the entries loaded when an older load fails after a newer one", async () => {
  const slow = held();
  let reads = 0;
  const list = (init) => {
    if (init?.method === "POST") return [201, {}];
    return reads++ ? [200, [S]] : slow.route();
  };
  const p = await zazaki({ [ENTRIES]: list });
  // The form waits for the held list, so its promise settles only after the release.
  const typing = type(p, "spelling", SPELLING);
  await settle();
  const saving = p.send("spelling-form");
  await settle();
  slow.release([500, {}]);
  await Promise.all([typing, saving]);
  await settle();
  fill(p, { "try-word": "sa" });
  await p.send("try-form");
  assert.doesNotMatch(p.status(), /not loaded/);
});

test("draws nothing when the list fails after a sign-out", async () => {
  const slow = held();
  const p = await zazaki({ [ENTRIES]: slow.route, supabase: [204, ""] });
  await p.press("sign-out");
  slow.release([500, {}]);
  await settle();
  assert.equal(p.element("entry-speakers-only").hidden, true);
});

// Text that volunteers type.

test("gives a note its own direction in the table and in the review", async () => {
  const noted = { ...MARKED, note: "سلام." };
  const p = await zazaki({ [NEXT]: [200, { id: noted.id }] }, { entries: [noted] });
  assert.equal(rowsOf(p, "sound")[0].children[1].attributes.dir, "auto");
  await press(p, "entry-next");
  const note = p.element("entry-facts").children.find((each) => each.textContent === "سلام.");
  assert.equal(note.attributes.dir, "auto");
});

for (const id of ["sound-note", "spelling-note", "sources", "credit-text", "new-name", "written", "say", "note",
  "comment", "fix-written", "fix-say", "fix-note"]) {
  test(`gives the text of #${id} its own direction`, () => assert.match(tag(id), /\sdir="auto"/));
}

test("drops what Listen said about another entry when Change fills the form", async () => {
  const p = await zazaki({}, { entries: [S, spellingEntry("4", "s", ["s"], { mine: true })] });
  p.element("spelling-approximate").textContent = "approximate: x for y";
  await named(p, "spelling", "Change s").listeners.click();
  await settle();
  assert.equal(p.element("spelling-approximate").textContent, "");
});

// Review.

const reviewing = (changes, entries = [MARKED]) => zazaki(changes, { entries });

async function review(p) {
  await named(p, "sound", "Review a").listeners.click();
  await settle();
}

const REFUSALS = [
  ["not-active", "Not saved: no."],
  ["key-taken", "Not saved: no. Ask a maintainer to sort out the two entries."],
  ["terms-missing", "Not saved: no. Use Change your terms above, accept them, and try again."],
  ["invalid-review", "Not saved: no. Change the comment and try again."],
];

for (const [error, said] of REFUSALS) {
  test(`gives true advice, or none, for a verdict refused with ${error}`, async () => {
    const p = await reviewing({ [`${ENTRIES}/2/review`]: [403, { error, detail: "no" }] });
    await review(p);
    await press(p, "entry-approve");
    assert.equal(p.status(), said);
  });
}

test("keeps an entry opened from the table, and its comment, when no next entry waits", async () => {
  const p = await reviewing({ [NEXT]: [204, ""] });
  await review(p);
  fill(p, { "entry-comment": "half a thought" });
  await press(p, "entry-next");
  assert.equal(p.element("entry-under-review").hidden, false);
  assert.equal(p.element("entry-comment").value, "half a thought");
  assert.equal(p.status(), "No other entry is waiting for your review. The entry shown stays open.");
});

test("keeps the reason when the list for the next entry is not loaded", async () => {
  let reads = 0;
  const p = await zazaki({ [ENTRIES]: () => (reads++ ? [500, {}] : [200, []]), [NEXT]: [200, { id: "9" }] });
  await press(p, "entry-next");
  assert.match(p.status(), /^Entries not loaded/);
});

test("points Listen of the review to the problems of the entry", () => {
  assert.match(tag("entry-listen"), /aria-describedby="entry-problems"/);
});

// The languages are read again for a volunteer who is no speaker any more.
async function heldRecheck(changes = {}) {
  const slow = held();
  let reads = 0;
  const speaker = [200, [{ code: "zza", name: "Zazaki", speaker: true }]];
  const p = await reviewing({
    "/languages": () => (reads++ ? slow.route() : speaker),
    [`${ENTRIES}/2/review`]: [403, { error: "not-a-speaker", detail: "no" }],
    "/languages/zul/entries": [200, []],
    "/languages/zul/base-voices": [200, []],
    ...changes,
  });
  await review(p);
  const deciding = p.press("entry-approve");
  await settle();
  return { p, release: async () => { slow.release(speaker); await deciding; await settle(); } };
}

test("lists nothing after a sign-out that came while the speakers were read again", async () => {
  const { p, release } = await heldRecheck({ supabase: [204, ""] });
  await p.press("sign-out");
  const lists = () => p.ownRequests().filter((url) => /^\/languages\/[^/]+\/entries$/.test(url));
  const before = lists();
  await release();
  assert.deepEqual(lists(), before);
});

test("lists nothing twice after a language change while the speakers were read again", async () => {
  const { p, release } = await heldRecheck();
  fill(p, { "language-choice": "zul" });
  await p.send("language-form");
  await settle();
  await release();
  assert.equal(p.sent("/languages/zul/entries"), 1);
});

// The first save in a language without speakers.

const NEWCOMER = [200, [{ code: "zza", name: "Zazaki", speaker: false }]];
const SOUND = { "sound-symbol": "s", "sound-class": "CONSONANT", "sound-example": "sa" };
const stores = (init) => (init?.method === "POST" ? [201, {}] : [200, []]);

test("says that the entry was saved although the languages are not loaded", async () => {
  let reads = 0;
  const p = await zazaki({ [ENTRIES]: stores, "/languages": () => (reads++ ? [500, {}] : NEWCOMER) });
  await send(p, "sound", SOUND);
  assert.match(p.status(), /^Saved\. Your sound now waits for a second speaker\. Languages not loaded/);
});

test("still announces the filled spelling form when the languages then fail to load", async () => {
  const slow = held();
  let reads = 0;
  const p = await zazaki({ [ENTRIES]: stores, "/languages": () => (reads++ ? slow.route() : NEWCOMER) });
  await send(p, "sound", { ...SOUND, "sound-letters": "s" });
  assert.match(p.status(), /the spelling form below now holds your letters/);
  slow.release([500, {}]);
  await settle();
  assert.match(p.status(), /the spelling form below now holds your letters.*Languages not loaded/);
});

test("says nothing of a save when the languages fail after a sign-out", async () => {
  const slow = held();
  let reads = 0;
  const p = await zazaki({
    [ENTRIES]: stores, "/languages": () => (reads++ ? slow.route() : NEWCOMER), supabase: [204, ""],
  });
  await send(p, "sound", SOUND);
  await p.press("sign-out");
  slow.release([500, {}]);
  await settle();
  assert.doesNotMatch(p.status(), /Saved/);
});

test("leaves the language that the volunteer is choosing", async () => {
  const slow = held();
  let reads = 0;
  const p = await zazaki({ [ENTRIES]: stores, "/languages": () => (reads++ ? slow.route() : NEWCOMER) });
  await send(p, "sound", SOUND);
  p.element("language-choice").value = "kmr";
  slow.release([200, [{ code: "zza", name: "Zazaki", speaker: true }, { code: "kmr", name: "Zzz", speaker: false }]]);
  await settle();
  assert.equal(p.element("language-choice").value, "kmr");
});

// Refusals.

for (const [name, said] of [["an empty reading", ""], ["a typed reading", "s"]]) {
  test(`goes to the sounds field when a spelling with ${name} lacks one of its sounds`, async () => {
    const p = await zazaki({});
    await send(p, "spelling", { ...SPELLING, "spelling-said": said });
    assert.match(p.status(), /^Not sent: /);
    assert.equal(p.focused(), p.element("spelling-sounds"));
  });
}

for (const [name, leave] of [
  ["a sign-out", (p) => p.press("sign-out")],
  ["a language change", (p) => {
    fill(p, { "language-choice": "zul" });
    p.send("language-form");
  }],
]) {
  test(`does not say "Not sent:" after ${name} during the last check`, async () => {
    let [p, checks] = [undefined, Number.NaN];
    const check = () => {
      if (++checks === 2) leave(p);
      return "[]";
    };
    p = await zazaki({
      "/languages": [200, [{ code: "zza", name: "Zazaki", speaker: true }, { code: "zul", name: "Zzz" }]],
      "/languages/zul/entries": [200, []],
      "/languages/zul/base-voices": [200, []],
      supabase: [204, ""],
    }, { edeng: edengWith({ check }) });
    await type(p, "spelling", SPELLING);
    checks = 0;
    await p.send("spelling-form");
    await settle();
    assert.ok(checks >= 2, `checks: ${checks}`);
    assert.doesNotMatch(p.status(), /Not sent/);
  });
}

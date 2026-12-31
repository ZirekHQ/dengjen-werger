// A second speaker reviews entries, and a maintainer can confirm one alone.
import assert from "node:assert/strict";
import { test } from "node:test";
import {
  ENTRIES, RENDER, SPEECH, buttons, edengWith, named, rowsOf, sent, settle, soundEntry, spellingEntry, text, voice,
  zazaki,
} from "./entries.mjs";
import { held } from "./page.mjs";

const NEXT = `${ENTRIES}/next`;
const verdictOf = (id) => `${ENTRIES}/${id}/review`;
const overrideOf = (id) => `${ENTRIES}/${id}/override`;

const SOUND = soundEntry("1", "s", { oneSpeaker: true, status: "one_speaker" });
const VOWEL = soundEntry("3", "a", { soundClass: "VOWEL" });
const SPELLING = spellingEntry("2", "s", ["s"], { exampleWritten: "sa", exampleSaid: ["s", "a"] });
const ENTRIES_ON_SCREEN = [SOUND, SPELLING, VOWEL];
const NOT_SPEAKER = { "/languages": [200, [{ code: "zza", name: "Zazaki", speaker: false }]] };

const review = (changes = {}, options = {}) =>
  zazaki({ [NEXT]: [200, SPELLING], ...changes }, { entries: ENTRIES_ON_SCREEN, ...options });

async function shown(changes, options) {
  const p = await review(changes, options);
  p.element("entry-next").focus();
  await p.press("entry-next");
  await settle();
  return p;
}

const panel = (p) => p.element("entry-under-review");
const facts = (p) => text(p.element("entry-facts"));
const listReads = (p) => p.calls.filter(([url, init]) => url === ENTRIES && !init.method).length;

async function press(p, id) {
  await p.press(id);
  await settle();
}

async function click(p, kind, label) {
  await named(p, kind, label).listeners.click();
  await settle();
}

const labels = (p, kind) => buttons(p.element(`${kind}-rows`)).map((button) => button.attributes["aria-label"]);

test("gives a volunteer who is no speaker no review controls, and says why", async () => {
  const p = await review(NOT_SPEAKER);
  assert.equal(p.element("entry-speakers-only").hidden, false);
  assert.equal(p.element("entry-next").hidden, true);
  assert.equal(panel(p).hidden, true);
  assert.equal(labels(p, "sound").includes("Review s"), false);
});

test("offers a speaker the next entry and a Review of each marked entry of another", async () => {
  const mine = soundEntry("4", "m", { oneSpeaker: true, mine: true });
  const p = await review({}, { entries: [...ENTRIES_ON_SCREEN, mine] });
  assert.equal(p.element("entry-speakers-only").hidden, true);
  assert.equal(p.element("entry-next").hidden, false);
  assert.deepEqual(labels(p, "sound").filter((label) => label.startsWith("Review")), ["Review s"]);
  assert.equal(labels(p, "spelling").includes("Review s"), false);
});

test("says that nothing waits", async () => {
  const p = await shown({ [NEXT]: [204, ""] });
  assert.equal(p.status(), "No entry is waiting for your review.");
  assert.equal(panel(p).hidden, true);
});

test("shows the next entry with its reading, says it and moves to its title", async () => {
  const p = await shown();
  assert.equal(panel(p).hidden, false);
  assert.equal(p.element("entry-title").textContent, "s");
  assert.equal(facts(p), "Kind Spelling Sounds s Example word sa Reading s a");
  assert.equal(p.status(), "Entry to review: s.");
  assert.equal(p.focused(), p.element("entry-title"));
  const example = p.element("entry-facts").children[5];
  assert.deepEqual([example.attributes.lang, example.attributes.dir], ["zza", "auto"]);
  assert.equal(p.element("entry-title").attributes.lang, "zza");
});

test("gives the panel its start title back when the language of the entry is left", async () => {
  const p = await shown({
    "/languages": [200, [{ code: "zza", name: "Zazaki", speaker: true }, { code: "zul", name: "Zulu" }]],
    "/languages/zul/base-voices": [200, [voice("other", ["a", "s"])]],
    "/languages/zul/entries": [200, []],
  });
  p.element("language-choice").value = "zul";
  await p.send("language-form");
  await settle();
  const title = p.element("entry-title");
  assert.equal(title.textContent, "The entry");
  assert.deepEqual([title.attributes.lang, title.attributes.dir], [undefined, undefined]);
});

test("shows a sound and its note", async () => {
  const noted = soundEntry("1", "s", { note: "as in sun" });
  const p = await shown({ [NEXT]: [200, noted] }, { entries: [noted] });
  assert.equal(facts(p), "Kind Sound Sound s Example word sa Note as in sun");
});

test("lists the entries again for a next entry that the tables do not have", async () => {
  let lists = 0;
  const p = await shown({ [ENTRIES]: () => [200, lists++ ? ENTRIES_ON_SCREEN : [SOUND, VOWEL]] }, { entries: [] });
  assert.equal(p.element("entry-title").textContent, "s");
  assert.equal(panel(p).hidden, false);
});

test("says that a next entry which the list still lacks has changed", async () => {
  const p = await shown({}, { entries: [SOUND, VOWEL] });
  assert.equal(p.status(), "That entry has just changed. Show the next entry.");
  assert.equal(panel(p).hidden, true);
});

test("plays the entry under review", async () => {
  const p = await shown();
  await press(p, "entry-listen");
  assert.deepEqual(sent(p, SPEECH), [{ phonemes: ["s", "a"], voice: "first" }]);
});

test("shows what the voice replaces, and plays it", async () => {
  const edeng = edengWith({ map_to: () => JSON.stringify({ phonemes: ["s"], approximate: [["ʃ", "s"]] }) });
  const p = await shown({}, { edeng });
  assert.match(p.element("entry-problems").textContent, /Approximate: ʃ plays as s\./);
});

test("shows the problems of the entry under review and does not play it", async () => {
  const edeng = edengWith({ check: (pack) =>
    JSON.stringify(pack.includes('match = "s"') ? [{ rule: "s", message: "bad" }] : []) });
  const p = await shown({}, { edeng });
  assert.equal(p.element("entry-problems").textContent, "Bad.");
  assert.equal(p.element("entry-listen").attributes["aria-disabled"], "true");
  await press(p, "entry-listen");
  assert.equal(p.status(), "No audio for s: fix the problem under this row first.");
  assert.equal(p.sent(SPEECH), 0);
});

test("approves, closes the entry, lists the entries again and moves to the next button", async () => {
  const p = await shown({ [verdictOf("2")]: [204, ""] });
  const before = listReads(p);
  p.element("entry-approve").focus();
  await press(p, "entry-approve");
  assert.deepEqual(sent(p, verdictOf("2")), [{ verdict: "APPROVED", comment: null }]);
  assert.equal(p.status(), "Approved: s.");
  assert.equal(panel(p).hidden, true);
  assert.equal(p.focused(), p.element("entry-next"));
  assert.equal(listReads(p), before + 1);
});

test("rejects with the comment, and the next entry starts with an empty one", async () => {
  const p = await shown({ [verdictOf("2")]: [204, ""] });
  p.element("entry-comment").value = "not like this";
  await press(p, "entry-reject");
  assert.deepEqual(sent(p, verdictOf("2")), [{ verdict: "REJECTED", comment: "not like this" }]);
  assert.equal(p.status(), "Rejected: s.");
  await press(p, "entry-next");
  assert.equal(p.element("entry-comment").value, "");
});

for (const [code, status, advice] of [
  ["own-entry", 403, "Another speaker has to review your own entry. Show the next entry."],
  ["conflict", 409, "Either someone else decided or changed s first, or you confirmed it alone "
    + "and another speaker has to review it. Show the next entry."],
  ["not-found", 404, "It was changed or withdrawn. Show the next entry."],
]) {
  test(`gives a next step after ${code}`, async () => {
    const p = await shown({ [verdictOf("2")]: [status, { error: code, detail: "no" }] });
    const before = listReads(p);
    await press(p, "entry-approve");
    assert.equal(p.status(), `Not saved: no. ${advice}`);
    assert.equal(panel(p).hidden, true);
    assert.equal(listReads(p), before + 1);
  });
}

test("keeps the entry and the comment when the server refuses the comment", async () => {
  const p = await shown({ [verdictOf("2")]: [422, { error: "email-address", detail: "no address" }] });
  p.element("entry-comment").value = "a@b.c";
  await press(p, "entry-reject");
  assert.equal(p.status(), "Not saved: no address. Change the comment and try again.");
  assert.equal(panel(p).hidden, false);
  assert.equal(p.element("entry-comment").value, "a@b.c");
});

test("takes the controls away from a volunteer who is no speaker any more", async () => {
  let asked = 0;
  const p = await shown({
    "/languages": () => [200, [{ code: "zza", name: "Zazaki", speaker: asked++ === 0 }]],
    [verdictOf("2")]: [403, { error: "not-a-speaker", detail: "no" }],
  });
  p.element("entry-approve").focus();
  await press(p, "entry-approve");
  assert.match(p.status(), /^Not saved: no\. Only speakers of this language review its entries\./);
  assert.equal(p.element("entry-next").hidden, true);
  assert.equal(p.element("entry-speakers-only").hidden, false);
  assert.equal(p.focused(), p.element("review-entries-heading"));
});

test("sends one verdict for two presses", async () => {
  const slow = held();
  const p = await shown({ [verdictOf("2")]: slow.route });
  const first = p.press("entry-approve");
  const second = p.press("entry-reject");
  await settle();
  assert.equal(p.element("entry-reject").attributes["aria-disabled"], "true");
  slow.release([204, ""]);
  await Promise.all([first, second]);
  assert.equal(p.sent(verdictOf("2")), 1);
});

test("leaves another entry open when the answer for the first one comes", async () => {
  const slow = held();
  const p = await shown({ [verdictOf("2")]: slow.route });
  const pressed = p.press("entry-approve");
  await settle();
  await click(p, "sound", "Review s");
  assert.equal(p.element("entry-approve").attributes["aria-disabled"], "false");
  p.element("entry-comment").value = "still typing";
  slow.release([204, ""]);
  await pressed;
  await settle();
  assert.equal(panel(p).hidden, false);
  assert.match(facts(p), /^Kind Sound/);
  assert.equal(p.element("entry-comment").value, "still typing");
});

test("says nothing and lists nothing for a verdict answered after sign-out", async () => {
  const slow = held();
  const p = await shown({ [verdictOf("2")]: slow.route, supabase: [204, ""] });
  p.element("entry-comment").value = "my words";
  const pressed = p.press("entry-approve");
  await settle();
  await press(p, "sign-out");
  assert.equal(p.element("entry-comment").value, "");
  const [before, said] = [listReads(p), p.status()];
  slow.release([204, ""]);
  await pressed;
  assert.equal(p.status(), said);
  assert.equal(listReads(p), before);
  assert.equal(panel(p).hidden, true);
  assert.equal(p.element("entry-next").hidden, true);
  assert.equal(p.element("entry-speakers-only").hidden, true);
});

const OTHER_ENTRIES = "/languages/zul/entries";
const TWO_LANGUAGES = {
  "/languages": [200, [
    { code: "zza", name: "Zazaki", speaker: true }, { code: "zul", name: "Zulu", speaker: true },
  ]],
  "/languages/zul/base-voices": [200, [voice("other", ["a", "s"])]],
  [OTHER_ENTRIES]: [200, []],
};

// Chooses the other language, then lets the held call answer: nothing more may be read, and only `news` may be said.
async function answeredAfterTheChange(p, slow, answer, pressed, news) {
  p.element("language-choice").value = "zul";
  await p.send("language-form");
  await settle();
  const said = p.status();
  slow.release(answer);
  await pressed;
  await settle();
  assert.equal(p.status(), news ?? said);
  assert.equal(p.sent(OTHER_ENTRIES), 1);
  assert.equal(panel(p).hidden, true);
}

test("drops a next entry answered after another language was chosen", async () => {
  const slow = held();
  const p = await review({ ...TWO_LANGUAGES, [NEXT]: slow.route });
  const pressed = p.press("entry-next");
  await settle();
  await answeredAfterTheChange(p, slow, [200, SPELLING], pressed);
});

test("drops a next entry whose list comes after another language was chosen", async () => {
  const slow = held();
  const p = await review({ ...TWO_LANGUAGES, [NEXT]: [200, spellingEntry("9", "s", ["s"])] });
  p.routes[ENTRIES] = slow.route;
  const pressed = p.press("entry-next");
  await settle();
  await answeredAfterTheChange(p, slow, [200, ENTRIES_ON_SCREEN], pressed);
});

test("lists nothing for a verdict answered after another language was chosen", async () => {
  const slow = held();
  const p = await shown({ ...TWO_LANGUAGES, [verdictOf("2")]: slow.route });
  const pressed = p.press("entry-approve");
  await settle();
  await answeredAfterTheChange(p, slow, [204, ""], pressed, "Approved: s.");
});

test("lists nothing for a confirmation answered after another language was chosen", async () => {
  const slow = held();
  const p = await asked({ ...TWO_LANGUAGES, [overrideOf("2")]: slow.route });
  const pressed = named(p, "spelling", "Yes, confirm s alone").listeners.click();
  await settle();
  const news = 'Confirmed alone: s. It has the "one speaker" mark.';
  await answeredAfterTheChange(p, slow, [204, ""], pressed, news);
});

test("asks for the next entry once for two presses", async () => {
  const slow = held();
  const p = await review({ [NEXT]: slow.route });
  const presses = [p.press("entry-next"), p.press("entry-next")];
  await settle();
  slow.release([200, SPELLING]);
  await Promise.all(presses);
  assert.equal(p.sent(NEXT), 1);
});

for (const focused of ["entry-title", "entry-listen"]) {
  test(`closes an entry that is gone from the list, says so, and moves the focus off ${focused}`, async () => {
    const slow = held();
    let lists = 0;
    const p = await shown({
      [ENTRIES]: () => [200, lists++ ? [SOUND, VOWEL] : ENTRIES_ON_SCREEN],
      [overrideOf("3")]: slow.route,
      "/hand-rules": [200, []],
    }, { role: "maintainer" });
    await click(p, "sound", "Confirm a alone");
    const pressed = named(p, "sound", "Yes, confirm a alone").listeners.click();
    await settle();
    p.element(focused).focus();
    slow.release([204, ""]);
    await pressed;
    await settle();
    assert.equal(panel(p).hidden, true);
    assert.match(p.status(), /The entry under review was changed or withdrawn\. Show the next entry\./);
    assert.equal(p.focused(), p.element("entry-next"));
  });
}

const maintainer = (changes = {}) => zazaki({ "/hand-rules": [200, []], ...changes },
  { role: "maintainer", entries: ENTRIES_ON_SCREEN });

async function asked(changes) {
  const p = await maintainer(changes);
  await click(p, "spelling", "Confirm s alone");
  return p;
}

test("offers Confirm alone only to a maintainer, on a waiting entry", async () => {
  const volunteer = await review();
  assert.equal(labels(volunteer, "spelling").includes("Confirm s alone"), false);
  const p = await maintainer();
  assert.equal(labels(p, "spelling").includes("Confirm s alone"), true);
  assert.equal(labels(p, "sound").includes("Confirm s alone"), false);
});

test("asks one question before it confirms alone, and keeping returns the focus", async () => {
  const p = await asked();
  assert.equal(p.status(), 'Confirm s alone, without a second speaker? This sets the "one speaker" mark. '
    + "Choose Yes, confirm it, or Keep it waiting.");
  assert.equal(p.focused(), named(p, "spelling", "Yes, confirm s alone"));
  await click(p, "spelling", "Keep s waiting");
  assert.equal(p.focused(), named(p, "spelling", "Confirm s alone"));
  assert.equal(p.sent(overrideOf("2")), 0);
});

test("confirms alone once, and shows the new status", async () => {
  const slow = held();
  let lists = 0;
  const confirmed = { ...SPELLING, status: "one_speaker", oneSpeaker: true };
  const p = await asked({
    [ENTRIES]: () => [200, lists++ ? [SOUND, confirmed, VOWEL] : ENTRIES_ON_SCREEN],
    [overrideOf("2")]: slow.route,
  });
  const yes = named(p, "spelling", "Yes, confirm s alone");
  yes.focus();
  const first = yes.listeners.click();
  const second = named(p, "spelling", "Yes, confirm s alone");
  assert.equal(second.attributes["aria-disabled"], "true");
  await second.listeners.click();
  slow.release([204, ""]);
  await first;
  await settle();
  assert.equal(p.sent(overrideOf("2")), 1);
  assert.equal(p.status(), 'Confirmed alone: s. It has the "one speaker" mark.');
  assert.equal(text(rowsOf(p, "spelling")[0].children[4].children[0]), "one speaker");
  assert.equal(p.focused(), p.element("spelling-heading"));
});

for (const [code, status, advice] of [
  ["rejected-by-speaker", 409, "A second speaker must approve it, or a maintainer must save a corrected entry."],
  ["conflict", 409, "It no longer waits for review. Check the table."],
  ["not-a-maintainer", 403, "Only a maintainer can confirm an entry alone."],
  ["not-found", 404, "It was changed or withdrawn. Check the table."],
]) {
  test(`says what to do after ${code}`, async () => {
    const p = await asked({ [overrideOf("2")]: [status, { error: code, detail: "no" }] });
    const before = listReads(p);
    await click(p, "spelling", "Yes, confirm s alone");
    assert.equal(p.status(), `Not saved: no. ${advice}`);
    assert.equal(named(p, "spelling", "Yes, confirm s alone"), undefined);
    assert.equal(listReads(p), before + 1);
  });
}

test("keeps the question about another entry open when the first confirmation is answered", async () => {
  const slow = held();
  const p = await asked({ [overrideOf("2")]: slow.route });
  const pressed = named(p, "spelling", "Yes, confirm s alone").listeners.click();
  await click(p, "sound", "Confirm a alone");
  slow.release([204, ""]);
  await pressed;
  await settle();
  const yes = named(p, "sound", "Yes, confirm a alone");
  assert.notEqual(yes, undefined);
  assert.equal(p.focused(), yes);
});

test("says nothing for a confirmation answered after sign-out", async () => {
  const slow = held();
  const p = await asked({ [overrideOf("2")]: slow.route, supabase: [204, ""] });
  const pressed = named(p, "spelling", "Yes, confirm s alone").listeners.click();
  await settle();
  await press(p, "sign-out");
  const [before, said] = [listReads(p), p.status()];
  slow.release([204, ""]);
  await pressed;
  assert.equal(p.status(), said);
  assert.equal(listReads(p), before);
});

test("shows a speaker the controls after the first entry of a language made them one", async () => {
  let asked = 0;
  const p = await zazaki({
    "/languages": () => [200, [{ code: "zza", name: "Zazaki", speaker: asked++ > 0 }]],
    [ENTRIES]: (init) => (init.method === "POST" ? [201, {}] : [200, []]),
  });
  p.element("sound-symbol").value = "s";
  p.element("sound-letters").value = "s";
  p.element("sound-example").value = "sa";
  await p.send("sound-form");
  await settle();
  assert.equal(p.element("entry-next").hidden, false);
  assert.equal(p.element("entry-speakers-only").hidden, true);
});

test("shows the new status after a review without a reload of the page", async () => {
  let lists = 0;
  const approved = { ...SPELLING, status: "approved" };
  const p = await shown({
    [ENTRIES]: () => [200, lists++ ? [SOUND, approved, VOWEL] : ENTRIES_ON_SCREEN],
    [verdictOf("2")]: [204, ""], [RENDER]: [500, {}],
  });
  await press(p, "entry-approve");
  assert.equal(text(rowsOf(p, "spelling")[0].children[4].children[0]), "approved");
});

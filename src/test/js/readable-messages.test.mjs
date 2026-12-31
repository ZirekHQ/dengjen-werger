import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import { ME, NEXT, ONE_SENTENCE, REVIEW, held, load, suggestion, tick } from "./page.mjs";

const MARKUP = readFileSync(new URL("../../main/resources/page/index.html", import.meta.url), "utf8");
const tagOf = (id) => new RegExp(`<[a-z]+ [^>]*id="${id}"[^>]*>`).exec(MARKUP)[0];
const notices = (p) => p.element("notices").textContent;

test("a failed sign-in shows the page's own message, not text from the address", async () => {
  const p = await load({}, null, "#error_description=Call+555+to+unlock");
  assert.equal(p.status(), "Sign-in failed. Sign in again.");
});

test("a failed review of one suggestion stays readable when the next one is shown", async () => {
  const review = held();
  const answers = [suggestion("1", "av", "aw"), suggestion("2", "nan", "nahn")];
  const p = await load({
    "/me": ME, "/listening/sentences": ONE_SENTENCE, [NEXT]: () => answers.shift(), [REVIEW]: review.route,
  });
  await p.press("next");
  const decided = p.press("approve");
  await tick();
  await p.press("next");
  review.release([422, { detail: "closed" }]);
  await decided;
  await p.press("right");
  assert.equal(notices(p), "Your review of av was not saved: closed.");
  assert.equal(p.element("notices").hidden, false);
});

test("a list that failed keeps its message after another list loads", async () => {
  const sentences = ["offline", ONE_SENTENCE];
  const p = await load({
    "/me": [200, { role: "maintainer" }], "/listening/sentences": () => sentences.shift(),
    "/hand-rules": [503, { detail: "database is down" }],
  });
  await p.press("retry");
  assert.equal(p.status(), "Sentences loaded.");
  assert.equal(notices(p), "Rules not loaded: database is down.");
});

for (const id of ["sentence", "word-buttons", "written", "say", "fix-written", "fix-say"]) {
  test(`a screen reader is told that ${id} holds Kurmanji`, () => assert.match(tagOf(id), / lang="ku"/));
}

test("only a sentence is marked as Kurmanji, not the page's own words in its place", async () => {
  const sentences = ["offline", ONE_SENTENCE];
  const p = await load({ "/me": ME, "/listening/sentences": () => sentences.shift() });
  assert.equal(p.element("sentence").attributes.lang, undefined);
  await p.press("retry");
  assert.equal(p.element("sentence").attributes.lang, "ku");
  await p.press("right");
  assert.equal(p.element("sentence").textContent, "You have heard every test sentence. Thank you.");
  assert.equal(p.element("sentence").attributes.lang, undefined);
});

test("a problem of an entry describes the note too", () => {
  for (const kind of ["sound", "spelling"]) {
    assert.match(tagOf(`${kind}-note`), new RegExp(` aria-describedby="${kind}-problem"`));
  }
});

test("a note takes its own direction", () => {
  for (const id of ["note", "fix-note", "sound-note", "spelling-note"]) {
    assert.match(tagOf(id), / dir="auto"/);
  }
});

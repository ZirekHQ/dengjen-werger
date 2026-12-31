import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import { ENTRIES, zazaki } from "./entries.mjs";
import { ME, NEXT, ONE_SENTENCE, REVIEW, load, page, session, suggestion, tick } from "./page.mjs";
import { isolated } from "../../main/resources/static/volunteer-text.js";

const TOKEN = "abcdefghijklmnop";
const DOWN = [500, { detail: "database is down" }];

const notices = (p) => p.element("notices");

test("a name in the Latin script is shown as typed", () => {
  assert.equal(isolated("Zazakî (Dimilî)"), "Zazakî (Dimilî)");
});

test("a right-to-left name is isolated from the text around it", () => {
  assert.equal(isolated("کوردی"), "\u2068کوردی\u2069");
});

test("direction controls are removed from a shown name", () => {
  assert.equal(isolated("\u202Eikazaz\u2069"), "\u2068ikazaz\u2069");
});

test("a language option holds an isolated right-to-left name", async () => {
  const languages = [200, [{ code: "ckb", name: "کوردی", speaker: false }]];
  const p = await load({ "/me": ME, "/listening/sentences": ONE_SENTENCE, "/languages": languages });
  assert.equal(p.element("language-choice").children[0].textContent, "\u2068کوردی\u2069 (ckb)");
});

test("a refused invitation stays said when the languages then fail to load", async () => {
  const p = page({
    "/me": ME, "/listening/sentences": ONE_SENTENCE, "/languages": DOWN,
    [`/invites/${TOKEN}/accept`]: [403, { error: "own-invite", detail: "you sent this link" }],
  }, session());
  p.context.location.search = `?invite=${TOKEN}`;
  await p.run();
  assert.equal(p.status(), "Invitation not accepted: you sent this link. "
    + "Languages not loaded: database is down. Reload the page to try again.");
});

const twoFailures = () => load({
  "/me": [200, { role: "maintainer" }], "/listening/sentences": "offline", "/hand-rules": DOWN, [NEXT]: [204, ""],
});

test("a kept message is not rebuilt when the page says something else", async () => {
  const p = await twoFailures();
  p.routes["/listening/sentences"] = ONE_SENTENCE;
  await p.press("retry");
  const [kept] = notices(p).children;
  assert.ok(kept);
  await p.press("next");
  assert.equal(notices(p).children[0], kept);
});

test("the list of earlier problems is not a second live region", () => {
  const markup = readFileSync(new URL("../../main/resources/page/index.html", import.meta.url), "utf8");
  assert.doesNotMatch(/<ul id="notices"[^>]*>/.exec(markup)[0], /aria-live|role=/);
});

// Safari does not announce a list whose markers are hidden.
test("the list of earlier problems keeps its markers, so that a screen reader announces a list", () => {
  const css = readFileSync(new URL("../../main/resources/static/app.css", import.meta.url), "utf8");
  assert.match(css, /^#notices \{ list-style-position: inside; \}$/m);
  assert.doesNotMatch(css, /list-style(-type)?:/);
});

test("the list of earlier problems is styled as the status is", () => {
  const css = readFileSync(new URL("../../main/resources/static/app.css", import.meta.url), "utf8");
  assert.match(css, /^#status, #notices \{[^}]*border:/m);
});

test("sign-out clears the earlier problems", async () => {
  const p = await twoFailures();
  await p.press("sign-out");
  assert.deepEqual([notices(p).textContent, notices(p).hidden], ["", true]);
});

test("a volunteer list that loads again drops its earlier problem", async () => {
  const entries = [DOWN];
  const p = await zazaki({ [ENTRIES]: () => entries.shift() ?? [200, []] });
  assert.match(p.status(), /^Entries not loaded/);
  await p.send("language-form");
  await tick();
  await tick();
  await p.send("try-form");
  assert.doesNotMatch(p.status(), /Entries not loaded/);
  assert.equal(notices(p).textContent, "");
});

test("an audio that failed is not kept as an earlier problem", async () => {
  const p = await load({
    "/me": ME, "/listening/sentences": ONE_SENTENCE, "/listening/sentences/1/audio": "offline", [NEXT]: [204, ""],
  });
  await p.press("play");
  assert.match(p.status(), /^No audio/);
  await p.press("next");
  assert.equal(notices(p).textContent, "");
});

test("a review that is saved after all drops its earlier problem", async () => {
  const answers = [[503, { detail: "busy" }], [204, ""]];
  const p = await load({
    "/me": ME, "/listening/sentences": ONE_SENTENCE, [NEXT]: () => suggestion("1", "av", "aw"),
    [REVIEW]: () => answers.shift(),
  });
  await p.press("next");
  await p.press("approve");
  await p.press("right");
  assert.match(notices(p).textContent, /your review of av was saved: busy/);
  await p.press("approve");
  await p.press("right");
  assert.equal(notices(p).textContent, "");
});

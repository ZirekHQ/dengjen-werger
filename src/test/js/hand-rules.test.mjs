import assert from "node:assert/strict";
import { test } from "node:test";
import { DOWN, NO_SENTENCES, held, load, page, tick } from "./page.mjs";

const RULES = "/hand-rules";
const confirmOf = (id) => `${RULES}/${id}/confirm`;
const MAINTAINER = [200, { role: "maintainer" }];
const SPELLING = { id: "1", language: "kmr", kind: "spelling", letters: "sh", sounds: ["ʃ"], exampleWritten: "shev" };
const SOUND = { id: "2", language: "kmr", kind: "sound", symbol: "ʒ", soundClass: "CONSONANT", exampleWord: null };
const SPELLING_LINE = "kmr: sh -> ʃ (shev)";
const SOUND_LINE = "kmr: consonant ʒ";

const signedIn = (rules, extra) =>
  load({ "/me": MAINTAINER, "/listening/sentences": NO_SENTENCES, [RULES]: rules, ...extra });

const lines = (p) => p.element("hand-rules-list").children.map((item) => item.children[0].textContent.trimEnd());
const button = (p, at) => p.element("hand-rules-list").children[at].children.at(-1);
const press = (p, at) => {
  button(p, at).focus();
  return button(p, at).listeners.click();
};

test("shows no rules to anybody but a maintainer", async () => {
  const p = await load({ "/me": [200, { role: "contributor" }], "/listening/sentences": NO_SENTENCES });
  assert.equal(p.element("hand-rules").hidden, true);
  assert.equal(p.sent(RULES), 0);
});

test("lists each rule with a button that names it", async () => {
  const p = await signedIn([200, [SPELLING, SOUND]]);
  assert.equal(p.element("hand-rules").hidden, false);
  assert.deepEqual(lines(p), [SPELLING_LINE, SOUND_LINE]);
  assert.equal(button(p, 0).textContent, "Added by hand");
  assert.equal(button(p, 0).attributes["aria-label"], `Added by hand: ${SPELLING_LINE}`);
  assert.equal(p.element("hand-rules-empty").hidden, true);
});

test("says that no rule is waiting", async () => {
  const p = await signedIn([200, []]);
  assert.deepEqual(lines(p), []);
  assert.equal(p.element("hand-rules-empty").hidden, false);
});

test("says why the rules are not loaded", async () => {
  const p = await signedIn([500, { detail: "no database" }]);
  assert.equal(p.status(), "Rules not loaded: no database.");
  assert.equal(p.element("hand-rules-empty").hidden, true);
});

test("removes a confirmed rule and moves the focus on, then to the heading", async () => {
  const p = await signedIn([200, [SPELLING, SOUND]], { [confirmOf(1)]: [204, {}], [confirmOf(2)]: [204, {}] });
  const next = button(p, 1);
  await press(p, 0);
  assert.equal(p.calls.at(-1)[1].method, "POST");
  assert.equal(p.status(), `Confirmed: ${SPELLING_LINE}.`);
  assert.deepEqual(lines(p), [SOUND_LINE]);
  assert.equal(p.focused(), next);
  await press(p, 0);
  assert.deepEqual(lines(p), []);
  assert.equal(p.element("hand-rules-empty").hidden, false);
  assert.equal(p.focused(), p.element("hand-rules-heading"));
});

const confirmingFirst = async () => {
  const late = held();
  const p = await signedIn([200, [SPELLING, SOUND]], { [confirmOf(1)]: late.route });
  const running = press(p, 0);
  await tick();
  const answer = () => {
    late.release([204, {}]);
    return running;
  };
  return { p, answer };
};

test("leaves the focus where the user moved it while the confirmation ran", async () => {
  const { p, answer } = await confirmingFirst();
  p.element("sign-out").focus();
  await answer();
  assert.deepEqual(lines(p), [SOUND_LINE]);
  assert.equal(p.focused(), p.element("sign-out"));
});

test("moves the focus on for a user who waited on the button", async () => {
  const { p, answer } = await confirmingFirst();
  const next = button(p, 1);
  assert.equal(p.focused(), button(p, 0));
  assert.equal(button(p, 0).disabled, undefined);
  await answer();
  assert.equal(p.focused(), next);
});

for (const [name, answer, message] of [
  ["a refusal", [409, { detail: "this rule is being changed; try again" }],
    "Not confirmed: this rule is being changed; try again."],
  ["a server error", [500, {}],
    "It is not clear if the confirmation was saved: the server answered 500. You can try again."],
  ["an unreachable server", "offline", `It is not clear if the confirmation was saved: ${DOWN}. You can try again.`],
]) {
  test(`keeps the rule after ${name}`, async () => {
    const p = await signedIn([200, [SPELLING]], { [confirmOf(1)]: answer });
    await press(p, 0);
    assert.equal(p.status(), message);
    assert.deepEqual(lines(p), [SPELLING_LINE]);
  });
}

test("removes a rule that is gone and says so", async () => {
  const p = await signedIn([200, [SPELLING, SOUND]], { [confirmOf(1)]: [404, { detail: "no such rule" }] });
  const next = button(p, 1);
  await press(p, 0);
  assert.equal(p.status(), `${SPELLING_LINE} is no longer on the list.`);
  assert.deepEqual(lines(p), [SOUND_LINE]);
  assert.equal(p.focused(), next);
});

test("keeps the confirmation when a second click on the same rule fails late", async () => {
  const releases = [];
  const route = () => new Promise((resolve) => releases.push(resolve));
  const p = await signedIn([200, [SPELLING]], { [confirmOf(1)]: route });
  const first = press(p, 0);
  const second = press(p, 0);
  await tick();
  releases[0]([204, {}]);
  await first;
  releases[1]([500, {}]);
  await second;
  assert.equal(p.status(), `Confirmed: ${SPELLING_LINE}.`);
});

test("ignores a list that arrives after sign-out", async () => {
  const late = held();
  const p = page({ "/me": MAINTAINER, "/listening/sentences": NO_SENTENCES, [RULES]: late.route });
  const running = p.run();
  await tick();
  p.press("sign-out");
  late.release([200, [SPELLING]]);
  await running;
  assert.equal(p.element("hand-rules").hidden, true);
  assert.deepEqual(lines(p), []);
  assert.equal(p.status(), "Signed out.");
});

test("ignores a confirmation that arrives after sign-out", async () => {
  const late = held();
  const p = await signedIn([200, [SPELLING]], { [confirmOf(1)]: late.route });
  const running = press(p, 0);
  await tick();
  p.press("sign-out");
  late.release([204, {}]);
  await running;
  assert.equal(p.status(), "Signed out.");
  assert.equal(p.element("hand-rules").hidden, true);
});

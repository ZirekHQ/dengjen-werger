import assert from "node:assert/strict";
import { test } from "node:test";
import {
  DOWN, FIRST, FRESH, NEXT, OTHER_ACCOUNT, REVIEW, UNREAD, expired, held, ready, reviewing, suggestion, theirs, tick,
} from "./page.mjs";

const SECOND = suggestion("2", "nan", "nan");
const DECIDED = [409, { error: "already-decided", detail: "another reviewer decided this suggestion first" }];
const shown = (p) => [p.status(), p.element("fix").hidden, p.element("fix-written").textContent];

for (const [name, answer, message] of [
  ["answers 500 with a reason", [500, { detail: "database is down" }], "No suggestion: database is down."],
  ["cannot be reached", "offline", `No suggestion: ${DOWN}.`],
  ["answers something other than JSON", [200, "<html>"], `No suggestion: ${UNREAD}.`],
  ["has nothing left", [204, ""], "Nothing is waiting for review right now."],
]) {
  test(`hides the old suggestion when the server ${name}`, async () => {
    const p = await reviewing();
    assert.equal(p.element("fix").hidden, false);
    p.routes[NEXT] = answer;
    await p.press("next");
    assert.equal(p.status(), message);
    assert.equal(p.element("fix").hidden, true);
  });
}

test("signs out when the next suggestion answers 401", async () => {
  const p = await reviewing();
  assert.equal(p.element("fix").hidden, false);
  p.routes[NEXT] = [401, ""];
  await p.press("next");
  assert.equal(p.status(), "Werger no longer accepts your sign-in. Sign in again.");
  assert.equal(p.element("fix").hidden, true);
  assert.equal(p.signInShown(), true);
  assert.equal(p.stored(), null);
});

// Presses "next" twice and answers the second request before the first.
async function overlap(first, second) {
  const p = await ready();
  const slow = held();
  p.routes[NEXT] = slow.route;
  const older = p.press("next");
  await tick();
  p.routes[NEXT] = second;
  await p.press("next");
  slow.release(first);
  await older;
  return p;
}

for (const [name, first] of [
  ["a late failure", [500, { detail: "x" }]],
  ["a late network failure", "offline"],
  ["a late success", FIRST],
]) {
  test(`ignores ${name} after a newer suggestion`, async () => {
    const p = await overlap(first, SECOND);
    assert.deepEqual(shown(p), ["Suggestion for nan.", false, "nan"]);
  });
}

test("ignores a late suggestion after a newer failure", async () => {
  const p = await overlap(FIRST, [500, { detail: "down" }]);
  assert.deepEqual(shown(p), ["No suggestion: down.", true, ""]);
});

test("says that the volunteer is signed out when the session is gone, and logs nothing", async () => {
  const p = await ready();
  p.store(null);
  await p.press("next");
  assert.equal(p.status(), "You are signed out. Sign in again.");
  assert.equal(p.element("fix").hidden, true);
  assert.equal(p.signInShown(), true);
  assert.equal(p.errors.length, 0);
});

test("logs a network failure", async () => {
  const p = await ready();
  p.routes[NEXT] = "offline";
  await p.press("next");
  assert.deepEqual(p.errors.map((error) => error.message), ["fetch failed"]);
});

test("surfaces a rendering error instead of reporting a failed request", async () => {
  const p = await ready();
  p.element("fix-written").closest = () => { throw new Error("render bug"); };
  await assert.rejects(p.press("next"), { message: "render bug" });
  assert.equal(p.status(), "Suggestion for av.");
});

for (const [name, answer, why] of [["cannot be reached", "offline", DOWN],
  ["answers 502", [502, {}], "the server answered 502"]]) {
  test(`keeps the form and sends once when the suggestion POST ${name}`, async () => {
    const p = await reviewing();
    p.routes["/pronunciation-fixes"] = answer;
    await p.submit();
    assert.equal(p.status(), `It is not clear if your suggestion was saved: ${why}. You can send it again.`);
    assert.equal(p.wasReset(), false);
    assert.equal(p.sent("/pronunciation-fixes"), 1);
  });

  for (const button of ["approve", "reject"]) {
    test(`keeps the suggestion and sends once when the ${button} request ${name}`, async () => {
      const p = await reviewing();
      p.routes[REVIEW] = answer;
      await p.press(button);
      assert.equal(p.status(), `It is not clear if your review of av was saved: ${why}. You can try again.`);
      assert.equal(p.element("notices").textContent, "", "the status says it already");
      assert.equal(p.element("fix").hidden, false);
      assert.equal(p.sent(REVIEW), 1);
    });
  }
}

test("keeps the form when the server rejects a suggestion", async () => {
  const p = await reviewing();
  p.routes["/pronunciation-fixes"] = [400, { detail: "too long" }];
  await p.submit();
  assert.equal(p.status(), "Not sent: too long.");
  assert.equal(p.wasReset(), false);
});

test("thanks the volunteer and clears the form after a saved suggestion", async () => {
  const p = await reviewing();
  p.routes["/pronunciation-fixes"] = [201, ""];
  await p.submit();
  assert.equal(p.status(), "Thank you. Another speaker will review your suggestion.");
  assert.equal(p.wasReset(), true);
});

test("sends a suggestion once while the first request runs", async () => {
  const p = await reviewing();
  const slow = held();
  p.routes["/pronunciation-fixes"] = slow.route;
  const first = p.submit();
  await tick();
  const second = p.submit();
  assert.equal(p.element("send").attributes["aria-disabled"], "true");
  slow.release([201, ""]);
  await Promise.all([first, second]);
  assert.equal(p.sent("/pronunciation-fixes"), 1);
  assert.equal(p.element("send").attributes["aria-disabled"], "false");
});

test("keeps text typed while the suggestion was on its way", async () => {
  const p = await reviewing();
  const slow = held();
  p.routes["/pronunciation-fixes"] = slow.route;
  const sending = p.submit();
  await tick();
  p.element("written").value = "the next word";
  slow.release([201, ""]);
  await sending;
  assert.equal(p.status(), "Thank you. Another speaker will review your suggestion.");
  assert.equal(p.wasReset(), false);
});

test("thanks the volunteer and closes the suggestion after a saved review", async () => {
  const p = await reviewing();
  p.routes[REVIEW] = [204, ""];
  await p.press("approve");
  assert.equal(p.status(), "Thank you, your review is saved.");
  assert.equal(p.element("fix").hidden, true);
});

/** Presses Approve twice, then answers both reviews in turn. */
async function approvedTwice(first, second) {
  const p = await reviewing();
  const [one, two] = [held(), held()];
  p.routes[REVIEW] = one.route;
  const presses = [p.press("approve")];
  await tick();
  p.routes[REVIEW] = two.route;
  presses.push(p.press("approve"));
  await tick();
  one.release(first);
  await presses[0];
  two.release(second);
  await presses[1];
  return p;
}

for (const [name, late] of [
  ["a network failure", "offline"], ["a 502", [502, {}]], ["a refusal", [403, { detail: "no" }]],
  ["an already-decided answer", DECIDED],
]) {
  test(`keeps a review saved when ${name} answers a second press`, async () => {
    const p = await approvedTwice([204, ""], late);
    assert.equal(p.status(), "Thank you, your review is saved.");
    assert.equal(p.element("notices").textContent, "");
  });
}

test("says that a review is saved after a second press was told that it is decided", async () => {
  const p = await approvedTwice(DECIDED, [204, ""]);
  assert.equal(p.status(), "Thank you, your review of av is saved.");
});

for (const [name, act, message] of [
  ["suggestion", (p) => p.submit(), "Not sent"],
  ["review", (p) => p.press("approve"), "Your review of av was not saved"],
]) {
  test(`says that the ${name} did not leave the page when renewal fails`, async () => {
    const p = await reviewing();
    p.store(expired());
    p.routes.supabase = "offline";
    const before = p.ownRequests().length;
    await act(p);
    assert.equal(p.status(),
      `${message}: your session could not be renewed, because the server could not be reached. Try again.`);
    assert.equal(p.element("notices").textContent, "", "the status says it already");
    assert.equal(p.ownRequests().length, before);
  });
}

test("says that the suggestion may be decided already after a lost answer", async () => {
  const p = await reviewing();
  p.routes[REVIEW] = "offline";
  await p.press("approve");
  p.routes[REVIEW] = DECIDED;
  await p.press("approve");
  assert.equal(p.status(),
    "This suggestion is already decided. If you tried before, your review may be the one that was saved.");
  assert.equal(p.element("fix").hidden, true);
});

test("keeps the server's reason for another 409", async () => {
  const p = await reviewing();
  p.routes[REVIEW] = [409, { error: "something-else", detail: "the review window closed" }];
  await p.press("approve");
  assert.equal(p.status(), "Your review of av was not saved: the review window closed.");
  assert.equal(p.element("notices").textContent, "", "the status says it already");
});

const unclear = "It is not clear if your review of av was saved:";
for (const [name, answer, message] of [
  ["a network failure", "offline", `${unclear} ${DOWN}.`],
  ["a 502", [502, {}], `${unclear} the server answered 502.`],
  ["a success", [204, ""], "Thank you, your review of av is saved."],
  ["a 403", [403, { detail: "nobody reviews their own suggestion" }],
    "Your review of av was not saved: nobody reviews their own suggestion."],
  ["an already-decided answer", DECIDED,
    "The suggestion for av is already decided. If you tried before, your review may be the one that was saved."],
]) {
  test(`names the word and leaves the next suggestion alone after ${name} arrives late`, async () => {
    const p = await reviewing();
    const slow = held();
    p.routes[REVIEW] = slow.route;
    const review = p.press("approve");
    await tick();
    p.routes[NEXT] = SECOND;
    await p.press("next");
    p.element("comment").value = "for B";
    slow.release(answer);
    await review;
    assert.deepEqual(shown(p), [message, false, "nan"]);
    assert.equal(p.element("comment").value, "for B");
  });
}

// Holds the renewal of an "approve" press until the volunteer has moved on.
async function lateRenewal(meanwhile, answer) {
  const p = await reviewing();
  p.store(expired());
  const renewal = held();
  p.routes.supabase = renewal.route;
  const review = p.press("approve");
  await tick();
  p.element("fix").hidden = true;
  meanwhile(p);
  renewal.release(answer);
  await review;
  assert.equal(p.sent(REVIEW), 0);
  return p;
}

test("names the word of an unsent review and gives no retry advice", async () => {
  const p = await lateRenewal(() => {}, "offline");
  assert.equal(p.status(),
    "Your review of av was not saved: your session could not be renewed, because the server could not be reached.");
});

test("names the word of a review left unsent because another account signed in", async () => {
  const p = await lateRenewal((page) => page.store(theirs()), FRESH);
  assert.equal(p.status(), `Your review of av was not saved: ${OTHER_ACCOUNT}`);
});

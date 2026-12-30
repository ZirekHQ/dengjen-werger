import assert from "node:assert/strict";
import { test } from "node:test";
import { DOWN, FRESH, NEXT, UNREAD, expired, held, load, newer, page, ready, tick } from "./page.mjs";

test("deletes the session and sends nothing when renewal answers 400", async () => {
  const p = await ready();
  p.store(expired());
  p.routes.supabase = [400, {}];
  await p.press("next");
  assert.equal(p.stored(), null);
  assert.equal(p.sent(NEXT), 0);
  assert.equal(p.status(), "Your session could not be renewed. Sign in again.");
  assert.equal(p.signInShown(), true);
});

test("keeps the session and sends nothing when renewal answers 503", async () => {
  const p = await ready();
  p.store(expired());
  p.routes.supabase = [503, {}];
  await p.press("next");
  assert.equal(p.stored().refreshToken, "r");
  assert.equal(p.sent(NEXT), 0);
  assert.equal(p.status(),
    "No suggestion: your session could not be renewed, because the server answered 503. Try again.");
  assert.equal(p.signInShown(), false);
});

test("says why at load and offers sign-in when renewal answers 400", async () => {
  const p = await load({ supabase: [400, {}] }, expired());
  assert.equal(p.status(), "Your session could not be renewed. Sign in again.");
  assert.equal(p.signInShown(), true);
  assert.equal(p.stored(), null);
  assert.deepEqual(p.ownRequests(), []);
});

for (const [name, answer, why] of [
  ["cannot reach the server", "offline", DOWN],
  ["answers 500", [500, {}], "the server answered 500"],
  ["answers 503 with a page", [503, "<html>"], "the server answered 503"],
  ["answers 429", [429, {}], "the server answered 429"],
  ["answers 401 for a bad key", [401, {}], "the server answered 401"],
  ["answers 403", [403, {}], "the server answered 403"],
  ["answers something other than JSON", [200, "<html>"], UNREAD],
  ["answers without a session", [200, {}], UNREAD],
]) {
  test(`keeps the session at load when renewal ${name}`, async () => {
    const p = await load({ supabase: answer }, expired());
    assert.equal(p.status(), `Your session could not be renewed: ${why}. Reload the page to try again.`);
    assert.equal(p.signInShown(), false);
    assert.equal(p.stored().refreshToken, "r");
  });
}

test("offers sign-out when renewal fails at load, and signs out without renewing", async () => {
  const p = page({ supabase: "offline" }, expired());
  p.element("sign-out").hidden = true;
  await p.run();
  assert.equal(p.element("sign-out").hidden, false);
  assert.equal(p.signInShown(), false);
  assert.equal(p.stored().refreshToken, "r");
  p.press("sign-out");
  assert.equal(p.stored(), null);
  assert.equal(p.signInShown(), true);
  assert.equal(p.element("sign-out").hidden, true);
  assert.equal(p.status(), "Signed out.");
});

for (const [name, inside, moves] of [["was in a hidden section", true, 1], ["was elsewhere", false, 0]]) {
  test(`moves the focus to the email field only if it ${name}`, async () => {
    const p = await ready();
    const focused = {};
    let focusCalls = 0;
    p.context.document.activeElement = focused;
    p.element("listen").contains = (node) => inside && node === focused;
    p.element("email").focus = () => { focusCalls += 1; };
    p.store(expired());
    p.routes.supabase = [400, {}];
    await p.press("next");
    assert.equal(p.signInShown(), true);
    assert.equal(focusCalls, moves);
  });
}

test("renews again on the next press after renewal could not reach the server", async () => {
  const p = await ready();
  p.store(expired());
  p.routes.supabase = "offline";
  await p.press("next");
  assert.equal(p.status(),
    "No suggestion: your session could not be renewed, because the server could not be reached. Try again.");
  assert.equal(p.signInShown(), false);
  assert.equal(p.stored().refreshToken, "r");
  p.routes.supabase = FRESH;
  await p.press("next");
  assert.equal(p.status(), "Suggestion for av.");
  assert.equal(p.stored().refreshToken, "r2");
});

for (const [name, answer, token] of [
  ["succeeds", FRESH, "r2"],
  ["is refused", [400, {}], undefined],
  ["cannot reach the server", "offline", "r"],
]) {
  test(`renews once for two actions when renewal ${name}`, async () => {
    const p = await ready();
    p.store(expired());
    const renewal = held();
    p.routes.supabase = renewal.route;
    p.routes["/listening/preview"] = [200, ""];
    p.element("say").value = "x";
    const next = p.press("next");
    p.press("hear-say");
    await tick();
    renewal.release(answer);
    await next;
    await tick();
    assert.equal(p.calls.filter(([url]) => url.includes("grant_type=refresh_token")).length, 1);
    assert.equal(p.stored()?.refreshToken, token);
  });
}

for (const [name, answer] of [
  ["is refused", [400, {}]],
  ["succeeds", FRESH],
  ["answers 503", [503, {}]],
  ["cannot reach the server", "offline"],
]) {
  test(`uses the session another tab saved when its own renewal ${name}`, async () => {
    const p = await ready();
    p.store(expired());
    p.routes.supabase = () => {
      p.store(newer());
      return answer;
    };
    await p.press("next");
    assert.equal(p.stored().refreshToken, "newer");
    assert.equal(p.status(), "Suggestion for av.");
    assert.equal(p.calls.at(-1)[1].headers.Authorization, "Bearer b");
  });
}

test("stays signed out when another tab signs out during renewal", async () => {
  const p = await ready();
  p.store(expired());
  p.routes.supabase = () => {
    p.store(null);
    return FRESH;
  };
  await p.press("next");
  assert.equal(p.stored(), null);
  assert.equal(p.signInShown(), true);
  assert.equal(p.sent(NEXT), 0);
});

const SECRET = "eyJsecret";
for (const [name, answer, logged] of [
  ["answers 503", [503, { msg: SECRET }], ["Session renewal failed with status 503"]],
  ["answers 400", [400, { msg: SECRET }], ["Session renewal failed with status 400"]],
  ["answers something other than JSON", [200, `<${SECRET}>`], []],
  ["cannot reach the server", "offline", []],
]) {
  test(`logs no answer body when renewal ${name}`, async () => {
    const p = await load({ supabase: answer }, expired());
    assert.deepEqual(p.errors.map(String), logged);
  });
}

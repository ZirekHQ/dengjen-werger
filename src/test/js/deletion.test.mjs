import assert from "node:assert/strict";
import { test } from "node:test";
import { DOWN, FRESH, OTHER_ACCOUNT, expired, held, newer, ready, theirs, tick } from "./page.mjs";

const UNSURE = "It is not clear if your account was deleted:";
const RELOAD = "Reload the page to check.";
const SIGN_IN_AGAIN = "To make sure, sign in to the account you tried to delete. "
  + "If Werger says it belongs to a deleted account, it is deleted. If you can sign in, delete it again.";

const NOT_SENT = "This request to delete your account was not sent, because you are signed out. "
  + "Sign in again to delete the account. "
  + "If Werger then refuses the sign-in because the account is deleted, an earlier request deleted it.";

const deletions = (p) => p.calls.filter(([url, init]) => url === "/me" && init?.method === "DELETE").length;

/** Presses "delete-yes"; another tab saves the given session while the request is out. */
async function deleteAccount(answer, savedMeanwhile) {
  const p = await ready();
  p.routes["/me"] = () => {
    if (savedMeanwhile !== undefined) p.store(savedMeanwhile);
    return answer;
  };
  await p.press("delete-yes");
  return p;
}

for (const [status, message] of [
  [204, "Your account and your sign-in record are deleted."],
  [202, "Your account is deleted. Your sign-in record is not removed yet. Werger keeps trying."],
]) {
  test(`signs out after a deletion answered ${status}`, async () => {
    const p = await deleteAccount([status, ""]);
    assert.equal(deletions(p), 1);
    assert.equal(p.stored(), null);
    assert.equal(p.signInShown(), true);
    assert.equal(p.status(), message);
  });
}

for (const [name, answer, why] of [
  ["cannot be reached", "offline", `${DOWN}.`],
  ["answers 500", [500, { detail: "database is down" }], "database is down."],
  ["cuts its answer off", [502, "cut"], "the server answered 502."],
]) {
  test(`keeps the session when the server ${name} during deletion`, async () => {
    const p = await deleteAccount(answer);
    assert.equal(deletions(p), 1);
    assert.equal(p.stored().refreshToken, "r");
    assert.equal(p.signInShown(), false);
    assert.equal(p.status(), `${UNSURE} ${why} ${RELOAD}`);
  });
}

for (const [name, answer, why] of [
  ["a 500", [500, { detail: "database is down" }], "database is down."],
  ["a network failure", "offline", `${DOWN}.`],
]) {
  for (const [who, saved, advice] of [
    ["signed out", null, SIGN_IN_AGAIN],
    ["renewed the same account", newer(), RELOAD],
  ]) {
    test(`advises after ${name} when another tab ${who}`, async () => {
      const p = await deleteAccount(answer, saved);
      assert.equal(p.status(), `${UNSURE} ${why} ${advice}`);
    });
  }
}

for (const [name, saved, advice] of [
  ["another account signed in", theirs(), SIGN_IN_AGAIN],
  ["the same account signed in again", newer(), RELOAD],
]) {
  test(`treats a 401 as an uncertain outcome when ${name}`, async () => {
    const p = await deleteAccount([401, { detail: "expired" }], saved);
    assert.equal(deletions(p), 1);
    assert.deepEqual(p.stored(), saved);
    assert.equal(p.status(), `${UNSURE} expired. ${advice}`);
  });
}

test("sends no deletion when another account is saved", async () => {
  const p = await ready();
  const replacement = theirs();
  p.store(replacement);
  await p.press("delete-yes");
  assert.equal(deletions(p), 0);
  assert.equal(p.status(), `Your account was not deleted: ${OTHER_ACCOUNT}`);
  assert.deepEqual(p.stored(), replacement);
});

test("keeps the session of an account that signs in while the deletion runs", async () => {
  const replacement = theirs();
  const p = await deleteAccount([204, ""], replacement);
  assert.equal(deletions(p), 1);
  assert.deepEqual(p.stored(), replacement);
});

for (const [name, renewal] of [["succeeds", FRESH], ["is refused", [400, {}]]]) {
  test(`says the account was not deleted when a renewal that ${name} ends after sign-out`, async () => {
    const p = await ready();
    p.store(expired());
    const slow = held();
    p.routes.supabase = slow.route;
    const pending = p.press("delete-yes");
    await tick();
    p.press("sign-out");
    slow.release(renewal);
    await pending;
    assert.equal(deletions(p), 0);
    assert.equal(p.status(), NOT_SENT);
    assert.equal(p.focused(), p.element("email"));
  });
}

test("speaks of the retry only when an earlier answer was lost and the retry is not sent", async () => {
  const p = await deleteAccount("offline");
  p.store(expired());
  const slow = held();
  p.routes.supabase = slow.route;
  const retry = p.press("delete-yes");
  await tick();
  p.press("sign-out");
  slow.release(FRESH);
  await retry;
  assert.equal(deletions(p), 1);
  assert.equal(p.status(), NOT_SENT);
});

test("sends one request for two presses of the delete button", async () => {
  const p = await ready();
  const slow = held();
  p.routes["/me"] = slow.route;
  const first = p.press("delete-yes");
  await tick();
  const second = p.press("delete-yes");
  await tick();
  assert.equal(deletions(p), 1);
  slow.release([204, ""]);
  await Promise.all([first, second]);
});

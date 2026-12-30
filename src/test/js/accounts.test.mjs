import assert from "node:assert/strict";
import { test } from "node:test";
import { FRESH, ME, NEXT, OTHER_ACCOUNT, expired, load, newer, ready, theirs } from "./page.mjs";

const RENEWAL_ANSWERS = [["is refused", [400, {}]], ["succeeds", FRESH], ["cannot reach the server", "offline"]];

for (const [name, answer] of RENEWAL_ANSWERS) {
  test(`keeps the other account and sends nothing when it signs in during a renewal that ${name}`, async () => {
    const p = await ready();
    const replacement = theirs();
    p.store(expired());
    p.routes.supabase = () => {
      p.store(replacement);
      return answer;
    };
    await p.press("next");
    assert.deepEqual(p.stored(), replacement);
    assert.equal(p.sent(NEXT), 0);
    assert.equal(p.status(), `No suggestion: ${OTHER_ACCOUNT}`);
  });
}

for (const [name, answer] of RENEWAL_ANSWERS) {
  test(`does not renew the other account's expired session, though renewal ${name}`, async () => {
    const p = await ready();
    const replacement = theirs({ expiresAt: 0 });
    p.store(replacement);
    p.routes.supabase = answer;
    const before = p.calls.length;
    await p.press("next");
    assert.equal(p.calls.length, before);
    assert.equal(p.status(), `No suggestion: ${OTHER_ACCOUNT}`);
    assert.deepEqual(p.stored(), replacement);
  });
}

test("sends nothing for another account until the own account is back", async () => {
  const p = await ready();
  const replacement = theirs();
  p.store(replacement);
  const before = p.calls.length;
  await p.press("next");
  assert.equal(p.status(), `No suggestion: ${OTHER_ACCOUNT}`);
  await p.submit();
  assert.equal(p.status(), `Not sent: ${OTHER_ACCOUNT}`);
  assert.equal(p.calls.length, before);
  assert.deepEqual(p.stored(), replacement);
  p.store(newer());
  await p.press("next");
  assert.equal(p.status(), "Suggestion for av.");
});

test("does not sign the other account out", async () => {
  const p = await ready();
  const replacement = theirs();
  p.store(replacement);
  const before = p.calls.length;
  await p.press("sign-out");
  assert.equal(p.calls.length, before);
  assert.equal(p.status(), `Not signed out: ${OTHER_ACCOUNT}`);
  assert.deepEqual(p.stored(), replacement);
  assert.equal(p.signInShown(), false);
  p.store(newer());
  await p.press("sign-out");
  assert.equal(p.status(), "Signed out.");
  assert.equal(p.stored(), null);
  assert.equal(p.signInShown(), true);
});

test("does not save a renewed session that names no account", async () => {
  const p = await ready();
  p.store(expired());
  p.routes.supabase = [200, { access_token: "a2", refresh_token: "r2", expires_in: 3600 }];
  await p.press("next");
  assert.equal(p.stored().refreshToken, "r");
  assert.equal(p.sent(NEXT), 0);
});

for (const [name, changes] of [["a valid", {}], ["an expired", { expiresAt: 0 }]]) {
  test(`treats ${name} saved session without an account as signed out`, async () => {
    const p = await load({ "/me": ME, supabase: FRESH }, { ...expired(), expiresAt: Date.now() + 3600_000,
      ...changes, account: undefined });
    assert.equal(p.signInShown(), true);
    assert.equal(p.calls.length, 0);
    assert.doesNotMatch(p.status(), /another account/);
  });
}

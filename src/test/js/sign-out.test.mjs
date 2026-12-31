import assert from "node:assert/strict";
import { test } from "node:test";
import { NEXT, REVIEW, SUPABASE, expired, held, reviewing, suggestion, tick } from "./page.mjs";

const PREVIEW = "/listening/preview";
const FIXES = "/pronunciation-fixes";

function assertStillSignedOut(p) {
  assert.equal(p.status(), "Signed out.");
  assert.equal(p.focused(), p.element("email"));
  assert.equal(p.element("player").src, undefined);
}

for (const [request, path, start, success] of [
  ["sentence audio", "/listening/sentences/1/audio", (p) => p.press("play"), [200, ""]],
  ["preview audio", PREVIEW, (p) => p.press("hear-say"), [200, ""]],
  ["suggestion audio", PREVIEW, (p) => p.press("hear-fix"), [200, ""]],
  ["the next suggestion", NEXT, (p) => p.press("next"), suggestion("2", "nan", "nan")],
  ["a review", REVIEW, (p) => p.press("approve"), [204, ""]],
  ["a sent suggestion", FIXES, (p) => p.submit(), [201, {}]],
]) {
  for (const [outcome, answer] of [
    ["a success", success], ["a refusal", [400, {}]], ["a server error", [500, {}]], ["no answer", "offline"],
  ]) {
    test(`ignores ${outcome} for ${request} after sign-out`, async () => {
      const p = await reviewing();
      p.element("say").value = "x";
      const slow = held();
      p.routes[path] = slow.route;
      // "hear-say" returns no promise to wait for.
      const pending = start(p);
      await tick();
      p.press("sign-out");
      slow.release(answer);
      await pending;
      await tick();
      assert.equal(p.sent(path), path === NEXT ? 2 : 1);
      assertStillSignedOut(p);
    });
  }
}

test("ignores audio that fails to start after sign-out", async () => {
  const p = await reviewing();
  p.routes[PREVIEW] = [200, ""];
  let refuse;
  p.element("player").play = () => new Promise((_, reject) => { refuse = reject; });
  const playing = p.press("hear-fix");
  await tick();
  p.press("sign-out");
  refuse(new Error("not allowed"));
  await playing;
  assert.equal(p.status(), "Signed out.");
});

test("stops the audio that plays at sign-out", async () => {
  const p = await reviewing();
  p.routes[PREVIEW] = [200, ""];
  await p.press("hear-fix");
  p.press("sign-out");
  assert.equal(p.element("player").paused, true);
  assert.equal(p.element("player").src, undefined);
  assert.deepEqual(p.revoked.at(-1), "blob:x");
});

const REFUSED = "Werger no longer accepts your sign-in: expired.";

/** Brings the sign-in form back with a request that answers 401. */
async function refuseSignIn(p, late) {
  const [path, trigger] = late === FIXES ? [REVIEW, () => p.press("approve")] : [FIXES, () => p.submit()];
  p.routes[path] = [401, { detail: "expired" }];
  await trigger();
  assert.equal(p.status(), REFUSED);
}

function assertRefused(p) {
  assert.equal(p.status(), REFUSED);
  assert.equal(p.signInShown(), true);
  assert.equal(p.element("player").src, undefined);
}

for (const [request, path, start, success] of [
  ["sentence audio", "/listening/sentences/1/audio", (p) => p.press("play"), [200, ""]],
  ["preview audio", PREVIEW, (p) => p.press("hear-say"), [200, ""]],
  ["suggestion audio", PREVIEW, (p) => p.press("hear-fix"), [200, ""]],
  ["the sentences", "/listening/sentences", (p) => p.press("retry"), [200, [{ index: 1, text: "nû" }]]],
  ["the next suggestion", NEXT, (p) => p.press("next"), suggestion("2", "nan", "nan")],
  ["a review", REVIEW, (p) => p.press("approve"), [204, ""]],
  ["a sent suggestion", FIXES, (p) => p.submit(), [201, {}]],
]) {
  test(`ignores a late answer for ${request} after a refused sign-in`, async () => {
    const p = await reviewing();
    p.element("say").value = "x";
    const slow = held();
    p.routes[path] = slow.route;
    const pending = start(p);
    await tick();
    await refuseSignIn(p, path);
    slow.release(success);
    await pending;
    await tick();
    assertRefused(p);
    assert.equal(p.element("sentence").textContent, "av");
  });
}

test("ignores audio that fails to start after a refused sign-in", async () => {
  const p = await reviewing();
  p.routes[PREVIEW] = [200, ""];
  let refuse;
  p.element("player").play = () => new Promise((_, reject) => { refuse = reject; });
  const playing = p.press("hear-fix");
  await tick();
  await refuseSignIn(p, PREVIEW);
  refuse(new Error("not allowed"));
  await playing;
  assert.equal(p.status(), REFUSED);
});

test("says nothing more when a renewal ends after sign-out", async () => {
  const p = await reviewing();
  p.store(expired());
  const slow = held();
  p.routes.supabase = slow.route;
  const pending = p.press("next");
  await tick();
  assert.ok(p.calls.at(-1)[0].startsWith(SUPABASE));
  p.press("sign-out");
  slow.release([400, {}]);
  await pending;
  assertStillSignedOut(p);
});

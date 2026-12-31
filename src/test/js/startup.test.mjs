import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import {
  DOWN, FRESH, HIDDEN_AT_START, ME, NO_SENTENCES, SUPABASE, UNREAD, expired, held, load, newer, page, session, tick,
} from "./page.mjs";

const signedIn = { "/me": ME, "/listening/sentences": NO_SENTENCES };

test("the stub page hides at start what the served page hides", () => {
  const markup = readFileSync(new URL("../../main/resources/page/index.html", import.meta.url), "utf8");
  const tags = markup.match(/<[a-z][^>]*\shidden(?=[\s>=])[^>]*>/g);
  const hidden = tags.map((tag) => /\sid="([^"]+)"/.exec(tag)?.[1]);
  assert.deepEqual([...HIDDEN_AT_START].sort(), hidden.sort());
});

test("the stub page, like a browser, gives no focus to what is hidden or inside something hidden", () => {
  const p = page({});
  const row = p.context.document.createElement("button");
  p.element("sign-in").append(row);
  for (const element of [p.element("sign-out"), p.element("email"), row]) element.focus();
  assert.equal(p.focused(), undefined);
  p.element("sign-in").hidden = false;
  p.element("email").focus();
  assert.equal(p.focused(), p.element("email"));
});

for (const [name, meta] of [
  ["both settings", {}],
  ["the Supabase address", { "supabase-publishable-key": "k" }],
  ["the publishable key", { "supabase-url": SUPABASE }],
  ["a non-empty Supabase address", { "supabase-url": "", "supabase-publishable-key": "k" }],
  ["a non-empty publishable key", { "supabase-url": SUPABASE, "supabase-publishable-key": "" }],
]) {
  test(`does not start without ${name}`, async () => {
    for (const stored of [session(), null]) {
      const p = await load({ meta }, stored);
      assert.equal(p.status(), "The page could not start: its sign-in settings are missing. Reload the page.");
      assert.equal(p.signInShown(), false);
      assert.equal(p.calls.length, 0);
    }
  });
}

test("renews with the settings the server wrote into the page", async () => {
  const p = await load({ ...signedIn, supabase: FRESH }, expired());
  const [url, init] = p.calls[0];
  assert.ok(url.startsWith(`${SUPABASE}/auth/v1/`));
  assert.equal(init.headers.apikey, "k");
  assert.equal(p.sent("/page-config"), 0);
});

test("shows the signed-in role", async () => {
  const p = await load({ ...signedIn });
  assert.deepEqual(p.log, []);
  assert.equal(p.element("who").textContent, "Signed in as a volunteer.");
});

test("shows the sign-in form on a first visit and says nothing", async () => {
  const p = await load({}, null);
  assert.deepEqual(p.log, ["sign-in"]);
});

const SUSPENDED = [403, { detail: "account suspended" }];

test("shows a suspended person only sign-out and the account deletion", async () => {
  const p = await load({ "/me": SUSPENDED });
  assert.deepEqual(p.log, ["say:This account is suspended."]);
  const shown = ["sign-in", "listen", "suggest", "review", "account", "who", "sign-out", "hand-rules"]
    .filter((id) => !p.element(id).hidden);
  assert.deepEqual(shown, ["account", "sign-out"]);
  assert.equal(p.ownRequests().length, 1);
});

/** `press` also reaches a hidden control, so a test names the control and every parent that can be hidden. */
const assertVisible = (p, ...ids) => {
  for (const id of ids) assert.equal(p.element(id).hidden, false, `${id} is hidden`);
};

test("lets a suspended person sign out", async () => {
  const p = await load({ "/me": SUSPENDED });
  assertVisible(p, "sign-out", "account");
  p.press("sign-out");
  assert.equal(p.status(), "Signed out.");
  assert.equal(p.signInShown(), true);
  assert.equal(p.element("account").hidden, true);
  assert.equal(p.stored(), null);
});

test("lets a suspended person delete the account", async () => {
  const p = await load({ "/me": SUSPENDED });
  p.routes["/me"] = [204, ""];
  assertVisible(p, "delete-start", "account");
  assert.equal(p.element("delete-confirm").hidden, true);
  p.press("delete-start");
  assertVisible(p, "delete-yes", "delete-confirm", "account");
  await p.press("delete-yes");
  assert.equal(p.status(), "Your account and your sign-in record are deleted.");
  assert.equal(p.signInShown(), true);
  assert.equal(p.stored(), null);
});

test("does not call another refusal a suspension", async () => {
  const p = await load({ "/me": [403, { detail: "blocked by a proxy" }] });
  assert.equal(p.status(), "Sign-in check failed: blocked by a proxy.");
  assert.equal(p.element("account").hidden, true);
  assert.equal(p.signInShown(), true);
});

for (const [name, body, message] of [
  ["gives a reason", { detail: "account deleted" }, "Werger no longer accepts your sign-in: account deleted."],
  ["gives no reason", "", "Werger no longer accepts your sign-in. Sign in again."],
]) {
  test(`signs out when the sign-in check answers 401 and ${name}`, async () => {
    const p = await load({ "/me": [401, body] });
    assert.equal(p.status(), message);
    assert.equal(p.signInShown(), true);
    assert.equal(p.stored(), null);
  });
}

test("shows no sign-in form when another tab replaced the refused session", async () => {
  const p = page({}, session());
  p.routes["/me"] = () => {
    p.store(newer());
    return [401, { detail: "expired" }];
  };
  await p.run();
  assert.equal(p.status(), "Your sign-in changed in another tab. Reload the page.");
  assert.equal(p.signInShown(), false);
  assert.equal(p.stored().refreshToken, "newer");
});

for (const [name, answer, why] of [
  ["answers 500 without a reason", [500, {}], "the server answered 500"],
  ["cannot be reached", "offline", DOWN],
  ["answers something other than JSON", [200, "<html>"], UNREAD],
]) {
  test(`offers sign-in when the sign-in check ${name}`, async () => {
    const p = await load({ "/me": answer });
    assert.deepEqual(p.log, [`say:Sign-in check failed: ${why}.`, "sign-in"]);
  });
}

test("surfaces a rendering error on load instead of reporting an outage", async () => {
  await assert.rejects(load({ "/me": ME, "/listening/sentences": [200, "null"] }), { name: "TypeError" });
});

for (const [name, answer, why] of [
  ["cannot be reached", "offline", DOWN],
  ["answers something other than JSON", [200, "<html>"], UNREAD],
]) {
  test(`offers a retry when the sentence list ${name}`, async () => {
    const p = await load({ "/me": ME, "/listening/sentences": answer });
    assert.equal(p.status(), `Sentences not loaded: ${why}.`);
    assert.equal(p.element("retry").hidden, false);
    assert.equal(p.element("sentence").textContent, "The test sentences could not be loaded.");
    p.routes["/listening/sentences"] = [200, [{ index: 1, text: "av" }]];
    await p.press("retry");
    assert.equal(p.element("sentence").textContent, "av");
    assert.equal(p.status(), "Sentences loaded.");
    assert.equal(p.focused(), p.element("sentence"));
  });
}

for (const [name, focused, expected] of [
  ["stays on a field the person moved to", "written", "written"],
  ["leaves the retry control for the sentence", "retry", "sentence"],
]) {
  test(`after a retry that works, focus ${name}`, async () => {
    const p = await load({ "/me": ME, "/listening/sentences": "offline" });
    const answer = held();
    p.routes["/listening/sentences"] = answer.route;
    const pressed = p.press("retry");
    // The page asks for the token before it asks for the sentences.
    await tick();
    p.element(focused).focus();
    answer.release([200, [{ index: 1, text: "av" }]]);
    await pressed;
    assert.equal(p.status(), "Sentences loaded.");
    assert.equal(p.focused(), p.element(expected));
  });
}

for (const [name, answer] of [["sentences", [200, [{ index: 1, text: "av" }]]], ["a failure", [500, {}]]]) {
  for (const [when, then] of [
    ["a sign-out", () => {}],
    ["a sign-out and a new sign-in", (p) => p.store(newer())],
  ]) {
    test(`drops ${name} that a retry gets after ${when}`, async () => {
      const p = await load({ "/me": ME, "/listening/sentences": "offline" });
      const slow = held();
      p.routes["/listening/sentences"] = slow.route;
      const pressed = p.press("retry");
      await tick();
      p.press("sign-out");
      then(p);
      slow.release(answer);
      await pressed;
      assert.equal(p.status(), "Signed out.");
      assert.equal(p.element("sentence").textContent, "The test sentences could not be loaded.");
      assert.equal(p.focused(), p.element("email"));
    });
  }
}

test("says nothing and keeps the focus when the sentences load the first time", async () => {
  const p = await load({ "/me": ME, "/listening/sentences": [200, [{ index: 1, text: "av" }]] });
  assert.equal(p.status(), "");
  assert.equal(p.focused(), undefined);
});

for (const [name, answer, message] of [
  ["cannot be reached", "offline", `Sign-in failed: ${DOWN}. Sign in again.`],
  ["answers 500", [500, {}], "Sign-in failed: the server answered 500. Sign in again."],
  ["answers something other than JSON", [200, "<html>"], `Sign-in failed: ${UNREAD}. Sign in again.`],
  ["refuses the token", [400, {}], "Sign-in failed: the link did not carry a valid session."],
  ["answers without a session", [200, {}], "Sign-in failed: the link did not carry a valid session."],
]) {
  test(`reports a failed sign-in link when Supabase ${name}`, async () => {
    const p = await load({ supabase: answer }, null, "#refresh_token=zzz");
    assert.equal(p.status(), message);
    assert.equal(p.signInShown(), true);
  });
}

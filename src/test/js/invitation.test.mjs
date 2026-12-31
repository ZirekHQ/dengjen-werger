import assert from "node:assert/strict";
import { test } from "node:test";
import { A, DOWN, ME, NO_SENTENCES, held, load, newer, page, tick } from "./page.mjs";
import { ENTRIES, RENDER, edengWith, rendered, rowsOf, settle, soundEntry } from "./entries.mjs";

const TOKEN = "abcDEF0123456789_-abcDEF0123456789_-abcDEFg";
const ACCEPT = `/invites/${TOKEN}/accept`;
const KEPT = "werger.invite";
const LANGUAGES = [200, [{ code: "zza", name: "Zazaki", speaker: true }]];
const routes = (changes) => ({
  "/me": ME, "/listening/sentences": NO_SENTENCES, "/languages": LANGUAGES,
  "/volunteer/terms": [200, { sources: "x", credit: "none", creditText: null }],
  "/languages/zza/base-voices": [200, []], [ACCEPT]: [200, { language: "zza" }], ...changes,
});

/** Opens the page at an address with `?invite=`. */
async function invited(changes, stored, query = `?invite=${TOKEN}`) {
  const p = page(routes(changes), stored);
  p.context.location.search = query;
  await p.run();
  return p;
}

test("accepts the invitation of a signed-in volunteer and chooses its language", async () => {
  const p = await invited();
  assert.equal(p.sent(ACCEPT), 1);
  assert.equal(p.status(), "Invitation accepted: you are now a speaker of Zazaki.");
  assert.equal(p.storage.getItem(KEPT), null);
  assert.equal(p.storage.getItem(`werger.language.${A}`), "zza");
  assert.equal(p.element("voice-step").hidden, false);
  assert.deepEqual(p.addresses, ["/"]);
});

test("keeps the invitation through sign-in and takes it out of the address", async () => {
  const p = await invited({}, null);
  assert.equal(p.storage.getItem(KEPT), TOKEN);
  assert.deepEqual(p.addresses, ["/"]);
  assert.equal(p.status(), "Sign in to accept your invitation.");
  assert.equal(p.sent(ACCEPT), 0);
  p.store({ account: A, accessToken: "a", refreshToken: "r", expiresAt: Date.now() + 3600_000 });
  p.context.location.search = "";
  await p.run();
  assert.equal(p.sent(ACCEPT), 1);
});

test("keeps the sign-in fragment while it takes the invitation out", async () => {
  const p = page(routes({ supabase: [400, {}] }), null);
  p.context.location.search = `?invite=${TOKEN}`;
  p.context.location.hash = "#refresh_token=zzz";
  await p.run();
  assert.equal(p.addresses[0], "/#refresh_token=zzz");
  assert.equal(p.status(), "Sign-in failed: the link did not carry a valid session.");
});

for (const [name, token] of [
  ["is too short", "abc"], ["is too long", "a".repeat(200)], ["has a path in it", "..%2F..%2Fme%3F0123456789"],
  ["is empty", ""],
]) {
  test(`ignores an invitation that ${name}`, async () => {
    const p = await invited({}, undefined, `?invite=${token}`);
    assert.equal(p.storage.getItem(KEPT), null);
    assert.ok(p.calls.every(([url]) => !url.startsWith("/invites/")));
    assert.equal(p.status(), "This invitation link is not valid. Ask the sender for a new one.");
    assert.deepEqual(p.addresses, ["/"]);
  });
}

test("sends no token that storage holds in a wrong shape", async () => {
  const p = page(routes(), undefined);
  p.storage.setItem(KEPT, "../me");
  await p.run();
  assert.ok(p.calls.every(([url]) => !url.startsWith("/invites/")));
});

for (const [name, answer, message] of [
  ["used", [409, { error: "invite-used", detail: "somebody has already used this invitation link" }],
    "Invitation not accepted: somebody has already used this invitation link. Ask the sender for a new link."],
  ["own", [403, { error: "own-invite", detail: "you sent this link: give it to another speaker" }],
    "Invitation not accepted: you sent this link: give it to another speaker."],
]) {
  test(`drops a refused invitation (${name}) and says why`, async () => {
    const p = await invited({ [ACCEPT]: answer });
    assert.equal(p.status(), message);
    assert.equal(p.storage.getItem(KEPT), null);
  });
}

for (const [name, answer, why] of [
  ["answers 500", [500, { detail: "database is down" }], "database is down"],
  ["cannot be reached", "offline", DOWN],
  ["is busy", [429, {}], "the server answered 429"],
  ["answers 200 without a readable body", [200, "<html>"], "the page could not read the answer"],
]) {
  test(`keeps the invitation when the server ${name}`, async () => {
    const p = await invited({ [ACCEPT]: answer });
    assert.equal(p.status(), `It is not clear if your invitation was accepted: ${why}. Reload the page to try again.`);
    assert.equal(p.storage.getItem(KEPT), TOKEN);
  });
}

for (const [what, path, failure] of [
  ["terms", "/volunteer/terms", "Terms not loaded"], ["languages", "/languages", "Languages not loaded"],
]) {
  test(`still says that the invitation was accepted when the ${what} then fail to load`, async () => {
    const p = await invited({ [path]: [500, { detail: "database is down" }] });
    assert.equal(p.status(), "Invitation accepted: you are now a speaker of zza. "
      + `${failure}: database is down. Reload the page to try again.`);
  });
}

test("drops the invitation at sign-out", async () => {
  const p = await invited({ [ACCEPT]: "offline" });
  p.press("sign-out");
  assert.equal(p.storage.getItem(KEPT), null);
});

test("drops the invitation and the language when the account is deleted", async () => {
  const p = await invited({ [ACCEPT]: "offline" });
  p.storage.setItem(`werger.language.${A}`, "zza");
  p.routes["/me"] = [204, ""];
  await p.press("delete-yes");
  assert.equal(p.storage.getItem(KEPT), null);
  assert.equal(p.storage.getItem(`werger.language.${A}`), null);
});

test("asks for nothing more when another tab signed in again before the acceptance arrived", async () => {
  const slow = held();
  const p = page(routes({ [ACCEPT]: slow.route }));
  p.context.location.search = `?invite=${TOKEN}`;
  const running = p.run();
  await tick();
  p.press("sign-out");
  p.store(newer());
  const before = p.calls.length;
  slow.release([200, { language: "zza" }]);
  await running;
  assert.deepEqual(p.calls.slice(before).map(([url]) => url), []);
  assert.equal(p.element("sources").value, "");
  assert.equal(p.element("language-choice").children.length, 0);
  assert.equal(p.element("language-step").hidden, true);
});

for (const [how, leave] of [
  ["a sign-out", (p) => p.press("sign-out")],
  ["a refused sign-in", (p) => {
    p.routes["/pronunciation-fixes"] = [401, { detail: "expired" }];
    return p.submit();
  }],
]) {
  test(`ignores an acceptance that arrives after ${how}`, async () => {
    const slow = held();
    const p = page(routes({ [ACCEPT]: slow.route }));
    p.context.location.search = `?invite=${TOKEN}`;
    const running = p.run();
    await tick();
    await leave(p);
    const said = p.status();
    slow.release([200, { language: "zza" }]);
    await running;
    assert.equal(p.status(), said);
    assert.equal(p.storage.getItem(`werger.language.${A}`), null);
    assert.equal(p.element("voice-step").hidden, true);
  });
}

const entryFormsShown = (p) => ["sound-content", "spelling-content"].filter((id) => !p.element(id).hidden);

/** An invited speaker who has accepted no terms yet, in a language with another speaker's sound. */
async function invitedWithoutTerms() {
  const p = page(routes({
    "/volunteer/terms": [204, ""], [ENTRIES]: [200, [soundEntry("1", "s")]], [RENDER]: rendered,
  }), undefined, { edeng: edengWith() });
  p.context.location.search = `?invite=${TOKEN}`;
  await p.run();
  await settle();
  return p;
}

test("keeps the entry forms closed to an invited speaker until the terms are saved", async () => {
  const p = await invitedWithoutTerms();
  assert.deepEqual(entryFormsShown(p), []);
  assert.equal(p.element("language-current").hidden, false);
  assert.equal(p.status(), "Invitation accepted: you are now a speaker of Zazaki.");
  await p.send("terms-form");
  assert.deepEqual(entryFormsShown(p), ["sound-content", "spelling-content"]);
  assert.equal(rowsOf(p, "sound").length, 1);
});

test("lets an invited speaker without terms review, which needs none", async () => {
  const p = await invitedWithoutTerms();
  assert.equal(p.element("entry-next").hidden, false);
});

// A speaker invites another speaker with a link.
import assert from "node:assert/strict";
import { test } from "node:test";
import { ENTRIES, settle, voice, zazaki } from "./entries.mjs";
import { held } from "./page.mjs";
import { wireInvite } from "../../main/resources/static/volunteer-invite.js";

const INVITES = "/languages/zza/invites";
const LINK = "https://werger.example/?invite=abcdefghijklmnop";
const MADE = [201, { link: LINK }];

function clipboard(writeText = async () => {}) {
  const written = [];
  return { written, writeText: async (link) => { await writeText(); written.push(link); } };
}

const refusing = () => clipboard(async () => { throw new Error("denied"); });

const speaker = (changes = {}, options = {}) => zazaki({ [INVITES]: MADE, ...changes }, options);

async function invite(p) {
  await p.press("invite-create");
  await settle();
}

const manual = (p) => [p.element("invite-manual").hidden, p.element("invite-link").value];

test("offers the invitation to speakers only", async () => {
  assert.equal((await speaker()).element("invite").hidden, false);
  const other = await speaker({ "/languages": [200, [{ code: "zza", name: "Zazaki", speaker: false }]] });
  assert.equal(other.element("invite").hidden, true);
});

test("copies the link, says how long it works, and keeps it nowhere", async () => {
  const copied = clipboard();
  const p = await speaker({}, { clipboard: copied });
  await invite(p);
  assert.deepEqual(copied.written, [LINK]);
  assert.equal(p.status(), "Invitation link copied. It works once and for 14 days.");
  assert.deepEqual(manual(p), [true, ""]);
  assert.equal(p.storage.getItem("werger.invite"), null);
  assert.deepEqual(p.errors, []);
});

test("shows the link selected in a field when the clipboard refuses", async () => {
  const p = await speaker({}, { clipboard: refusing() });
  await invite(p);
  assert.deepEqual(manual(p), [false, LINK]);
  assert.equal(p.focused(), p.element("invite-link"));
  assert.equal(p.element("invite-link").selected, true);
  assert.equal(p.status(), "The page could not copy the link. Copy it from the field. It works once and for 14 days.");
  assert.deepEqual(p.errors, []);
});

test("takes the link away when another language is chosen", async () => {
  const p = await speaker({
    "/languages": [200, [
      { code: "zza", name: "Zazaki", speaker: true }, { code: "zul", name: "Zulu", speaker: true },
    ]],
    "/languages/zul/base-voices": [200, [voice("other", ["a"])]],
    "/languages/zul/entries": [200, []],
  }, { clipboard: refusing() });
  await invite(p);
  p.element("language-choice").value = "zul";
  await p.send("language-form");
  await settle();
  assert.deepEqual(manual(p), [true, ""]);
});

test("shows the server's text at the limit of open links", async () => {
  const detail = "you have 5 open invitation links for this language, which is the limit";
  const p = await speaker({ [INVITES]: [409, { error: "too-many-invites", detail }] });
  await invite(p);
  assert.equal(p.status(), `No invitation link: ${detail}.`);
});

const DETAIL = "you do not speak this language";
const NEXT_STEP = `No invitation link: ${DETAIL}. Ask a speaker of this language for an invitation link.`;

/** A speaker whom the server refuses as none, and whom the next list of languages shows as none. */
function noSpeakerAnyMore(list = (speaks) => [200, [{ code: "zza", name: "Zazaki", speaker: speaks }]]) {
  let asked = 0;
  return speaker({
    "/languages": () => list(asked++ === 0),
    [INVITES]: [403, { error: "not-a-speaker", detail: DETAIL }],
  });
}

test("says the next step to a volunteer who is no speaker, takes the button away and keeps the focus", async () => {
  const p = await noSpeakerAnyMore();
  p.element("invite-create").focus();
  await invite(p);
  assert.equal(p.status(), NEXT_STEP);
  assert.equal(p.element("invite").hidden, true);
  assert.equal(p.focused(), p.element("language-heading"));
});

test("leaves the focus where the volunteer moved it while the speakers were read again", async () => {
  const slow = held();
  let asked = 0;
  const p = await speaker({
    "/languages": () => (asked++ ? slow.route() : [200, [{ code: "zza", name: "Zazaki", speaker: true }]]),
    [INVITES]: [403, { error: "not-a-speaker", detail: DETAIL }],
  });
  p.element("invite-create").focus();
  const pressed = p.press("invite-create");
  await settle();
  p.element("sign-out").focus();
  slow.release([200, [{ code: "zza", name: "Zazaki", speaker: false }]]);
  await pressed;
  assert.equal(p.focused(), p.element("sign-out"));
});

test("leaves the focus on the body when the button did not have it at the refusal", async () => {
  const p = await noSpeakerAnyMore();
  const body = {};
  p.context.document.body = body;
  p.context.document.activeElement = body;
  await invite(p);
  assert.equal(p.element("invite").hidden, true);
  assert.equal(p.focused(), body);
});

test("keeps the next step on show when the speakers cannot be read again", async () => {
  const p = await noSpeakerAnyMore((speaks) =>
    (speaks ? [200, [{ code: "zza", name: "Zazaki", speaker: true }]] : [500, { detail: "broken" }]));
  await invite(p);
  assert.ok(p.status().startsWith(`${NEXT_STEP} Languages not loaded`), p.status());
});

test("does not call a server failure a refusal", async () => {
  const p = await speaker({ [INVITES]: [500, { detail: "broken" }] });
  await invite(p);
  assert.equal(p.status(), "It is not clear if a link was made: broken. You can try again.");
});

test("says when no answer comes", async () => {
  const p = await speaker({ [INVITES]: "offline" });
  await invite(p);
  assert.match(p.status(), /^It is not clear if a link was made: the server could not be reached\./);
});

test("makes one link for two presses", async () => {
  const slow = held();
  const p = await speaker({ [INVITES]: slow.route });
  const presses = [p.press("invite-create"), p.press("invite-create")];
  await settle();
  slow.release(MADE);
  await Promise.all(presses);
  assert.equal(p.sent(INVITES), 1);
});

test("copies and shows nothing for a link that comes after sign-out", async () => {
  const slow = held();
  const copied = clipboard();
  const p = await speaker({ [INVITES]: slow.route, supabase: [204, ""] }, { clipboard: copied });
  const pressed = p.press("invite-create");
  await settle();
  await p.press("sign-out");
  await settle();
  const said = p.status();
  slow.release(MADE);
  await pressed;
  assert.deepEqual(copied.written, []);
  assert.equal(p.status(), said);
  assert.equal(p.element("invite").hidden, true);
});

// A sign-in after the sign-out can choose the same language, so the language alone does not show that he left.
test("copies no link after a sign-out although the same language is chosen", async () => {
  const [slow, copied, listeners, session] = [held(), clipboard(), {}, { over: false }];
  const fields = new Map();
  wireInvite({
    $: (id) => fields.get(id) ?? fields.set(id, { addEventListener: (type, run) => { listeners[id] = run; } }).get(id),
    state: { code: "zza" }, say: () => {}, busy: (id, action) => action(), signOutCheck: () => () => session.over,
    api: slow.route, failures: {}, clipboard: copied,
  });
  const pressed = listeners["invite-create"]();
  session.over = true;
  slow.release({ ok: true, json: async () => ({ link: LINK }) });
  await pressed;
  assert.deepEqual(copied.written, []);
});

test("copies and says nothing for a link that comes after another language was chosen", async () => {
  const slow = held();
  const copied = clipboard();
  const p = await speaker({
    [INVITES]: slow.route,
    "/languages": [200, [
      { code: "zza", name: "Zazaki", speaker: true }, { code: "zul", name: "Zulu", speaker: true },
    ]],
    "/languages/zul/base-voices": [200, [voice("other", ["a"])]],
    "/languages/zul/entries": [200, []],
  }, { clipboard: copied });
  const pressed = p.press("invite-create");
  await settle();
  p.element("language-choice").value = "zul";
  await p.send("language-form");
  await settle();
  const said = p.status();
  slow.release(MADE);
  await pressed;
  assert.deepEqual(copied.written, []);
  assert.equal(p.status(), said);
});

test("shows no link when the clipboard refuses after sign-out", async () => {
  const slow = held();
  const p = await speaker({ supabase: [204, ""] }, {
    clipboard: clipboard(async () => {
      await slow.route();
      throw new Error("denied");
    }),
  });
  const pressed = p.press("invite-create");
  await settle();
  await p.press("sign-out");
  await settle();
  slow.release();
  await pressed;
  assert.deepEqual(manual(p), [true, ""]);
});

test("offers the invitation after the first entry of a language made its sender a speaker", async () => {
  let asked = 0;
  const p = await speaker({
    "/languages": () => [200, [{ code: "zza", name: "Zazaki", speaker: asked++ > 0 }]],
    [ENTRIES]: (init) => (init.method === "POST" ? [201, {}] : [200, []]),
  });
  p.element("sound-symbol").value = "s";
  p.element("sound-letters").value = "s";
  p.element("sound-example").value = "sa";
  await p.send("sound-form");
  await settle();
  assert.equal(p.element("invite").hidden, false);
});

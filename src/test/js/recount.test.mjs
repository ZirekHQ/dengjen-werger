// The recount alone: on the page a sign-out also clears the language, which hides the sign-out guard.
import assert from "node:assert/strict";
import { test } from "node:test";
import { recountVoices } from "../../main/resources/static/volunteer-voice.js";

async function recounted(signedOut) {
  const text = { textContent: "old" };
  const voice = { key: "v", language: "kmr", shared: 1, total: 2 };
  await recountVoices({
    state: { code: "zza", voices: [voice], counted: new Map([["v", text]]) },
    counts: { voiceLoads: 0, recounts: 0 },
    api: async () => ({ ok: true, json: async () => ({ voices: [{ ...voice, shared: 2 }] }) }),
    failures: { unanswered: assert.fail },
    signOutCheck: () => () => signedOut,
  });
  return text.textContent;
}

test("recounts the shared sounds of a voice", async () => {
  assert.equal(await recounted(false), "v: kmr voice, shares 2 of 2 sounds");
});

test("changes no voice when the recount arrives after a sign-out", async () => {
  assert.equal(await recounted(true), "old");
});

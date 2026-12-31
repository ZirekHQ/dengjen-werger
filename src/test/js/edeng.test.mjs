// Runs the feature with eDeng's released module, not with a stub.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import * as edeng from "../../main/resources/static/vendor/edeng_wasm.js";
import { ME, NO_SENTENCES, load } from "./page.mjs";

edeng.initSync({
  module: readFileSync(new URL("../../main/resources/static/vendor/edeng_wasm_bg.wasm", import.meta.url)),
});

const SPEECH = "/languages/zza/speech";
const voice = { key: "english", language: "en", soundSet: ["a", "c", "k"], shared: 0, total: 1, selected: true };

test("plays a sound the voice lacks as its nearest sound", async () => {
  const p = await load({
    "/me": ME, "/listening/sentences": NO_SENTENCES,
    "/volunteer/terms": [200, { sources: "x", credit: "none", creditText: null }],
    "/languages": [200, [{ code: "zza", name: "Zazaki", speaker: true }]],
    "/languages/zza/base-voices": [200, [voice]],
    "/languages/zza/entries": [200, [{ kind: "sound", status: "approved", symbol: "cʰ" }]],
    [SPEECH]: [200, ""],
    "/packs/render": [422, { error: "no-spelling", detail: "no spelling yet", omitted: [] }],
  }, undefined, undefined, { edeng: () => edeng });
  await p.send("language-form");
  await p.element("voice-list").children[0].children[1].listeners.click();
  assert.deepEqual(p.errors, []);
  assert.equal(p.element("module-missing").hidden, true);
  assert.deepEqual(JSON.parse(p.calls.at(-1)[1].body), { phonemes: ["c"], voice: "english" });
});

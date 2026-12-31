import assert from "node:assert/strict";
import { test } from "node:test";
import { SPEECH, buttons, edengWith, fill, sent, settle, voice, zazaki } from "./entries.mjs";

const SOUND_SET = ["a", "b", "c", "d", "e", "f", "g"];
const VOICES = { "/languages/zza/base-voices": [200, [voice("first", SOUND_SET)]] };

/** Knows `a`, `b` and `ş` as vowels; answers the sound set in order. */
function nearest(asked) {
  return (symbol, set, count) => {
    asked.push(symbol);
    if (symbol === "x") throw "no features for x";
    return JSON.stringify(JSON.parse(set).slice(0, count));
  };
}

async function picking(letter = "", soundClass = "VOWEL") {
  const asked = [];
  const p = await zazaki(VOICES, { edeng: edengWith({ nearest: nearest(asked) }) });
  fill(p, { "sound-letters": letter, "sound-class": soundClass });
  await p.press("sound-pick");
  await settle();
  return { p, asked };
}

const candidates = (p) => p.element("sound-candidates").children.map((item) => item.children[0].textContent);
const button = (p, label) =>
  buttons(p.element("sound-candidates")).find((each) => each.attributes["aria-label"] === label);

test("starts from the typed letter when eDeng knows it", async () => {
  const { asked } = await picking("e");
  assert.equal(asked.at(-1), "e");
});

for (const [soundClass, start] of [["VOWEL", "a"], ["CONSONANT", "t"]]) {
  test(`starts a ${soundClass.toLowerCase()} from "${start}" when eDeng does not know the letter`, async () => {
    const { asked } = await picking("x", soundClass);
    assert.equal(asked.at(-1), start);
  });
}

test("shows five candidates, then the next ones, then says there are no more", async () => {
  const { p } = await picking();
  assert.deepEqual(candidates(p), ["a", "b", "c", "d", "e"]);
  p.press("sound-none");
  assert.deepEqual(candidates(p), ["f", "g"]);
  p.press("sound-none");
  assert.match(p.status(), /There are no more sounds/);
});

test("plays a candidate and takes the chosen one as the symbol", async () => {
  const { p } = await picking();
  await button(p, "Listen to b").listeners.click();
  assert.deepEqual(sent(p, SPEECH), [{ phonemes: ["b"], voice: "first" }]);
  await button(p, "This one: c").listeners.click();
  assert.equal(p.element("sound-symbol").value, "c");
});

test("drops the candidates when the letter changes", async () => {
  const { p } = await picking();
  p.element("sound-letters").listeners.input();
  assert.deepEqual(candidates(p), []);
  assert.equal(p.element("sound-none").hidden, true);
});

test("asks for a voice before it can offer sounds", async () => {
  const p = await zazaki({ "/languages/zza/base-voices": [200, []] }, { edeng: edengWith() });
  await p.press("sound-pick");
  assert.equal(p.status(), "Choose a base voice first, or type the symbol yourself.");
});

test("says that the chosen voice cannot be loaded when it can offer no sounds", async () => {
  const p = await zazaki({ "/languages/zza/base-voices": [200, { voices: [], unavailable: "gone" }] },
    { edeng: edengWith() });
  await p.press("sound-pick");
  assert.equal(p.status(), "The chosen voice cannot be loaded now. Type the symbol yourself.");
});

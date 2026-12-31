// What happens when the volunteer goes on while a check or a save is still running.
import assert from "node:assert/strict";
import { test } from "node:test";
import {
  ENTRIES, RENDER, edengWith, fill, named, rendered, sent, settle, soundEntry, spellingEntry, type, zazaki,
} from "./entries.mjs";
import { held, tick } from "./page.mjs";

const S = soundEntry("1", "s", { mine: true });
const M = soundEntry("2", "m", { mine: true });
const SPELLING = { "spelling-letters": "x", "spelling-sounds": "s", "spelling-example": "as", "spelling-said": "a s" };

const puts = (p, id) => sent(p, `${ENTRIES}/${id}`, "PUT");

/** Presses Save on a changed sound and holds the check that the press starts. */
async function savingSound() {
  const slow = held();
  const p = await zazaki({ [`${ENTRIES}/1`]: [201, {}], [`${ENTRIES}/2`]: [201, {}] }, { entries: [S, M] });
  await named(p, "sound", "Change s").listeners.click();
  p.routes[RENDER] = slow.route;
  p.element("sound-symbol").value = "z";
  const pending = p.send("sound-form");
  await tick();
  p.routes[RENDER] = rendered;
  return { p, finish: async () => {
    slow.release([200, ""]);
    await pending;
    await settle();
  } };
}

for (const [how, act, left] of [
  ["Change on another row", (p) => named(p, "sound", "Change m").listeners.click(), "m"],
  ["Cancel", (p) => p.press("sound-cancel"), ""],
]) {
  test(`sends nothing after ${how} during the check of a save`, async () => {
    const { p, finish } = await savingSound();
    await act(p);
    await finish();
    assert.deepEqual([...puts(p, "1"), ...puts(p, "2")], []);
    assert.match(p.status(), /Nothing was sent: the form changed/);
    assert.equal(p.element("sound-symbol").value, left);
  });
}

test("checks the row it sends although the volunteer types in the other form", async () => {
  const slow = held();
  const check = (pack) => JSON.stringify(pack.includes('match = "x"') ? [{ rule: "x", message: "bad" }] : []);
  const p = await zazaki({}, { edeng: edengWith({ check }), entries: [S] });
  p.routes[RENDER] = slow.route;
  fill(p, SPELLING);
  const pending = p.send("spelling-form");
  await tick();
  p.routes[RENDER] = rendered;
  await type(p, "sound", { "sound-symbol": "z" });
  slow.release([200, 'match = "x"\nsounds = "s"']);
  await pending;
  await settle();
  assert.deepEqual(sent(p, ENTRIES), []);
  assert.equal(p.status(), "Not sent: bad");
});

test("keeps a change that was started while the save was sent", async () => {
  const slow = held();
  const p = await zazaki({}, { entries: [S, M] });
  p.routes[`${ENTRIES}/1`] = slow.route;
  await named(p, "sound", "Change s").listeners.click();
  const pending = p.send("sound-form");
  await settle();
  await named(p, "sound", "Change m").listeners.click();
  slow.release([201, {}]);
  await pending;
  await settle();
  assert.equal(p.element("sound-symbol").value, "m");
  assert.equal(p.element("sound-cancel").hidden, false);
});

test("keeps a reading that is typed while the page fills it", async () => {
  const slow = held();
  const p = await zazaki({}, { entries: [S] });
  p.routes[RENDER] = slow.route;
  fill(p, { ...SPELLING, "spelling-said": "" });
  const older = p.element("spelling-form").listeners.input({ target: p.element("spelling-example") });
  await settle();
  p.element("spelling-said").value = "MINE";
  const newer = p.element("spelling-form").listeners.input({ target: p.element("spelling-said") });
  p.routes[RENDER] = rendered;
  slow.release([200, 'match = "x"\nsounds = "s"']);
  await older;
  await newer;
  await settle();
  assert.equal(p.element("spelling-said").value, "MINE");
});

test("keeps the reading when a later check cannot run", async () => {
  const p = await zazaki({}, { entries: [S] });
  await type(p, "spelling", { ...SPELLING, "spelling-said": "" });
  const before = p.element("spelling-said").value;
  p.routes[RENDER] = [503, { detail: "down" }];
  await type(p, "spelling", { "spelling-example": "sa" });
  assert.ok(before);
  assert.equal(p.element("spelling-said").value, before);
});

test("names a first spelling that the server leaves out", async () => {
  const none = [422, { error: "no-spelling" }];
  const p = await zazaki({ [RENDER]: none }, { entries: [S, spellingEntry("3", "x", ["q"])] });
  assert.match(p.element("spelling-rows").children[1].children[0].children[0].textContent, /left out/);
  await type(p, "spelling", { ...SPELLING, "spelling-sounds": "q", "spelling-said": "" });
  assert.match(p.element("spelling-problem").textContent, /^eDeng cannot take this spelling[^.]*\.[^.]*\.$/);
});

test("says that an example cannot be read while a spelling it needs is out of the pack", async () => {
  const check = (pack) => JSON.stringify(pack.includes('match = "x"') ? [{ rule: "x", message: "bad" }] : []);
  const check_examples = () => JSON.stringify([{ rule: "s", word: "xs", expected: "s", got: "" }]);
  const entries = [S, spellingEntry("3", "x", ["s"]), spellingEntry("4", "s", ["s"], { exampleWritten: "xs" })];
  const p = await zazaki({}, { edeng: edengWith({ check, check_examples }), entries });
  assert.equal(p.element("spelling-rows").children[3].children[0].children[0].textContent,
    'The example cannot be read until the spelling "x" is corrected.');
});

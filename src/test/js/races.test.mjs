// What happens when the volunteer goes on while a check or a save is still running.
import assert from "node:assert/strict";
import { test } from "node:test";
import {
  ENTRIES, RENDER, edengWith, fill, named, rendered, sent, settle, soundEntry, spellingEntry, text, type, zazaki,
} from "./entries.mjs";
import { expired, held, session, tick } from "./page.mjs";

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
  assert.equal(p.status(), "Not sent: Bad.");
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

test("fills no reading of an example word that has changed since", async () => {
  const slow = held();
  const p = await zazaki({}, { entries: [S] });
  p.routes[RENDER] = slow.route;
  fill(p, { ...SPELLING, "spelling-said": "" });
  const older = p.element("spelling-form").listeners.input({ target: p.element("spelling-example") });
  await settle();
  let endPause;
  p.context.setTimeout = (done) => { endPause = done; };
  p.element("spelling-example").value = "sas";
  const newer = p.element("spelling-form").listeners.input({ target: p.element("spelling-example") });
  p.routes[RENDER] = rendered;
  slow.release([200, 'match = "x"\nsounds = "s"']);
  await older;
  assert.equal(p.element("spelling-said").value, "");
  endPause();
  await newer;
  assert.equal(p.element("spelling-said").value, "s a s");
});

/** Presses Save on a spelling with `said` as its typed reading, changes the field during the render. */
async function changingTheReading(said, next) {
  const slow = held();
  const p = await zazaki({ [ENTRIES]: (init) => (init.method === undefined ? [200, [S]] : [201, {}]) });
  fill(p, { ...SPELLING, "spelling-said": "" });
  if (said) {
    p.element("spelling-said").value = said;
    await p.element("spelling-form").listeners.input({ target: p.element("spelling-said") });
  }
  p.routes[RENDER] = slow.route;
  p.element("spelling-note").value = "n";
  const pending = p.send("spelling-form");
  await tick();
  p.routes[RENDER] = rendered;
  p.element("spelling-said").value = next;
  const typing = p.element("spelling-form").listeners.input({ target: p.element("spelling-said") });
  await settle();
  slow.release([200, 'match = "x"\nsounds = "s"']);
  await Promise.all([pending, typing]);
  await settle();
  return p;
}

for (const [how, said, next] of [["cleared", "s a", ""], ["typed", "", "s a"]]) {
  test(`sends nothing when a reading is ${how} during the check of a save`, async () => {
    const p = await changingTheReading(said, next);
    assert.deepEqual(sent(p, ENTRIES), []);
    assert.match(p.status(), /Nothing was sent: the form changed/);
  });
}

test("refuses a draft whose rule does not load although its example needs a removed spelling", async () => {
  const check = (pack) => JSON.stringify(["x", "y"].filter((rule) => pack.includes(`match = "${rule}"`)).slice(0, 1)
    .map((rule) => ({ rule, message: `bad ${rule}` })));
  const p = await zazaki({}, { edeng: edengWith({ check }), entries: [S, spellingEntry("3", "x", ["s"])] });
  await type(p, "spelling", { ...SPELLING, "spelling-letters": "y", "spelling-example": "xy" });
  assert.equal(p.element("spelling-problem").textContent, "Bad y.");
  await p.send("spelling-form");
  await settle();
  assert.deepEqual(sent(p, ENTRIES), []);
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

/** A server that keeps no pack and leaves out the entries for which `left` holds. */
const noPack = (left) => (init) => {
  const omitted = JSON.parse(init.body).entries.flatMap((form, at) => (left(form) ? [at] : []));
  return [422, { error: "no-spelling", omitted }];
};
const rowTexts = (p, kind) => p.element(`${kind}-rows`).children.map(text);

test("names a sound that the server leaves out before the first spelling", async () => {
  const p = await zazaki({ [RENDER]: noPack((form) => form.symbol === "ˈa") },
    { entries: [S, soundEntry("5", "ˈa")] });
  const [refused, ...rest] = rowTexts(p, "sound").reverse();
  assert.match(refused, /eDeng cannot take this symbol/);
  assert.doesNotMatch(rest.join(), /left out/);
});

test("does not say that another spelling is used when the server keeps none", async () => {
  const entries = [S, spellingEntry("3", "x", ["q"]), spellingEntry("4", "x", ["r"])];
  const p = await zazaki({ [RENDER]: noPack((form) => form.kind === "spelling") }, { entries });
  const rows = rowTexts(p, "spelling").join();
  assert.match(rows, /cannot take this spelling/);
  assert.doesNotMatch(rows, /Another spelling/);
});

test("names every spelling when the server's positions cannot be read", async () => {
  const none = [422, { error: "no-spelling", omitted: "all" }];
  const p = await zazaki({ [RENDER]: none }, { entries: [S, spellingEntry("3", "x", ["q"])] });
  assert.match(rowTexts(p, "spelling").join(), /left out/);
});

const BOTH = [200, [{ code: "kmr", name: "Kurmanji", speaker: true }, { code: "zza", name: "Zazaki", speaker: true }]];

/** Holds the request that `act` sends, leaves for Kurmanji, and then answers it. */
async function answeredElsewhere(act, answer) {
  const slow = held();
  const p = await zazaki({ "/languages": BOTH, "/languages/kmr/base-voices": [200, []],
    "/languages/kmr/entries": [200, []] }, { entries: [S] });
  p.element("language-choice").value = "zza";
  await p.send("language-form");
  await settle();
  p.routes[`${ENTRIES}/1`] = slow.route;
  p.routes[ENTRIES] = (init) => (init.method === "POST" ? slow.route() : [200, [S]]);
  const pending = act(p);
  await settle();
  p.element("language-choice").value = "kmr";
  await p.send("language-form");
  slow.release(answer);
  await pending;
  await settle();
  return p.status();
}

const saveSound = (p) => {
  fill(p, { "sound-symbol": "z", "sound-example": "za" });
  return p.send("sound-form");
};
const withdraw = async (p) => {
  await named(p, "sound", "Withdraw s").listeners.click();
  return named(p, "sound", "Yes, withdraw s").listeners.click();
};
/** Withdraws while the session is being renewed, so the held answer is the renewal's and no DELETE leaves. */
const withdrawUnsent = async (p) => {
  await named(p, "sound", "Withdraw s").listeners.click();
  p.routes.supabase = p.routes[`${ENTRIES}/1`];
  p.store(expired());
  const pressed = named(p, "sound", "Yes, withdraw s").listeners.click();
  // The change of language must not wait for that renewal.
  p.store(session());
  return pressed;
};
/** Saves a sound whose session runs out during the check, so the renewal is held and no POST leaves. */
const saveUnsent = async (p) => {
  p.routes.supabase = p.routes[`${ENTRIES}/1`];
  p.routes[RENDER] = (init) => {
    p.store(expired());
    return rendered(init);
  };
  const pending = saveSound(p);
  await settle();
  p.store(session());
  return pending;
};

for (const [name, act, answer, message] of [
  ["a save", saveSound, [201, {}],
    "Saved for Zazaki: your sound “z” now waits for a second speaker. Choose Zazaki to see it."],
  ["a refused save", saveSound, [409, { error: "conflict", detail: "taken" }],
    "Your sound “z” for Zazaki: Not saved: taken. Choose Zazaki to try again."],
  ["a withdrawal", withdraw, [204, ""], "Withdrawn from Zazaki: s. Choose Zazaki to see its entries."],
  ["a refused withdrawal", withdraw, [403, { error: "not-yours", detail: "not yours" }],
    "s for Zazaki: Not withdrawn: not yours. Choose Zazaki. Ask its author or a maintainer."],
  ["a save refused with its own advice", saveSound, [409, { error: "key-taken", detail: "taken" }],
    "Your sound “z” for Zazaki: Not saved: taken. Choose Zazaki. "
      + "Change or withdraw the entry that holds it first, or ask a maintainer."],
  ["an unclear save", saveSound, [500, { detail: "down" }],
    "Your sound “z” for Zazaki: It is not clear if it was saved: down. Choose Zazaki, check the table, then try again."],
  ["a save lost on the network", saveSound, "offline", "Your sound “z” for Zazaki: It is not clear if it was saved: "
    + "the server could not be reached. Choose Zazaki, check the table, then try again."],
  ["a withdrawal lost on the network", withdraw, "offline", "s for Zazaki: It is not clear if it was withdrawn: "
    + "the server could not be reached. Choose Zazaki, check the table, then try again."],
  ["a save that was not sent", saveUnsent, "offline", "Your sound “z” for Zazaki: Not saved: your session could not "
    + "be renewed, because the server could not be reached. Choose Zazaki to try again."],
  ["a withdrawal that was not sent", withdrawUnsent, "offline", "s for Zazaki: Not withdrawn: your session could not "
    + "be renewed, because the server could not be reached. Choose Zazaki to try again."],
  ["an unclear withdrawal", withdraw, [500, { detail: "down" }],
    "s for Zazaki: It is not clear if it was withdrawn: down. Choose Zazaki, check the table, then try again."],
]) {
  test(`names the language of ${name} that is answered after another language was chosen`, async () => {
    assert.equal(await answeredElsewhere(act, answer), message);
  });
}

test("keeps the letter that is typed while the sound is saved", async () => {
  const slow = held();
  const p = await zazaki({}, { entries: [S] });
  p.routes[ENTRIES] = (init) => (init.method === "POST" ? slow.route() : [200, [S]]);
  const pending = saveSound(p);
  await settle();
  p.element("sound-letters").value = "j";
  slow.release([201, {}]);
  await pending;
  await settle();
  assert.equal(p.element("sound-letters").value, "j");
});

test("names a first spelling that the server leaves out", async () => {
  const none = noPack((form) => form.kind === "spelling");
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

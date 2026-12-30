import assert from "node:assert/strict";
import { test } from "node:test";
import { DOWN, NEXT, REVIEW, held, reviewing, suggestion, tick } from "./page.mjs";

const PREVIEW = "/listening/preview";
const SECOND = suggestion("2", "nan", "nan");

for (const [move, act, message] of [
  ["the next suggestion", (p) => {
    p.routes[NEXT] = SECOND;
    return p.press("next");
  }, "Suggestion for nan."],
  ["a review", (p) => {
    p.routes[REVIEW] = [204, ""];
    return p.press("approve");
  }, "Thank you, your review is saved."],
]) {
  for (const [name, answer] of [["audio", [200, ""]], ["a failure", [500, {}]]]) {
    test(`drops ${name} that arrives after ${move}`, async () => {
      const p = await reviewing();
      const slow = held();
      p.routes[PREVIEW] = slow.route;
      const playing = p.press("hear-fix");
      await tick();
      await act(p);
      slow.release(answer);
      await playing;
      assert.equal(p.element("player").src, undefined);
      assert.equal(p.status(), message);
    });
  }
}

test("drops a failure that arrives after a newer play request", async () => {
  const p = await reviewing();
  const slow = held();
  p.routes[PREVIEW] = slow.route;
  const older = p.press("hear-fix");
  await tick();
  p.routes[PREVIEW] = [200, ""];
  await p.press("hear-fix");
  slow.release([500, {}]);
  await older;
  assert.equal(p.status(), "");
});

for (const [button, path] of [
  ["play", "/listening/sentences/1/audio"],
  ["hear-say", "/listening/preview"],
  ["hear-fix", "/listening/preview"],
]) {
  for (const [name, answer] of [["cannot be reached", "offline"], ["cuts the audio off", [200, "cut"]]]) {
    test(`recovers on the next press of "${button}" after the server ${name}`, async () => {
      const p = await reviewing();
      p.element("say").value = "x";
      p.routes[path] = answer;
      // "hear-say" returns no promise to wait for.
      await p.press(button);
      await tick();
      assert.equal(p.status(), `No audio: ${DOWN}.`);
      p.routes[path] = [200, ""];
      await p.press(button);
      await tick();
      assert.equal(p.sent(path), 2);
      assert.equal(p.status(), "");
    });
  }
}

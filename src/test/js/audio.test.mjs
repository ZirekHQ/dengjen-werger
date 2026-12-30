import assert from "node:assert/strict";
import { test } from "node:test";
import { DOWN, reviewing, tick } from "./page.mjs";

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
      assert.equal(p.calls.at(-1)[0], path);
      assert.equal(p.status(), "");
    });
  }
}

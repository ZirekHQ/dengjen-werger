import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { test } from "node:test";

const vendored = (name) => readFileSync(new URL(`../../main/resources/static/vendor/${name}`, import.meta.url));

for (const name of ["edeng_wasm.js", "edeng_wasm_bg.wasm"]) {
  test(`${name} is the released file that SOURCE.txt names`, () => {
    const sum = createHash("sha256").update(vendored(name)).digest("hex");
    const listed = new RegExp(`^([0-9a-f]{64}) {2}${name}$`, "m").exec(vendored("SOURCE.txt").toString());
    assert.equal(sum, listed?.[1]);
  });
}

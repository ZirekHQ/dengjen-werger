// The fake page makes any element it is asked for, so this reads the ids from the scripts themselves.
// Ids built from parts are checked at run time by the hook in page.mjs.
import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { test } from "node:test";

const SCRIPTS = new URL("../../main/resources/static/", import.meta.url);
const LOOKUP = /(?:\$|getElementById)\(\s*["']([^"']+)["']/g;

const lookedUp = () => readdirSync(SCRIPTS)
  .filter((name) => name.endsWith(".js"))
  .flatMap((name) => [...readFileSync(new URL(name, SCRIPTS), "utf8").matchAll(LOOKUP)].map(([, id]) => id));

test("has every element that the scripts look up", () => {
  const markup = readFileSync(new URL("../../main/resources/page/index.html", import.meta.url), "utf8");
  const inPage = new Set(markup.matchAll(/\sid="([^"]+)"/g).map(([, id]) => id));
  const ids = new Set(lookedUp());
  assert.ok(ids.size > 50, `only ${ids.size} lookups found`);
  assert.deepEqual([...ids].filter((id) => !inPage.has(id)), []);
});

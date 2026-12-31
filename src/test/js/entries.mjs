// Entries as the server lists them, and a signed-in page with a language and its entries.
import { ME, NO_SENTENCES, load, tick } from "./page.mjs";

export const ENTRIES = "/languages/zza/entries";
export const SPEECH = "/languages/zza/speech";
export const RENDER = "/packs/render";

const entry = (id, kind, changes) => ({
  id, kind, status: "pending_review", oneSpeaker: false, note: null, symbol: null, soundClass: null, exampleWord: null,
  letters: null, sounds: null, exampleWritten: null, exampleSaid: null, waitingForMaintainer: false, mine: false,
  ...changes,
});

export const soundEntry = (id, symbol, changes) =>
  entry(id, "sound", { symbol, soundClass: "CONSONANT", exampleWord: `${symbol}a`, ...changes });

export const spellingEntry = (id, letters, sounds, changes) =>
  entry(id, "spelling", { letters, sounds, exampleWritten: letters, exampleSaid: sounds, ...changes });

/** The pack that the server would render: the inventory and one rule for each spelling of known sounds. */
export function packOf({ entries }) {
  const sounds = (soundClass) => entries.filter((e) => e.kind === "sound" && e.soundClass === soundClass)
    .map((e) => e.symbol);
  const known = new Set([...sounds("VOWEL"), ...sounds("CONSONANT")]);
  const rules = entries.filter((e) => e.kind === "spelling" && e.sounds.every((s) => known.has(s)));
  return [
    "[inventory]", `vowels = ${JSON.stringify(sounds("VOWEL"))}`, `consonants = ${JSON.stringify(sounds("CONSONANT"))}`,
    ...rules.flatMap((e) => ["[[pass.rule]]", `match = ${JSON.stringify(e.letters)}`,
      `sounds = ${JSON.stringify(e.sounds.join(""))}`]),
  ].join("\n");
}

export const rendered = (init) => [200, packOf(JSON.parse(init.body))];

/** Stands in for eDeng: every pack is clean unless `changes` says otherwise. */
export const edengWith = (changes) => () => ({
  default: async () => {},
  check: () => "[]",
  check_examples: () => "[]",
  phonemize: (pack, word) => [...word].join(" "),
  map_to: (phonemes) => JSON.stringify({ phonemes: JSON.parse(phonemes), approximate: [] }),
  nearest: () => "[]",
  ...changes,
});

export const voice = (key, soundSet) =>
  ({ key, language: "tr", soundSet, shared: 2, total: 3, selected: true });

const VOICE = voice("first", ["a", "m", "s", "t"]);

/** Lets the page finish what it started without waiting for it. */
export async function settle() {
  for (let turn = 0; turn < 20; turn++) await tick();
}

/** A signed-in volunteer who chose Zazaki, with the entries and the voice on screen. */
export async function zazaki(changes, { edeng = edengWith(), role = "volunteer", entries = [], clipboard } = {}) {
  const p = await load({
    "/me": role === "volunteer" ? ME : [200, { role }],
    "/listening/sentences": NO_SENTENCES,
    "/pronunciation-fixes/pending": [200, []],
    "/volunteer/terms": [200, { sources: "my family", credit: "none", creditText: null }],
    "/languages": [200, [{ code: "zza", name: "Zazaki", speaker: true }]],
    "/languages/zza/base-voices": [200, [VOICE]],
    [ENTRIES]: [200, entries],
    [RENDER]: rendered,
    [SPEECH]: [200, ""],
    ...changes,
  }, undefined, undefined, { edeng, clipboard });
  await p.send("language-form");
  await settle();
  return p;
}

export const rowsOf = (p, kind) => p.element(`${kind}-rows`).children;
export const cells = (row) => row.children;
export const text = (element) => element.children.length
  ? element.children.map(text).join(" ") : element.textContent;
export const buttons = (element) => [
  ...(element.textContent && element.listeners.click ? [element] : []),
  ...element.children.flatMap(buttons),
];
export const named = (p, kind, label) =>
  buttons(p.element(`${kind}-rows`)).find((button) => button.attributes["aria-label"] === label);
export const sent = (p, path, method = "POST") =>
  p.calls.filter(([url, init]) => url === path && init.method === method).map(([, init]) => JSON.parse(init.body));

export function fill(p, fields) {
  for (const [id, value] of Object.entries(fields)) p.element(id).value = value;
}

/** Types into a form and waits for the check that follows the pause. */
export async function type(p, kind, fields) {
  fill(p, fields);
  await p.element(`${kind}-form`).listeners.input({ target: p.element(Object.keys(fields).at(-1)) });
  await settle();
}

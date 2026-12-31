// Checks a draft pack with eDeng and says which row each problem belongs to.
import { LIVE, normal, unreadExample } from "./volunteer-text.js";

const MAX_ROUNDS = 10;
export const OMITTED = {
  sound: "eDeng cannot take this symbol, so the sound is left out. Type one sound without stress marks or spaces.",
  spelling: "eDeng cannot take this spelling, so it is left out. Add each of its sounds to your sounds first.",
};
const SAME_LETTERS = "Another spelling with the same letters is used instead of this one.";

const lower = (letters) => normal(letters).toLowerCase();
const without = (rows, gone) => rows.filter((row) => !gone.includes(row));

function add(report, row, message) {
  report.problems.set(row.id, [...(report.problems.get(row.id) ?? []), message]);
}

const STRESS = /[ˈˌ]/;
const UNUSED = " This spelling is not used in that word.";
const DROP_STRESS = " Remove the stress marks (ˈ ˌ) from the reading: the rules do not produce them.";

const exampleMessage = ({ word, expected, got, fired }) => `"${word}" is read "${got}", not "${expected}".`
  + (fired ? "" : UNUSED) + (STRESS.test(expected) && !STRESS.test(got) ? DROP_STRESS : "");

const exampleFailures = ({ check_examples }, pack) =>
  JSON.parse(check_examples(pack))
    .map((failure) => ({ rule: failure.rule, word: failure.word, message: exampleMessage(failure) }));

const rowsNamed = (rows, rule) =>
  rows.filter(({ form }) => form.kind === "spelling" && lower(form.letters) === lower(rule));

/**
 * The rows at fault for a failure of a rule. Of two spellings with the same letters, that is the one the pack holds,
 * and of two that it holds, the one with the failing example.
 */
function culprits(rows, pack, { rule, word }) {
  const named = rule ? rowsNamed(rows, rule) : [];
  const held = named.filter(({ form }) => holds(pack, form));
  const failing = held.filter(({ form }) => word !== undefined && normal(form.exampleWritten) === normal(word));
  return [failing, held, named].find((list) => list.length) ?? [];
}

const spelled = (rows) => rows.filter(({ form }) => form.kind === "spelling");

const unmarked = (char) => char.normalize("NFD").match(/^[a-z]/)?.[0] ?? char;

// Close to eDeng's folding, not equal to it: lowercase, composed, and a Latin letter that no spelling has loses its mark.
const folded = (word, alphabet) => [...[...word].map((char) => char.toLowerCase()).join("").normalize("NFC")]
  .map((char) => (alphabet.has(char) ? char : unmarked(char))).join("");

/**
 * Reads `word` from left to right, to find a spelling to name. Whether a word can be read is for eDeng to say. Each
 * step is at a position `at` of the folded `text`, and has the longest of the `spellings` that starts there, or no
 * `letters`.
 */
function walk(word, spellings) {
  const alphabet = new Set(spellings.flatMap((letters) => [...lower(letters)]));
  const text = folded(word, alphabet);
  const longest = spellings.filter(lower).sort((one, other) => lower(other).length - lower(one).length);
  const steps = [];
  for (let at = 0; at < text.length;) {
    const letters = longest.find((spelling) => text.startsWith(lower(spelling), at));
    steps.push({ at, letters });
    at += letters ? lower(letters).length : String.fromCodePoint(text.codePointAt(at)).length;
  }
  return { text, alphabet, steps };
}

const covers = (text, part, at) =>
  [...part].some((_, back) => back <= at && text.startsWith(part, at - back));

const usedOf = (word, held, gone) =>
  walk(word, [...held, ...gone]).steps.find(({ letters }) => gone.includes(letters))?.letters;

/** The first of `gone` that would read a letter of `word` that none of `held` reads. */
function neededOf(word, held, gone) {
  const { text, alphabet, steps } = walk(word, held);
  return steps.filter(({ letters }) => !letters)
    .map(({ at }) => gone.find((letters) => covers(text, folded(letters, alphabet), at)))
    .find(Boolean);
}

/**
 * For a pack, the spelling that it lacks and that stands in the way of a row's example word, or nothing. An example
 * that `failed` is read with the lacking spellings too, because one of them may be why. Any other example stands in
 * no way while eDeng reads it.
 */
function lacking(tools, rows, pack, removed) {
  const held = spelled(rows).filter(({ form }) => holds(pack, form)).map(({ form }) => lower(form.letters));
  const gone = spelled([...removed, ...rows]).map(({ form }) => form.letters)
    .filter((letters) => !held.includes(lower(letters)));
  return ({ form: { exampleWritten } }, failed) => {
    if (failed) {
      return usedOf(exampleWritten, held, gone);
    }
    const unread = gone.length && phonemized(tools, pack, exampleWritten).unread;
    return unread ? neededOf(exampleWritten, held, gone) : undefined;
  };
}

// A failure that names an example word is no other row's, although the rows share the rule's letters.
const isOwn = ({ form }, { word }) => word === undefined || normal(form.exampleWritten) === normal(word);

const failedRows = (rows, pack, found) =>
  new Set(found.flatMap((failure) => culprits(rows, pack, failure).filter((row) => isOwn(row, failure))));

const cannotRead = (letters) => `The example cannot be read until the spelling "${letters}" is corrected.`;

/** Says it under each row of the pack whose example cannot be read, and answers those rows. */
function markUnread(tools, rows, pack, found, report) {
  const missing = lacking(tools, rows, pack, report.removed);
  const failed = failedRows(rows, pack, found);
  const unread = new Set();
  for (const row of spelled(rows).filter(({ form }) => holds(pack, form))) {
    const letters = missing(row, failed.has(row));
    if (letters) {
      add(report, row, cannotRead(letters));
      unread.add(row);
    }
  }
  return unread;
}

/** Puts each message under the rows of its rule, unless `unread` holds the row, and answers those rows. */
function blame(rows, pack, found, report, unread = new Set()) {
  const blamed = new Set();
  for (const failure of found) {
    for (const row of culprits(rows, pack, failure)) {
      if (!unread.has(row) && !report.problems.get(row.id)?.includes(failure.message)) {
        add(report, row, failure.message);
      }
      blamed.add(row);
    }
  }
  return [...blamed];
}

async function isClean(rows, { render, edeng }) {
  const rendered = await render(rows.map((row) => row.form));
  if (rendered.noSpelling) {
    return true;
  }
  return Boolean(rendered.pack) && !JSON.parse(edeng.check(rendered.pack)).length
    && !exampleFailures(edeng, rendered.pack).length;
}

function remove(rows, gone, report) {
  report.removed.push(...gone);
  return without(rows, gone);
}

// A problem without a rule is the draft's when the pack is fine without it.
async function unnamed(rows, [{ message }], tools, report) {
  const draft = rows.find((row) => row.isDraft);
  if (draft && await isClean(without(rows, [draft]), tools)) {
    add(report, draft, message);
    return remove(rows, [draft], report);
  }
  report.table.push(message);
  return undefined;
}

function holds(pack, form) {
  if (form.kind === "sound") {
    const listed = [...pack.matchAll(/^(?:vowels|consonants) = (.*)$/gm)].flatMap(([, list]) => JSON.parse(list));
    return listed.includes(normal(form.symbol));
  }
  const quoted = (text) => JSON.stringify(text);
  return pack.includes(`match = ${quoted(normal(form.letters))}\nsounds = ${quoted(form.sounds.map(normal).join(""))}`);
}

/** Whether a form names a sound that no live sound entry, apart from the `removed` rows, gives to a pack. */
export function lacksSounds({ sounds = [] }, entries, removed) {
  const out = new Set(removed.map((row) => row.id));
  const known = new Set(entries.filter((entry) => entry.kind === "sound" && LIVE.has(entry.status) && !out.has(entry.id))
    .map((entry) => normal(entry.symbol)));
  return !sounds.every((sound) => known.has(normal(sound)));
}

function whyOmitted(row, rows) {
  const { kind, letters } = row.form;
  const twin = kind === "spelling"
    && rows.some((other) => other !== row && other.form.kind === kind && lower(other.form.letters) === lower(letters));
  return twin ? SAME_LETTERS : OMITTED[kind];
}

// /packs/render leaves out what eDeng would refuse, without saying so.
function findOmitted(rows, omitted, report) {
  for (const row of rows.filter(omitted)) {
    add(report, row, whyOmitted(row, rows));
  }
}

// The server's `omitted` positions hold no superseded spelling, so none of them has a twin that is used.
function reportNoPack(rows, omitted, report) {
  if (!omitted) {
    findOmitted(rows, ({ form }) => form.kind === "spelling", report);
    return;
  }
  for (const row of rows.filter((_, at) => omitted.includes(at))) {
    add(report, row, OMITTED[row.form.kind]);
  }
}

/** One render and check. Answers the rows for the next round, or nothing when the check is finished. */
async function oneRound(rows, tools, report) {
  const rendered = await tools.render(rows.map((row) => row.form));
  if (rendered.failed) {
    report.unavailable = true;
  } else if (rendered.invalid !== undefined) {
    add(report, rows[rendered.invalid], rendered.detail);
    return remove(rows, [rows[rendered.invalid]], report);
  } else if (rendered.noSpelling) {
    reportNoPack(rows, rendered.omitted, report);
  } else if (rendered.pack) {
    return judge(rows, rendered.pack, tools, report);
  }
  return undefined;
}

// A pack that loads keeps every rule, so that one wrong reading does not spoil the examples of other rows.
async function judgeExamples(rows, pack, tools, report) {
  const found = exampleFailures(tools.edeng, pack);
  const unread = markUnread(tools, rows, pack, found, report);
  if (found.length && !blame(rows, pack, found, report, unread).length) {
    return unnamed(rows, found, tools, report);
  }
  report.pack = pack;
  findOmitted(rows, ({ form }) => !holds(pack, form), report);
  readDraft(tools, rows, pack, report);
  return undefined;
}

// check_examples skips a letter that no rule reads, so the draft's example is read too.
function readDraft(tools, rows, pack, report) {
  const draft = rows.find((row) => row.isDraft && row.form.kind === "spelling" && !report.problems.has(row.id));
  const { unread } = draft ? phonemized(tools, pack, draft.form.exampleWritten) : {};
  if (unread) {
    add(report, draft, unread);
  }
}

function judge(rows, pack, tools, report) {
  const broken = JSON.parse(tools.edeng.check(pack));
  if (!broken.length) {
    return judgeExamples(rows, pack, tools, report);
  }
  const blamed = blame(rows, pack, broken, report);
  return blamed.length ? remove(rows, blamed, report) : unnamed(rows, broken, tools, report);
}

async function rounds(rows, tools, report) {
  let left = rows;
  for (let round = 0; left?.length && round < MAX_ROUNDS; round++) {
    left = await oneRound(left, tools, report);
  }
  if (left?.length) {
    report.table.push("There are too many problems to check at once. Fix the ones shown first.");
  }
}

async function packReport(rows, tools) {
  const report = { pack: undefined, problems: new Map(), table: [], unavailable: false, removed: [], changed: new Map() };
  try {
    await rounds(rows, tools, report);
  } catch (error) {
    tools.failed(error);
    report.unavailable = true;
  }
  return report;
}

// What fails only with the form's row is told at the form, and the other rows stay as they are.
async function excuseOthers(report, rows, saved, tools) {
  const others = rows.filter((row) => !row.isDraft && report.problems.has(row.id));
  if (!rows.some((row) => row.isDraft) || !others.length) {
    return;
  }
  const before = await packReport(saved, tools);
  for (const row of before.unavailable ? [] : others) {
    if (!before.problems.has(row.id)) {
      report.problems.delete(row.id);
      report.changed.set(row.id, row.form.exampleWritten ?? row.form.exampleWord);
    }
  }
}

/**
 * Checks `rows` (`{id, form, isDraft}`). `tools` holds `render(forms)`, eDeng's module as `edeng` and `failed(error)`.
 * With the `saved` rows, what fails only because of the draft is listed in `changed` (row id to example word) and not
 * in `problems`. Answers also the checked pack, the rows `removed` from it, the problems of no row, and whether the
 * check could not run.
 */
export async function checkRows(rows, tools, saved) {
  const report = await packReport(rows, tools);
  if (saved) {
    await excuseOthers(report, rows, saved, tools);
  }
  return report;
}

function phonemized({ edeng }, pack, word) {
  try {
    return { said: edeng.phonemize(pack, word) };
  } catch (error) {
    // A pack that does not load is the check's to report.
    return JSON.parse(edeng.check(pack)).length ? {} : { unread: unreadExample(error) };
  }
}

// eDeng does not name the spelling to correct, so one that the pack lacks is named before eDeng's own refusal.
function readFrom(tools, pack, forms, removed) {
  const standIn = forms.at(-1);
  if (!holds(pack, standIn)) {
    return { unread: OMITTED.spelling };
  }
  const letters = lacking(tools, forms.map((form) => ({ form })), pack, removed)({ form: standIn }, false);
  return letters ? { unread: cannotRead(letters) } : phonemized(tools, pack, standIn.exampleWritten);
}

function standInAnswer(tools, rendered, forms, removed) {
  if (rendered.pack) {
    return readFrom(tools, rendered.pack, forms, removed);
  }
  if (rendered.invalid === forms.length - 1) {
    return { unread: rendered.detail };
  }
  return rendered.noSpelling ? { unread: OMITTED.spelling } : { unavailable: Boolean(rendered.failed) };
}

/**
 * How eDeng reads the draft spelling's example word: `{said}`, `{unread}` with its reason, `{unavailable}` when the
 * check could not run, or `{}`. The draft's own sounds stand in for the reading until it is known.
 */
export async function readExample(rows, draft, tools) {
  const rest = without(rows, [draft]);
  const { removed } = await checkRows(rest, tools);
  const standIn = { ...draft.form, exampleSaid: draft.form.sounds };
  const forms = [...without(rest, removed).map((row) => row.form), standIn];
  try {
    return standInAnswer(tools, await tools.render(forms), forms, removed);
  } catch (error) {
    tools.failed(error);
    return { unavailable: true };
  }
}

async function renderOnce({ api, failures }, body) {
  const response = await api("/packs/render", { method: "POST", body });
  if (response.ok) {
    return { pack: await response.text() };
  }
  const refusal = await failures.problemBody(response);
  if (refusal.error === "invalid-entry" && Number.isInteger(refusal.entry)) {
    return { invalid: refusal.entry, detail: failures.explain(refusal, response.status) };
  }
  return refusal.error === "no-spelling" ? { noSpelling: true, omitted: positions(refusal.omitted) } : { failed: true };
}

const positions = (value) => (Array.isArray(value) && value.every(Number.isInteger) ? value : undefined);

/** Renders forms of a language, and never sends the same content twice. A failure is not kept. */
export function createRenderer(ctx) {
  const kept = new Map();
  const render = (language, forms) => {
    const body = JSON.stringify({ language, entries: forms });
    if (!kept.has(body)) {
      const answer = renderOnce(ctx, body);
      kept.set(body, answer);
      answer.then((result) => result.failed && kept.delete(body), () => kept.delete(body));
    }
    return kept.get(body);
  };
  return { render, clear: () => kept.clear() };
}

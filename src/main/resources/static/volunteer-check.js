// Checks a draft pack with eDeng and says which row each problem belongs to.
import { normal } from "./volunteer-text.js";

const MAX_ROUNDS = 10;
const OMITTED = {
  sound: "eDeng cannot take this symbol, so the sound is left out. Type one sound without stress marks or spaces.",
  spelling: "eDeng cannot take this spelling, so it is left out. Add each of its sounds to your sounds first.",
};
const SAME_LETTERS = "Another spelling with the same letters is used instead of this one.";

const lower = (letters) => normal(letters).toLowerCase();
const without = (rows, gone) => rows.filter((row) => !gone.includes(row));

function add(report, row, message) {
  report.problems.set(row.id, [...(report.problems.get(row.id) ?? []), message]);
}

const exampleMessage = ({ word, expected, got, fired }) =>
  `"${word}" is read "${got}", not "${expected}".${fired ? "" : " This spelling is not used in that word."}`;

function problemsOf({ check, check_examples }, pack) {
  const broken = JSON.parse(check(pack));
  return broken.length
    ? broken
    : JSON.parse(check_examples(pack)).map((failure) => ({ rule: failure.rule, message: exampleMessage(failure) }));
}

/** The rows of a named rule. A draft that shares its letters is tried out first. */
function rowsOf(rows, rule) {
  const named = rows.filter(({ form }) => form.kind === "spelling" && lower(form.letters) === lower(rule));
  const drafts = named.filter((row) => row.isDraft);
  return drafts.length ? drafts : named;
}

function blame(rows, found, report) {
  const blamed = new Set();
  for (const { rule, message } of found) {
    for (const row of rule ? rowsOf(rows, rule) : []) {
      add(report, row, message);
      blamed.add(row);
    }
  }
  return [...blamed];
}

async function isClean(rows, { render, edeng }) {
  const rendered = await render(rows.map((row) => row.form));
  return Boolean(rendered.noSpelling) || (Boolean(rendered.pack) && !problemsOf(edeng, rendered.pack).length);
}

// A problem without a rule is the draft's when the pack is fine without it.
async function unnamed(rows, [{ message }], tools, report) {
  const draft = rows.find((row) => row.isDraft);
  if (draft && await isClean(without(rows, [draft]), tools)) {
    add(report, draft, message);
    return without(rows, [draft]);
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

function whyOmitted(row, rows) {
  const { kind, letters } = row.form;
  const twin = kind === "spelling"
    && rows.some((other) => other !== row && other.form.kind === kind && lower(other.form.letters) === lower(letters));
  return twin ? SAME_LETTERS : OMITTED[kind];
}

// /packs/render leaves out what eDeng would refuse, without saying so.
function findOmitted(rows, pack, report) {
  for (const row of rows.filter(({ form }) => !holds(pack, form))) {
    add(report, row, whyOmitted(row, rows));
  }
}

/** One render and check. Answers the rows for the next round, or nothing when the check is finished. */
async function oneRound(rows, tools, report) {
  const rendered = await tools.render(rows.map((row) => row.form));
  if (rendered.failed) {
    report.unavailable = true;
  } else if (rendered.invalid !== undefined) {
    add(report, rows[rendered.invalid], rendered.detail);
    return without(rows, [rows[rendered.invalid]]);
  } else if (rendered.pack) {
    return judge(rows, rendered.pack, tools, report);
  }
  return undefined;
}

function judge(rows, pack, tools, report) {
  const found = problemsOf(tools.edeng, pack);
  if (!found.length) {
    report.pack = pack;
    findOmitted(rows, pack, report);
    return undefined;
  }
  const blamed = blame(rows, found, report);
  return blamed.length ? without(rows, blamed) : unnamed(rows, found, tools, report);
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

/**
 * Checks `rows` (`{id, form, isDraft}`). `tools` holds `render(forms)`, eDeng's module as `edeng` and `failed(error)`.
 * Answers the pack without the bad rows, the problems by row, those of no row, and whether the check could not run.
 */
export async function checkRows(rows, tools) {
  const report = { pack: undefined, problems: new Map(), table: [], unavailable: false };
  try {
    await rounds(rows, tools, report);
  } catch (error) {
    tools.failed(error);
    report.unavailable = true;
  }
  return report;
}

function phonemized({ edeng }, pack, word) {
  try {
    return { said: edeng.phonemize(pack, word) };
  } catch (error) {
    // A pack that does not load is the check's to report.
    return JSON.parse(edeng.check(pack)).length
      ? {} : { unread: `${error}. Use an example word whose letters all have a spelling.` };
  }
}

function standInAnswer(tools, rendered, forms) {
  const standIn = forms.at(-1);
  if (rendered.pack) {
    return holds(rendered.pack, standIn)
      ? phonemized(tools, rendered.pack, standIn.exampleWritten) : { unread: OMITTED.spelling };
  }
  if (rendered.invalid === forms.length - 1) {
    return { unread: rendered.detail };
  }
  return { unavailable: Boolean(rendered.failed) };
}

/**
 * How eDeng reads the draft spelling's example word: `{said}`, `{unread}` with its reason, `{unavailable}` when the
 * check could not run, or `{}`. The draft's own sounds stand in for the reading until it is known.
 */
export async function readExample(rows, draft, tools) {
  const rest = without(rows, [draft]);
  const { problems } = await checkRows(rest, tools);
  const standIn = { ...draft.form, exampleSaid: draft.form.sounds };
  const forms = [...rest.filter((row) => !problems.has(row.id)).map((row) => row.form), standIn];
  try {
    return standInAnswer(tools, await tools.render(forms), forms);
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
  return refusal.error === "no-spelling" ? { noSpelling: true } : { failed: true };
}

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

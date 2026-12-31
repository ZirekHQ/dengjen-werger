// Checking the draft pack, and drawing what came out.
import { checkRows, lacksSounds, readExample } from "./volunteer-check.js";
import { KINDS, complete, typedForm } from "./volunteer-forms.js";
import { offeredExample, useLetters } from "./volunteer-offer.js";
import { drawReview } from "./volunteer-review.js";
import { drawTable } from "./volunteer-tables.js";
import { LIVE, faultOf, formOf, normal, sentences, soundList } from "./volunteer-text.js";

export const emptyReport = () =>
  ({ pack: undefined, problems: new Map(), table: [], unavailable: false, removed: [], changed: new Map() });
const draftId = ({ kind, editing }) => editing ?? `draft-${kind}`;

const typedDraft = ({ $ }, book, kind) => kind && { kind, form: typedForm($, kind), editing: book.editing[kind] };

// The draft is tried in place of another spelling of its letters, or the render would drop one of the two.
const sameLetters = (one, other) => one.kind === "spelling" && other.kind === "spelling"
  && normal(one.letters).toLowerCase() === normal(other.letters).toLowerCase();

/** The live entries as `saved`, and as `rows` with the draft standing in for the entry it changes. */
function packRows(book, draft) {
  const saved = book.entries.filter((entry) => LIVE.has(entry.status))
    .map((entry) => ({ id: entry.id, form: formOf(entry) }));
  if (!draft || !complete(draft.form)) {
    return { rows: saved, saved };
  }
  const rest = saved.filter((row) => row.id !== draft.editing && !sameLetters(row.form, draft.form));
  return { rows: [...rest, { id: draftId(draft), form: draft.form, isDraft: true }], saved };
}

const REFILL = 'Clear the field "How the example word sounds" to have it filled in again.';

// A change keeps the stored reading, which new sounds make wrong.
function keptReading({ $ }, book) {
  const stored = book.entries.find((entry) => entry.id === book.editing.spelling);
  return Boolean(stored) && $("spelling-said").value === stored.exampleSaid.join(" ")
    && soundList($("spelling-sounds").value).join(" ") !== stored.sounds.join(" ");
}

function problemsOfForm(ctx, book, kind) {
  const problems = book.report.problems.get(draftId({ kind, editing: book.editing[kind] })) ?? [];
  const refillHelps = kind === "spelling" && problems.length && keptReading(ctx, book)
    && !faultOf(typedForm(ctx.$, kind));
  return refillHelps ? [...problems, REFILL] : problems;
}

export function showMessages(ctx, book) {
  const { $ } = ctx;
  for (const kind of KINDS) {
    const problems = problemsOfForm(ctx, book, kind);
    $(`${kind}-problem`).textContent = sentences(problems);
    $(`${kind}-problem`).hidden = !problems.length;
    showChanges(ctx, kind, book.draft === kind ? [...book.report.changed.values()] : []);
  }
  $("table-problem").textContent = sentences(book.report.table);
  $("table-problem").hidden = !book.report.table.length;
  $("check-note").hidden = !book.report.unavailable;
}

function showChanges({ $ }, kind, words) {
  const named = [...new Set(words)].map((word) => `"${word}"`);
  const read = named.length > 1 ? "are read" : "is read";
  $(`${kind}-changes`).textContent = named.length ? `This changes how ${named.join(", ")} ${read}.` : "";
  $(`${kind}-changes`).hidden = !named.length;
}

export function draw(view) {
  const { ctx, book, audio } = view;
  if (!book.code) {
    return;
  }
  for (const kind of KINDS) {
    drawTable(view, kind);
  }
  showMessages(ctx, book);
  audio.note();
  for (const id of ["table-consonants", "pick-consonants"]) {
    ctx.$(id).hidden = !audio.framed(book.module);
  }
  drawReview(view);
}

const toolsOf = ({ ctx, renderer }, code, module, isStale) => ({
  // A check that nobody waits for any more sends nothing further.
  render: async (forms) => (isStale() ? { failed: true } : renderer.render(code, forms)),
  edeng: module,
  failed: ctx.failures.unanswered,
});

/** How eDeng reads the draft spelling, unless the volunteer typed the reading. */
async function readingOf(rows, saidTyped, tools) {
  const draft = rows.find((row) => row.isDraft && row.form.kind === "spelling");
  return draft && !saidTyped ? { id: draft.id, ...await readExample(rows, draft, tools) } : undefined;
}

const hasAnswer = (reading) => reading !== undefined && (reading.said !== undefined || Boolean(reading.unread));

const withReading = (rows, reading) => rows.map((row) => (hasAnswer(reading) && row.id === reading.id
  ? { ...row, form: { ...row.form, exampleSaid: soundList(reading.said ?? "") } } : row));

function noteReading(report, reading) {
  const known = report.problems.get(reading?.id) ?? [];
  if (reading?.unread && !known.includes(reading.unread)) {
    report.problems.set(reading.id, [...known, reading.unread]);
  }
  report.unavailable ||= Boolean(reading?.unavailable);
}

// A spelling without a reading cannot be rendered.
const renderable = (rows) => rows.filter((row) => row.form.exampleSaid?.length !== 0);

/** Checks the pack with `draft` (`{kind, form, editing}` or nothing) in it. */
async function judge(view, draft, tools) {
  const fault = draft && faultOf(draft.form);
  return fault ? judgeWithout(view, draft, fault, tools) : judgeWith(view, draft, tools);
}

// eDeng would report such a draft in words about sounds, so only the pack without it goes there.
async function judgeWithout(view, draft, { message }, tools) {
  const { report } = await judgeWith(view, undefined, tools);
  report.problems.set(draftId(draft), [message]);
  return { report };
}

async function judgeWith(view, draft, tools) {
  const { rows, saved } = packRows(view.book, draft);
  const reading = await readingOf(rows, view.book.saidTyped, tools);
  const report = await checkRows(renderable(withReading(rows, reading)), tools, saved);
  noteReading(report, reading);
  return { report, reading };
}

async function checkPack(view, tools, isStale) {
  const draft = typedDraft(view.ctx, view.book, view.book.draft);
  const offer = view.book.offer;
  const first = await judge(view, draft, tools);
  const judged = await offeredExample(offer, draft, first, (other) => judge(view, other, tools));
  // Typing drops the offer before its own check starts.
  if (!isStale() && !(judged.instead && view.book.offer !== offer)) {
    // The offer is for the check that follows the filling: a later one must not replace the example.
    if (hasAnswer(judged.reading)) {
      view.book.offer = undefined;
    }
    showJudged(view, judged);
  }
}

function showJudged(view, { report, reading, instead }) {
  // The volunteer may have typed a reading while eDeng's was on the way.
  if (hasAnswer(reading) && !view.book.saidTyped) {
    view.ctx.$("spelling-said").value = reading.said ?? "";
  }
  if (instead) {
    useLetters(view, instead);
  }
  view.book.report = report;
  draw(view);
}

// Without the entries, a check would blame a form for sounds that the volunteer has.
export async function check(view) {
  const mine = ++view.checks;
  const signedOut = view.ctx.signOutCheck();
  const isStale = () => signedOut() || mine !== view.checks;
  const module = await view.ctx.soundModule();
  if (isStale()) {
    return;
  }
  view.book.module = module;
  if (module.check && view.book.loaded) {
    await checkPack(view, toolsOf(view, view.book.code, module, isStale), isStale);
  } else {
    draw(view);
  }
}

/** The problems of the form about to be sent, the field at fault, and eDeng's reading of its example word. */
export async function checked(view, sending) {
  const signedOut = view.ctx.signOutCheck();
  const code = view.book.code;
  const module = await view.ctx.soundModule();
  if (!module.check || !view.book.loaded) {
    return {};
  }
  const fault = faultOf(sending.form);
  if (fault) {
    return { problems: [fault.message], field: fault.field };
  }
  const tools = toolsOf(view, code, module, () => signedOut() || view.book.code !== code);
  const { report, reading } = await judge(view, sending, tools);
  const problems = complete(sending.form) ? report.problems.get(draftId(sending)) : undefined;
  const atSounds = Boolean(problems) && lacksSounds(sending.form, view.book.entries, report.removed);
  return { problems, said: reading?.said, atSounds };
}

export async function refuse(view, kind, problems) {
  const signedOut = view.ctx.signOutCheck();
  const code = view.book.code;
  view.book.draft = kind;
  await check(view);
  if (signedOut() || view.book.code !== code) {
    return;
  }
  // Recorded as said, so that a check still due does not replace "Not sent:" with the same problem.
  view.book.announced[kind] = shownText(view.ctx, kind);
  view.ctx.say(`Not sent: ${sentences(problems)}`);
}

const shownText = ({ $ }, kind) => [$(`${kind}-problem`), $(`${kind}-changes`)]
  .filter((element) => !element.hidden).map((element) => element.textContent).join(" ");

// A new message of the form's row is said once, after `lead`; the same one is not repeated at the next key press.
export function announce({ ctx, book }, kind, lead = "") {
  const text = shownText(ctx, kind);
  if (text && text !== book.announced[kind]) {
    ctx.say(`${lead} ${text}`.trim());
  }
  book.announced[kind] = text;
}

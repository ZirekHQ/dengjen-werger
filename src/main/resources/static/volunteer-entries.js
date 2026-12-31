// The entries of the chosen language: loading them, checking the draft pack, and drawing what came out.
import { createAudio } from "./volunteer-audio.js";
import { checkRows, createRenderer, lacksSounds, readExample } from "./volunteer-check.js";
import {
  KINDS, clearForm, complete, fillForm, sendForm, typedForm, unchanged, withdrawEntry,
} from "./volunteer-forms.js";
import { offerNext, offeredExample, useLetters } from "./volunteer-offer.js";
import { createPicker } from "./volunteer-pick.js";
import {
  askAlone, confirmAlone, drawReview, keepWaiting, resetReview, showEntry, wireReview,
} from "./volunteer-review.js";
import { drawTable } from "./volunteer-tables.js";
import {
  LIVE, approximateWords, formOf, normal, sentence, sentences, soundList, spokenWords,
} from "./volunteer-text.js";
import { NO_MODULE, recountVoices } from "./volunteer-voice.js";

const emptyReport = () =>
  ({ pack: undefined, problems: new Map(), table: [], unavailable: false, removed: [], changed: new Map() });
const draftId = ({ kind, editing }) => editing ?? `draft-${kind}`;

const freshBook = () => ({
  code: undefined, entries: [], loaded: false, report: emptyReport(), module: undefined, draft: undefined,
  asking: undefined,
  editing: {}, saidTyped: false, offer: undefined, sounds: undefined,
  buttons: { sound: new Map(), spelling: new Map() },
  withdrawing: new Set(), announced: {}, reviewed: undefined, confirming: undefined,
});

// The inputs that take text in the volunteer's language.
const LANGUAGE_INPUTS = ["sound-letters", "sound-example", "spelling-letters", "spelling-example", "try-word"];
const FIRST_FIELD = { sound: "sound-letters", spelling: "spelling-letters" };

function markLanguage({ $ }, code) {
  for (const input of LANGUAGE_INPUTS.map((id) => $(id))) {
    if (code) {
      input.setAttribute("lang", code);
      input.setAttribute("dir", "auto");
    } else {
      input.removeAttribute("lang");
    }
  }
}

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
  return kind === "spelling" && problems.length && keptReading(ctx, book) ? [...problems, REFILL] : problems;
}

function showMessages(ctx, book) {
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

function draw(view) {
  const { ctx, book, audio } = view;
  if (!book.code) {
    return;
  }
  for (const kind of KINDS) {
    drawTable(view, kind);
  }
  showMessages(ctx, book);
  audio.note();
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
async function check(view) {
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

/** The problems of the form about to be sent, and eDeng's reading of its example word. */
async function checked(view, sending) {
  const signedOut = view.ctx.signOutCheck();
  const code = view.book.code;
  const module = await view.ctx.soundModule();
  if (!module.check || !view.book.loaded) {
    return {};
  }
  const tools = toolsOf(view, code, module, () => signedOut() || view.book.code !== code);
  const { report, reading } = await judge(view, sending, tools);
  const problems = complete(sending.form) ? report.problems.get(draftId(sending)) : undefined;
  const atSounds = Boolean(problems) && lacksSounds(sending.form, view.book.entries, report.removed);
  return { problems, said: reading?.said, atSounds };
}

async function refuse(view, kind, problems) {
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

// The entries of a voice's shared sounds are the Sounds, so only their change makes the counts stale.
function recountIfSoundsChanged({ ctx, book }) {
  const sounds = JSON.stringify(book.entries.filter((entry) => entry.kind === "sound"));
  if (book.sounds !== undefined && book.sounds !== sounds) {
    void recountVoices(ctx);
  }
  book.sounds = sounds;
}

// The rows stay as last listed, without notes that may no longer hold.
function unload(view) {
  view.book.loaded = false;
  view.book.report = emptyReport();
  draw(view);
}

async function reload(view) {
  const { ctx, book } = view;
  const mine = ++view.loads;
  const stale = () => mine !== view.loads;
  const answer = await ctx.load(`/languages/${book.code}/entries`, "Entries not loaded", stale);
  if (answer) {
    await take(view, answer.value, stale);
  } else if (!stale()) {
    unload(view);
  }
}

async function take(view, entries, stale) {
  const { ctx, book } = view;
  Object.assign(book, { entries, loaded: true });
  recountIfSoundsChanged(view);
  draw(view);
  await check(view);
  if (book.draft && !stale()) {
    announce(view, book.draft, ctx.$("status").textContent);
  }
}

function resetForms(view) {
  for (const kind of KINDS) {
    clearForm(view.ctx.$, kind);
  }
  view.picker.reset();
}

/** Empties the tables, the forms and all that was checked, and drops late answers. */
function reset(view) {
  const { ctx, book, audio, renderer } = view;
  view.checks++;
  view.loads++;
  Object.assign(book, freshBook());
  renderer.clear();
  resetForms(view);
  for (const id of ["sound-rows", "spelling-rows"]) {
    ctx.$(id).replaceChildren();
  }
  ctx.$("try-word").value = ctx.$("try-sounds").textContent = ctx.$("spelling-approximate").textContent = "";
  showMessages(ctx, book);
  audio.reset();
  resetReview(view);
}

function open(view, code) {
  if (view.book.code !== code) {
    reset(view);
    view.book.code = code;
    markLanguage(view.ctx, code);
  }
  for (const kind of KINDS) {
    view.ctx.$(`${kind}-content`).hidden = !code;
  }
  return code ? reload(view) : undefined;
}

async function edited(view, kind, lead) {
  const mine = ++view.edits;
  // A check of the older text must not fill the form during the pause.
  view.checks++;
  view.book.draft = kind;
  const signedOut = view.ctx.signOutCheck();
  await view.ctx.delay();
  if (mine === view.edits && !signedOut()) {
    await check(view);
    announce(view, kind, lead);
  }
}

const shownText = ({ $ }, kind) => [$(`${kind}-problem`), $(`${kind}-changes`)]
  .filter((element) => !element.hidden).map((element) => element.textContent).join(" ");

// A new message of the form's row is said once, after `lead`; the same one is not repeated at the next key press.
function announce({ ctx, book }, kind, lead = "") {
  const text = shownText(ctx, kind);
  if (text && text !== book.announced[kind]) {
    ctx.say(`${lead} ${text}`.trim());
  }
  book.announced[kind] = text;
}

function fillSaid({ ctx, book }, entry) {
  book.offer = undefined;
  book.saidTyped = true;
  ctx.$("spelling-said").value = entry.exampleSaid.join(" ");
  ctx.$("spelling-approximate").textContent = "";
}

async function change(view, entry) {
  const { ctx, book } = view;
  const kind = entry.kind;
  book.editing[kind] = entry.id;
  book.draft = kind;
  fillForm(ctx.$, kind, entry);
  if (kind === "spelling") {
    fillSaid(view, entry);
  }
  ctx.$(`${kind}-cancel`).hidden = false;
  ctx.$(kind === "sound" ? "sound-symbol" : "spelling-letters").focus();
  await check(view);
  announce(view, kind);
}

// The Cancel button goes, so the focus must not stay on it.
function focusOffCancel({ ctx }, kind) {
  if (ctx.focused() === ctx.$(`${kind}-cancel`)) {
    ctx.$(FIRST_FIELD[kind]).focus();
  }
}

function leaveForm(view, kind) {
  focusOffCancel(view, kind);
  delete view.book.editing[kind];
  delete view.book.announced[kind];
  if (view.book.draft === kind) {
    view.book.draft = undefined;
  }
  if (kind === "spelling") {
    view.book.saidTyped = false;
    view.book.offer = undefined;
    view.ctx.$("spelling-approximate").textContent = "";
  }
  clearForm(view.ctx.$, kind);
}

// What was typed during the send stays; it no longer changes the entry that was just replaced.
function keepForm(view, { kind, editing }) {
  if (editing && view.book.editing[kind] === editing) {
    focusOffCancel(view, kind);
    delete view.book.editing[kind];
    view.ctx.$(`${kind}-cancel`).hidden = true;
  }
}

function withdrawn(view, { id, kind }) {
  if (view.book.editing[kind] === id) {
    leaveForm(view, kind);
  }
}

function saved(view, request) {
  const { kind, form, editing } = request;
  // A first entry in a language without speakers makes its sender one.
  if (!view.ctx.speaker()) {
    view.ctx.refreshSpeaker().then(() => draw(view));
  }
  if (!unchanged(view.ctx, view.sender, request)) {
    keepForm(view, request);
    return;
  }
  if (kind === "sound" && !editing) {
    offerNext(view, form);
  }
  leaveForm(view, kind);
  if (kind === "sound") {
    view.picker.reset();
  }
}

function ask(view, entry, name) {
  view.book.asking = entry.id;
  draw(view);
  view.book.buttons[entry.kind].get(`yes:${entry.id}`)?.focus();
  view.ctx.say(`Withdraw ${name}? Choose Yes, withdraw it, or Keep it.`);
}

function keep(view, entry) {
  view.book.asking = undefined;
  draw(view);
  view.book.buttons[entry.kind].get(`withdraw:${entry.id}`)?.focus();
}

async function withdraw(view, entry, name) {
  const { withdrawing } = view.book;
  if (withdrawing.has(entry.id)) {
    return;
  }
  withdrawing.add(entry.id);
  draw(view);
  try {
    await withdrawEntry(view.ctx, view.sender, entry, name);
  } finally {
    withdrawing.delete(entry.id);
    draw(view);
  }
}

function typed(view, kind, target) {
  if (kind === "spelling") {
    view.book.offer = undefined;
    view.ctx.$("spelling-approximate").textContent = "";
  }
  if (target === view.ctx.$("spelling-said")) {
    view.book.saidTyped = Boolean(target.value.trim());
  }
  return edited(view, kind);
}

function wireForm(view, kind) {
  const { ctx } = view;
  ctx.$(`${kind}-form`).addEventListener("submit", (event) => {
    event.preventDefault();
    return ctx.busy(`${kind}-save`, () => sendForm(ctx, view.sender, kind));
  });
  ctx.$(`${kind}-form`).addEventListener("input", (event) => typed(view, kind, event.target));
  ctx.$(`${kind}-cancel`).addEventListener("click", () => {
    leaveForm(view, kind);
    return check(view);
  });
}

/** Why no pack can read a word, or nothing when one can. */
function whyNoReading({ module, report, loaded }) {
  if (module && !module.phonemize) {
    return `No reading: ${NO_MODULE}`;
  }
  return report.pack ? undefined : whyNoPack(report, loaded);
}

function whyNoPack(report, loaded) {
  if (!loaded) {
    return "No reading: your entries are not loaded. Reload the page to try again.";
  }
  if (report.unavailable) {
    return "No reading: the check of your entries is not available right now. Try again later.";
  }
  return report.table.length
    ? "No reading: the check stopped at the problems shown above the sounds table. Fix them first."
    : "There is nothing to read a word with yet: add a spelling first.";
}

function read(view) {
  const { ctx, book } = view;
  const word = ctx.$("try-word").value.trim();
  const why = whyNoReading(book);
  if (why) {
    ctx.say(why);
    return undefined;
  }
  try {
    return book.module.phonemize(book.report.pack, word);
  } catch (error) {
    ctx.say(sentence(`Not read: ${error}`));
    return undefined;
  }
}

/** Plays `words`; answers what the voice replaced, or nothing when `isStale` or the volunteer has left. */
async function playAndTell(view, words, isStale = () => false) {
  const signedOut = view.ctx.signOutCheck();
  const code = view.book.code;
  await view.audio.speak(words);
  if (signedOut() || view.book.code !== code || isStale()) {
    return undefined;
  }
  return approximateWords(view.audio.hearing(words, view.book.module)?.approximate ?? []);
}

async function tryWord(view) {
  const sounds = read(view);
  const shown = view.ctx.$("try-sounds");
  shown.textContent = sounds ?? "";
  if (sounds) {
    const approximate = await playAndTell(view, spokenWords(sounds), () => shown.textContent !== sounds);
    if (approximate) {
      shown.textContent = `${sounds}, ${approximate}`;
    }
  }
}

async function listenToForm(view) {
  const { $ } = view.ctx;
  const typedSounds = () => $("spelling-said").value.trim() || $("spelling-sounds").value;
  const said = typedSounds();
  $("spelling-approximate").textContent = "";
  const approximate = await playAndTell(view, spokenWords(said), () => typedSounds() !== said);
  if (approximate !== undefined) {
    $("spelling-approximate").textContent = approximate;
  }
}

function wireExtras(view) {
  const { ctx } = view;
  ctx.$("try-form").addEventListener("submit", (event) => {
    event.preventDefault();
    return tryWord(view);
  });
  ctx.$("spelling-listen").addEventListener("click", () => listenToForm(view));
}

const actionsOf = (view) => ({
  change: (entry) => change(view, entry),
  ask: (entry, name) => ask(view, entry, name),
  keep: (entry) => keep(view, entry),
  withdraw: (entry, name) => withdraw(view, entry, name),
  review: (entry) => showEntry(view, entry, view.ctx.focused()),
  askAlone: (entry, name) => askAlone(view, entry, name),
  keepWaiting: (entry) => keepWaiting(view, entry),
  confirmAlone: (entry, name) => confirmAlone(view, entry, name),
});

/** What sending needs of the entries. */
const senderOf = (view) => ({
  get code() { return view.book.code; },
  get editing() { return view.book.editing; },
  get saidTyped() { return view.book.saidTyped; },
  checked: (sending) => checked(view, sending),
  refuse: (kind, problems) => refuse(view, kind, problems),
  saved: (request) => saved(view, request),
  withdrawn: (entry) => withdrawn(view, entry),
  reload: () => reload(view),
});

function viewOf(ctx) {
  const view = { ctx, book: freshBook(), checks: 0, loads: 0, edits: 0, reviews: 0 };
  Object.assign(view, { deciding: new Set(), overriding: new Set() });
  view.draw = () => draw(view);
  view.reload = () => reload(view);
  view.audio = createAudio(ctx);
  view.renderer = createRenderer(ctx);
  view.actions = actionsOf(view);
  view.sender = senderOf(view);
  view.picker = createPicker(ctx, view.audio, (symbol) => {
    const chosen = `Chosen: ${symbol}.`;
    ctx.$("sound-symbol").value = symbol;
    ctx.say(chosen);
    return edited(view, "sound", chosen);
  });
  return view;
}

/** The Sounds and Spelling tables with their forms. `open` takes the language, or nothing at sign-out. */
export function createEntries(ctx) {
  const view = viewOf(ctx);
  KINDS.forEach((kind) => wireForm(view, kind));
  wireExtras(view);
  wireReview(view);
  const voiceChanged = () => {
    ctx.$("spelling-approximate").textContent = "";
    view.picker.reset();
    draw(view);
  };
  return { open: (code) => open(view, code), voiceChanged };
}

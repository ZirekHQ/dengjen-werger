// The entries of the chosen language: loading them, checking the draft pack, and drawing what came out.
import { createAudio } from "./volunteer-audio.js";
import { checkRows, createRenderer, readExample } from "./volunteer-check.js";
import { KINDS, clearForm, complete, fillForm, offerSpelling, sendForm, typedForm, withdrawEntry } from
  "./volunteer-forms.js";
import { createPicker } from "./volunteer-pick.js";
import { drawTable } from "./volunteer-tables.js";
import { LIVE, approximateWords, formOf, normal, spokenWords } from "./volunteer-text.js";

const emptyReport = () => ({ pack: undefined, problems: new Map(), table: [], unavailable: false });
const draftId = (book, kind) => book.editing[kind] ?? `draft-${kind}`;

const freshBook = () => ({
  code: undefined, entries: [], report: emptyReport(), module: undefined, draft: undefined, asking: undefined,
  editing: {}, saidTyped: false, buttons: { sound: new Map(), spelling: new Map() },
});

/** The live entries and the row of the form being typed in, which stands in for the entry it changes. */
function checkInput(ctx, book) {
  const { draft, entries, editing } = book;
  const rows = entries.filter((entry) => LIVE.has(entry.status) && !(draft && entry.id === editing[draft]))
    .map((entry) => ({ id: entry.id, form: formOf(entry) }));
  const form = draft && typedForm(ctx.$, draft);
  if (!form || !complete(form)) {
    return rows;
  }
  return [...rows.filter((row) => !sameLetters(row.form, form)), { id: draftId(book, draft), form, isDraft: true }];
}

// The draft is tried in place of another spelling of its letters, or the render would drop one of the two.
const sameLetters = (one, other) => one.kind === "spelling" && other.kind === "spelling"
  && normal(one.letters).toLowerCase() === normal(other.letters).toLowerCase();

function showMessages(ctx, book) {
  const { $ } = ctx;
  for (const kind of KINDS) {
    const problems = book.report.problems.get(draftId(book, kind)) ?? [];
    $(`${kind}-problem`).textContent = problems.join(" ");
    $(`${kind}-problem`).hidden = !problems.length;
  }
  $("table-problem").textContent = book.report.table.join(" ");
  $("table-problem").hidden = !book.report.table.length;
  $("check-note").hidden = !book.report.unavailable;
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
}

const toolsOf = ({ ctx, renderer }, code, module, isStale) => ({
  // A check that nobody waits for any more sends nothing further.
  render: async (forms) => (isStale() ? { failed: true } : renderer.render(code, forms)),
  edeng: module,
  failed: ctx.failures.unanswered,
});

/** Fills an untouched reading of the spelling draft from eDeng, and keeps the reason when it cannot. */
async function fillReading(view, rows, tools, isStale) {
  const draft = rows.find((row) => row.isDraft && row.form.kind === "spelling");
  if (!draft || view.book.saidTyped) {
    return undefined;
  }
  const { said, unread, unavailable } = await readExample(rows, draft, tools);
  if (!isStale()) {
    view.ctx.$("spelling-said").value = said ?? "";
    draft.form = typedForm(view.ctx.$, "spelling");
  }
  return { id: draft.id, unread, unavailable };
}

// A spelling without a reading cannot be rendered.
const renderable = (rows) => rows.filter((row) => row.form.exampleSaid?.length !== 0);

async function runCheck(view) {
  const { ctx, book } = view;
  const mine = ++view.checks;
  const signedOut = ctx.signOutCheck();
  const isStale = () => signedOut() || mine !== view.checks;
  const module = await ctx.soundModule();
  if (isStale()) {
    return;
  }
  book.module = module;
  if (!module.check) {
    draw(view);
    return;
  }
  await checkPack(view, toolsOf(view, book.code, module, isStale), isStale);
}

async function checkPack(view, tools, isStale) {
  const rows = checkInput(view.ctx, view.book);
  const reading = await fillReading(view, rows, tools, isStale);
  if (isStale()) {
    return;
  }
  const report = await checkRows(renderable(rows), tools);
  if (isStale()) {
    return;
  }
  if (reading?.unread) {
    report.problems.set(reading.id, [...(report.problems.get(reading.id) ?? []), reading.unread]);
  }
  report.unavailable ||= Boolean(reading?.unavailable);
  view.book.report = report;
  draw(view);
}

function check(view) {
  view.running = runCheck(view);
  return view.running;
}

// Typing during a send starts a newer check, and only the newest one writes the report.
async function newestCheck(view) {
  let awaited = check(view);
  await awaited;
  while (awaited !== view.running) {
    awaited = view.running;
    await awaited;
  }
}

/** The form to send, or nothing when its own row has a problem. */
async function checked(view, kind) {
  const { ctx, book } = view;
  book.draft = kind;
  await newestCheck(view);
  const problems = book.report.problems.get(draftId(book, kind));
  if (problems) {
    ctx.say(`Not sent: ${problems.join(" ")}`);
    return undefined;
  }
  return typedForm(ctx.$, kind);
}

async function reload(view) {
  const { ctx, book } = view;
  const mine = ++view.loads;
  const stale = () => mine !== view.loads;
  const answer = await ctx.load(`/languages/${book.code}/entries`, "Entries not loaded", stale);
  if (answer) {
    book.entries = answer.value;
    draw(view);
    await check(view);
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
  ctx.$("try-word").value = ctx.$("try-sounds").textContent = "";
  showMessages(ctx, book);
  audio.reset();
}

function open(view, code) {
  if (view.book.code !== code) {
    reset(view);
    view.book.code = code;
  }
  for (const kind of KINDS) {
    view.ctx.$(`${kind}-content`).hidden = !code;
  }
  return code ? reload(view) : undefined;
}

// Waits for the typing to pause.
async function edited(view, kind) {
  const mine = ++view.edits;
  view.book.draft = kind;
  const signedOut = view.ctx.signOutCheck();
  await view.ctx.delay();
  if (mine === view.edits && !signedOut()) {
    await check(view);
  }
}

function change(view, entry) {
  const { ctx, book } = view;
  const kind = entry.kind;
  book.editing[kind] = entry.id;
  book.draft = kind;
  fillForm(ctx.$, kind, entry);
  if (kind === "spelling") {
    book.saidTyped = true;
    ctx.$("spelling-said").value = entry.exampleSaid.join(" ");
  }
  ctx.$(`${kind}-cancel`).hidden = false;
  ctx.$(kind === "sound" ? "sound-symbol" : "spelling-letters").focus();
  return check(view);
}

function leaveForm(view, kind) {
  delete view.book.editing[kind];
  view.book.draft = undefined;
  if (kind === "spelling") {
    view.book.saidTyped = false;
  }
  clearForm(view.ctx.$, kind);
}

// After a new sound, a pack still needs a spelling of it before it can be read.
function saved(view, { kind, form, editing }) {
  const offered = kind === "sound" && !editing && offerSpelling(view.ctx.$, form);
  leaveForm(view, kind);
  if (kind === "sound") {
    view.picker.reset();
  }
  if (offered) {
    view.book.draft = "spelling";
    view.book.saidTyped = false;
    view.ctx.say("Saved the sound. A pack needs a spelling before it can be read, so the spelling form below now "
      + "holds your letters, sound and example word. Check it and save it.");
  }
}

function ask(view, id) {
  view.book.asking = id;
  draw(view);
}

function wireForm(view, kind) {
  const { ctx, book } = view;
  ctx.$(`${kind}-form`).addEventListener("submit", (event) => {
    event.preventDefault();
    return ctx.busy(`${kind}-save`, () => sendForm(ctx, view.sender, kind));
  });
  ctx.$(`${kind}-form`).addEventListener("input", (event) => {
    if (event.target === ctx.$("spelling-said")) {
      book.saidTyped = Boolean(event.target.value.trim());
    }
    return edited(view, kind);
  });
  ctx.$(`${kind}-cancel`).addEventListener("click", () => {
    leaveForm(view, kind);
    return check(view);
  });
}

function read(view) {
  const { ctx, book } = view;
  const word = ctx.$("try-word").value.trim();
  if (!book.module?.phonemize || !book.report.pack) {
    ctx.say("There is nothing to read a word with yet: add a spelling first.");
    return undefined;
  }
  try {
    return book.module.phonemize(book.report.pack, word);
  } catch (error) {
    ctx.say(`Not read: ${error}.`);
    return undefined;
  }
}

async function tryWord(view) {
  const sounds = read(view);
  view.ctx.$("try-sounds").textContent = sounds ?? "";
  if (sounds) {
    const signedOut = view.ctx.signOutCheck();
    await view.audio.speak(spokenWords(sounds));
    if (signedOut()) {
      return;
    }
    const heard = view.audio.hearing(spokenWords(sounds), view.book.module);
    view.ctx.$("try-sounds").textContent = [sounds, approximateWords(heard?.approximate ?? [])]
      .filter(Boolean).join(", ");
  }
}

function listenToForm(view) {
  const { $ } = view.ctx;
  const said = $("spelling-said").value.trim() || $("spelling-sounds").value;
  return view.audio.speak(spokenWords(said));
}

function wireExtras(view) {
  const { ctx } = view;
  ctx.$("try-form").addEventListener("submit", (event) => {
    event.preventDefault();
    return tryWord(view);
  });
  ctx.$("spelling-listen").addEventListener("click", () => listenToForm(view));
}

function viewOf(ctx) {
  const view = { ctx, book: freshBook(), checks: 0, loads: 0, edits: 0 };
  view.audio = createAudio(ctx);
  view.renderer = createRenderer(ctx);
  view.actions = {
    change: (entry) => change(view, entry),
    ask: (id) => ask(view, id),
    withdraw: (entry, name) => withdrawEntry(ctx, view.sender, entry, name),
  };
  // What sending needs of the entries.
  view.sender = {
    get code() { return view.book.code; },
    get editing() { return view.book.editing; },
    checked: (kind) => checked(view, kind),
    saved: (request) => saved(view, request),
    reload: () => reload(view),
  };
  view.picker = createPicker(ctx, view.audio, (symbol) => {
    ctx.$("sound-symbol").value = symbol;
    return edited(view, "sound");
  });
  return view;
}

/** The Sounds and Spelling tables with their forms. `open` takes the language, or nothing at sign-out. */
export function createEntries(ctx) {
  const view = viewOf(ctx);
  KINDS.forEach((kind) => wireForm(view, kind));
  wireExtras(view);
  const voiceChanged = () => {
    view.picker.reset();
    draw(view);
  };
  return { open: (code) => open(view, code), voiceChanged };
}

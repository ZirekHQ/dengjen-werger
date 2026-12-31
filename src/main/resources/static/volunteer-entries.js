// The entries of the chosen language: loading them, and wiring their tables and forms.
import { createAudio } from "./volunteer-audio.js";
import { createRenderer } from "./volunteer-check.js";
import { announce, check, checked, draw, emptyReport, refuse, showMessages } from "./volunteer-draft.js";
import { KINDS, clearForm } from "./volunteer-forms.js";
import { ask, change, edited, keep, saved, wireForm, withdraw, withdrawn } from "./volunteer-life.js";
import { createPicker } from "./volunteer-pick.js";
import {
  askAlone, confirmAlone, keepWaiting, resetReview, showEntry, wireReview,
} from "./volunteer-review.js";
import { wireExtras } from "./volunteer-try.js";
import { recountVoices } from "./volunteer-voice.js";

const freshBook = () => ({
  code: undefined, entries: [], loaded: false, loading: false, report: emptyReport(), module: undefined,
  draft: undefined, asking: undefined,
  editing: {}, saidTyped: false, offer: undefined, sounds: undefined,
  buttons: { sound: new Map(), spelling: new Map() },
  withdrawing: new Set(), announced: {}, reviewed: undefined, confirming: undefined,
});

// The inputs that take text in the volunteer's language.
const LANGUAGE_INPUTS = ["sound-letters", "sound-example", "spelling-letters", "spelling-example", "try-word"];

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

async function arrive(view, answer, stale) {
  if (answer) {
    await take(view, answer.value, stale);
  } else if (!stale()) {
    unload(view);
  }
}

async function reload(view) {
  const { ctx, book } = view;
  const mine = ++view.loads;
  const stale = () => mine !== view.loads;
  book.loading = true;
  const answer = await ctx.load(`/languages/${book.code}/entries`, "Entries not loaded", stale);
  await arrive(view, answer, stale);
  // A stale load leaves the flag to the newer load.
  if (!stale()) {
    book.loading = false;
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

// What the page says about consonants needs the module, also while the entries load or after they failed to.
async function learnModule(view) {
  const signedOut = view.ctx.signOutCheck();
  const code = view.book.code;
  const module = await view.ctx.soundModule();
  if (!signedOut() && view.book.code === code) {
    view.book.module = module;
    draw(view);
  }
}

function open(view, code) {
  if (view.book.code !== code) {
    reset(view);
    view.book.code = code;
    markLanguage(view.ctx, code);
    void learnModule(view);
  }
  showContent(view);
  // Reviewing needs no accepted terms, so the entries load while the tables and forms are still hidden.
  return code ? reload(view) : undefined;
}

// The server refuses a save without accepted terms.
function showContent({ ctx, book }) {
  for (const kind of KINDS) {
    ctx.$(`${kind}-content`).hidden = !(book.code && ctx.state.accepted);
  }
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
  withdrawn: (entry, held) => withdrawn(view, entry, held),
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

/**
 * The Sounds and Spelling tables with their forms. `open` takes the language, or nothing at sign-out, and
 * `termsAccepted` shows them once the terms are saved.
 */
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
  return { open: (code) => open(view, code), termsAccepted: () => showContent(view), voiceChanged };
}

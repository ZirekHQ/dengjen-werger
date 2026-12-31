// A second speaker's review of one entry, and a maintainer's confirmation without one.
import { notesOf, viewOf, whyMute } from "./volunteer-tables.js";
import { LIVE, sentences } from "./volunteer-text.js";

const GONE = "The entry under review was changed or withdrawn. Show the next entry.";
const VERDICTS = { "entry-approve": "APPROVED", "entry-reject": "REJECTED" };
const DONE = { APPROVED: "Approved", REJECTED: "Rejected" };
// After these the entry is no longer the reviewer's to decide.
const OVER = new Set(["own-entry", "not-a-speaker", "conflict", "not-found"]);

const ADVICE = {
  "own-entry": () => "Another speaker has to review your own entry. Show the next entry.",
  "not-a-speaker": () =>
    "Only speakers of this language review its entries. Ask a speaker for an invitation link.",
  conflict: (name) => `Either someone else decided or changed ${name} first, or you confirmed it alone `
    + "and another speaker has to review it. Show the next entry.",
  "not-found": () => "It was changed or withdrawn. Show the next entry.",
  "email-address": () => "Change the comment and try again.",
  "invalid-review": () => "Change the comment and try again.",
  "key-taken": () => "Ask a maintainer to sort out the two entries.",
  "terms-missing": () => "Use Change your terms above, accept them, and try again.",
};

const CONFIRM_ADVICE = {
  "rejected-by-speaker": "A second speaker must approve it, or a maintainer must save a corrected entry.",
  conflict: "It no longer waits for review. Check the table.",
  "not-a-maintainer": "Only a maintainer can confirm an entry alone.",
  "not-found": "It was changed or withdrawn. Check the table.",
};

const underReview = ({ book }) =>
  book.entries.find((entry) => entry.id === book.reviewed && LIVE.has(entry.status));

function close(view) {
  const { ctx, book } = view;
  const losesFocus = ctx.$("entry-under-review").contains(ctx.focused());
  book.reviewed = undefined;
  ctx.$("entry-under-review").hidden = true;
  if (losesFocus) {
    ctx.$("entry-next").focus();
  }
}

function fact({ ctx }, name, value, lang) {
  const [term, description] = [ctx.create("dt"), ctx.create("dd")];
  term.textContent = name;
  description.textContent = value;
  if (lang) {
    description.setAttribute("lang", lang);
    description.setAttribute("dir", "auto");
  }
  return [term, description];
}

// A note is in whatever language its writer chose, so it takes a direction and no language.
function noteFact(view, note) {
  const [term, description] = fact(view, "Note", note);
  description.setAttribute("dir", "auto");
  return [term, description];
}

function factsOf(view, shown) {
  const { entry, example, text } = shown;
  const code = view.book.code;
  const sound = entry.kind === "sound";
  return [
    fact(view, "Kind", sound ? "Sound" : "Spelling"),
    fact(view, sound ? "Sound" : "Sounds", sound ? entry.symbol : entry.sounds.join(" ")),
    fact(view, "Example word", example, code),
    ...(sound ? [] : [fact(view, "Reading", text)]),
    ...(entry.note ? [noteFact(view, entry.note)] : []),
  ].flat();
}

function drawEntry(view, entry) {
  const { ctx, book, audio } = view;
  const shown = viewOf(entry, book, audio);
  const title = ctx.$("entry-title");
  title.textContent = shown.letters;
  title.setAttribute("lang", book.code);
  title.setAttribute("dir", "auto");
  ctx.$("entry-facts").replaceChildren(...factsOf(view, shown));
  ctx.$("entry-problems").textContent = sentences(notesOf(shown, book.report));
  ctx.$("entry-consonant").hidden = !(shown.consonant && audio.framed(book.module));
  ctx.$("entry-listen").setAttribute("aria-disabled", String(Boolean(whyMute(shown)) || audio.silent(book.module)));
  const busy = String(view.deciding.has(entry.id));
  Object.keys(VERDICTS).forEach((id) => ctx.$(id).setAttribute("aria-disabled", busy));
}

function drawControls({ ctx }, speaker) {
  const next = ctx.$("entry-next");
  const losesFocus = !speaker && ctx.focused() === next;
  ctx.$("entry-speakers-only").hidden = speaker;
  next.hidden = !speaker;
  if (losesFocus) {
    const heading = ctx.$("review-entries-heading");
    heading.setAttribute("tabindex", "-1");
    heading.focus();
  }
}

/** Draws the review controls and the entry under review from `view.book`. */
export function drawReview(view) {
  const { ctx, book } = view;
  drawControls(view, ctx.speaker());
  const entry = underReview(view);
  if (book.reviewed && !entry) {
    close(view);
    ctx.say(`${ctx.$("status").textContent} ${GONE}`.trim());
  }
  ctx.$("entry-under-review").hidden = !entry;
  if (entry) {
    drawEntry(view, entry);
  }
}

export function resetReview(view) {
  view.reviews++;
  view.deciding.clear();
  for (const id of ["entry-speakers-only", "entry-next", "entry-under-review"]) {
    view.ctx.$(id).hidden = true;
  }
  view.ctx.$("entry-facts").replaceChildren();
  resetTitle(view.ctx.$("entry-title"));
  view.ctx.$("entry-problems").textContent = "";
  view.ctx.$("entry-comment").value = "";
}

// The text of page/index.html, which is English and takes the direction of the page.
function resetTitle(title) {
  title.textContent = "The entry";
  title.removeAttribute("lang");
  title.removeAttribute("dir");
}

/** Shows `entry` for a verdict and moves to it, unless the volunteer has moved on since `from`. */
export function showEntry(view, entry, from) {
  const { ctx, book } = view;
  view.reviews++;
  if (book.reviewed !== entry.id) {
    ctx.$("entry-comment").value = "";
  }
  book.reviewed = entry.id;
  drawReview(view);
  const notes = ctx.$("entry-problems").textContent;
  ctx.say(`Entry to review: ${ctx.$("entry-title").textContent}. ${notes}`.trim());
  ctx.focusIfNotMoved(from, ctx.$("entry-title"));
}

// An entry that the volunteer opened from the table stays open, with any comment typed on it.
function sayNoneWaiting(view) {
  if (underReview(view)) {
    view.ctx.say("No other entry is waiting for your review. The entry shown stays open.");
    return;
  }
  close(view);
  view.ctx.say("No entry is waiting for your review.");
}

async function showNext(view) {
  const { ctx, book } = view;
  const from = ctx.$("entry-next");
  const mine = ++view.reviews;
  const stale = () => mine !== view.reviews;
  const answer = await ctx.load(`/languages/${book.code}/entries/next`, "Entry not loaded", stale);
  if (!answer) {
    return;
  }
  if (!answer.value) {
    sayNoneWaiting(view);
    return;
  }
  await showListed(view, answer.value.id, from, stale);
}

// The tables hold what the review shows, so an entry they lack is listed first.
async function showListed(view, id, from, stale) {
  const listed = () => view.book.entries.find((entry) => entry.id === id);
  if (!listed()) {
    await view.reload();
  }
  if (stale()) {
    return;
  }
  if (listed()) {
    showEntry(view, listed(), from);
  } else if (view.book.loaded) {
    view.ctx.say("That entry has just changed. Show the next entry.");
  }
}

function sayVerdict({ ctx }, answer, verdict, name) {
  if (answer.done) {
    ctx.say(`${DONE[verdict]}: ${name}.`);
  } else {
    ctx.sayNotSaved(answer, ADVICE[answer.code]?.(name) ?? "");
  }
}

async function sendVerdict(view, id, body) {
  const { ctx, book } = view;
  view.deciding.add(id);
  drawReview(view);
  try {
    const path = `/languages/${book.code}/entries/${id}/review`;
    return await ctx.send(path, body, 204).catch(ctx.failures.unanswered);
  } finally {
    view.deciding.delete(id);
  }
}

async function decide(view, verdict) {
  const { ctx, book } = view;
  const id = book.reviewed;
  if (!id || view.deciding.has(id)) {
    return;
  }
  const [code, name] = [book.code, ctx.$("entry-title").textContent];
  const signedOut = ctx.signOutCheck();
  const answer = await sendVerdict(view, id, { verdict, comment: ctx.$("entry-comment").value || null });
  if (signedOut()) {
    return;
  }
  sayVerdict(view, answer, verdict, name);
  if (book.code === code) {
    await settleVerdict(view, id, answer);
  }
}

async function settleVerdict(view, id, answer) {
  const { book } = view;
  const over = answer.done || OVER.has(answer.code);
  if (over && book.reviewed === id) {
    close(view);
  }
  drawReview(view);
  if (await recheckSpeaker(view, answer) && (over || answer.unclear)) {
    await view.reload();
  }
}

// False when a sign-out or another language came while the speakers were read again.
async function recheckSpeaker({ ctx, book }, answer) {
  const signedOut = ctx.signOutCheck();
  const code = book.code;
  if (answer.code === "not-a-speaker") {
    await ctx.refreshSpeaker();
  }
  return !signedOut() && book.code === code;
}

function listen(view) {
  const entry = underReview(view);
  if (!entry) {
    return undefined;
  }
  const shown = viewOf(entry, view.book, view.audio);
  const why = whyMute(shown);
  return why ? view.ctx.say(why) : view.audio.speak(shown.words, shown.consonant);
}

export function wireReview(view) {
  const { ctx } = view;
  ctx.$("entry-next").addEventListener("click", () => ctx.busy("entry-next", () => showNext(view)));
  ctx.$("entry-listen").addEventListener("click", () => listen(view));
  for (const [id, verdict] of Object.entries(VERDICTS)) {
    ctx.$(id).addEventListener("click", () => decide(view, verdict));
  }
}

function sayConfirmed({ ctx }, answer, name) {
  if (answer.done) {
    ctx.say(`Confirmed alone: ${name}. It has the "one speaker" mark.`);
  } else {
    ctx.sayNotSaved(answer, CONFIRM_ADVICE[answer.code] ?? "Try again.");
  }
}

async function sendOverride(view, id) {
  const { ctx, book } = view;
  view.overriding.add(id);
  view.draw();
  try {
    const path = `/languages/${book.code}/entries/${id}/override`;
    return await ctx.send(path, undefined, 204).catch(ctx.failures.unanswered);
  } finally {
    view.overriding.delete(id);
  }
}

export async function confirmAlone(view, entry, name) {
  const { ctx, book } = view;
  if (view.overriding.has(entry.id)) {
    return;
  }
  const code = book.code;
  const signedOut = ctx.signOutCheck();
  const answer = await sendOverride(view, entry.id);
  if (signedOut()) {
    return;
  }
  sayConfirmed(view, answer, name);
  if (book.code !== code) {
    return;
  }
  if (book.confirming === entry.id) {
    book.confirming = undefined;
  }
  view.draw();
  if (answer.done || answer.unclear || answer.code in CONFIRM_ADVICE) {
    await view.reload();
  }
}

export function askAlone(view, entry, name) {
  view.book.confirming = entry.id;
  view.draw();
  view.book.buttons[entry.kind].get(`alone:${entry.id}`)?.focus();
  view.ctx.say(`Confirm ${name} alone, without a second speaker? This sets the "one speaker" mark. `
    + "Choose Yes, confirm it, or Keep it waiting.");
}

export function keepWaiting(view, entry) {
  view.book.confirming = undefined;
  view.draw();
  view.book.buttons[entry.kind].get(`confirm:${entry.id}`)?.focus();
}

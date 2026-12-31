// The two entry forms: what they hold, and sending or withdrawing an entry.
import { OMITTED } from "./volunteer-check.js";
import { isolated, normal, sentence, soundList } from "./volunteer-text.js";

export const KINDS = ["sound", "spelling"];
const value = ($, id) => $(id).value.trim();

/** The form of a kind as the server takes it. */
export function typedForm($, kind) {
  const note = value($, `${kind}-note`) || null;
  if (kind === "sound") {
    const symbol = value($, "sound-symbol");
    return { kind, symbol, soundClass: $("sound-class").value, exampleWord: value($, "sound-example"), note };
  }
  return {
    kind,
    letters: value($, "spelling-letters"),
    sounds: soundList(value($, "spelling-sounds")),
    exampleWritten: value($, "spelling-example"),
    exampleSaid: soundList(value($, "spelling-said")),
    note,
  };
}

/** Whether all that a draft check needs is filled in; the reading of a spelling may still be missing. */
export function complete(form) {
  return form.kind === "sound"
    ? Boolean(form.symbol && form.exampleWord)
    : Boolean(form.letters && form.sounds.length && form.exampleWritten);
}

function setFields($, fields) {
  for (const [id, text] of Object.entries(fields)) {
    $(id).value = text;
  }
}

export function fillForm($, kind, { symbol, soundClass, exampleWord, letters, sounds, exampleWritten, note }) {
  if (kind === "sound") {
    setFields($, {
      "sound-letters": "", "sound-symbol": symbol, "sound-class": soundClass, "sound-example": exampleWord,
    });
  } else {
    setFields($, {
      "spelling-letters": letters, "spelling-sounds": sounds.join(" "), "spelling-example": exampleWritten,
    });
  }
  setFields($, { [`${kind}-note`]: note ?? "" });
}

export function clearForm($, kind) {
  const ids = kind === "sound"
    ? ["sound-letters", "sound-symbol", "sound-example", "sound-note"]
    : ["spelling-letters", "spelling-sounds", "spelling-example", "spelling-said", "spelling-note"];
  setFields($, Object.fromEntries(ids.map((id) => [id, ""])));
  if (kind === "sound") {
    $("sound-class").value = "VOWEL";
  }
  $(`${kind}-cancel`).hidden = true;
}

const ADVICE = {
  "conflict": "The entries are loaded again: change the one that holds this, or choose another.",
  "key-taken": "Change or withdraw the entry that holds it first, or ask a maintainer.",
  "rejected-by-speaker": "Ask a maintainer to save a corrected one.",
  "pack-unchecked": "Nothing was changed. Try again later.",
  "held-by-hand": "Ask a maintainer to take it out of eDeng, then withdraw it again.",
  "terms-missing": "Use Change your terms above, accept them, and try again.",
  "not-a-speaker": "Ask a speaker of this language for an invitation link.",
  "not-yours": "Ask its author or a maintainer.",
};

const advice = (code) => ADVICE[code] ?? "Change the fields and try again.";

// The server changes nothing when it cannot check the pack, although it answers with a 5xx status.
const settled = (answer) => (answer.code === "pack-unchecked" && answer.unclear
  ? { rejected: answer.unclear, code: answer.code } : answer);

const path = (code, id) => {
  const one = id ? `/${id}` : "";
  return `/languages/${code}/entries${one}`;
};

const written = (form, anyReading) => JSON.stringify(anyReading ? { ...form, exampleSaid: undefined } : form);

/** Whether the form still holds what `request` took from it. A reading that nobody typed is the page's to fill. */
export function unchanged({ $ }, book, { kind, editing, form, saidTyped, letter }) {
  const pageFills = !saidTyped && !book.saidTyped;
  return book.editing[kind] === editing && letter === letterOf($, kind)
    && written(form, pageFills) === written(typedForm($, kind), pageFills);
}

// The sound's letter is no part of the server's form, but a reset of the sound form empties it.
const letterOf = ($, kind) => (kind === "sound" ? value($, "sound-letters") : undefined);

const withSaid = (request, said) =>
  (said === undefined ? request : { ...request, form: { ...request.form, exampleSaid: soundList(said) } });

async function post(ctx, book, request, signedOut) {
  const { code, editing, form } = request;
  const method = editing ? "PUT" : "POST";
  const answer = await ctx.send(path(code, editing), form, 201, method).catch(ctx.failures.unanswered);
  if (!signedOut()) {
    await sent(ctx, book, request, settled(answer));
  }
}

const FILL_SAID = 'fill in "How the example word sounds", because the page cannot read the example word now';

// The field that each of these eDeng refusals is about.
const NAMED_FIELD = new Map([[OMITTED.sound, "sound-symbol"], [OMITTED.spelling, "spelling-letters"]]);

// The input that holds each field of an entry.
const INPUTS = {
  symbol: "sound-symbol", exampleWord: "sound-example", letters: "spelling-letters", sounds: "spelling-sounds",
  exampleWritten: "spelling-example", exampleSaid: "spelling-said",
};

const blamedField = (kind, { problems, atSounds, field }) =>
  INPUTS[field] ?? (atSounds ? "spelling-sounds" : NAMED_FIELD.get(problems[0]) ?? `${kind}-example`);

// `from` held the focus at Save; the volunteer who moved on during the check keeps the new place.
function focusField(ctx, from, id) {
  if (ctx.focused() === from) {
    ctx.$(id).focus();
  }
}

// An empty reading is never sent.
async function refuseUnread(ctx, book, from, verdict) {
  focusField(ctx, from, verdict.problems ? blamedField("spelling", verdict) : "spelling-said");
  await book.refuse("spelling", verdict.problems ?? [FILL_SAID]);
}

async function refuseForm(ctx, book, kind, from, verdict) {
  focusField(ctx, from, blamedField(kind, verdict));
  await book.refuse(kind, verdict.problems);
}

/** What a form holds now, so that `unchanged` can tell later whether it still does. */
function taken({ $ }, { code, editing, saidTyped }, kind) {
  const [form, letter] = [typedForm($, kind), letterOf($, kind)];
  return { code, kind, editing: editing[kind], form, saidTyped, letter };
}

/** Sends a checked form as a new entry, or in place of the one being changed. */
export async function sendForm(ctx, book, kind) {
  const signedOut = ctx.signOutCheck();
  const from = ctx.focused();
  const request = taken(ctx, book, kind);
  const verdict = await book.checked(request);
  if (signedOut() || book.code !== request.code) {
    return;
  }
  const filled = withSaid(request, verdict.said);
  if (!unchanged(ctx, book, request)) {
    ctx.say("Nothing was sent: the form changed while it was checked. Press Save again.");
  } else if (filled.form.exampleSaid?.length === 0) {
    await refuseUnread(ctx, book, from, verdict);
  } else if (verdict.problems) {
    await refuseForm(ctx, book, kind, from, verdict);
  } else {
    await post(ctx, book, { ...filled, from }, signedOut);
  }
}

const nameOf = ({ state }, code) =>
  isolated(state.languages.find((language) => language.code === code)?.name ?? code);

const UNSURE_SAVED = "It is not clear if it was saved";

// A conflict's advice speaks of entries loaded again, and those shown now are another language's.
function nextAway({ failures }, { rejected, unclear, error, code }, language) {
  if (unclear || (error && !failures.unsent(error))) {
    return `Choose ${language}, check the table, then try again.`;
  }
  const own = rejected && code !== "conflict" ? ADVICE[code] : undefined;
  return own ? `Choose ${language}. ${own}` : `Choose ${language} to try again.`;
}

// Names what was sent and its language, because another language is shown by now.
function sayAway(ctx, what, answer, language) {
  ctx.say(`${what} for ${language}: ${ctx.$("status").textContent} ${nextAway(ctx, answer, language)}`);
}

// What to do next depends on the language, so only what happened is said here.
function sayFailedSave({ say, failures }, { rejected, unclear, error }) {
  if (rejected) {
    say(`Not saved: ${rejected}.`);
  } else if (unclear) {
    say(`${UNSURE_SAVED}: ${unclear}.`);
  } else {
    failures.sayUnsaved(error, "Not saved", UNSURE_SAVED, "", true);
  }
}

function saySavedAway(ctx, { code, kind, form }, answer) {
  const language = nameOf(ctx, code);
  const entry = `${kind} “${form.symbol ?? form.letters}”`;
  if (answer.done) {
    ctx.say(`Saved for ${language}: your ${entry} now waits for a second speaker. Choose ${language} to see it.`);
  } else {
    sayFailedSave(ctx, answer);
    sayAway(ctx, `Your ${entry}`, answer, language);
  }
}

function blame(ctx, { kind, from }, { rejected, field }) {
  const id = field === "note" ? `${kind}-note` : INPUTS[field];
  if (id) {
    ctx.$(`${kind}-problem`).textContent = sentence(rejected);
    ctx.$(`${kind}-problem`).hidden = false;
    focusField(ctx, from, id);
  }
}

function saySaved(ctx, book, request, answer) {
  if (answer.done) {
    ctx.say(`Saved. Your ${request.kind} now waits for a second speaker.`);
    return;
  }
  ctx.sayNotSaved(answer, advice(answer.code));
  if (unchanged(ctx, book, request)) {
    blame(ctx, request, answer);
  }
}

async function sent(ctx, book, request, answer) {
  if (book.code !== request.code) {
    saySavedAway(ctx, request, answer);
    return;
  }
  saySaved(ctx, book, request, answer);
  if (answer.done) {
    book.saved(request);
  }
  if (answer.done || answer.unclear || answer.code === "conflict") {
    await book.reload();
  }
}

const UNSURE_WITHDRAWN = "It is not clear if it was withdrawn";
const CHECK_TABLE = "Check the table, then try again.";

function sayWithdrawal({ say, failures }, { done, rejected, unclear, error }, name, { advised, check, elsewhere }) {
  if (done) {
    say(`Withdrawn: ${name}.`);
  } else if (rejected) {
    say(`Not withdrawn: ${rejected}. ${advised}`.trim());
  } else if (unclear) {
    say(`${UNSURE_WITHDRAWN}: ${unclear}. ${check}`.trim());
  } else {
    failures.sayUnsaved(error, "Not withdrawn", UNSURE_WITHDRAWN, ` ${check}`.trimEnd(), elsewhere);
  }
}

function sayWithdrawnAway(ctx, code, answer, name) {
  const language = nameOf(ctx, code);
  if (answer.done) {
    ctx.say(`Withdrawn from ${language}: ${name}. Choose ${language} to see its entries.`);
    return;
  }
  sayWithdrawal(ctx, answer, name, { advised: "", check: "", elsewhere: true });
  sayAway(ctx, name, answer, language);
}

export async function withdrawEntry(ctx, book, entry, name) {
  const signedOut = ctx.signOutCheck();
  const [code, held] = [book.code, taken(ctx, book, entry.kind)];
  const answer = await ctx.send(path(code, entry.id), undefined, 204, "DELETE").catch(ctx.failures.unanswered);
  if (signedOut()) {
    return;
  }
  if (book.code !== code) {
    sayWithdrawnAway(ctx, code, settled(answer), name);
    return;
  }
  sayWithdrawal(ctx, settled(answer), name, { advised: advice(answer.code), check: CHECK_TABLE });
  if (answer.done) {
    book.withdrawn(entry, held);
  }
  await book.reload();
}

const OFFERED = ["spelling-letters", "spelling-sounds", "spelling-example", "spelling-said"];

/** Puts the letter, the new sound and the example word into an empty spelling form. */
export function offerSpelling($, { symbol, exampleWord }) {
  const letters = normal(value($, "sound-letters"));
  if (!letters || OFFERED.some((id) => value($, id))) {
    return false;
  }
  setFields($, {
    "spelling-letters": letters, "spelling-sounds": symbol, "spelling-example": exampleWord, "spelling-said": "",
  });
  return true;
}

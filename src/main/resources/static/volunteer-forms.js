// The two entry forms: what they hold, and sending or withdrawing an entry.
import { normal, soundList } from "./volunteer-text.js";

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
  "terms-missing": "Use Change your terms above, accept them, and try again.",
  "not-a-speaker": "Ask a speaker of this language for an invitation link.",
  "not-yours": "Ask its author or a maintainer.",
};

const advice = (code) => ADVICE[code] ?? "Change the fields and try again.";

// The server changes nothing when it cannot check the pack, although it answers with a 5xx status.
const settled = (answer) => (answer.code === "pack-unchecked" && answer.unclear
  ? { rejected: answer.unclear, code: answer.code } : answer);

const path = (code, id) => `/languages/${code}/entries${id ? `/${id}` : ""}`;

const written = (form, anyReading) => JSON.stringify(anyReading ? { ...form, exampleSaid: undefined } : form);

/** Whether the form still holds what `request` took from it. A reading that nobody typed is the page's to fill. */
export function unchanged({ $ }, book, { kind, editing, form, saidTyped }) {
  const pageFills = !saidTyped && !book.saidTyped;
  return book.editing[kind] === editing && written(form, pageFills) === written(typedForm($, kind), pageFills);
}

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

// An empty reading is never sent. After a refusal the focus goes to the sounds if they are at fault, else to the example.
async function refuseUnread(ctx, book, { problems, atSounds }) {
  const blamed = atSounds ? "spelling-sounds" : "spelling-example";
  ctx.$(problems ? blamed : "spelling-said").focus();
  await book.refuse("spelling", problems ?? [FILL_SAID]);
}

async function refuseForm(ctx, book, kind, { problems, atSounds }) {
  if (atSounds) {
    ctx.$("spelling-sounds").focus();
  }
  await book.refuse(kind, problems);
}

/** Sends a checked form as a new entry, or in place of the one being changed. */
export async function sendForm(ctx, book, kind) {
  const signedOut = ctx.signOutCheck();
  const { code, saidTyped } = book;
  const request = { code, kind, editing: book.editing[kind], form: typedForm(ctx.$, kind), saidTyped };
  const verdict = await book.checked(request);
  if (signedOut() || book.code !== request.code) {
    return;
  }
  const filled = withSaid(request, verdict.said);
  if (!unchanged(ctx, book, request)) {
    ctx.say("Nothing was sent: the form changed while it was checked. Press Save again.");
  } else if (filled.form.exampleSaid?.length === 0) {
    await refuseUnread(ctx, book, verdict);
  } else if (verdict.problems) {
    await refuseForm(ctx, book, kind, verdict);
  } else {
    await post(ctx, book, filled, signedOut);
  }
}

async function sent(ctx, book, request, answer) {
  if (answer.done) {
    ctx.say(`Saved. Your ${request.kind} now waits for a second speaker.`);
    if (book.code === request.code) {
      book.saved(request);
    }
  } else {
    ctx.sayNotSaved(answer, advice(answer.code));
  }
  if (book.code === request.code && (answer.done || answer.unclear || answer.code === "conflict")) {
    await book.reload();
  }
}

function sayWithdrawal({ say, failures }, { done, rejected, unclear, error, code }, name) {
  const unsure = "It is not clear if it was withdrawn";
  if (done) {
    say(`Withdrawn: ${name}.`);
  } else if (rejected) {
    say(`Not withdrawn: ${rejected}. ${advice(code)}`);
  } else if (unclear) {
    say(`${unsure}: ${unclear}. Check the table, then try again.`);
  } else {
    failures.sayUnsaved(error, "Not withdrawn", unsure, " Check the table, then try again.");
  }
}

export async function withdrawEntry(ctx, book, entry, name) {
  const signedOut = ctx.signOutCheck();
  const code = book.code;
  const answer = await ctx.send(path(code, entry.id), undefined, 204, "DELETE").catch(ctx.failures.unanswered);
  if (signedOut()) {
    return;
  }
  sayWithdrawal(ctx, settled(answer), name);
  if (book.code === code) {
    if (answer.done) {
      book.withdrawn(entry);
    }
    await book.reload();
  }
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

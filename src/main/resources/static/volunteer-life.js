// The life of a Sound or Spelling form: typing, changing an entry, sending, leaving and withdrawing.
import { announce, check, draw } from "./volunteer-draft.js";
import { clearForm, fillForm, sendForm, unchanged, withdrawEntry } from "./volunteer-forms.js";
import { offerNext } from "./volunteer-offer.js";

const FIRST_FIELD = { sound: "sound-letters", spelling: "spelling-letters" };

export async function edited(view, kind, lead) {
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

function fillSaid({ ctx, book }, entry) {
  book.offer = undefined;
  book.saidTyped = true;
  ctx.$("spelling-said").value = entry.exampleSaid.join(" ");
  ctx.$("spelling-approximate").textContent = "";
}

export async function change(view, entry) {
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

// What was typed during the send stays; it no longer changes the entry that was just replaced or withdrawn.
function keepForm(view, { kind, editing }) {
  if (editing && view.book.editing[kind] === editing) {
    focusOffCancel(view, kind);
    delete view.book.editing[kind];
    view.ctx.$(`${kind}-cancel`).hidden = true;
  }
}

export function withdrawn(view, { id, kind }, held) {
  if (view.book.editing[kind] !== id) {
    return;
  }
  if (unchanged(view.ctx, view.sender, held)) {
    leaveForm(view, kind);
  } else {
    keepForm(view, { kind, editing: id });
  }
}

export function saved(view, request) {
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

export function ask(view, entry, name) {
  view.book.asking = entry.id;
  draw(view);
  view.book.buttons[entry.kind].get(`yes:${entry.id}`)?.focus();
  view.ctx.say(`Withdraw ${name}? Choose Yes, withdraw it, or Keep it.`);
}

export function keep(view, entry) {
  view.book.asking = undefined;
  draw(view);
  view.book.buttons[entry.kind].get(`withdraw:${entry.id}`)?.focus();
}

export async function withdraw(view, entry, name) {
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

export function wireForm(view, kind) {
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

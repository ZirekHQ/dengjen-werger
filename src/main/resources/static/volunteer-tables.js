// The Sounds and Spelling tables.
import {
  LIVE, approximateWords, isolated, lettersFor, sentence, spokenWords, statusWords, unreadExample, unstressed,
} from "./volunteer-text.js";

const HEADINGS = { sound: "sounds-heading", spelling: "spelling-heading" };
const BODIES = { sound: "sound-rows", spelling: "spelling-rows" };
const NO_READING = "no reading";
const COLUMNS = 5;

/**
 * The phoneme text of an entry: eDeng's reading of its example word in the checked pack, else as stored. Answers
 * `unread` with the reason when eDeng cannot read that word.
 */
function reading(entry, { report, module }) {
  if (entry.kind === "sound") {
    return { text: entry.symbol };
  }
  // A row that only the draft changes keeps its stored reading.
  if (report.pack && module?.phonemize && LIVE.has(entry.status) && !report.changed.has(entry.id)) {
    try {
      return { text: module.phonemize(report.pack, entry.exampleWritten) };
    } catch (error) {
      return { text: NO_READING, unread: unreadExample(error) };
    }
  }
  return { text: entry.exampleSaid.join(" ") };
}

const wordsOf = (sound, text) => (sound ? [[unstressed(text)]] : spokenWords(text));

/** What one row says, apart from its buttons. */
export function viewOf(entry, book, audio) {
  const bad = book.report.problems.has(entry.id);
  const { text, unread } = bad ? { text: NO_READING } : reading(entry, book);
  const sound = entry.kind === "sound";
  const words = text === NO_READING ? [] : wordsOf(sound, text);
  const heard = words.length ? audio.hearing(words, book.module) : undefined;
  return {
    entry, text, words, bad: bad || Boolean(unread), unread,
    consonant: sound && entry.soundClass === "CONSONANT",
    missing: heard?.missing ?? [],
    approximate: approximateWords(heard?.approximate ?? []),
    letters: sound ? lettersFor(entry.symbol, book.entries) : entry.letters,
    example: sound ? entry.exampleWord : entry.exampleWritten,
  };
}

function cell({ create }, tag, text, lang) {
  const element = create(tag);
  element.textContent = text;
  if (lang) {
    element.setAttribute("lang", lang);
    element.setAttribute("dir", "auto");
  }
  return element;
}

// Every button's accessible name includes its row.
function button({ ctx, book }, view, action, { text, label, press }) {
  const element = ctx.create("button");
  Object.assign(element, { type: "button", textContent: text });
  element.setAttribute("aria-label", label);
  if (view.notes.length) {
    element.setAttribute("aria-describedby", `notes-${view.entry.id}`);
  }
  element.addEventListener("click", press);
  book.buttons[view.entry.kind].set(`${action}:${view.entry.id}`, element);
  return element;
}

export function whyMute({ bad, words, missing, letters }) {
  if (bad) {
    return `No audio for ${letters}: fix the problem under this row first.`;
  }
  if (!words.length) {
    return `No audio for ${letters}: this entry has no reading.`;
  }
  return missing.length ? sentence(`No audio for ${letters}: ${missing.join("; ")}`) : undefined;
}

const leftOutNote = ({ letters, exampleWritten }) =>
  `Left out of eDeng: it takes one line for this entry and for “${isolated(letters)}” as in `
    + `“${isolated(exampleWritten)}”, and that entry was chosen for the line.`;

/** Why a row is left out, its problems, and what its audio replaces or lacks. */
export const notesOf = (view, report) => [
  ...(view.entry.leftOutFor ? [leftOutNote(view.entry.leftOutFor)] : []),
  ...(report.problems.get(view.entry.id) ?? []).map(sentence),
  ...(view.unread ? [view.unread] : []),
  ...view.missing.map((why) => sentence(`No audio: ${why}`)),
  ...(view.approximate ? [view.approximate] : []),
];

function listenCell(table, view) {
  const { ctx, book, audio } = table;
  const why = whyMute(view);
  const listen = button(table, view, "listen", {
    text: "Listen",
    label: `Listen to ${view.letters}`,
    press: () => (why ? ctx.say(why) : audio.speak(view.words, view.consonant)),
  });
  listen.setAttribute("aria-disabled", String(Boolean(why) || audio.silent(book.module)));
  const holder = ctx.create("td");
  holder.append(listen);
  return holder;
}

function withdrawButtons(table, view) {
  const { book, actions } = table;
  const { entry, letters } = view;
  if (book.asking !== entry.id) {
    return [button(table, view, "withdraw",
      { text: "Withdraw", label: `Withdraw ${letters}`, press: () => actions.ask(entry, letters) })];
  }
  const yes = button(table, view, "yes",
    { text: "Yes, withdraw it", label: `Yes, withdraw ${letters}`, press: () => actions.withdraw(entry, letters) });
  yes.setAttribute("aria-disabled", String(book.withdrawing.has(entry.id)));
  return [yes, button(table, view, "keep", { text: "Keep it", label: `Keep ${letters}`,
    press: () => actions.keep(entry) })];
}

function changeButtons(table, view) {
  const { ctx, actions } = table;
  const { entry, letters } = view;
  if (!entry.mine && !ctx.isMaintainer()) {
    return [];
  }
  const change = button(table, view, "change",
    { text: "Change", label: `Change ${letters}`, press: () => actions.change(entry) });
  // A landed entry can be changed, but the server never takes it back.
  return entry.status === "landed" ? [change] : [change, ...withdrawButtons(table, view)];
}

function reviewButtons(table, view) {
  const { ctx, actions } = table;
  const { entry, letters } = view;
  return ctx.speaker() && entry.oneSpeaker && !entry.mine && LIVE.has(entry.status)
    ? [button(table, view, "review",
      { text: "Review", label: `Review ${letters}`, press: () => actions.review(entry) })]
    : [];
}

function confirmButtons(table, view) {
  const { ctx, book, actions } = table;
  const { entry, letters } = view;
  if (!ctx.isMaintainer() || entry.status !== "pending_review") {
    return [];
  }
  if (book.confirming !== entry.id) {
    return [button(table, view, "confirm",
      { text: "Confirm alone", label: `Confirm ${letters} alone`, press: () => actions.askAlone(entry, letters) })];
  }
  const yes = button(table, view, "alone", { text: "Yes, confirm it", label: `Yes, confirm ${letters} alone`,
    press: () => actions.confirmAlone(entry, letters) });
  yes.setAttribute("aria-disabled", String(table.overriding.has(entry.id)));
  return [yes, button(table, view, "wait", { text: "Keep it waiting", label: `Keep ${letters} waiting`,
    press: () => actions.keepWaiting(entry) })];
}

function statusCell(table, view) {
  const holder = table.ctx.create("td");
  const words = cell(table.ctx, "span", statusWords(view.entry));
  const pressable = [...reviewButtons(table, view), ...confirmButtons(table, view), ...changeButtons(table, view)];
  // The space keeps a screen reader from running the status into the first button.
  holder.append(words, ...(pressable.length ? [cell(table.ctx, "span", " "), ...pressable] : []));
  return holder;
}

function notesRow({ ctx }, view) {
  const line = ctx.create("tr");
  const holder = ctx.create("td");
  Object.assign(holder, { colSpan: COLUMNS, id: `notes-${view.entry.id}` });
  holder.append(...view.notes.map((note) => cell(ctx, "p", note)));
  line.append(holder);
  return line;
}

// A note is in whatever language its writer chose, so it takes a direction and no language.
function noteCell(ctx, note) {
  const holder = cell(ctx, "td", note);
  holder.setAttribute("dir", "auto");
  return holder;
}

function rowsOf(table, entry) {
  const { ctx, book, audio } = table;
  const view = viewOf(entry, book, audio);
  view.notes = notesOf(view, book.report);
  const line = ctx.create("tr");
  const head = cell(ctx, "th", view.letters, book.code);
  head.setAttribute("scope", "row");
  const like = entry.note ? noteCell(ctx, entry.note) : cell(ctx, "td", view.example, book.code);
  line.append(head, like, cell(ctx, "td", view.text), listenCell(table, view), statusCell(table, view));
  return view.notes.length ? [line, notesRow(table, view)] : [line];
}

const keyOf = (buttons, element) => [...buttons].find(([, button]) => button === element)?.[0];

// A redraw replaces the rows, so the focus goes back to the same button, or else to the table's heading.
function redrawKeepingFocus(table, kind, draw) {
  const { ctx, book } = table;
  const body = ctx.$(BODIES[kind]);
  const focused = ctx.focused();
  const inside = Boolean(focused) && body.contains(focused);
  const key = inside ? keyOf(book.buttons[kind], focused) : undefined;
  book.buttons[kind] = new Map();
  draw(body);
  if (inside) {
    const heading = ctx.$(HEADINGS[kind]);
    heading.setAttribute("tabindex", "-1");
    (book.buttons[kind].get(key) ?? heading).focus();
  }
}

/** Draws the rows of one kind from `book`: its `entries`, `report`, `module`, `code` and `asking`. */
export function drawTable(table, kind) {
  redrawKeepingFocus(table, kind, (body) => {
    const entries = table.book.entries.filter((entry) => entry.kind === kind);
    body.replaceChildren(...entries.flatMap((entry) => rowsOf(table, entry)));
  });
}

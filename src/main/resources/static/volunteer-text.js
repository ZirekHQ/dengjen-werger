// Entries and phoneme text, without the page.
export const LIVE = new Set(["pending_review", "approved", "one_speaker", "landed"]);

export const unstressed = (sound) => sound.replace(/[ˈˌ]/g, "").trim();

/** The sounds of a text typed or read by eDeng: sounds end at spaces, words at `|`. */
export const soundList = (text) => text.split(/[\s|]+/).filter(Boolean);

/** The same text as words of sounds to play, without stress marks. */
export const spokenWords = (text) =>
  text.split("|").map((word) => soundList(word).map(unstressed).filter(Boolean)).filter((word) => word.length);

/** The form that the server takes, from a stored entry. */
export function formOf(entry) {
  const { kind, note } = entry;
  const fields = kind === "sound"
    ? ["symbol", "soundClass", "exampleWord"] : ["letters", "sounds", "exampleWritten", "exampleSaid"];
  return { kind, note, ...Object.fromEntries(fields.map((field) => [field, entry[field]])) };
}

const STATUS = { pending_review: "waiting for a second speaker", approved: "approved", rejected: "rejected by a speaker" };

export function statusWords({ status, oneSpeaker, waitingForMaintainer }) {
  const alone = oneSpeaker || status === "one_speaker";
  const facts = [status === "landed" && "in eDeng", alone && "one speaker"].filter(Boolean);
  const words = facts.length ? facts : [STATUS[status] ?? status];
  if (waitingForMaintainer) {
    words.push("a maintainer still has to add the rule by hand");
  }
  return words.join(", ");
}

export const normal = (text) => text.normalize("NFC").trim();

const NEEDS_ISOLATION = /\p{Bidi_Control}|(?![\p{Script=Latin}0-9])[\p{L}\p{N}]/u;

/** A typed name as it goes into one string with other text. A name in the Latin script stays as it is. */
export const isolated = (name) =>
  (NEEDS_ISOLATION.test(name) ? `\u2068${name.replace(/\p{Bidi_Control}/gu, "")}\u2069` : name);

// The pack fields in the order in which the server tests them, with its names for them.
const PACK_FIELDS = {
  sound: { symbol: "symbol", exampleWord: "example word" },
  spelling: {
    letters: "letters", sounds: "sounds", exampleWritten: "example word as written",
    exampleSaid: "sound of the example word",
  },
};

// The server's own two rules for text that enters a pack (`PackEntryController`, `Emails`).
// The spaces are listed because `\s` means more characters here than in Java.
const FAULTS = [
  [/\p{Bidi_Control}/u, "must not hold an invisible character that changes text direction"],
  [/(?<![^\t\n\v\f\r @])[^\t\n\v\f\r @]+@[^\t\n\v\f\r @.]*\.[^\t\n\v\f\r @]/u, "must not hold an email address"],
];

/** The first field of a form whose text the server refuses, as `{field, message}`, or nothing. */
export function faultOf(form) {
  const texts = Object.entries(PACK_FIELDS[form.kind])
    .map(([field, name]) => ({ field, name, text: [form[field] ?? ""].flat().join("") }));
  return FAULTS.flatMap(([pattern, rule]) => texts.filter(({ text }) => pattern.test(text))
    .map(({ field, name }) => ({ field, message: `the ${name} ${rule}` })))[0];
}

function withoutStops(text) {
  let end = text.length;
  while (text[end - 1] === ".") {
    end--;
  }
  return text.slice(0, end);
}

/** A message with a capital first letter, unless it starts with a quote or a symbol, and one full stop at its end. */
export function sentence(message) {
  const text = withoutStops(String(message).trim()).replace(/^[a-z](?![A-Z])/, (first) => first.toUpperCase());
  return /[?!]$/.test(text) ? text : `${text}.`;
}

export const sentences = (messages) => messages.map(sentence).join(" ");

/** What a spelling says whose example word eDeng refused to read with `error`. */
export const unreadExample = (error) => `${sentence(error)} Use an example word whose letters all have a spelling. `
  + "Until the other letters have one, use the letters of this spelling as the example.";

const spells = (entry, symbol) =>
  entry.kind === "spelling" && LIVE.has(entry.status) && entry.sounds.length === 1
  && unstressed(entry.sounds[0]) === symbol;

/** The letters that write exactly this sound, or else the sound's symbol. */
export const lettersFor = (symbol, entries) => entries.find((entry) => spells(entry, symbol))?.letters ?? symbol;

/** The pairs of a nearest-sound answer in words that a screen reader reads. */
export const approximateWords = (pairs) => {
  const plays = pairs.map(([from, to]) => `${from} plays as ${to}`).join(", ");
  return pairs.length ? `approximate: ${plays}` : "";
};

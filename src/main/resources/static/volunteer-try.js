// Trying words by ear: a typed word, and the example word of the spelling form.
import { approximateWords, sentence, spokenWords } from "./volunteer-text.js";
import { NO_MODULE } from "./volunteer-voice.js";

/** Why no pack can read a word, or nothing when one can. */
function whyNoReading({ module, report, loaded, loading }) {
  if (module && !module.phonemize) {
    return `No reading: ${NO_MODULE}`;
  }
  return report.pack ? undefined : whyNoPack(report, loaded, loading);
}

function whyNoPack(report, loaded, loading) {
  if (loading) {
    return "No reading: your entries are still loading. Try again in a moment.";
  }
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

export function wireExtras(view) {
  const { ctx } = view;
  ctx.$("try-form").addEventListener("submit", (event) => {
    event.preventDefault();
    return tryWord(view);
  });
  ctx.$("spelling-listen").addEventListener("click", () => listenToForm(view));
}

// Plays the volunteer's own sounds in the chosen voice.
import { sentence } from "./volunteer-text.js";
import { NO_MODULE, currentVoice, playable } from "./volunteer-voice.js";

// The server's limit for one speech request.
const MAX_PHONEMES = 300;

const unique = (items) => [...new Map(items.map((item) => [String(item), item])).values()];

/** Words of sounds as the voice plays them, with a space between words, and what it had to replace or lacks. */
export function mapping(words, soundSet, mapTo) {
  const read = words.map((word) => playable(word, soundSet, mapTo));
  return {
    phonemes: read.filter((word) => word.phonemes.length)
      .flatMap((word, at) => (at ? [" ", ...word.phonemes] : word.phonemes)),
    approximate: unique(read.flatMap((word) => word.approximate)),
    missing: unique(read.flatMap((word) => word.missing)),
  };
}

const ENGINE_DOWN = "Listening is not available: the voice engine does not answer. Your entries can still be saved.";
const NO_VOICES = "Listening is not available: no voice is installed. Your entries can still be saved.";
const NOT_CHOSEN = "Listening is not available until you choose a base voice above.";

const UNLOADABLE =
  "Listening is not available: the chosen voice cannot be loaded now. Your entries can still be saved.";

function noteWithoutVoice({ unavailable, voices }) {
  if (unavailable) {
    return UNLOADABLE;
  }
  return voices.length ? NOT_CHOSEN : NO_VOICES;
}

/** Says once, near the tables, why no audio can be had. A missing module has its own notice. */
function note({ $, state }, engineDown) {
  let text = "";
  if (state.code && state.voicesLoaded && !currentVoice(state)) {
    text = noteWithoutVoice(state);
  } else if (engineDown) {
    text = ENGINE_DOWN;
  }
  $("audio-note").textContent = text;
  $("audio-note").hidden = !text;
}

/** Why nothing can be played, or nothing when it can. */
function whyNot(ctx, module) {
  if (!module?.map_to) {
    return `No audio: ${NO_MODULE}`;
  }
  if (currentVoice(ctx.state)) {
    return undefined;
  }
  if (ctx.state.unavailable) {
    return "No audio: the chosen voice cannot be loaded now.";
  }
  return `No audio: ${ctx.state.voices.length ? "choose a base voice first." : "no voice is installed."}`;
}

/** Whether the volunteer signed out or chose another language since this was called. */
function leftSince(ctx) {
  const signedOut = ctx.signOutCheck();
  const code = ctx.state.code;
  return () => signedOut() || ctx.state.code !== code;
}

function engineAnswered(ctx, audio, down) {
  audio.engineDown = down;
  note(ctx, down);
}

async function send(ctx, audio, phonemes) {
  const left = leftSince(ctx);
  const { key } = currentVoice(ctx.state);
  const stale = () => left() || currentVoice(ctx.state)?.key !== key;
  const body = JSON.stringify({ phonemes, voice: key });
  const refused = (status) => engineAnswered(ctx, audio, status === 503);
  const path = `/languages/${ctx.state.code}/speech`;
  const played = await ctx.play(path, { method: "POST", body }, stale, refused);
  if (played && !stale()) {
    engineAnswered(ctx, audio, false);
  }
  return played && !stale();
}

const frameVowel = (soundSet, mapTo) => mapping([["a"]], soundSet, mapTo).phonemes;

/** False only when the chosen voice is known to have nothing near `a`, so a consonant is played alone. */
function framed({ state }, module) {
  const voice = currentVoice(state);
  return !voice || !module?.map_to || frameVowel(voice.soundSet, module.map_to).length > 0;
}

// The vowel on both sides is for the ear only, so what the voice replaces or lacks of it is not told.
function between({ phonemes, ...told }, soundSet, mapTo) {
  const vowel = frameVowel(soundSet, mapTo);
  return { ...told, phonemes: phonemes.length ? [...vowel, ...phonemes, ...vowel] : phonemes };
}

/**
 * Plays `words` (lists of sounds without stress marks) and says why when it cannot. A single `consonant` is played
 * between two `a`, because alone it is too short to hear.
 */
async function speak(ctx, audio, words, consonant) {
  const stale = leftSince(ctx);
  ctx.say("");
  const module = await ctx.soundModule();
  if (stale()) {
    return;
  }
  const why = whyNot(ctx, module);
  if (why) {
    ctx.say(why);
  } else {
    const { soundSet } = currentVoice(ctx.state);
    const read = mapping(words, soundSet, module.map_to);
    await playMapped(ctx, audio, consonant ? between(read, soundSet, module.map_to) : read);
  }
}

async function playMapped(ctx, audio, { phonemes, missing }) {
  if (!phonemes.length) {
    ctx.say(sentence(`No audio: ${missing.join("; ") || "there is no sound to play"}`));
  } else if (phonemes.length > MAX_PHONEMES) {
    ctx.say("No audio: the word is too long to play. Try a shorter one.");
  } else if (await send(ctx, audio, phonemes) && missing.length) {
    ctx.say(sentence(`Not played: ${missing.join("; ")}`));
  }
}

/** What a row shows about its words before anything is played. */
function hearing({ state }, words, module) {
  const voice = currentVoice(state);
  return module?.map_to && voice ? mapping(words, voice.soundSet, module.map_to) : undefined;
}

/** The audio of entries, for the tables, the forms and a single entry anywhere else. */
export function createAudio(ctx) {
  const audio = { engineDown: false };
  return {
    speak: (words, consonant) => speak(ctx, audio, words, consonant),
    note: () => note(ctx, audio.engineDown),
    hearing: (words, module) => hearing(ctx, words, module),
    framed: (module) => framed(ctx, module),
    silent: (module) => Boolean(whyNot(ctx, module)),
    reset: () => {
      audio.engineDown = false;
      note(ctx, false);
    },
  };
}

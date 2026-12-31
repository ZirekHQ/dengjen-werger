// Plays the volunteer's own sounds in the chosen voice.
import { NO_MODULE, currentVoice, playable } from "./volunteer-voice.js";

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

/** Says once, near the tables, why no audio can be had. A missing module has its own notice. */
function note({ $, state }, engineDown) {
  let text = "";
  if (state.code && state.voicesLoaded && !currentVoice(state)) {
    text = state.voices.length ? NOT_CHOSEN : NO_VOICES;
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
  return `No audio: ${ctx.state.voices.length ? "choose a base voice first." : "no voice is installed."}`;
}

async function send(ctx, audio, phonemes) {
  const { state, play } = ctx;
  const code = state.code;
  const signedOut = ctx.signOutCheck();
  const stale = () => signedOut() || state.code !== code;
  const body = JSON.stringify({ phonemes, voice: currentVoice(state).key });
  const refused = (status) => {
    audio.engineDown = status === 503;
    note(ctx, audio.engineDown);
  };
  const played = await play(`/languages/${code}/speech`, { method: "POST", body }, stale, refused);
  if (played && !stale()) {
    audio.engineDown = false;
    note(ctx, false);
  }
  return played && !stale();
}

/** Plays `words` (lists of sounds without stress marks) and says why when it cannot. */
async function speak(ctx, audio, words) {
  const signedOut = ctx.signOutCheck();
  ctx.say("");
  const module = await ctx.soundModule();
  if (signedOut()) {
    return;
  }
  const why = whyNot(ctx, module);
  if (why) {
    ctx.say(why);
    return;
  }
  const { phonemes, missing } = mapping(words, currentVoice(ctx.state).soundSet, module.map_to);
  if (!phonemes.length) {
    ctx.say(`No audio: ${missing.join("; ") || "there is no sound to play."}`);
  } else if (await send(ctx, audio, phonemes) && missing.length) {
    ctx.say(`Not played: ${missing.join("; ")}.`);
  }
}

/** The audio of entries, for the tables, the forms and a single entry anywhere else. */
export function createAudio(ctx) {
  const audio = { engineDown: false };
  return {
    speak: (words) => speak(ctx, audio, words),
    note: () => note(ctx, audio.engineDown),
    /** What a row shows about its words before anything is played. */
    hearing: (words, module) => {
      const voice = currentVoice(ctx.state);
      return module?.map_to && voice ? mapping(words, voice.soundSet, module.map_to) : undefined;
    },
    silent: (module) => Boolean(whyNot(ctx, module)),
    reset: () => {
      audio.engineDown = false;
      note(ctx, false);
    },
  };
}

// The base voice: the list, the choice, and listening to a voice before choosing it.
import { LIVE, isolated, sentence, unstressed } from "./volunteer-text.js";

const PREVIEW_SOUNDS = 5;
const FALLBACK_SOUNDS = ["a", "m", "i"];
const NO_VOICE = "No voice is installed, so there is no audio. You can still enter and save your sounds and spellings.";
const NOT_CHOSEN = "No voice is chosen for this language yet. Choose one below.";
export const NO_MODULE = "the sound module did not load. Reload the page to try again.";

/** The first few sounds of the entries, without stress marks, or three common ones. */
export function previewSounds(entries) {
  const typed = entries
    .filter((entry) => LIVE.has(entry.status))
    .flatMap((entry) => (entry.kind === "sound" ? [entry.symbol] : entry.sounds));
  const sounds = typed.map((sound) => unstressed(sound).trim()).filter((sound) => sound && sound !== "|");
  const first = [...new Set(sounds)].slice(0, PREVIEW_SOUNDS);
  return first.length ? first : FALLBACK_SOUNDS;
}

/** Maps each sound to the voice on its own, so that one unknown sound does not silence the others. */
export function playable(sounds, soundSet, mapTo) {
  const set = JSON.stringify(soundSet);
  const phonemes = [];
  const approximate = [];
  const missing = [];
  for (const sound of sounds) {
    try {
      const mapped = JSON.parse(mapTo(JSON.stringify([sound]), set));
      phonemes.push(...mapped.phonemes);
      approximate.push(...mapped.approximate);
    } catch (error) {
      missing.push(String(error));
    }
  }
  return { phonemes, approximate, missing };
}

const spaced = (phonemes) => phonemes.flatMap((phoneme, at) => (at ? [" ", phoneme] : [phoneme]));

function sayNoSound(say, missing) {
  const why = `No audio: ${missing.join("; ")}`;
  say(`${sentence(why)} Try another voice.`);
}

// `overtaken` also counts later plays, so it must not reach `play`, which counts its own.
async function speak({ state, load, play, say }, voice, { map_to }, { stale, overtaken }) {
  const entries = await load(`/languages/${state.code}/entries`, "No audio", overtaken);
  if (!entries) {
    return;
  }
  const { phonemes, missing } = playable(previewSounds(entries.value), voice.soundSet, map_to);
  if (!phonemes.length) {
    sayNoSound(say, missing);
    return;
  }
  const body = JSON.stringify({ phonemes: spaced(phonemes), voice: voice.key });
  if (await play(`/languages/${state.code}/speech`, { method: "POST", body }, stale) && missing.length && !stale()) {
    say(sentence(`Not played: ${missing.join("; ")}`));
  }
}

/** Counts a new preview, and answers whether the page or a later play has moved on since. */
function previewChecks(ctx) {
  const code = ctx.state.code;
  const mine = ++ctx.counts.listens;
  const signedOut = ctx.signOutCheck();
  const stale = () => signedOut() || mine !== ctx.counts.listens || ctx.state.code !== code;
  const watchPlays = () => {
    const played = ctx.plays();
    return () => stale() || ctx.plays() !== played;
  };
  return { stale, watchPlays };
}

/** Plays a few of the language's sounds in a voice, and stores nothing. */
async function listen(ctx, voice) {
  const { stale, watchPlays } = previewChecks(ctx);
  ctx.say("");
  const module = await ctx.soundModule();
  if (stale()) {
    return;
  }
  // Counted after the load: a form's Listen that waited for it was clicked earlier and must not win.
  const overtaken = watchPlays();
  if (!module.map_to) {
    ctx.say(`No audio: ${NO_MODULE}`);
    return;
  }
  await speak(ctx, voice, module, { stale, overtaken });
}

function listenButton(ctx, voice) {
  const button = ctx.create("button");
  Object.assign(button, { type: "button", textContent: "Listen" });
  button.setAttribute("aria-label", `Listen to ${voice.key}`);
  button.addEventListener("click", () => listen(ctx, voice));
  return button;
}

function voiceItem(ctx, voice, at, checked) {
  const line = ctx.create("li");
  const label = ctx.create("label");
  const radio = ctx.create("input");
  const text = ctx.create("span");
  Object.assign(radio, { type: "radio", name: "voice", id: `voice-${at}`, value: voice.key, checked });
  text.textContent = described(voice);
  label.append(radio, text);
  line.append(label, listenButton(ctx, voice));
  return { line, radio, key: voice.key, text };
}

const described = ({ key, language, shared, total }) =>
  `${key}: ${language} voice, shares ${shared} of ${total} sounds`;

// Only the words change, so that the focus and a choice not yet saved stay.
function recount({ state }, fresh) {
  const now = new Map(fresh.map(({ key, shared, total }) => [key, { shared, total }]));
  state.voices = state.voices.map((voice) => ({ ...voice, ...now.get(voice.key) }));
  for (const voice of state.voices) {
    const text = state.counted.get(voice.key);
    text.textContent = described(voice);
  }
}

/** Brings the shared sounds of the listed voices up to date; a failure keeps the old list and says nothing. */
export async function recountVoices(ctx) {
  const { state, counts, api, failures, signOutCheck } = ctx;
  const signedOut = signOutCheck();
  const [code, list, mine] = [state.code, counts.voiceLoads, ++counts.recounts];
  const stale = () => signedOut() || state.code !== code || counts.voiceLoads !== list || counts.recounts !== mine;
  try {
    const response = await api(`/languages/${code}/base-voices`);
    const fresh = response.ok ? await response.json() : undefined;
    if (fresh && !stale()) {
      recount(ctx, fresh.voices);
    }
  } catch (error) {
    failures.unanswered(error);
  }
}

const isListed = (voices, key) => voices.some((voice) => voice.key === key);

// Never shows the notice: while the voices load, the list is empty.
function hideNoticeIfChosen($, voices, key) {
  if (isListed(voices, key)) {
    $("voice-none").hidden = true;
  }
}

function noticeText({ unavailable }, voices) {
  if (unavailable) {
    return `The chosen voice ${unavailable} cannot be loaded now. `
      + "The choice is kept. Choosing another voice replaces it.";
  }
  return voices.length ? NOT_CHOSEN : NO_VOICE;
}

function showVoices(ctx, voices, chosen) {
  const { $, state } = ctx;
  const items = voices.map((voice, at) => voiceItem(ctx, voice, at, voice.key === chosen));
  state.radios = items.map(({ radio }) => radio);
  state.counted = new Map(items.map(({ key, text }) => [key, text]));
  $("voice-list").replaceChildren(...items.map(({ line }) => line));
  $("voice-none").textContent = noticeText(state, voices);
  $("voice-none").hidden = false;
  hideNoticeIfChosen($, voices, chosen);
  $("voice-form").hidden = $("accent-notice").hidden = !voices.length;
}

export function clearVoices(ctx) {
  ctx.state.unavailable = undefined;
  showVoices(ctx, []);
  ctx.$("voice-none").hidden = true;
}

// A choice the server did not store holds for this visit.
const chosenKey = (state) => state.visit.get(state.code) ?? state.selected;

export const currentVoice = (state) => state.voices.find((voice) => voice.key === chosenKey(state));

export async function reloadVoices(ctx) {
  const { state, counts, load } = ctx;
  const mine = ++counts.voiceLoads;
  state.voices = [];
  state.voicesLoaded = false;
  state.selected = undefined;
  clearVoices(ctx);
  const stale = () => mine !== counts.voiceLoads;
  const answer = await load(`/languages/${state.code}/base-voices`, "Voices not loaded", stale);
  if (answer) {
    voicesArrived(ctx, answer.value, mine);
  }
}

function voicesArrived(ctx, { voices, unavailable }, list) {
  const { state } = ctx;
  state.voices = voices;
  state.voicesLoaded = true;
  const stored = state.stored?.list === list ? state.stored.key : undefined;
  state.selected = stored ?? voices.find((voice) => voice.selected)?.key;
  const kept = stored ?? unavailable;
  state.unavailable = isListed(voices, kept) ? undefined : kept;
  showVoices(ctx, voices, chosenKey(state));
  ctx.voiceChanged();
}

function chosen({ $, state, say, sayNotSaved, voiceChanged }, key, answer) {
  if (answer.done) {
    state.visit.delete(state.code);
    say(`Voice ${key} chosen.`);
  } else if (answer.code === "not-a-speaker") {
    state.visit.set(state.code, key);
    say(`Voice ${key} is used for this visit only: ${answer.rejected}. `
      + "To store it, ask a speaker of this language for an invitation link.");
  } else {
    sayNotSaved(answer, "Choose a voice and try again.");
    return;
  }
  state.selected = key;
  if (answer.done && state.voicesLoaded) {
    state.unavailable = isListed(state.voices, key) ? undefined : key;
    $("voice-none").textContent = noticeText(state, state.voices);
    $("voice-none").hidden = !state.unavailable;
  }
  hideNoticeIfChosen($, state.voices, key);
  voiceChanged();
}

/** Answers whether a language has been chosen since this call. */
export function choiceSince(counts) {
  const at = counts.voiceLoads;
  return () => counts.voiceLoads !== at;
}

// A radio that the volunteer has checked since the list was loaded stays checked.
function moveCheck(state, key) {
  const shown = chosenKey(state);
  if (state.radios.find((radio) => radio.checked)?.value === shown) {
    state.radios.forEach((radio) => { radio.checked = radio.value === key; });
  }
}

// The list was loaded again while the choice was on its way.
function answeredAfterReload(ctx, key, answer) {
  if (answer.done || answer.code === "not-a-speaker") {
    moveCheck(ctx.state, key);
  }
  chosen(ctx, key, answer);
  // The list asked for before this answer may still arrive and name the old voice.
  if (answer.done) {
    ctx.state.stored = { list: ctx.counts.voiceLoads, key };
  }
}

// The volunteer moved on to another language: only a choice that may be lost still needs saying.
function lostChoice({ $, state, say, sayNotSaved }, { key, code }, answer) {
  if (answer.done) {
    state.visit.delete(code);
    return;
  }
  sayNotSaved(answer, "Choose that language to try again.");
  const name = state.languages.find((language) => language.code === code)?.name ?? code;
  say(`Voice ${key} for ${isolated(name)}: ${$("status").textContent}`);
}

async function saveVoice(ctx) {
  const { state, send, say, signOutCheck, failures } = ctx;
  const code = state.code;
  const key = state.radios.find((radio) => radio.checked)?.value;
  if (!key) {
    say("Choose a voice first.");
    return;
  }
  const signedOut = signOutCheck();
  const reloaded = choiceSince(ctx.counts);
  const answer = await send(`/languages/${code}/base-voice`, { key }, 204, "PUT").catch(failures.unanswered);
  if (!signedOut()) {
    voiceAnswered(ctx, { key, code }, answer, reloaded());
  }
}

function voiceAnswered(ctx, choice, answer, reloaded) {
  if (ctx.state.code !== choice.code) {
    lostChoice(ctx, choice, answer);
  } else if (reloaded) {
    answeredAfterReload(ctx, choice.key, answer);
  } else {
    chosen(ctx, choice.key, answer);
  }
}

export function wireVoice(ctx) {
  ctx.$("voice-form").addEventListener("submit", (event) => {
    event.preventDefault();
    return ctx.busy("voice-use", () => saveVoice(ctx));
  });
}

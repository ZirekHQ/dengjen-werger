// Pick by ear: finds a sound's symbol by listening to candidates from the chosen voice.
import { NO_MODULE, currentVoice } from "./volunteer-voice.js";

const PAGE = 5;
const START = { VOWEL: "a", CONSONANT: "t" };

/** The typed letter when eDeng knows it as a sound of the class, else a common sound of the class. */
function startOf(letter, soundClass, nearest) {
  const common = START[soundClass];
  try {
    // nearest answers nothing when the letter is not of the class of the one sound in the set.
    return letter && JSON.parse(nearest(letter, JSON.stringify([common]), 1)).length ? letter : common;
  } catch {
    return common;
  }
}

function candidateButton({ ctx }, text, label, press) {
  const button = ctx.create("button");
  Object.assign(button, { type: "button", textContent: text });
  button.setAttribute("aria-label", label);
  button.addEventListener("click", press);
  return button;
}

function candidate(picker, symbol) {
  const { ctx, audio, chose, consonant } = picker;
  const item = ctx.create("li");
  const name = ctx.create("span");
  name.textContent = symbol;
  item.append(
    name,
    candidateButton(picker, "Listen", `Listen to ${symbol}`, () => audio.speak([[symbol]], consonant)),
    candidateButton(picker, "This one", `This one: ${symbol}`, () => chose(symbol)),
  );
  return item;
}

function showPage(picker) {
  const { ctx, found, from } = picker;
  ctx.$("sound-candidates").replaceChildren(
    ...found.slice(from, from + PAGE).map((symbol) => candidate(picker, symbol)),
  );
  ctx.$("sound-none").hidden = !found.length;
}

function search({ ctx }, { nearest }, voice) {
  const letter = ctx.$("sound-letters").value.trim();
  const start = startOf(letter, ctx.$("sound-class").value, nearest);
  return JSON.parse(nearest(start, JSON.stringify(voice.soundSet), voice.soundSet.length));
}

async function pick(picker) {
  const { ctx } = picker;
  const signedOut = ctx.signOutCheck();
  const code = ctx.state.code;
  const module = await ctx.soundModule();
  if (!signedOut() && ctx.state.code === code) {
    offer(picker, module);
  }
}

function offer(picker, module) {
  const { ctx } = picker;
  const voice = currentVoice(ctx.state);
  if (!module.nearest || !voice) {
    const noVoice = ctx.state.unavailable
      ? "The chosen voice cannot be loaded now. Type the symbol yourself."
      : "Choose a base voice first, or type the symbol yourself.";
    ctx.say(module.nearest ? noVoice : `No sounds: ${NO_MODULE}`);
    return;
  }
  const consonant = ctx.$("sound-class").value === "CONSONANT";
  Object.assign(picker, { found: search(picker, module, voice), from: 0, consonant });
  showPage(picker);
  ctx.say(listed(picker.found.length));
}

// The buttons and the list stand in this order: "Pick the sound by ear", the list, "None of these".
function listed(found) {
  const count = Math.min(found, PAGE);
  const sounds = count === 1 ? "1 sound" : `${count} sounds`;
  return found
    ? `${sounds} listed below the button "Pick the sound by ear".`
    : "This voice has no such sound. Type the symbol yourself.";
}

function listedMore({ found, from }) {
  const last = Math.min(from + PAGE, found.length);
  const count = last - from;
  const sounds = count === 1 ? "1 more sound" : `${count} more sounds`;
  return `${sounds}, ${from + 1} to ${last} of ${found.length}, listed above the button "None of these".`;
}

function next(picker) {
  if (picker.from + PAGE >= picker.found.length) {
    picker.ctx.say("There are no more sounds. Type the symbol yourself, or change vowel or consonant.");
    return;
  }
  picker.from += PAGE;
  showPage(picker);
  picker.ctx.say(listedMore(picker));
}

export function createPicker(ctx, audio, chose) {
  const picker = { ctx, audio, chose, found: [], from: 0 };
  const reset = () => {
    Object.assign(picker, { found: [], from: 0 });
    showPage(picker);
  };
  ctx.$("sound-pick").addEventListener("click", () => ctx.busy("sound-pick", () => pick(picker)));
  ctx.$("sound-none").addEventListener("click", () => next(picker));
  ctx.$("sound-letters").addEventListener("input", reset);
  ctx.$("sound-class").addEventListener("input", reset);
  return { reset };
}

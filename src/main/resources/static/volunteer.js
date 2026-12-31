// The volunteer's page. It reads no browser global: app.js passes in everything it touches.
import { createEntries } from "./volunteer-entries.js";
import { acceptInvite, clearLink, forgetInvite, wireInvite } from "./volunteer-invite.js";
import { isolated } from "./volunteer-text.js";
import { choiceSince, clearVoices, currentVoice, reloadVoices, wireVoice } from "./volunteer-voice.js";

export { hasInvite, takeInvite } from "./volunteer-invite.js";

const languageKey = (account) => `werger.language.${account}`;
const STEPS = ["terms", "language", "voice"];
const RELOAD = " Reload the page to try again.";
const MODULE_NOTICE = "Listening to voices, sounds and spellings and checking your entries are not available: "
  + "the sound module did not load. Your entries can still be saved." + RELOAD;

// Puts news in front of what the page just said, so that neither is lost.
const sayBefore = ({ $, say }, news) => say(`${news} ${$("status").textContent}`.trim());

export const orderedLanguages = (languages) =>
  [...languages].sort((a, b) => Number(b.speaker) - Number(a.speaker) || a.name.localeCompare(b.name));

async function fetchJson({ api, failures }, path, what) {
  const response = await api(path);
  if (response.status === 204) {
    return { value: null };
  }
  if (!response.ok) {
    return { message: `${what}: ${await failures.problem(response)}.${RELOAD}` };
  }
  return { value: await response.json() };
}

/** One GET whose late, failed or stale answer gives nothing. */
async function load(ctx, path, what, isStale = () => false, tell = ctx.failures.sayProblem) {
  const signedOut = ctx.signOutCheck();
  const answer = await fetchJson(ctx, path, what).catch(ctx.failures.unanswered);
  if (signedOut() || isStale()) {
    return undefined;
  }
  if ("value" in answer) {
    ctx.failures.settle(what);
    return answer;
  }
  tell(what, answer, RELOAD);
  return undefined;
}

// aria-disabled rather than disabled, which would drop the focus.
function busyGuard($) {
  const busy = new Set();
  return async (id, work) => {
    if (busy.has(id)) {
      return;
    }
    busy.add(id);
    $(id).setAttribute("aria-disabled", "true");
    try {
      await work();
    } finally {
      busy.delete(id);
      $(id).setAttribute("aria-disabled", "false");
    }
  };
}

function sayNotSaved({ say, failures }, { rejected, unclear, error }, advice) {
  const unsure = "It is not clear if it was saved";
  if (rejected) {
    say(`Not saved: ${rejected}. ${advice}`.trim());
  } else if (unclear) {
    say(`${unsure}: ${unclear}. You can try again.`);
  } else {
    failures.sayUnsaved(error, "Not saved", unsure, " You can try again.");
  }
}

/** Shows one step of the first visit at a time, and the buttons that lead back to the others. */
function showStep({ $, state }, step) {
  for (const name of STEPS) {
    $(`${name}-step`).hidden = name !== step;
  }
  $("terms-change").hidden = !state.accepted || step === "terms";
  $("language-change").hidden = !state.accepted || step === "language";
  $("terms-close").hidden = !state.accepted;
  $("language-current").hidden = !state.code;
}

// For a step the volunteer asked for; a step shown on load takes no focus.
function goTo(ctx, step, from) {
  showStep(ctx, step);
  ctx.focusIfNotMoved(from, ctx.$(`${step}-legend`));
}

const stepAfterTerms = (state) => (state.code ? "voice" : "language");

function askCreditName($) {
  const wanted = $("credit").value !== "none";
  $("credit-name").hidden = !wanted;
  $("credit-text").required = wanted;
}

function fillTerms($, { sources, credit, creditText }) {
  $("sources").value = sources;
  $("credit").value = credit;
  $("credit-text").value = creditText ?? "";
  askCreditName($);
}

function typedTerms($) {
  const credit = $("credit").value;
  return { sources: $("sources").value, credit, creditText: credit === "none" ? null : $("credit-text").value };
}

async function saveTerms(ctx) {
  const signedOut = ctx.signOutCheck();
  const answer = await ctx.send("/volunteer/terms", typedTerms(ctx.$), 204, "PUT").catch(ctx.failures.unanswered);
  if (signedOut()) {
    return;
  }
  if (!answer.done) {
    ctx.sayNotSaved(answer, "Change the terms and save them again.");
    return;
  }
  ctx.state.accepted = true;
  ctx.termsAccepted();
  ctx.say("Terms saved.");
  goTo(ctx, stepAfterTerms(ctx.state), ctx.$("terms-step"));
}

function wireTerms(ctx) {
  const { $, state } = ctx;
  $("credit").addEventListener("change", () => askCreditName($));
  $("terms-form").addEventListener("submit", (event) => {
    event.preventDefault();
    return ctx.busy("terms-save", () => saveTerms(ctx));
  });
  $("terms-change").addEventListener("click", () => goTo(ctx, "terms", $("terms-change")));
  $("terms-close").addEventListener("click", () => goTo(ctx, stepAfterTerms(state), $("terms-step")));
}

const nameOf = (state, code) => state.languages.find((language) => language.code === code)?.name ?? code;

const tellListeners = ({ listeners, state }) => listeners.forEach((listener) => listener(state.code));

// The name is in the volunteer's script, which may run the other way than the page.
function showCurrent({ $, create, state }, code) {
  const name = create("bdi");
  name.setAttribute("dir", "auto");
  name.textContent = nameOf(state, code);
  $("language-current").replaceChildren("Your language: ", name, ` (${code})`);
}

function rememberLanguage(ctx, code) {
  const { $, state, storage, account } = ctx;
  state.code = code;
  showCurrent(ctx, code);
  $("language-choice").value = code;
  storage.setItem(languageKey(account()), code);
  tellListeners(ctx);
}

// `from` is the control the volunteer used, which the next step hides; a restored language has none.
async function chooseLanguage(ctx, code, from) {
  rememberLanguage(ctx, code);
  if (from) {
    goTo(ctx, "voice", from);
  }
  await reloadVoices(ctx);
}

function languageOption(create, { code, name, speaker }) {
  const option = create("option");
  option.value = code;
  option.setAttribute("dir", "auto");
  option.textContent = `${isolated(name)} (${code})${speaker ? ", you speak it" : ""}`;
  return option;
}

const speaks = (state) => Boolean(state.languages.find((language) => language.code === state.code)?.speaker);

function offerInvite({ $, state }) {
  $("invite").hidden = !speaks(state);
}

async function reloadLanguages({ $, state, create, load }, tell) {
  const answer = await load("/languages", "Languages not loaded", undefined, tell);
  if (answer) {
    state.languages = orderedLanguages(answer.value);
    listLanguages({ $, state, create });
    offerInvite({ $, state });
  }
  return Boolean(answer);
}

// Keeps the language that the volunteer is choosing in the list.
function listLanguages({ $, state, create }) {
  const chosen = $("language-choice").value;
  $("language-choice").replaceChildren(...state.languages.map((language) => languageOption(create, language)));
  const listed = state.languages.some((language) => language.code === chosen);
  $("language-choice").value = listed ? chosen : state.code ?? state.languages[0]?.code ?? "";
}

// A reload that follows a save or an invitation must not hide what is on show when its failure is told.
function refreshSpeaker(ctx) {
  return reloadLanguages(ctx, (what, answer, advice) => {
    const news = ctx.$("status").textContent;
    ctx.failures.sayProblem(what, answer, advice);
    sayBefore(ctx, news);
  });
}

// A field is cleared only while it still holds the added value: the volunteer may already type the next language.
function clearAdded($, { code, name }) {
  for (const [id, added] of [["new-code", code], ["new-name", name]]) {
    if ($(id).value.trim() === added) {
      $(id).value = "";
    }
  }
}

async function languageAdded(ctx, language, chosenSince) {
  const { code, name } = language;
  const signedOut = ctx.signOutCheck();
  if (await reloadLanguages(ctx)) {
    ctx.say(`Added ${isolated(name)}.`);
    clearAdded(ctx.$, language);
    // A volunteer who left the step or chose a language meanwhile keeps the language in use.
    if (!ctx.$("language-step").hidden && !chosenSince()) {
      await chooseLanguage(ctx, code, ctx.$("add-language-form"));
    }
  } else if (!signedOut()) {
    sayBefore(ctx, `Added ${isolated(name)}.`);
  }
}

async function addLanguage(ctx) {
  const language = { code: ctx.$("new-code").value.trim(), name: ctx.$("new-name").value.trim() };
  const signedOut = ctx.signOutCheck();
  const chosenSince = choiceSince(ctx.counts);
  const answer = await ctx.send("/languages", language, 201).catch(ctx.failures.unanswered);
  if (signedOut()) {
    return;
  }
  if (answer.done) {
    await languageAdded(ctx, language, chosenSince);
    return;
  }
  const taken = answer.code === "language-exists";
  ctx.sayNotSaved(answer, taken ? "Choose it in the list, or use another code." : "Change the fields and try again.");
}

function useLanguage(ctx) {
  const code = ctx.$("language-choice").value || ctx.state.languages[0]?.code;
  return code ? chooseLanguage(ctx, code, ctx.$("language-step")) : ctx.say("Add a language first.");
}

function wireLanguage(ctx) {
  const { $ } = ctx;
  $("language-form").addEventListener("submit", (event) => {
    event.preventDefault();
    return useLanguage(ctx);
  });
  $("add-language-form").addEventListener("submit", (event) => {
    event.preventDefault();
    return ctx.busy("language-add", () => addLanguage(ctx));
  });
  $("language-change").addEventListener("click", () => goTo(ctx, "language", $("language-change")));
}

const accepted = (state, code) => `Invitation accepted: you are now a speaker of ${isolated(nameOf(state, code))}.`;

async function restore(ctx, invited) {
  const { state, storage, account, say } = ctx;
  const code = invited ?? storage.getItem(languageKey(account()));
  const listed = state.languages.some((language) => language.code === code);
  const voices = listed ? chooseLanguage(ctx, code) : undefined;
  if (invited) {
    say(accepted(state, invited));
  }
  showStep(ctx, state.accepted ? stepAfterTerms(state) : "terms");
  await voices;
}

async function joinByInvitation(ctx) {
  const invited = await acceptInvite(ctx);
  if (invited) {
    ctx.storage.setItem(languageKey(ctx.account()), invited);
  }
  return invited;
}

async function firstVisit(ctx) {
  const signedOut = ctx.signOutCheck();
  const invited = await joinByInvitation(ctx);
  if (signedOut()) {
    return;
  }
  const terms = await ctx.load("/volunteer/terms", "Terms not loaded");
  if (!terms || !await refreshSpeaker(ctx)) {
    // The token is gone, so no reload would say this again.
    if (invited && !signedOut()) {
      sayBefore(ctx, accepted(ctx.state, invited));
    }
    return;
  }
  ctx.state.accepted = terms.value !== null;
  if (ctx.state.accepted) {
    fillTerms(ctx.$, terms.value);
  }
  await restore(ctx, invited);
}

/** Loads eDeng's module once; a failed download leaves the rest of the page working. */
function soundModuleOf({ loadModule, failures }) {
  let loading;
  return () => {
    loading ??= loadModule().catch((error) => {
      failures.unanswered(error);
      return {};
    });
    return loading;
  };
}

async function checkModule(ctx) {
  const signedOut = ctx.signOutCheck();
  const module = await ctx.soundModule();
  if (module.map_to) {
    ctx.$("said-filled").hidden = false;
  } else if (!signedOut()) {
    ctx.$("module-missing").textContent = MODULE_NOTICE;
    ctx.$("module-missing").hidden = false;
    ctx.say(`${ctx.$("status").textContent} ${MODULE_NOTICE}`.trim());
  }
}

const freshState = () => ({
  accepted: false, languages: [], voices: [], radios: [], visit: new Map(), code: undefined, selected: undefined,
  stored: undefined,
});

function contextOf(deps) {
  const ctx = {
    ...deps,
    state: freshState(),
    counts: { listens: 0, voiceLoads: 0, recounts: 0 },
    listeners: [],
    busy: busyGuard(deps.$),
    soundModule: soundModuleOf(deps),
    speaker: () => speaks(ctx.state),
    refreshSpeaker: () => refreshSpeaker(ctx),
    load: (path, what, isStale, tell) => load(ctx, path, what, isStale, tell),
    sayNotSaved: (answer, advice) => sayNotSaved(ctx, answer, advice),
  };
  return ctx;
}

// Empties everything the signed-out volunteer typed or was shown.
function reset(ctx) {
  const { $ } = ctx;
  Object.assign(ctx.state, freshState());
  showStep(ctx, undefined);
  clearVoices(ctx);
  fillTerms($, { sources: "", credit: "named" });
  $("language-choice").replaceChildren();
  $("new-code").value = $("new-name").value = "";
  $("language-current").textContent = "";
  $("module-missing").hidden = true;
  tellListeners(ctx);
}

function forgetAccount({ storage, account }) {
  forgetInvite(storage);
  storage.removeItem(languageKey(account()));
}

// A link belongs to the language it was made for.
function wireInvitations(ctx) {
  wireInvite(ctx);
  ctx.listeners.push(() => {
    clearLink(ctx);
    offerInvite(ctx);
  });
}

function wireEntries(ctx) {
  const entries = createEntries(ctx);
  ctx.listeners.push(entries.open);
  ctx.voiceChanged = entries.voiceChanged;
  ctx.termsAccepted = entries.termsAccepted;
}

/**
 * The volunteer's part of the signed-in page.
 *
 * `deps`: `$`, `create`, `api`, `send`, `say`, `play`, `plays`, `signOutCheck`, `focusIfNotMoved`, `focused`, `delay`,
 * `isMaintainer`, `storage`, `account`, `clipboard`, `loadModule` and `failures` (`unanswered`, `problem`,
 * `problemBody`, `explain`, `reason`, `sayProblem`, `sayUnsaved`).
 */
export function createVolunteer(deps) {
  const ctx = contextOf(deps);
  wireEntries(ctx);
  wireInvitations(ctx);
  wireTerms(ctx);
  wireLanguage(ctx);
  wireVoice(ctx);
  askCreditName(ctx.$);
  return {
    open: () => Promise.all([checkModule(ctx), firstVisit(ctx)]),
    reset: () => reset(ctx),
    forgetInvite: () => forgetInvite(ctx.storage),
    forgetAccount: () => forgetAccount(ctx),
    language: () => ctx.state.code,
    voice: () => currentVoice(ctx.state),
    soundModule: ctx.soundModule,
    onLanguageChange: (listener) => ctx.listeners.push(listener),
  };
}

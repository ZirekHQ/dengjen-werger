// Signs in through Supabase Auth's REST endpoints directly, so the page loads no third-party script.
import { createVolunteer, hasInvite, takeInvite } from "./volunteer.js";

const STORE = "werger.session";
const $ = (id) => document.getElementById(id);
// The server writes both into the page. Its Content Security Policy allows requests to this server and to the
// Supabase project only.
const setting = (name) => document.querySelector(`meta[name="${name}"]`)?.content;
const config = { supabaseUrl: setting("supabase-url"), publishableKey: setting("supabase-publishable-key") };
let fix;
let sentences = [];
let current = 0;
const SIGNED_IN = [
  "language", "sounds", "spelling", "review-entries", "listen", "suggest", "review", "account", "who", "sign-out",
];

// Failed saves and loads stay readable after a later message replaces them in the live region.
const kept = new Map();

const drawn = new Map();

function addLine(key) {
  const line = document.createElement("li");
  line.setAttribute("dir", "auto");
  $("notices").append(line);
  drawn.set(key, line);
  return line;
}

// A line stays the same element while its message holds, so that nothing is inserted twice.
function drawLine(key, text) {
  const line = drawn.get(key) ?? addLine(key);
  if (line.textContent !== text) {
    line.textContent = text;
  }
}

function showKept() {
  const shown = $("status").textContent;
  const wanted = new Map([...kept].filter(([, text]) => !shown.includes(text)));
  for (const [key, line] of drawn) {
    if (!wanted.has(key)) {
      line.remove();
      drawn.delete(key);
    }
  }
  wanted.forEach((text, key) => drawLine(key, text));
  $("notices").hidden = !wanted.size;
}

function keep(key, text) {
  kept.set(key, text);
  showKept();
}

function settle(key) {
  if (kept.delete(key)) {
    showKept();
  }
}

function say(message) {
  $("status").textContent = message;
  showKept();
}

function saved() {
  try {
    const session = JSON.parse(localStorage.getItem(STORE));
    return session?.account ? session : null;
  } catch {
    return null;
  }
}

// Tokens are JWTs or opaque base64url strings; anything else is not a session from Supabase and is never stored.
const TOKEN = /^[\w-]+(?:\.[\w-]+){0,2}$/;

function token(value) {
  if (typeof value !== "string" || value.length > 8192 || !TOKEN.test(value)) {
    throw new Error("not a Supabase session");
  }
  return value;
}

const ACCOUNT = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;

function save(session) {
  const lifetime = Number.parseInt(session.expires_in, 10);
  const id = ACCOUNT.exec(session.user?.id)?.[0];
  if (!Number.isSafeInteger(lifetime) || lifetime <= 0 || !id) {
    throw new Error("not a Supabase session");
  }
  localStorage.setItem(STORE, JSON.stringify({
    account: id,
    accessToken: token(session.access_token),
    refreshToken: token(session.refresh_token),
    expiresAt: Date.now() + lifetime * 1000,
  }));
}

// A magic link or Google sign-in returns the session in the URL fragment. Anyone can craft a fragment, so the page
// stores nothing from it: it trades the refresh token for a session Supabase itself issues, and stores that.
async function takeSessionFromUrl() {
  const fragment = new URLSearchParams(location.hash.slice(1));
  const refreshToken = fragment.get("refresh_token");
  const failure = fragment.get("error_description");
  if (!refreshToken && !failure) {
    return;
  }
  history.replaceState(null, "", location.pathname);
  if (failure) {
    // Anyone can write the address, so none of its text is shown.
    say("Sign-in failed. Sign in again.");
    return;
  }
  try {
    save(await auth("token?grant_type=refresh_token", { refresh_token: refreshToken }));
  } catch (error) {
    const unchecked = error instanceof TypeError || error instanceof SyntaxError ||
      (error instanceof AuthError && !isRefusal(error));
    if (unchecked) {
      sayFailure("Sign-in failed", error, " Sign in again.");
    } else {
      say("Sign-in failed: the link did not carry a valid session.");
    }
  }
}

class AuthError extends Error {
  constructor(status) {
    super(`Supabase answered ${status}`);
    this.status = status;
  }
}

// Supabase answers 400 for a refresh token it will not accept. Other statuses say nothing about the token.
const isRefusal = (error) => error instanceof AuthError && error.status === 400;

async function auth(path, body) {
  const response = await fetch(`${config.supabaseUrl}/auth/v1/${path}`, {
    method: "POST",
    headers: { apikey: config.publishableKey, "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  if (!response.ok) {
    throw new AuthError(response.status);
  }
  return response.status === 204 ? null : response.json();
}

// The volunteer's request never left the page. A renewal request before it may have.
class NotSent extends Error {}
class NotRenewed extends NotSent {}
class AccountChanged extends NotSent {}
const unsent = (error) => error instanceof NotSent;

// All tabs share one saved session, so a sign-in in another tab can replace the account this tab shows.
let account;

function currentToken() {
  const session = saved();
  if (!session) {
    // The visible sign-in form means this tab has already said why.
    if ($("sign-in").hidden) {
      say("You are signed out. Sign in again.");
    }
    return null;
  }
  if (session.account !== account) {
    throw new AccountChanged();
  }
  return session.accessToken;
}

// Another tab may have replaced the session being renewed, so both functions compare before they write.
const isStillSaved = (refreshToken) => saved()?.refreshToken === refreshToken;

function forgetIfRefused(error, refreshToken) {
  // The status only: a parse error or an answer body can quote a token.
  if (error instanceof AuthError) {
    console.error(`Session renewal failed with status ${error.status}`);
  }
  if (!isStillSaved(refreshToken)) {
    return false;
  }
  if (!isRefusal(error)) {
    throw new NotRenewed("Session not renewed", { cause: error });
  }
  localStorage.removeItem(STORE);
  say("Your session could not be renewed. Sign in again.");
  return true;
}

async function renew(refreshToken) {
  try {
    const session = await auth("token?grant_type=refresh_token", { refresh_token: refreshToken });
    if (isStillSaved(refreshToken)) {
      save(session);
    }
  } catch (error) {
    if (forgetIfRefused(error, refreshToken)) {
      return null;
    }
  }
  return currentToken();
}

let renewal;

async function accessToken() {
  const session = saved();
  if (!session || session.account !== account || session.expiresAt - Date.now() > 60_000) {
    return currentToken();
  }
  renewal ??= renew(session.refreshToken).finally(() => {
    renewal = undefined;
  });
  return renewal;
}

class SignedOut extends Error {}
// The session was gone before the request left.
class SignedOutUnsent extends SignedOut {}

async function api(path, init = {}) {
  const token = await accessToken();
  if (!token) {
    showSignIn();
    throw new SignedOutUnsent();
  }
  const headers = { ...init.headers, Authorization: `Bearer ${token}` };
  if (init.body) {
    headers["Content-Type"] = "application/json";
  }
  const response = await fetch(path, { ...init, headers });
  if (response.status === 401) {
    await dropRefusedSession(response, token);
  }
  return response;
}

// Returns only when another tab has saved a different session, which the refusal says nothing about.
async function dropRefusedSession(response, token) {
  // A clone, so that the caller can still read the reason when the session stays.
  const { detail } = await problemBody(response.clone());
  const savedToken = saved()?.accessToken;
  if (savedToken && savedToken !== token) {
    return;
  }
  // The visible sign-in form means this tab has already said why.
  const told = !$("sign-in").hidden;
  showSignIn();
  if (savedToken) {
    localStorage.removeItem(STORE);
    const why = detail ? `: ${detail}` : ". Sign in again";
    say(`Werger no longer accepts your sign-in${why}.`);
  } else if (!told) {
    say("You are signed out. Sign in again.");
  }
  throw new SignedOut();
}

async function problemBody(response) {
  try {
    return (await response.json()) ?? {};
  } catch {
    return {};
  }
}

const explain = (body, status) => body.detail ?? `the server answered ${status}`;

const problem = async (response) => explain(await problemBody(response), response.status);

// Turns a request that got no usable answer into a value. Callers catch only the request, never the rendering.
function unanswered(error) {
  if (!(error instanceof SignedOut || error instanceof NotSent)) {
    console.error(error);
  }
  return { error };
}

function reason(error) {
  if (error instanceof NotRenewed) {
    return `your session could not be renewed, because ${reason(error.cause)}`;
  }
  if (error instanceof AccountChanged) {
    return "another account signed in on this browser";
  }
  if (error instanceof AuthError) {
    return `the server answered ${error.status}`;
  }
  return error instanceof TypeError ? "the server could not be reached" : "the page could not read the answer";
}

function nextStep(error) {
  if (error instanceof AccountChanged) {
    return " Reload the page.";
  }
  return error instanceof NotRenewed ? " Try again." : "";
}

// A signed-out volunteer has already been told why.
const failureText = (what, error, advice = nextStep(error)) =>
  (error instanceof SignedOut ? undefined : `${what}: ${reason(error)}.${advice}`);

function sayFailure(what, error, advice) {
  const text = failureText(what, error, advice);
  if (text) {
    say(text);
  }
}

// Every problem but that of an audio names a list, which stays on record until it loads.
function sayProblem(what, { message, error }, advice) {
  const text = message ?? failureText(what, error, advice);
  if (!text) {
    return;
  }
  say(text);
  if (what !== "No audio") {
    keep(what, text);
  }
}

// `elsewhere`: the caller says where to try again. A plain "Try again." is then left out,
// but only for an answer whose session was not renewed (`NotRenewed`).
function sayUnsaved(error, notSent, unclear, advice, elsewhere) {
  if (error instanceof NotSent) {
    sayFailure(notSent, error, elsewhere && error instanceof NotRenewed ? "" : undefined);
  } else {
    sayFailure(unclear, error, advice);
  }
}

let signOuts = 0;

// Returns a check that is true once the sign-in form has come back. A late answer must not change the page then.
function signOutCheck() {
  const before = signOuts;
  return () => signOuts !== before;
}

function showSignIn() {
  signOuts += 1;
  const shown = [...SIGNED_IN, "hand-rules"];
  const losesFocus = shown.some((id) => $(id).contains(document.activeElement));
  for (const id of shown) {
    $(id).hidden = true;
  }
  $("sign-in").hidden = false;
  askToDelete(false);
  volunteer.reset();
  kept.clear();
  showKept();
  stopAudio();
  if (losesFocus) {
    $("email").focus();
  }
}

// Audio fetched for one account must not go on playing for whoever uses the page next.
function stopAudio() {
  const player = $("player");
  player.pause();
  if (player.src) {
    URL.revokeObjectURL(player.src);
    player.removeAttribute("src");
    player.load();
  }
}

function askToDelete(asking) {
  $("delete-confirm").hidden = !asking;
  $("delete-start").hidden = asking;
}

async function fetchAccount() {
  const response = await api("/me");
  // api() returns a 401 only when another tab has replaced the refused session.
  if (response.status === 401) {
    return { message: "Your sign-in changed in another tab. Reload the page." };
  }
  if (!response.ok) {
    return refusedAccount(response);
  }
  return { me: await response.json() };
}

async function refusedAccount(response) {
  const body = await problemBody(response);
  if (response.status === 403 && body.detail === "account suspended") {
    return { suspended: true };
  }
  return { message: `Sign-in check failed: ${explain(body, response.status)}.`, offerSignIn: true };
}

// The server still lets a suspended person delete the account, and nothing else.
function showSuspended() {
  for (const id of ["account", "sign-out"]) {
    $(id).hidden = false;
  }
  $("sign-in").hidden = true;
  say("This account is suspended.");
}

async function showSignedIn() {
  const answer = await fetchAccount().catch(unanswered);
  if (answer.me) {
    await showAccount(answer.me);
  } else if (answer.suspended) {
    showSuspended();
  } else {
    showUnchecked(answer);
  }
}

function showUnchecked(answer) {
  if (answer.message) {
    say(answer.message);
    if (answer.offerSignIn) {
      showSignIn();
    }
  } else if (answer.error instanceof NotRenewed) {
    say(`Your session could not be renewed: ${reason(answer.error.cause)}. Reload the page to try again.`);
    $("sign-out").hidden = false;
  } else {
    sayFailure("Sign-in check failed", answer.error);
    showSignIn();
  }
}

let role;

async function showAccount(me) {
  role = me.role;
  $("who").textContent = `Signed in as a ${me.role}.`;
  for (const id of SIGNED_IN) {
    $(id).hidden = false;
  }
  $("sign-in").hidden = true;
  const loads = [volunteer.open(), loadSentences()];
  if (me.role === "maintainer") {
    $("hand-rules").hidden = false;
    loads.push(loadHandRules());
  }
  await Promise.all(loads);
}

async function fetchAudio(path, init) {
  const response = await api(path, init);
  if (!response.ok) {
    return { message: `No audio: ${await problem(response)}.`, status: response.status };
  }
  return { audio: await response.blob() };
}

let playRequests = 0;

// Plays audio the API returns, or says why there is none.
// isStale says whether the page moved on while the audio loaded, so old audio is never played over a new sentence.
async function play(path, init, isStale = () => false, refused = () => {}) {
  const request = ++playRequests;
  const signedOut = signOutCheck();
  const answer = await fetchAudio(path, init).catch(unanswered);
  if (request !== playRequests || signedOut() || isStale()) {
    return false;
  }
  if (!answer.audio) {
    sayProblem("No audio", answer);
    refused(answer.status);
    return false;
  }
  const player = $("player");
  URL.revokeObjectURL(player.src);
  player.src = URL.createObjectURL(answer.audio);
  try {
    await player.play();
  } catch {
    if (!signedOut()) {
      say("The audio could not start; use the player's play button.");
    }
    return false;
  }
  return true;
}

async function fetchSentences() {
  const response = await api("/listening/sentences");
  if (!response.ok) {
    return { message: `Sentences not loaded: ${await problem(response)}.` };
  }
  return { loaded: await response.json() };
}

// The page's own words in the sentence's place are English.
function showInPlaceOfSentence(message) {
  $("sentence").removeAttribute("lang");
  $("sentence").textContent = message;
}

function showNoSentences() {
  sentences = [];
  for (const id of ["play", "right", "wrong"]) {
    $(id).disabled = true;
  }
  $("sentence-count").textContent = "";
  showInPlaceOfSentence("The test sentences could not be loaded.");
  $("retry").hidden = false;
}

async function loadSentences() {
  const signedOut = signOutCheck();
  const answer = await fetchSentences().catch(unanswered);
  if (signedOut()) {
    return false;
  }
  if ("loaded" in answer) {
    $("retry").hidden = true;
    settle("Sentences not loaded");
    sentences = answer.loaded;
    current = 0;
    showSentence();
    return true;
  }
  showNoSentences();
  sayProblem("Sentences not loaded", answer);
  return false;
}

// The retry button is hidden after a success, so the focus and a message go to the sentence.
$("retry").addEventListener("click", async () => {
  say("");
  if (await loadSentences()) {
    focusIfNotMoved($("retry"), $("sentence"));
    say("Sentences loaded.");
  }
});

// A browser gives the focus to body when the focused control is hidden.
function focusIfNotMoved(from, to) {
  const focused = document.activeElement;
  if (!focused || focused === document.body || from.contains(focused)) {
    to.setAttribute("tabindex", "-1");
    to.focus();
  }
}

function showSentence() {
  $("words").hidden = true;
  const sentence = sentences[current];
  const done = !sentence;
  for (const id of ["play", "right", "wrong"]) {
    $(id).disabled = done;
  }
  if (done) {
    showInPlaceOfSentence("You have heard every test sentence. Thank you.");
  } else {
    $("sentence").setAttribute("lang", "ku");
    $("sentence").textContent = sentence.text;
  }
  $("sentence-count").textContent = done ? "" : `Sentence ${current + 1} of ${sentences.length}`;
}

$("play").addEventListener("click", async () => {
  const playing = current;
  say("Loading the sentence.");
  const path = `/listening/sentences/${sentences[playing].index}/audio`;
  // A message that arrived while the audio loaded stays.
  if (await play(path, {}, () => current !== playing) && $("status").textContent === "Loading the sentence.") {
    say("");
  }
});

$("right").addEventListener("click", () => {
  current += 1;
  showSentence();
  say(sentences[current] ? "Next sentence." : "That was the last sentence.");
  $("sentence").setAttribute("tabindex", "-1");
  $("sentence").focus();
});

$("wrong").addEventListener("click", () => {
  const buttons = $("word-buttons");
  buttons.replaceChildren();
  const words = sentences[current].text.match(/[\p{L}\p{N}]+/gu) ?? [];
  for (const word of words) {
    const button = document.createElement("button");
    button.type = "button";
    button.textContent = word;
    button.addEventListener("click", () => {
      $("written").value = word;
      $("say").value = "";
      say(`Now type how ${word} should sound.`);
      $("say").focus();
    });
    buttons.append(button, " ");
  }
  $("words").hidden = false;
  buttons.querySelector("button")?.focus();
});

async function preview(text, isStale) {
  say("");
  await play("/listening/preview", { method: "POST", body: JSON.stringify({ text }) }, isStale);
}

$("hear-say").addEventListener("click", () => {
  const text = $("say").value.trim();
  if (text.startsWith("/")) {
    say("Phonemes cannot be played yet; type a respelling to hear it.");
    return;
  }
  preview(text);
});

// Rises when a suggestion is fetched or a review is sent, even one that fails; either makes earlier audio stale.
let suggestionsLeft = 0;

$("hear-fix").addEventListener("click", () => {
  const leftBefore = suggestionsLeft;
  return preview(fix.say, () => suggestionsLeft !== leftBefore);
});

$("email-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const redirect = encodeURIComponent(location.origin + location.pathname);
  try {
    await auth(`otp?redirect_to=${redirect}`, { email: $("email").value, create_user: true });
    say("Check your email for the sign-in link.");
  } catch (error) {
    say(`Could not send the link: ${error.message}`);
  }
});

$("google").addEventListener("click", () => {
  const redirect = encodeURIComponent(location.origin + location.pathname);
  location.assign(`${config.supabaseUrl}/auth/v1/authorize?provider=google&redirect_to=${redirect}`);
});

$("sign-out").addEventListener("click", () => {
  const session = saved();
  if (session && session.account !== account) {
    sayFailure("Not signed out", new AccountChanged());
    return;
  }
  localStorage.removeItem(STORE);
  volunteer.forgetInvite();
  showSignIn();
  say("Signed out.");
  $("email").focus();
});

// A 4xx answer is a definite rejection. After a server error the change may or may not be saved.
async function send(path, body, accepted, method = "POST") {
  const response = await api(path, { method, body: JSON.stringify(body) });
  if (response.status === accepted) {
    return { done: true };
  }
  const refusal = await problemBody(response);
  if (refusal.error === "already-decided") {
    return { decided: true };
  }
  const why = explain(refusal, response.status);
  return response.status < 500
    ? { rejected: why, status: response.status, code: refusal.error, field: refusal.field }
    : { unclear: why, code: refusal.error };
}

const typedSuggestion = () => ({
  language: "kmr",
  written: $("written").value,
  say: $("say").value,
  note: $("note").value || null,
});

async function sendSuggestion(form) {
  const suggestion = typedSuggestion();
  const signedOut = signOutCheck();
  const answer = await send("/pronunciation-fixes", suggestion, 201).catch(unanswered);
  if (signedOut()) {
    return;
  }
  if (answer.done) {
    say("Thank you. Another speaker will review your suggestion.");
    // Text typed while the request ran must stay.
    if (JSON.stringify(typedSuggestion()) === JSON.stringify(suggestion)) {
      form.reset();
      $("written").focus();
    }
  } else if (answer.rejected) {
    say(`Not sent: ${answer.rejected}.`);
  } else if (answer.unclear) {
    say(`It is not clear if your suggestion was saved: ${answer.unclear}. You can send it again.`);
  } else {
    sayUnsaved(answer.error, "Not sent", "It is not clear if your suggestion was saved", " You can send it again.");
  }
}

let sending = false;

// aria-disabled rather than disabled, which would drop the focus.
function setSending(busy) {
  sending = busy;
  $("send").setAttribute("aria-disabled", String(busy));
}

$("suggest-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  if (sending) {
    return;
  }
  setSending(true);
  try {
    await sendSuggestion(event.target);
  } finally {
    setSending(false);
  }
});

let ruleButtons = [];

function ruleText({ language, kind, letters, sounds, symbol, soundClass, exampleWord, exampleWritten }) {
  const isSound = kind === "sound";
  const rule = isSound ? `${soundClass.toLowerCase()} ${symbol}` : `${letters} -> ${sounds.join(" ")}`;
  const example = isSound ? exampleWord : exampleWritten;
  return example ? `${language}: ${rule} (${example})` : `${language}: ${rule}`;
}

function dropRule(item, button) {
  const at = ruleButtons.indexOf(button);
  if (at < 0) {
    return;
  }
  const holdsFocus = item.contains(document.activeElement);
  ruleButtons.splice(at, 1);
  item.remove();
  $("hand-rules-empty").hidden = ruleButtons.length > 0;
  if (holdsFocus) {
    (ruleButtons[at] ?? ruleButtons[at - 1] ?? $("hand-rules-heading")).focus();
  }
}

async function confirmRule(id, text, item, button) {
  const answer = await send(`/hand-rules/${id}/confirm`, undefined, 204).catch(unanswered);
  // Signing out hides the section, and a late answer must not change the page.
  if ($("hand-rules").hidden) {
    return;
  }
  if (answer.done) {
    say(`Confirmed: ${text}.`);
    dropRule(item, button);
  } else if (ruleButtons.includes(button)) {
    // An unlisted rule is already confirmed, so a late failure must not replace that message.
    if (answer.status === 404) {
      say(`${text} is no longer on the list.`);
      dropRule(item, button);
    } else {
      sayUnconfirmed(answer);
    }
  }
}

function sayUnconfirmed({ rejected, unclear, error }) {
  const unsure = "It is not clear if the confirmation was saved";
  if (rejected) {
    say(`Not confirmed: ${rejected}.`);
  } else if (unclear) {
    say(`${unsure}: ${unclear}. You can try again.`);
  } else {
    sayUnsaved(error, "Not confirmed", unsure, " You can try again.");
  }
}

function ruleLine(rule) {
  const item = document.createElement("li");
  const line = document.createElement("span");
  const button = document.createElement("button");
  const text = ruleText(rule);
  line.textContent = `${text} `;
  line.setAttribute("dir", "auto");
  button.type = "button";
  button.textContent = "Added by hand";
  button.setAttribute("aria-label", `Added by hand: ${text}`);
  button.addEventListener("click", () => confirmRule(rule.id, text, item, button));
  item.append(line, button);
  return { item, button };
}

function showHandRules(rules) {
  const lines = rules.map(ruleLine);
  ruleButtons = lines.map(({ button }) => button);
  $("hand-rules-list").append(...lines.map(({ item }) => item));
  $("hand-rules-empty").hidden = lines.length > 0;
}

async function fetchHandRules() {
  const response = await api("/hand-rules");
  if (!response.ok) {
    return { message: `Rules not loaded: ${await problem(response)}.` };
  }
  return { rules: await response.json() };
}

async function loadHandRules() {
  const answer = await fetchHandRules().catch(unanswered);
  if ($("hand-rules").hidden) {
    return;
  }
  if (answer.rules) {
    showHandRules(answer.rules);
  } else {
    sayProblem("Rules not loaded", answer);
  }
}

async function fetchSuggestion() {
  const response = await api("/pronunciation-fixes/next");
  if (response.status === 204) {
    return { message: "Nothing is waiting for review right now." };
  }
  if (!response.ok) {
    return { message: `No suggestion: ${await problem(response)}.` };
  }
  return { suggestion: await response.json() };
}

function showSuggestion(suggestion) {
  fix = suggestion;
  $("fix-written").textContent = fix.written;
  $("fix-say").textContent = fix.sayKind === "phonemes" ? `/${fix.say}/ (IPA)` : fix.say;
  if (fix.sayKind === "phonemes") {
    $("fix-say").removeAttribute("lang");
  } else {
    $("fix-say").setAttribute("lang", "ku");
  }
  $("fix-note").textContent = fix.note ?? "None";
  $("hear-fix").hidden = fix.sayKind === "phonemes";
  $("comment").value = "";
  $("fix").hidden = false;
  say(`Suggestion for ${fix.written}.`);
  $("fix-written").closest("dl").setAttribute("tabindex", "-1");
  $("fix-written").closest("dl").focus();
}

// isStale says whether a newer request replaced this one, so a late answer never changes the page.
async function nextSuggestion(isStale) {
  suggestionsLeft += 1;
  $("fix").hidden = true;
  const signedOut = signOutCheck();
  const answer = await fetchSuggestion().catch(unanswered);
  if (signedOut() || isStale()) {
    return;
  }
  if (answer.suggestion) {
    showSuggestion(answer.suggestion);
  } else if (answer.message) {
    say(answer.message);
  } else {
    sayFailure("No suggestion", answer.error);
  }
}

let asked = 0;
$("next").addEventListener("click", () => {
  asked += 1;
  const mine = asked;
  return nextSuggestion(() => asked !== mine);
});

const reviewNotSaved = (word) => `Your review of ${word} was not saved`;
const reviewUnclear = (word) => `It is not clear if your review of ${word} was saved`;

function sayDecision({ done, decided, rejected }, word, open) {
  if (done) {
    const review = open ? "your review" : `your review of ${word}`;
    say(`Thank you, ${review} is saved.`);
  } else if (decided) {
    const subject = open ? "This suggestion" : `The suggestion for ${word}`;
    say(`${subject} is already decided. If you tried before, your review may be the one that was saved.`);
  } else {
    say(`${reviewNotSaved(word)}: ${rejected}.`);
  }
}

// Gives no retry advice once the reviewed suggestion is closed, because the buttons now act on another one.
function sayNoDecision({ unclear, error }, word, open) {
  const retry = open ? " You can try again." : "";
  if (unclear) {
    say(`${reviewUnclear(word)}: ${unclear}.${retry}`);
  } else {
    sayUnsaved(error, reviewNotSaved(word), reviewUnclear(word), retry, !open);
  }
}

// The status holds this text too, so the page does not show the same review twice.
function unsavedReview(word, { rejected, unclear, error }) {
  if (rejected) {
    return `${reviewNotSaved(word)}: ${rejected}.`;
  }
  if (unclear) {
    return `${reviewUnclear(word)}: ${unclear}.`;
  }
  return failureText((error instanceof NotSent ? reviewNotSaved : reviewUnclear)(word), error, "");
}

// The next suggestion's message replaces the live one, so a review that may be lost is also kept by its word.
function recordReview({ id, written }, answer) {
  const key = `review ${id}`;
  if (answer.done || answer.decided) {
    settle(key);
    return;
  }
  const text = unsavedReview(written, answer);
  if (text) {
    keep(key, text);
  }
}

// The shown suggestions whose review has ended. A late failed answer to a second press must not undo it.
const ended = new WeakSet();

async function decide(verdict) {
  suggestionsLeft += 1;
  const asked = fix;
  const review = { verdict, comment: $("comment").value || null };
  const signedOut = signOutCheck();
  const answer = await send(`/pronunciation-fixes/${asked.id}/review`, review, 204).catch(unanswered);
  if (signedOut() || (ended.has(asked) && !answer.done)) {
    return;
  }
  if (answer.done || answer.decided) {
    ended.add(asked);
  }
  const open = fix.id === asked.id && !$("fix").hidden;
  recordReview(asked, answer);
  if (!(answer.done || answer.decided || answer.rejected)) {
    sayNoDecision(answer, asked.written, open);
    return;
  }
  sayDecision(answer, asked.written, open);
  if (open) {
    $("fix").hidden = true;
    $("next").focus();
  }
}

$("approve").addEventListener("click", () => decide("APPROVED"));
$("reject").addEventListener("click", () => decide("REJECTED"));

$("delete-start").addEventListener("click", () => {
  askToDelete(true);
  $("delete-cancel").focus();
});

let deleting = false;

// aria-disabled rather than disabled, which would drop the focus.
function setDeleting(busy) {
  deleting = busy;
  for (const id of ["delete-yes", "delete-cancel"]) {
    $(id).setAttribute("aria-disabled", String(busy));
  }
}

$("delete-cancel").addEventListener("click", () => {
  if (deleting) {
    return;
  }
  askToDelete(false);
  $("delete-start").focus();
});

async function requestDeletion() {
  const response = await api("/me", { method: "DELETE" });
  if (response.status === 204 || response.status === 202) {
    return { done: true, waiting: response.status === 202 };
  }
  const why = await problem(response);
  // A 401 gets here only after another tab replaced the session. An earlier request may have deleted the account,
  // so the outcome is unknown.
  const refused = response.status >= 400 && response.status < 500 && response.status !== 401;
  return refused ? { rejected: why } : { unclear: why };
}

async function deleteAccount() {
  const answer = await requestDeletion().catch(unanswered);
  const unsure = "It is not clear if your account was deleted";
  // A reload shows the account saved now, or only the sign-in form.
  const gone = saved()?.account !== account;
  // A sign-in to a deleted account is refused (401) while its Supabase record exists. Once that record
  // is gone, the sign-in creates a new account, so the advice deletes whatever the sign-in finds.
  const check = gone
    ? " To make sure, sign in to the account you tried to delete. If Werger says it belongs to a deleted account,"
      + " it is deleted. If you can sign in, delete it again."
    : " Reload the page to check.";
  if (answer.done) {
    // Another tab may have signed in another account while the request ran.
    if (saved()?.account === account) {
      localStorage.removeItem(STORE);
    }
    volunteer.forgetAccount();
    showSignIn();
    say(answer.waiting
      ? "Your account is deleted. Your sign-in record is not removed yet. Werger keeps trying."
      : "Your account and your sign-in record are deleted.");
    $("email").focus();
  } else if (answer.rejected) {
    say(`Your account was not deleted: ${answer.rejected}.`);
  } else if (answer.unclear) {
    say(`${unsure}: ${answer.unclear}.${check}`);
  } else if (answer.error instanceof SignedOutUnsent) {
    // "Signed out." alone would leave the volunteer to think the account is gone.
    say("This request to delete your account was not sent, because you are signed out. "
      + "Sign in again to delete the account. "
      + "If Werger then refuses the sign-in because the account is deleted, an earlier request deleted it.");
    $("email").focus();
  } else {
    sayUnsaved(answer.error, "Your account was not deleted", unsure, check);
    if (answer.error instanceof SignedOut) {
      $("email").focus();
    }
  }
}

$("delete-yes").addEventListener("click", async () => {
  if (deleting) {
    return;
  }
  setDeleting(true);
  say("Deleting your account.");
  try {
    await deleteAccount();
  } finally {
    setDeleting(false);
  }
});

async function loadModule() {
  const edeng = await import("./vendor/edeng_wasm.js");
  await edeng.default();
  return edeng;
}

const volunteer = createVolunteer({
  $,
  create: (tag) => document.createElement(tag),
  api,
  send,
  say,
  play,
  plays: () => playRequests,
  signOutCheck,
  focusIfNotMoved,
  focused: () => document.activeElement,
  delay: () => new Promise((done) => setTimeout(done, 400)),
  isMaintainer: () => role === "maintainer",
  loadModule,
  storage: localStorage,
  account: () => account,
  clipboard: navigator.clipboard,
  failures: {unanswered, problem, problemBody, explain, reason, sayProblem, sayUnsaved, settle, unsent },
});

async function openSession() {
  takeInvite({ location, history, storage: localStorage, say });
  await takeSessionFromUrl();
  const session = saved();
  if (session) {
    account = session.account;
    await showSignedIn();
  } else {
    showSignIn();
    if (hasInvite(localStorage) && !$("status").textContent) {
      say("Sign in to accept your invitation.");
    }
  }
}

if (config.supabaseUrl && config.publishableKey) {
  await openSession();
} else {
  say("The page could not start: its sign-in settings are missing. Reload the page.");
}

// Invitations: making a link, and one from its link to its acceptance. A received token waits in storage while the
// volunteer signs in; a link that is made is kept nowhere.
const INVITE_KEY = "werger.invite";
const INVITE = /^[\w-]{16,128}$/;
const STALE_LINK = new Set(["invite-unknown", "invite-used", "invite-expired"]);

/** Keeps a well-shaped `?invite=` token until sign-in is done, and takes it out of the address. */
export function takeInvite({ location, history, storage, say }) {
  const query = new URLSearchParams(location.search);
  if (!query.has("invite")) {
    return;
  }
  history.replaceState(null, "", location.pathname + location.hash);
  const token = query.get("invite");
  if (INVITE.test(token)) {
    storage.setItem(INVITE_KEY, token);
  } else {
    say("This invitation link is not valid. Ask the sender for a new one.");
  }
}

export const hasInvite = (storage) => storage.getItem(INVITE_KEY) !== null;

export const forgetInvite = (storage) => storage.removeItem(INVITE_KEY);

async function request({ api, failures }, token) {
  const response = await api(`/invites/${token}/accept`, { method: "POST" });
  if (response.ok) {
    return { language: (await response.json()).language };
  }
  const body = await failures.problemBody(response);
  return { status: response.status, code: body.error, why: failures.explain(body, response.status) };
}

// A 401, 408 or 429 says nothing about the invitation itself.
const isDefinite = (status) => status >= 400 && status < 500 && ![401, 408, 429].includes(status);

const sayUnclear = (say, why) =>
  say(`It is not clear if your invitation was accepted: ${why}. Reload the page to try again.`);

function refused({ say, storage }, { status, code, why }) {
  if (!isDefinite(status)) {
    sayUnclear(say, why);
    return;
  }
  forgetInvite(storage);
  say(`Invitation not accepted: ${why}.${STALE_LINK.has(code) ? " Ask the sender for a new link." : ""}`);
}

function settle(ctx, answer) {
  if (answer.language) {
    forgetInvite(ctx.storage);
    return answer.language;
  }
  if (answer.status) {
    refused(ctx, answer);
  } else {
    sayUnclear(ctx.say, ctx.failures.reason(answer.error));
  }
  return undefined;
}

const LASTS = "It works once and for 14 days.";

async function requestLink({ api, failures }, code) {
  const response = await api(`/languages/${code}/invites`, { method: "POST" });
  if (response.ok) {
    return { link: (await response.json()).link };
  }
  const body = await failures.problemBody(response);
  return { status: response.status, code: body.error, why: failures.explain(body, response.status) };
}

const NEXT_STEPS = { "not-a-speaker": " Ask a speaker of this language for an invitation link." };

function sayNoLink({ say, failures }, { status, code, why, error }) {
  if (status && status < 500) {
    say(`No invitation link: ${why}.${NEXT_STEPS[code] ?? ""}`);
  } else {
    say(`It is not clear if a link was made: ${why ?? failures.reason(error)}. You can try again.`);
  }
}

// The button goes with the right to invite, and the focus must not go with it.
async function noLink(ctx, answer) {
  sayNoLink(ctx, answer);
  if (answer.code !== "not-a-speaker") {
    return;
  }
  const button = ctx.$("invite-create");
  const held = ctx.focused() === button;
  await ctx.refreshSpeaker();
  if (held && ctx.$("invite").hidden) {
    ctx.focusIfNotMoved(button, ctx.$("language-heading"));
  }
}

// The reason is not logged, since it could carry the link.
const copy = async ({ clipboard }, link) => {
  try {
    await clipboard.writeText(link);
    return true;
  } catch {
    return false;
  }
};

function showLink({ $, say }, link) {
  const field = $("invite-link");
  $("invite-manual").hidden = false;
  field.value = link;
  field.focus();
  field.select();
  say(`The page could not copy the link. Copy it from the field. ${LASTS}`);
}

export function clearLink({ $ }) {
  $("invite-manual").hidden = true;
  $("invite-link").value = "";
}

async function createLink(ctx) {
  const code = ctx.state.code;
  const signedOut = ctx.signOutCheck();
  const left = () => signedOut() || ctx.state.code !== code;
  clearLink(ctx);
  const answer = await requestLink(ctx, code).catch(ctx.failures.unanswered);
  if (left()) {
    return;
  }
  if (!answer.link) {
    await noLink(ctx, answer);
    return;
  }
  const copied = await copy(ctx, answer.link);
  if (left()) {
    return;
  }
  if (copied) {
    ctx.say(`Invitation link copied. ${LASTS}`);
  } else {
    showLink(ctx, answer.link);
  }
}

export function wireInvite(ctx) {
  ctx.$("invite-create").addEventListener("click", () => ctx.busy("invite-create", () => createLink(ctx)));
}

/** The language joined, or nothing when no invitation waits or none was accepted. */
export async function acceptInvite(ctx) {
  const token = ctx.storage.getItem(INVITE_KEY);
  if (!INVITE.test(token ?? "")) {
    forgetInvite(ctx.storage);
    return undefined;
  }
  const signedOut = ctx.signOutCheck();
  const answer = await request(ctx, token).catch(ctx.failures.unanswered);
  return signedOut() ? undefined : settle(ctx, answer);
}

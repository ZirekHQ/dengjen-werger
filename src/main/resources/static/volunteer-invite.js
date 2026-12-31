// An invitation from its link to its acceptance. The token waits in storage while the volunteer signs in.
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

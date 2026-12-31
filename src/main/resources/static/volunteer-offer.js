// The spelling form that the page fills after a new sound.
import { offerSpelling, typedForm } from "./volunteer-forms.js";

/** Fills the spelling form after a new sound and remembers it in `book.offer` until the volunteer touches it. */
export function offerNext({ ctx, book }, form) {
  if (offerSpelling(ctx.$, form)) {
    book.draft = "spelling";
    book.saidTyped = false;
    book.offer = typedForm(ctx.$, "spelling");
    ctx.say("Saved the sound. A pack needs a spelling before it can be read, so the spelling form below now "
      + "holds your letters, sound and example word. Check it and save it.");
  }
}

/**
 * `judged` (the check of `draft`), or the check with the spelling's own letters as the example, when eDeng cannot
 * read the filled word and can read those. That one has `instead: {word, letters}`.
 */
export async function offeredExample(offer, draft, judged, judge) {
  const { letters, exampleWritten } = draft?.form ?? {};
  if (!offer || draft?.kind !== "spelling" || !judged.reading?.unread) {
    return judged;
  }
  const again = await judge({ ...draft, form: { ...draft.form, exampleWritten: letters } });
  return again.reading?.said === undefined ? judged : { ...again, instead: { word: exampleWritten, letters } };
}

/** Puts the letters in the example field and says why. */
export function useLetters({ ctx, book }, { word, letters }) {
  book.offer = undefined;
  ctx.$("spelling-example").value = letters;
  ctx.say(`${ctx.$("status").textContent} The example word "${word}" needs letters that have no spelling yet, `
    + `so the example field now holds the letters "${letters}".`);
}

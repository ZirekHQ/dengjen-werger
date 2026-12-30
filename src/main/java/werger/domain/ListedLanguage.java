package werger.domain;

/** A language as one user sees it. {@code speaker} says that the user speaks it. */
public record ListedLanguage(String code, String name, boolean speaker) {}

package werger.domain;

/** How a volunteer wants to be named where their entries are published. */
public sealed interface Credit {
    record Named(String name) implements Credit {}

    record Alias(String alias) implements Credit {}

    record None() implements Credit {}
}

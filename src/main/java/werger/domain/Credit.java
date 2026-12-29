package werger.domain;

/** How a volunteer wants to be named where their entries are published. */
public sealed interface Credit {
    record Named(String name) implements Credit {
        public Named {
            if (name.isBlank()) {
                throw new IllegalArgumentException("a named credit needs a name");
            }
        }
    }

    record Alias(String alias) implements Credit {
        public Alias {
            if (alias.isBlank()) {
                throw new IllegalArgumentException("an alias credit needs an alias");
            }
        }
    }

    record None() implements Credit {}
}

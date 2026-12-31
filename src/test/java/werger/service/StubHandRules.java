package werger.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.adapters.db.HandRuleRepo;
import werger.domain.HandRule;
import werger.domain.ListedHandRule;

/** The stored rules in memory, all of them waiting. */
final class StubHandRules extends HandRuleRepo {
    private final List<ListedHandRule> rows = new ArrayList<>();

    StubHandRules() {
        super(new JdbcTemplate());
    }

    @Override
    public void add(String language, HandRule rule) {
        if (stored(language).stream().noneMatch(listed -> listed.rule().equals(rule))) {
            rows.add(new ListedHandRule(UUID.randomUUID(), language, rule));
        }
    }

    @Override
    public List<ListedHandRule> stored(String language) {
        return rows.stream()
                .filter(listed -> listed.language().equals(language))
                .toList();
    }

    @Override
    public Set<HandRule> waiting(String language) {
        return stored(language).stream().map(ListedHandRule::rule).collect(Collectors.toSet());
    }

    @Override
    public void markFound(UUID id) {
        throw new UnsupportedOperationException("a found sound stays stored, and these rules all wait");
    }

    @Override
    public void remove(UUID id) {
        rows.removeIf(listed -> listed.id().equals(id));
    }

    @Override
    public void removeUnconfirmed(UUID id) {
        remove(id);
    }

    @Override
    public void clear(String language) {
        rows.removeIf(listed -> listed.language().equals(language));
    }
}

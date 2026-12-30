package werger.service;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.adapters.db.HandRuleRepo;
import werger.domain.HandRule;
import werger.domain.ListedHandRule;

/** A rule list with no database behind it; {@code HandRuleIT} covers what a run lists. */
final class NoHandRules extends HandRuleRepo {
    NoHandRules() {
        super(new JdbcTemplate());
    }

    @Override
    public void add(String language, HandRule rule) {}

    @Override
    public List<ListedHandRule> stored(String language) {
        return List.of();
    }

    @Override
    public void remove(UUID id) {}

    @Override
    public void removeUnconfirmed(UUID id) {}

    @Override
    public void clear(String language) {}
}

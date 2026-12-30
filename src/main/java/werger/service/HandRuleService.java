package werger.service;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.dao.PessimisticLockingFailureException;
import werger.adapters.db.HandRuleRepo;
import werger.adapters.db.PackEntryRepo;
import werger.domain.HandRule;
import werger.domain.ListedHandRule;
import werger.domain.PackEntry;
import werger.domain.PackRow;
import werger.domain.Role;
import werger.domain.User;
import werger.ports.Result;

/** What maintainers see and confirm of the rules they add to eDeng by hand. */
public class HandRuleService {
    private static final Comparator<PackRow> IN_PACK_THEN_LATEST = Comparator.<PackRow, Boolean>comparing(row ->
                    PackRows.confirmed(row.state().status()) || row.state().landed())
            .thenComparing(row -> row.entry().submittedAt());

    private final HandRuleRepo rules;
    private final PackEntryRepo entries;
    private final AccountGuard accounts;

    /** A waiting rule, with one entry that has it where there is still one. */
    public record WaitingRule(ListedHandRule listed, Optional<PackEntry> example) {}

    public HandRuleService(HandRuleRepo rules, PackEntryRepo entries, AccountGuard accounts) {
        this.rules = rules;
        this.entries = entries;
        this.accounts = accounts;
    }

    /** The waiting rules of all languages, oldest first. */
    public Result<EntryError, List<WaitingRule>> waiting(User maintainer) {
        if (maintainer.role() != Role.MAINTAINER) {
            return Result.err(new EntryError.NotMaintainer());
        }
        List<ListedHandRule> listed = rules.waiting();
        Map<String, List<PackRow>> rows = listed.stream()
                .map(ListedHandRule::language)
                .distinct()
                .collect(Collectors.toMap(Function.identity(), entries::packRows));
        return Result.ok(listed.stream()
                .map(rule -> new WaitingRule(rule, example(rows.get(rule.language()), rule.rule())))
                .toList());
    }

    private static Optional<PackEntry> example(List<PackRow> rows, HandRule rule) {
        return rows.stream()
                .filter(row -> !PackRows.dead(row) && HandRule.of(row.entry()).equals(rule))
                .max(IN_PACK_THEN_LATEST)
                .map(PackRow::entry);
    }

    /** Records that the rule was added to eDeng. A second confirmation changes nothing. */
    public Result<EntryError, Void> confirm(User maintainer, UUID id) {
        if (maintainer.role() != Role.MAINTAINER) {
            return Result.err(new EntryError.NotMaintainer());
        }
        try {
            return accounts.save(
                    maintainer.id(), new EntryError.AccountDeleted(), () -> confirmed(id, maintainer.id()));
        } catch (PessimisticLockingFailureException _) {
            return Result.err(new EntryError.Conflict());
        }
    }

    private Result<EntryError, Void> confirmed(UUID id, UUID maintainer) {
        return rules.confirm(id, maintainer) ? Result.ok(null) : Result.err(new EntryError.NotFound());
    }

    /** The rules of the language that wait for a maintainer. */
    public Set<HandRule> waitingFor(String language) {
        return rules.waiting(language);
    }
}

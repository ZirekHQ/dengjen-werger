package werger.service;

import java.text.Normalizer;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import werger.adapters.db.HandRuleRepo;
import werger.domain.HandRule;
import werger.domain.ListedHandRule;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.PackRow;
import werger.domain.SoundClass;

/**
 * What a run over a word file knows about the hand-written parts: the rules the pack's entries need, the rules the
 * entries under review would need, what the live entries need, the sounds the manifest lists, and which rules the
 * manifest holds.
 */
record HandRules(
        Set<HandRule> inPack,
        Set<HandRule> pending,
        LiveRules live,
        Set<HandRule> inventory,
        Predicate<HandRule> held) {
    static HandRules of(List<PackRow> stored, List<PackRow> ruled, WordRules manifest) {
        Stream<PackRow> heldOpen = stored.stream().filter(HandRules::landedWithAnOpenChange);
        Stream<PackRow> pending = stored.stream().filter(row -> row.state().status() == PackEntryStatus.PENDING_REVIEW);
        List<PackEntry> live = stored.stream()
                .filter(row -> row.state().status().live() || landedWithAnOpenChange(row))
                .filter(Predicate.not(PackRows::dead))
                .map(PackRow::entry)
                .toList();
        return new HandRules(
                rules(Stream.concat(ruled.stream(), heldOpen).filter(Predicate.not(PackRows::dead))),
                rules(pending),
                LiveRules.of(live, manifest.inventory()),
                sounds(manifest.inventory()),
                manifest::holds);
    }

    /**
     * Brings the stored rules of {@code language} up to date. A listed sound that the manifest holds is marked as found,
     * and a confirmed rule stays while the manifest holds it or an entry under review has its content.
     */
    void update(String language, HandRuleRepo repo) {
        Set<HandRule> wanted = new HashSet<>(inPack);
        wanted.removeAll(inventory);
        wanted.forEach(rule -> repo.add(language, rule));
        repo.stored(language).stream()
                .filter(listed -> !wanted.contains(listed.rule()))
                .forEach(listed -> drop(listed, repo));
    }

    /** The confirmed or found rules the manifest holds and no live entry needs, for a maintainer to remove. */
    List<HandRule> removable(String language, HandRuleRepo repo) {
        Set<HandRule> waiting = repo.waiting(language);
        return repo.stored(language).stream()
                .map(ListedHandRule::rule)
                .filter(held.and(rule -> !live.need(rule) && !waiting.contains(rule)))
                .sorted(Comparator.comparing(HandRule::toString))
                .toList();
    }

    private void drop(ListedHandRule listed, HandRuleRepo repo) {
        boolean holds = held.test(listed.rule());
        if (holds && listed.rule() instanceof HandRule.Phoneme) {
            repo.markFound(listed.id());
        } else if (holds || pending.contains(listed.rule())) {
            repo.removeUnconfirmed(listed.id());
        } else {
            repo.remove(listed.id());
        }
    }

    private static boolean landedWithAnOpenChange(PackRow row) {
        return row.state().landed() && row.state().status() == PackEntryStatus.SUPERSEDED;
    }

    private static Set<HandRule> rules(Stream<PackRow> rows) {
        return rows.map(row -> HandRule.of(row.entry())).collect(Collectors.toSet());
    }

    /** The sounds the inventory lists, with each symbol in NFC. */
    static Set<HandRule> sounds(PackInventory inventory) {
        return Stream.concat(
                        sounds(inventory.vowels(), SoundClass.VOWEL),
                        sounds(inventory.consonants(), SoundClass.CONSONANT))
                .collect(Collectors.toSet());
    }

    private static Stream<HandRule> sounds(List<String> symbols, SoundClass soundClass) {
        return symbols.stream()
                .map(symbol -> new HandRule.Phoneme(Normalizer.normalize(symbol, Normalizer.Form.NFC), soundClass));
    }
}

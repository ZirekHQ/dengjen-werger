package werger.service;

import java.text.Normalizer;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import werger.adapters.db.HandRuleRepo;
import werger.domain.HandRule;
import werger.domain.ListedHandRule;
import werger.domain.PackEntryStatus;
import werger.domain.PackRow;
import werger.domain.SoundClass;

/**
 * What a run over a word file knows about the hand-written parts: the rules the pack's entries need, the rules the
 * entries under review would need, and the sounds the manifest already holds.
 */
record HandRules(Set<HandRule> inPack, Set<HandRule> pending, Set<HandRule> inventory) {
    static HandRules of(List<PackRow> stored, List<PackRow> inWords, PackInventory inventory) {
        Stream<PackRow> heldOpen = stored.stream().filter(HandRules::landedWithAnOpenChange);
        Stream<PackRow> pending = stored.stream().filter(row -> row.state().status() == PackEntryStatus.PENDING_REVIEW);
        return new HandRules(
                rules(Stream.concat(inWords.stream(), heldOpen).filter(Predicate.not(PackRows::dead))),
                rules(pending),
                sounds(inventory));
    }

    /**
     * Brings the stored rules of {@code language} up to date. A confirmed rule stays while an entry under review has its
     * content, unless the inventory holds its sound. A stored row is never rewritten.
     */
    void update(String language, HandRuleRepo repo) {
        Set<HandRule> wanted = new HashSet<>(inPack);
        wanted.removeAll(inventory);
        wanted.forEach(rule -> repo.add(language, rule));
        repo.stored(language).stream()
                .filter(listed -> !wanted.contains(listed.rule()))
                .forEach(listed -> drop(listed, repo));
    }

    private void drop(ListedHandRule listed, HandRuleRepo repo) {
        if (pending.contains(listed.rule()) && !inventory.contains(listed.rule())) {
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

    private static Set<HandRule> sounds(PackInventory inventory) {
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

package werger.service;

import java.text.Normalizer;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import werger.domain.HandRule;
import werger.domain.PackEntry;

/**
 * What the live entries need from a manifest: the rules they ask for, and the sounds that the {@code groups} of their
 * letter rules and readings split into. A group that waits for a sound the manifest lacks needs every sound in its text.
 * {@code inventory} has the manifest's sounds in NFC, like the groups.
 */
record LiveRules(Set<HandRule> rules, Set<String> groups, PackInventory inventory) {
    static LiveRules of(List<PackEntry> live, PackInventory inventory) {
        return new LiveRules(
                live.stream().map(HandRule::of).map(WordRules::comparable).collect(Collectors.toSet()),
                live.stream()
                        .flatMap(entry -> entry instanceof PackEntry.Spelling s ? groups(s) : Stream.empty())
                        .collect(Collectors.toSet()),
                inventory.mapped(LiveRules::nfc));
    }

    private static Stream<String> groups(PackEntry.Spelling spelling) {
        return Stream.of(spelling.sounds(), spelling.exampleSaid())
                .map(sounds -> nfc(String.join("", sounds)))
                .flatMap(text -> WordRules.groups(text).stream());
    }

    boolean need(HandRule rule) {
        HandRule compared = WordRules.comparable(rule);
        return rules.contains(compared)
                || switch (compared) {
                    case HandRule.Letters _ -> false;
                    case HandRule.Phoneme sound -> used(sound);
                };
    }

    private boolean used(HandRule.Phoneme sound) {
        PackInventory others = inventory.without(sound);
        return groups.stream()
                .filter(group -> group.contains(sound.symbol()))
                .anyMatch(group ->
                        !inventory.splits(group) || !inventory.symbols(group).equals(others.symbols(group)));
    }

    private static String nfc(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFC);
    }
}

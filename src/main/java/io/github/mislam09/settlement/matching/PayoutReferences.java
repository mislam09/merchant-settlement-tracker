package io.github.mislam09.settlement.matching;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Finds payout references inside bank text. Banks change case, drop punctuation, put other words around
 * the reference and cut it off at a fixed width, so {@code po_7Hq2LmXc91} may arrive as
 * {@code EXAMPLEPAY PO7HQ2LM}.
 */
final class PayoutReferences {

    /** Shorter fragments turn up by chance in dates and store numbers. */
    private static final int MIN_FRAGMENT = 6;
    /** Text without a digit may be an ordinary word, so it counts only if it is a long and complete reference. */
    private static final int MIN_WITHOUT_DIGIT = 10;
    private static final int MAX_JOINED_WORDS = 4;
    private static final Pattern NOT_ALPHANUMERIC = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern HAS_DIGIT = Pattern.compile(".*\\d.*");

    /** @param full payouts named in full; @param shortened payouts whose reference starts with a fragment of the text */
    record Hits(Set<Long> full, Set<Long> shortened) {

        boolean isEmpty() {
            return full.isEmpty() && shortened.isEmpty();
        }
    }

    private final TreeMap<String, Set<Long>> payoutsByKey = new TreeMap<>();
    private final Map<String, Long> payoutsByExactId = new HashMap<>();

    PayoutReferences(Collection<Payout> payouts) {
        for (Payout payout : payouts) {
            payoutsByExactId.put(payout.payoutId(), payout.id());
            addKey(normalise(payout.payoutId()), payout.id());
            addKey(normalise(withoutPrefix(payout.payoutId())), payout.id());
            if (payout.bankRef() != null) {
                addKey(normalise(payout.bankRef()), payout.id());
            }
        }
        // A reference shared by several payouts, such as a fixed descriptor, identifies none of them.
        payoutsByKey.values().removeIf(ids -> ids.size() > 1);
    }

    static String normalise(String text) {
        return NOT_ALPHANUMERIC.matcher(text).replaceAll("").toUpperCase(Locale.ROOT);
    }

    Hits find(BankLine line) {
        Set<Long> full = new HashSet<>();
        Set<Long> shortened = new HashSet<>();
        if (line.reference() != null && payoutsByExactId.containsKey(line.reference().strip())) {
            full.add(payoutsByExactId.get(line.reference().strip()));
        }
        for (String text : new String[]{line.reference(), line.description()}) {
            if (text != null) {
                search(text, full, shortened);
            }
        }
        return new Hits(full, full.isEmpty() ? shortened : Set.of());
    }

    private void search(String text, Set<Long> full, Set<Long> shortened) {
        List<String> words = NOT_ALPHANUMERIC.splitAsStream(text.toUpperCase(Locale.ROOT))
                .filter(word -> !word.isEmpty()).toList();
        for (int start = 0; start < words.size(); start++) {
            StringBuilder joined = new StringBuilder();
            for (int end = start; end < words.size() && end < start + MAX_JOINED_WORDS; end++) {
                String fragment = joined.append(words.get(end)).toString();
                boolean hasDigit = HAS_DIGIT.matcher(fragment).matches();
                if (fragment.length() >= (hasDigit ? MIN_FRAGMENT : MIN_WITHOUT_DIGIT)) {
                    full.addAll(payoutsByKey.getOrDefault(fragment, Set.of()));
                }
                if (fragment.length() >= MIN_FRAGMENT && hasDigit) {
                    payoutsByKey.subMap(fragment, false, fragment + Character.MAX_VALUE, false).values().forEach(shortened::addAll);
                }
            }
        }
    }

    private void addKey(String key, long payout) {
        if (key.length() >= MIN_FRAGMENT) {
            payoutsByKey.computeIfAbsent(key, k -> new HashSet<>()).add(payout);
        }
    }

    private static String withoutPrefix(String payoutId) {
        int separator = payoutId.indexOf('_');
        return separator >= 0 && separator <= 4 ? payoutId.substring(separator + 1) : payoutId;
    }
}

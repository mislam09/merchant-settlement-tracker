package io.github.mislam09.settlement.matching;

import java.util.ArrayList;
import java.util.List;

/**
 * Looks for a few amounts that add up to a target. The limits keep the worst case at 781 combinations and
 * keep chance hits rare: with more candidates, some subset would add up to almost any amount.
 */
final class SubsetSearch {

    static final int MAX_CANDIDATES = 12;
    static final int MAX_SIZE = 4;

    private final long target;
    private final long[] amounts;
    private final List<List<Integer>> solutions = new ArrayList<>();
    private final List<Integer> chosen = new ArrayList<>();

    private SubsetSearch(long target, long[] amounts) {
        this.target = target;
        this.amounts = amounts;
    }

    /** All index sets of two to {@link #MAX_SIZE} amounts whose sum is the target. */
    static List<List<Integer>> find(long target, long[] amounts) {
        if (amounts.length > MAX_CANDIDATES) {
            throw new IllegalArgumentException(amounts.length + " candidates exceed the limit of " + MAX_CANDIDATES);
        }
        SubsetSearch search = new SubsetSearch(target, amounts);
        search.extend(0, 0);
        return search.solutions;
    }

    private void extend(int from, long sum) {
        if (chosen.size() >= 2 && sum == target) {
            solutions.add(List.copyOf(chosen));
        }
        if (chosen.size() == MAX_SIZE) {
            return;
        }
        for (int i = from; i < amounts.length; i++) {
            chosen.add(i);
            extend(i + 1, Math.addExact(sum, amounts[i]));
            chosen.removeLast();
        }
    }
}

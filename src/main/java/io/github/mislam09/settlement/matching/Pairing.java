package io.github.mislam09.settlement.matching;

import io.github.mislam09.settlement.money.Money;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.function.BiPredicate;
import java.util.function.Function;

/**
 * Finds which records could settle each other and splits them into connected components. A component of
 * one and one has a single explanation. Anything larger has several equally good ones, so the caller
 * raises it for review instead of choosing.
 */
final class Pairing {

    record Component<L, R>(List<L> left, List<R> right) {

        boolean isOnlyChoice() {
            return left.size() == 1 && right.size() == 1;
        }
    }

    private Pairing() {
    }

    /**
     * @param reach     the dates on which a counterpart of a record on the left is looked for
     * @param plausible whether two records with the same amount, the right one within reach, could belong together
     * @return components with at least one plausible pair, in the order of {@code left}
     */
    static <L, R> List<Component<L, R>> components(Collection<L> left, Collection<R> right,
                                                   Function<L, Money> leftAmount, Function<R, Money> rightAmount,
                                                   Function<L, DateRange> reach, Function<R, LocalDate> rightDate,
                                                   BiPredicate<L, R> plausible) {
        Map<Money, NavigableMap<LocalDate, List<R>>> rightByAmount = new HashMap<>();
        right.forEach(r -> rightByAmount.computeIfAbsent(rightAmount.apply(r), k -> new TreeMap<>())
                .computeIfAbsent(rightDate.apply(r), k -> new ArrayList<>()).add(r));

        DisjointSets<Object> sets = new DisjointSets<>();
        for (L l : left) {
            DateRange dates = reach.apply(l);
            rightByAmount.getOrDefault(leftAmount.apply(l), Collections.emptyNavigableMap())
                    .subMap(dates.first(), true, dates.last(), true).values().stream().flatMap(List::stream)
                    .filter(r -> plausible.test(l, r)).forEach(r -> sets.union(l, r));
        }
        Map<Object, Component<L, R>> byRoot = new LinkedHashMap<>();
        left.stream().filter(sets::contains).forEach(l -> componentOf(byRoot, sets.find(l)).left().add(l));
        right.stream().filter(sets::contains).forEach(r -> componentOf(byRoot, sets.find(r)).right().add(r));
        return List.copyOf(byRoot.values());
    }

    private static <L, R> Component<L, R> componentOf(Map<Object, Component<L, R>> byRoot, Object root) {
        return byRoot.computeIfAbsent(root, k -> new Component<>(new ArrayList<>(), new ArrayList<>()));
    }
}

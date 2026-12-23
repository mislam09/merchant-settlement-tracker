package io.github.mislam09.settlement.matching;

import java.util.HashMap;
import java.util.Map;

/** Union-find with path halving. */
final class DisjointSets<T> {

    private final Map<T, T> parent = new HashMap<>();

    boolean contains(T item) {
        return parent.containsKey(item);
    }

    T find(T item) {
        T current = item;
        while (true) {
            T up = parent.get(current);
            if (up == null || up.equals(current)) {
                return current;
            }
            T grand = parent.get(up);
            parent.put(current, grand);
            current = grand;
        }
    }

    void union(T a, T b) {
        parent.putIfAbsent(a, a);
        parent.putIfAbsent(b, b);
        T rootA = find(a);
        T rootB = find(b);
        if (!rootA.equals(rootB)) {
            parent.put(rootB, rootA);
        }
    }
}

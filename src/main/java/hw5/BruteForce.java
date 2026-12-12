package hw5;

import java.util.*;

/**
 * Exact baseline: scans ALL columns and computes |Q ∩ C| with hash sets. Used (a) as ground truth to check
 * MergeList and (b) as the "no index" reference in the experiments.
 */
public final class BruteForce {
    public record Entry(String key, int overlap, int size) {}

    private BruteForce() {}

    /** All columns with overlap >= minOverlap, sorted by overlap DESC, size ASC, key ASC. */
    public static List<Entry> rank(Collection<Column> columns, Set<String> normalizedQuery, int minOverlap, String excludeTableId) {
        List<Entry> out = new ArrayList<>();
        for (Column c : columns) {
            if (excludeTableId != null && excludeTableId.equals(c.tableId())) continue;
            if (c.values().isEmpty()) continue;
            Set<String> small = c.size() < normalizedQuery.size() ? c.values() : normalizedQuery;
            Set<String> big = small == c.values() ? normalizedQuery : c.values();
            int ov = 0;
            for (String v : small) if (big.contains(v)) ov++;
            if (ov >= minOverlap) out.add(new Entry(c.key(), ov, c.size()));
        }
        out.sort(Comparator.comparingInt(Entry::overlap).reversed()
                .thenComparingInt(Entry::size).thenComparing(Entry::key));
        return out;
    }

    /**
     * Checks a MergeList answer against the exact ranking. Ties (same overlap and size) may legitimately be
     * ordered differently, so we check: same (overlap,size) sequence for the first min(k, #exact) positions,
     * every returned column exists in the exact ranking with the SAME overlap and size, and no duplicates.
     * @return null if correct, otherwise a description of the first problem found.
     */
    public static String verify(List<MergeList.Hit> hits, List<Entry> exact, int k) {
        int expected = Math.min(k, exact.size());
        if (hits.size() != expected) return "size " + hits.size() + " != expected " + expected;
        Map<String, Entry> byKey = new HashMap<>();
        for (Entry e : exact) byKey.put(e.key(), e);
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < expected; i++) {
            MergeList.Hit h = hits.get(i);
            Entry e = exact.get(i);
            if (h.overlap() != e.overlap() || h.size() != e.size())
                return "rank " + i + ": got (" + h.overlap() + "," + h.size() + ") expected (" + e.overlap() + "," + e.size() + ")";
            Entry t = byKey.get(h.colId());
            if (t == null) return "rank " + i + ": " + h.colId() + " has overlap 0 / does not exist in exact ranking";
            if (t.overlap() != h.overlap() || t.size() != h.size()) return "rank " + i + ": wrong stats for " + h.colId();
            if (!seen.add(h.colId())) return "duplicate " + h.colId();
        }
        return null;
    }
}

package hw5;

import org.apache.lucene.index.*;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.document.Document;
import org.apache.lucene.util.Bits;
import org.apache.lucene.util.BytesRef;

import java.io.IOException;
import java.util.*;

/**
 * MergeList for joinable-column search (top-k columns by set overlap).
 *
 * Query: a set Q of values. For every value q in Q the inverted index gives the POSTINGS LIST of the
 * columns containing q (sorted by doc id). overlap(Q, C) = |Q ∩ C| = the number of postings lists that
 * contain column C. MergeList performs a k-way MERGE of the |Q| sorted postings lists: a priority queue
 * ordered by the current doc id; at each step all lists positioned on the smallest doc id are popped, their
 * number is the overlap of that column, and they are advanced. Only a bounded min-heap of the best k
 * candidates is kept, so memory is O(|Q| + k), independent of the number of columns.
 *
 * Ranking: overlap DESC, then column size ASC (smaller column => higher containment/Jaccard), then doc id ASC.
 * The postings are traversed with TermsEnum.seekExact + PostingsEnum, segment by segment (leaf).
 */
public final class MergeList {

    public static final class Options {
        public int k = 10;
        public int minOverlap = 1;
        /** Columns of this table are never returned (use the query column's own table). null = no exclusion. */
        public String excludeTableId = null;
        /** Values contained in MORE than this many columns are ignored (0 = use all values). Approximate mode. */
        public int maxDocFreq = 0;
        public Options() {}
        public Options(int k) { this.k = k; }
    }

    public record Hit(int docId, int overlap, int size, String colId, String tableId, int colIdx,
                      String header, String ref) {
        public double containment(int querySize) { return querySize == 0 ? 0 : (double) overlap / querySize; }
    }

    public record Result(List<Hit> hits, int querySize, int termsUsed, int termsMissing, int termsSkippedFrequent,
                         long postingsScanned, long candidatesTouched, long nanos) {}

    private record Cand(int doc, int overlap, int size) {}

    /** "worst first" order, used by the bounded min-heap. */
    private static final Comparator<Cand> WORST_FIRST = (a, b) -> {
        if (a.overlap != b.overlap) return Integer.compare(a.overlap, b.overlap);
        if (a.size != b.size) return Integer.compare(b.size, a.size);
        return Integer.compare(b.doc, a.doc);
    };

    private MergeList() {}

    public static Result search(IndexSearcher searcher, Collection<String> queryValues, Options opt) throws IOException {
        long t0 = System.nanoTime();
        IndexReader reader = searcher.getIndexReader();

        // 1. normalise + deduplicate the query (same normalisation as at indexing time)
        TreeMap<BytesRef, Void> sorted = new TreeMap<>();
        for (String v : queryValues) {
            String n = ValueNormalizer.normalize(v);
            if (n != null) sorted.put(new BytesRef(n), null);
        }
        int querySize = sorted.size();

        // 2. global document frequency of every query value (length of its postings list)
        List<BytesRef> used = new ArrayList<>(sorted.size());
        int missing = 0, skipped = 0;
        long scanned = 0;
        for (BytesRef q : sorted.keySet()) {
            int df = reader.docFreq(new Term(Indexer.F_VALUE, q));
            if (df == 0) { missing++; continue; }
            if (opt.maxDocFreq > 0 && df > opt.maxDocFreq) { skipped++; continue; }
            used.add(q);
            scanned += df;
        }

        // 3. columns to exclude (all columns of the query's own table)
        // (read straight from the postings list of the "table_id" term: O(#columns of that table),
        //  no TopDocs/collector allocation, so the cost does not grow with the size of the index)
        Set<Integer> excluded = Collections.emptySet();
        if (opt.excludeTableId != null) {
            excluded = new HashSet<>();
            BytesRef tid = new BytesRef(opt.excludeTableId);
            for (LeafReaderContext leaf : reader.leaves()) {
                Terms tt = leaf.reader().terms(Indexer.F_TABLE);
                if (tt == null) continue;
                TermsEnum te = tt.iterator();
                if (!te.seekExact(tid)) continue;
                PostingsEnum pe = te.postings(null, PostingsEnum.NONE);
                for (int d = pe.nextDoc(); d != DocIdSetIterator.NO_MORE_DOCS; d = pe.nextDoc()) excluded.add(leaf.docBase + d);
            }
        }

        // 4. k-way merge of the postings lists, leaf by leaf, keeping a bounded min-heap of the best k
        PriorityQueue<Cand> heap = new PriorityQueue<>(Math.max(1, opt.k) + 1, WORST_FIRST);
        long touched = 0;
        Comparator<PostingsEnum> byDoc = Comparator.comparingInt(PostingsEnum::docID);
        for (LeafReaderContext leaf : reader.leaves()) {
            Terms terms = leaf.reader().terms(Indexer.F_VALUE);
            if (terms == null) continue;
            TermsEnum te = terms.iterator();
            PriorityQueue<PostingsEnum> pq = new PriorityQueue<>(Math.max(1, used.size()), byDoc);
            for (BytesRef q : used) {
                if (!te.seekExact(q)) continue;
                PostingsEnum pe = te.postings(null, PostingsEnum.NONE);
                if (pe.nextDoc() != DocIdSetIterator.NO_MORE_DOCS) pq.add(pe);
            }
            if (pq.isEmpty()) continue;
            Bits live = leaf.reader().getLiveDocs();
            NumericDocValues sizes = leaf.reader().getNumericDocValues(Indexer.F_SIZE);
            List<PostingsEnum> tmp = new ArrayList<>();
            while (!pq.isEmpty()) {
                int doc = pq.peek().docID();
                int count = 0;
                while (!pq.isEmpty() && pq.peek().docID() == doc) {
                    PostingsEnum pe = pq.poll();
                    count++;
                    if (pe.nextDoc() != DocIdSetIterator.NO_MORE_DOCS) tmp.add(pe);
                }
                pq.addAll(tmp);
                tmp.clear();
                touched++;
                if (count < opt.minOverlap) continue;
                if (live != null && !live.get(doc)) continue;
                int global = leaf.docBase + doc;
                if (excluded.contains(global)) continue;
                if (heap.size() >= opt.k && count < heap.peek().overlap) continue;   // cannot enter the top-k
                int size = (sizes != null && sizes.advanceExact(doc)) ? (int) sizes.longValue() : Integer.MAX_VALUE;
                Cand c = new Cand(global, count, size);
                if (heap.size() < opt.k) heap.add(c);
                else if (WORST_FIRST.compare(c, heap.peek()) > 0) { heap.poll(); heap.add(c); }
            }
        }

        // 5. best-first order and fetch of the stored fields only for the k winners
        List<Cand> best = new ArrayList<>(heap);
        best.sort(WORST_FIRST.reversed());
        StoredFields sf = searcher.storedFields();
        List<Hit> hits = new ArrayList<>(best.size());
        for (Cand c : best) {
            Document d = sf.document(c.doc);
            hits.add(new Hit(c.doc, c.overlap, c.size, d.get(Indexer.F_COL_ID), d.get(Indexer.F_TABLE),
                    d.getField(Indexer.F_COL_IDX).numericValue().intValue(), d.get(Indexer.F_HEADER), d.get(Indexer.F_REF)));
        }
        return new Result(hits, querySize, used.size(), missing, skipped, scanned, touched, System.nanoTime() - t0);
    }
}

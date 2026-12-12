package hw5;

import org.apache.lucene.document.Document;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.Term;
import org.apache.lucene.index.Terms;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.store.FSDirectory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * Entry point.
 *   index  <tables.json> <indexDir> [--max-tables N] [--no-merge] [--skip-numeric R]
 *   cli    <indexDir>                      interactive console (live demo)
 */
public final class MainCLI {

    public static void main(String[] args) throws Exception {
        // UTF-8 console output (on Windows run "chcp 65001" first so accents/symbols are displayed correctly)
        System.setOut(new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true, StandardCharsets.UTF_8));
        if (args.length < 1) { usage(); return; }
        switch (args[0]) {
            case "index" -> index(args);
            case "cli" -> cli(args);
            default -> usage();
        }
    }

    static void usage() {
        System.out.println("""
                Usage:
                  index <tables.json> <indexDir> [--max-tables N] [--no-merge] [--skip-numeric R]
                  cli   <indexDir>
                """);
    }

    // ------------------------------------------------------------------ index
    static void index(String[] a) throws Exception {
        if (a.length < 3) { usage(); return; }
        Path file = Paths.get(a[1]), dir = Paths.get(a[2]);
        int max = 0;
        Indexer.Options opt = new Indexer.Options();
        for (int i = 3; i < a.length; i++) {
            switch (a[i]) {
                case "--max-tables" -> max = Integer.parseInt(a[++i]);
                case "--no-merge" -> opt.forceMerge = false;
                case "--skip-numeric" -> opt.numericSkipThreshold = Double.parseDouble(a[++i]);
                default -> { System.err.println("Unknown option " + a[i]); return; }
            }
        }
        Indexer.BuildStats s = Indexer.build(file, dir, max, opt);
        System.out.printf(Locale.ROOT, """
                Index built in %.1f s (merge %.1f s)
                  tables read            : %,d   (malformed lines skipped: %,d)
                  columns seen           : %,d
                  columns indexed        : %,d   (all-null: %,d, skipped numeric: %,d)
                  postings entries       : %,d
                  index size on disk     : %.1f MiB
                """, s.seconds(), s.mergeSeconds(), s.tables(), s.malformedLines(), s.columnsSeen(),
                s.columnsIndexed(), s.columnsAllNull(), s.columnsSkippedNumeric(), s.postingsEntries(),
                s.indexBytes() / 1048576.0);
    }

    // ------------------------------------------------------------------ interactive console
    static void cli(String[] a) throws Exception {
        if (a.length < 2) { usage(); return; }
        Path indexDir = Paths.get(a[1]);
        try (FSDirectory dir = FSDirectory.open(indexDir);
             DirectoryReader reader = DirectoryReader.open(dir)) {
            IndexSearcher searcher = new IndexSearcher(reader);
            State st = new State();
            System.out.println("Joinable column search (MergeList over Lucene). Type 'help'.");
            info(reader, indexDir);
            BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            while (true) {
                System.out.print("\n> ");
                System.out.flush();
                String line = in.readLine();
                if (line == null) break;
                line = line.trim();
                if (line.isEmpty()) continue;
                String cmd = line.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
                String rest = line.length() > cmd.length() ? line.substring(cmd.length()).trim() : "";
                try {
                    switch (cmd) {
                        case "quit", "exit", "q!" -> { return; }
                        case "help", "?" -> help();
                        case "info" -> info(reader, indexDir);
                        case "k" -> { st.k = Integer.parseInt(rest); System.out.println("k = " + st.k); }
                        case "maxdf" -> { st.maxDf = Integer.parseInt(rest); System.out.println("maxdf = " + st.maxDf + (st.maxDf == 0 ? " (all values used: exact)" : " (frequent values ignored: approximate)")); }
                        case "exclude" -> { st.exclude = rest.equalsIgnoreCase("on"); System.out.println("exclude own table = " + st.exclude); }
                        case "q" -> runValues(searcher, st, Arrays.asList(rest.split(";")), null);
                        case "col" -> {
                            String[] p = rest.split("\\s+");
                            runColumn(searcher, st, p[0] + "#" + (p.length > 1 ? p[1] : "0"));
                        }
                        case "random" -> {
                            int doc = new Random().nextInt(reader.maxDoc());
                            runColumn(searcher, st, searcher.storedFields().document(doc).get(Indexer.F_COL_ID));
                        }
                        default -> System.out.println("Unknown command. Type 'help'.");
                    }
                } catch (Exception e) {
                    System.out.println("Error: " + e);
                }
            }
        }
    }

    static final class State { int k = 10; int maxDf = 0; boolean exclude = true; }

    static void help() {
        System.out.println("""
                Commands:
                  q v1; v2; v3        query with the given values (separated by ';')
                  col <tableId> [i]   use column i (default 0) of an indexed table as the query
                  random              use a random indexed column as the query
                  k <n>               number of results (default 10)
                  maxdf <n>           ignore query values present in more than n columns (0 = exact, default)
                  exclude on|off      hide/show the columns of the query's own table (default on)
                  info                index statistics
                  quit
                """);
    }

    static void info(DirectoryReader reader, Path dir) throws Exception {
        long terms = 0, sumDf = 0;
        for (LeafReaderContext l : reader.leaves()) {
            Terms t = l.reader().terms(Indexer.F_VALUE);
            if (t != null) { terms += Math.max(0, t.size()); sumDf += t.getSumDocFreq(); }
        }
        System.out.printf(Locale.ROOT, "Index: %,d columns, %,d segment(s), ~%,d distinct values, %,d postings, %.1f MiB on disk%n",
                reader.numDocs(), reader.leaves().size(), terms, sumDf, Indexer.dirSize(dir) / 1048576.0);
    }

    static void runColumn(IndexSearcher searcher, State st, String colId) throws Exception {
        TopDocs td = searcher.search(new TermQuery(new Term(Indexer.F_COL_ID, colId)), 1);
        if (td.scoreDocs.length == 0) { System.out.println("Column not found: " + colId); return; }
        Document d = searcher.storedFields().document(td.scoreDocs[0].doc);
        String vals = d.get(Indexer.F_VALS);
        if (vals == null) { System.out.println("Values were not stored in this index."); return; }
        List<String> q = Arrays.asList(vals.split("\n"));
        System.out.printf("Query column %s  header=\"%s\"  page=\"%s\"  |Q|=%d%n", colId, d.get(Indexer.F_HEADER),
                d.get(Indexer.F_REF), q.size());
        System.out.println("  values: " + sample(q, 8));
        runValues(searcher, st, q, d.get(Indexer.F_TABLE));
    }

    static void runValues(IndexSearcher searcher, State st, List<String> values, String ownTable) throws Exception {
        MergeList.Options o = new MergeList.Options(st.k);
        o.maxDocFreq = st.maxDf;
        o.excludeTableId = st.exclude ? ownTable : null;
        MergeList.Result r = MergeList.search(searcher, values, o);
        Set<String> qset = new HashSet<>();
        for (String v : values) { String n = ValueNormalizer.normalize(v); if (n != null) qset.add(n); }
        System.out.printf(Locale.ROOT, "MergeList: |Q|=%d, lists merged=%d (missing=%d, skipped frequent=%d), postings scanned=%,d, "
                        + "candidate columns=%,d, time=%.2f ms%n", r.querySize(), r.termsUsed(), r.termsMissing(),
                r.termsSkippedFrequent(), r.postingsScanned(), r.candidatesTouched(), r.nanos() / 1e6);
        if (r.hits().isEmpty()) { System.out.println("  no joinable column found."); return; }
        System.out.printf("%-4s %-7s %-7s %-6s %-26s %-4s %-28s %s%n", "#", "overlap", "contain", "|C|", "table", "col", "header", "page");
        StoredFieldsHelper sf = new StoredFieldsHelper(searcher);
        int rank = 1;
        for (MergeList.Hit h : r.hits()) {
            System.out.printf(Locale.ROOT, "%-4d %-7d %5.0f%%  %-6d %-26s %-4d %-28s %s%n", rank++, h.overlap(),
                    100 * h.containment(r.querySize()), h.size(), h.tableId(), h.colIdx(), cut(h.header(), 28), cut(h.ref(), 40));
            List<String> shared = sf.shared(h.docId(), qset);
            if (!shared.isEmpty()) System.out.println("       shared: " + sample(shared, 6));
        }
    }

    /** Reads the stored values of a hit to show the shared values. */
    static final class StoredFieldsHelper {
        final IndexSearcher s;
        StoredFieldsHelper(IndexSearcher s) { this.s = s; }
        List<String> shared(int doc, Set<String> q) throws Exception {
            String vals = s.storedFields().document(doc).get(Indexer.F_VALS);
            List<String> out = new ArrayList<>();
            if (vals == null) return out;
            for (String v : vals.split("\n")) if (q.contains(v)) out.add(v);
            return out;
        }
    }

    static String sample(List<String> l, int n) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < Math.min(n, l.size()); i++) { if (i > 0) sb.append(" | "); sb.append(cut(l.get(i), 25)); }
        if (l.size() > n) sb.append(" | ... +").append(l.size() - n);
        return sb.append("]").toString();
    }

    static String cut(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n - 3) + "...";
    }
}

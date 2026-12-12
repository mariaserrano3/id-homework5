package hw5;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.store.FSDirectory;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Correctness test of the whole pipeline (parser -> index -> MergeList) on 8 tiny hand-made tables whose
 * answers are known by construction. It covers: upper/lower case, accents/Unicode, extra whitespace,
 * nulls (EMPTY cells), duplicates inside a column, header cells in the middle of a table, all-null columns,
 * numeric columns, a malformed line, exclusion of the query's own table, k, minOverlap and the
 * frequent-value cut-off. Finally EVERY indexed column is used as a query and compared with brute force.
 *
 * Table layout (first row = header row; "!H:x" = header cell inside the data area; "" = EMPTY; "#N:x" = NUMERIC):
 *   t1 Capitals  : Capital {Madrid,Paris,Rome,Berlin,Lisbon} | Country {Spain,France,Italy,Germany,Portugal}
 *   t2 Cities    : City {madrid,PARIS,rome,berlin,lisbon,vienna} | Population (numeric)
 *   t3 Dups      : Capital {Madrid,Paris,Rome,Madrid,Paris,<empty>}      -> distinct = 3
 *   t4 Towns     : Town {Paris,Lyon,Nice,Berlin} | Region {IDF,ARA,PACA,BE}
 *   t5 Misc      : Place {Tokyo,Osaka,Kyoto,"Zu"+U+0308+"rich"}           (decomposed u-umlaut)
 *   t6 Spaces    : Name {Rome,"  Lisbon  ",ROME,Oslo}                    -> distinct = {rome,lisbon,oslo}
 *   t7 Big       : Name {Madrid,Paris,Rome,Berlin,Lisbon,Vienna,Oslo,Dublin}
 *   t8 Midheader : Col {!H:Madrid, Oslo} | Empty {<empty>,<empty>}      -> "madrid" is a HEADER, not a value
 */
class ToyDatasetTest {
    static final ObjectMapper M = new ObjectMapper();
    @TempDir static Path tmp;
    static Path tablesFile, indexDir;
    static FSDirectory dir;
    static DirectoryReader reader;
    static IndexSearcher searcher;
    static List<Column> allColumns = new ArrayList<>();
    static TableReader.ReadStats readStats;
    static Indexer.BuildStats buildStats;

    static final Set<String> Q1 = Set.of("Madrid", "Paris", "Rome", "Berlin", "Lisbon");

    // ------------------------------------------------------------------ fixture
    @BeforeAll
    static void build() throws Exception {
        List<String> lines = new ArrayList<>();
        lines.add(table("t1", "Capitals",
                r("Capital", "Country"), r("Madrid", "Spain"), r("Paris", "France"), r("Rome", "Italy"),
                r("Berlin", "Germany"), r("Lisbon", "Portugal")));
        lines.add(table("t2", "Cities",
                r("City", "Population"), r("madrid", "#N:3300000"), r("PARIS", "#N:2100000"), r("rome", "#N:2800000"),
                r("berlin", "#N:3600000"), r("lisbon", "#N:500000"), r("vienna", "#N:1900000")));
        lines.add(table("t3", "Dups",
                r("Capital"), r("Madrid"), r("Paris"), r("Rome"), r("Madrid"), r("Paris"), r("")));
        lines.add(table("t4", "Towns",
                r("Town", "Region"), r("Paris", "IDF"), r("Lyon", "ARA"), r("Nice", "PACA"), r("Berlin", "BE")));
        lines.add(table("t5", "Misc",
                r("Place"), r("Tokyo"), r("Osaka"), r("Kyoto"), r("Zu\u0308rich")));
        lines.add(table("t6", "Spaces",
                r("Name"), r("Rome"), r("  Lisbon  "), r("ROME"), r("Oslo")));
        lines.add(table("t7", "Big",
                r("Name"), r("Madrid"), r("Paris"), r("Rome"), r("Berlin"), r("Lisbon"), r("Vienna"), r("Oslo"), r("Dublin")));
        lines.add(table("t8", "Midheader",
                r("Col", "Empty"), r("!H:Madrid", ""), r("Oslo", "")));
        lines.add("{\"_id\":{\"$oid\":\"broken\"},\"cells\":[{\"isHea");     // truncated line, must be skipped
        tablesFile = tmp.resolve("toy_tables.json");
        Files.write(tablesFile, String.join("\n", lines).getBytes(StandardCharsets.UTF_8));

        indexDir = tmp.resolve("idx");
        Indexer.Options opt = new Indexer.Options();
        opt.verbose = false;
        buildStats = Indexer.build(tablesFile, indexDir, 0, opt);
        readStats = TableReader.read(tablesFile, 0, TableReader.DEFAULT_MAX_VALUE_CHARS, t -> allColumns.addAll(t.columns()));

        dir = FSDirectory.open(indexDir);
        reader = DirectoryReader.open(dir);
        searcher = new IndexSearcher(reader);
    }

    @AfterAll
    static void close() throws Exception { reader.close(); dir.close(); }

    // ------------------------------------------------------------------ helpers
    static String[] r(String... cells) { return cells; }

    static String table(String id, String page, String[]... rows) throws Exception {
        ObjectNode t = M.createObjectNode();
        t.putObject("_id").put("$oid", id);
        t.put("className", "Table");
        t.put("id", id);
        ArrayNode cells = t.putArray("cells");
        int maxCol = 0;
        for (int i = 0; i < rows.length; i++) {
            for (int j = 0; j < rows[i].length; j++) {
                String s = rows[i][j];
                boolean header = (i == 0);
                String type = "TEXT";
                if (s.startsWith("!H:")) { header = true; s = s.substring(3); }
                else if (s.startsWith("#N:")) { type = "NUMERIC"; s = s.substring(3); }
                else if (s.isEmpty()) type = "EMPTY";
                if (header) type = "HEADER";
                ObjectNode c = cells.addObject();
                c.put("className", "Cell");
                c.put("innerHTML", s);
                c.put("isHeader", header);
                c.put("type", type);
                c.putObject("Coordinates").put("row", i).put("column", j);
                c.put("cleanedText", s);
                maxCol = Math.max(maxCol, j);
            }
        }
        t.put("referenceContext", page);
        t.putObject("maxDimensions").put("row", rows.length - 1).put("column", maxCol);
        return M.writeValueAsString(t);
    }

    static MergeList.Result run(Collection<String> q, int k, String exclude) throws Exception {
        MergeList.Options o = new MergeList.Options(k);
        o.excludeTableId = exclude;
        return MergeList.search(searcher, q, o);
    }

    static List<String> keys(MergeList.Result r) { return r.hits().stream().map(MergeList.Hit::colId).toList(); }
    static List<Integer> overlaps(MergeList.Result r) { return r.hits().stream().map(MergeList.Hit::overlap).toList(); }
    static List<Integer> sizes(MergeList.Result r) { return r.hits().stream().map(MergeList.Hit::size).toList(); }

    static Column col(String key) {
        return allColumns.stream().filter(c -> c.key().equals(key)).findFirst().orElseThrow();
    }

    // ------------------------------------------------------------------ normaliser
    @Test void normalizerFoldsCaseWhitespaceAndUnicode() {
        assertEquals("new york", ValueNormalizer.normalize(" \u00A0New   YORK\t"));
        assertEquals(ValueNormalizer.normalize("Z\u00FCrich"), ValueNormalizer.normalize("Zu\u0308rich"));
        assertNull(ValueNormalizer.normalize("   "));
        assertNull(ValueNormalizer.normalize(null));
    }

    // ------------------------------------------------------------------ parser + index
    @Test void parserCountsAndCleansColumns() {
        assertEquals(8, readStats.tables);
        assertEquals(1, readStats.malformedLines, "the truncated line must be skipped and counted");
        assertEquals(12, readStats.columns);
        assertEquals(1, readStats.columnsAllNull, "t8 column 'Empty' has only EMPTY cells");
        assertEquals(Set.of("madrid", "paris", "rome", "berlin", "lisbon"), col("t1#0").values());
        assertEquals(Set.of("madrid", "paris", "rome"), col("t3#0").values(), "duplicates and the null collapse");
        assertEquals(Set.of("rome", "lisbon", "oslo"), col("t6#0").values(), "case + whitespace + duplicate");
        assertEquals(Set.of("oslo"), col("t8#0").values(), "a header cell in the middle is NOT a value");
        assertEquals("Col | Madrid", col("t8#0").header());
        assertTrue(col("t5#0").values().contains("z\u00FCrich"), "NFKC composes the decomposed u-umlaut");
    }

    @Test void indexHasOneDocumentPerNonEmptyColumn() {
        assertEquals(11, reader.numDocs());                 // 12 columns - 1 all-null
        assertEquals(11, buildStats.columnsIndexed());
        assertEquals(1, buildStats.columnsAllNull());
    }

    // ------------------------------------------------------------------ MergeList with known answers
    @Test void query1_exactRanking_excludingOwnTable() throws Exception {
        MergeList.Result r = run(Q1, 5, "t1");
        assertEquals(List.of("t2#0", "t7#0", "t3#0", "t6#0", "t4#0"), keys(r));
        assertEquals(List.of(5, 5, 3, 2, 2), overlaps(r));
        assertEquals(List.of(6, 8, 3, 3, 4), sizes(r));
        assertEquals(5, r.querySize());
        assertEquals(0, r.termsMissing());
        assertEquals("Cities", r.hits().get(0).ref());
        assertEquals("City", r.hits().get(0).header());
    }

    @Test void query1_withoutExclusionTheOwnColumnIsFirst() throws Exception {
        MergeList.Result r = run(Q1, 3, null);
        assertEquals(List.of("t1#0", "t2#0", "t7#0"), keys(r));
        assertEquals(List.of(5, 5, 5), overlaps(r));
    }

    @Test void query1_smallerKTruncatesTheSameRanking() throws Exception {
        assertEquals(List.of("t2#0", "t7#0"), keys(run(Q1, 2, "t1")));
        assertEquals(List.of("t2#0"), keys(run(Q1, 1, "t1")));
    }

    @Test void query2_typedValuesWithDifferentCase() throws Exception {
        MergeList.Result r = run(List.of("Oslo", "DUBLIN"), 10, null);
        assertEquals(List.of("t7#0", "t8#0", "t6#0"), keys(r));
        assertEquals(List.of(2, 1, 1), overlaps(r));
        assertEquals(List.of(8, 1, 3), sizes(r));
    }

    @Test void query3_unicodeCompositionIsIgnored() throws Exception {
        for (String q : List.of("Z\u00DCRICH", "Zu\u0308rich", "  z\u00FCrich ")) {
            MergeList.Result r = run(List.of(q), 10, null);
            assertEquals(List.of("t5#0"), keys(r), q);
            assertEquals(List.of(1), overlaps(r));
        }
    }

    @Test void queryDuplicatesAndNullsInTheQueryDoNotInflateTheOverlap() throws Exception {
        List<String> q = new ArrayList<>(List.of("Madrid", "MADRID", " madrid ", "", "Paris", "paris"));
        q.add(null);
        MergeList.Result r = run(q, 10, "t1");
        assertEquals(2, r.querySize());
        assertEquals(2, r.hits().get(0).overlap());       // never more than |Q|
    }

    @Test void minOverlapFiltersWeakCandidates() throws Exception {
        MergeList.Options o = new MergeList.Options(10);
        o.excludeTableId = "t1";
        o.minOverlap = 3;
        assertEquals(List.of("t2#0", "t7#0", "t3#0"), keys(MergeList.search(searcher, Q1, o)));
    }

    @Test void frequentValueCutoffIsAnExplicitApproximation() throws Exception {
        // df(paris)=5, df(rome)=5, df(madrid)=df(berlin)=df(lisbon)=4 -> cutoff 4 drops paris and rome
        MergeList.Options o = new MergeList.Options(10);
        o.excludeTableId = "t1";
        o.maxDocFreq = 4;
        MergeList.Result r = MergeList.search(searcher, Q1, o);
        assertEquals(2, r.termsSkippedFrequent());
        assertEquals(3, r.termsUsed());
        assertEquals(List.of("t2#0", "t7#0"), keys(r).subList(0, 2));
        assertEquals(List.of(3, 3), overlaps(r).subList(0, 2));
    }

    @Test void unknownValuesAndEmptyQueriesReturnNothing() throws Exception {
        MergeList.Result r = run(List.of("zzz-not-in-index"), 5, null);
        assertTrue(r.hits().isEmpty());
        assertEquals(1, r.termsMissing());
        assertTrue(run(List.of(), 5, null).hits().isEmpty());
        assertTrue(run(Arrays.asList("", "  ", null), 5, null).hits().isEmpty());
    }

    // ------------------------------------------------------------------ 100 % against brute force
    @Test void everyColumnAsQueryMatchesBruteForce() throws Exception {
        int checks = 0, wrong = 0;
        StringBuilder errors = new StringBuilder();
        for (Column qc : allColumns) {
            if (qc.values().isEmpty()) continue;
            for (boolean exclude : new boolean[]{true, false}) {
                String ex = exclude ? qc.tableId() : null;
                List<BruteForce.Entry> exact = BruteForce.rank(
                        allColumns, qc.values(), 1, ex);
                for (int k : new int[]{1, 2, 3, 5, 50}) {
                    MergeList.Options o = new MergeList.Options(k);
                    o.excludeTableId = ex;
                    MergeList.Result r = MergeList.search(searcher, qc.values(), o);
                    String problem = BruteForce.verify(r.hits(), exact, k);
                    checks++;
                    if (problem != null) { wrong++; errors.append(qc.key()).append(" k=").append(k).append(": ").append(problem).append('\n'); }
                }
            }
        }
        System.out.println("[ToyDatasetTest] MergeList vs brute force: " + (checks - wrong) + "/" + checks + " correct");
        assertEquals(0, wrong, errors.toString());
        assertEquals(11 * 2 * 5, checks);
    }
}

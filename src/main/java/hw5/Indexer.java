package hw5;

import org.apache.lucene.analysis.core.KeywordAnalyzer;
import org.apache.lucene.document.*;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;

import java.io.IOException;
import java.nio.file.*;
import java.util.stream.Stream;

/**
 * Builds the Lucene index: ONE Lucene Document PER COLUMN.
 *
 * Fields of a column document:
 *   col_id    StringField (stored)    "tableId#colIdx"           -> lookup of a column by key
 *   table_id  StringField (stored)    table identifier           -> excluding the query's own table
 *   col_idx   StoredField  int        column position
 *   header    StoredField             header text(s) of the column
 *   ref       StoredField             Wikipedia page of the table
 *   vals      StoredField             distinct normalised values joined by '\n' (to show matches in the demo)
 *   size      NumericDocValuesField   |C| = number of distinct values (tie-breaking, containment)
 *   v         StringField (NOT stored) ONE TERM PER DISTINCT VALUE (multi-valued) -> the postings lists
 *
 * ANALYZER CHOICE: the field "v" is a StringField, i.e. every cell value is indexed as a single atomic term
 * (KeywordAnalyzer semantics, IndexOptions.DOCS: no frequencies, no positions, no norms). Values are normalised
 * beforehand by {@link ValueNormalizer} (NFKC, whitespace, lower-case), identically at query time.
 * A tokenising analyzer (Standard/English/Whitespace) would be wrong for joins: "new york" would be split into
 * "new" and "york" and would spuriously overlap with "york university" or "new jersey"; stemming/stop words
 * would merge different entities ("the who" / "who"). The IndexWriter is still configured with a
 * KeywordAnalyzer so that no field could ever be tokenised by accident.
 */
public final class Indexer {

    public static final String F_VALUE = "v", F_COL_ID = "col_id", F_TABLE = "table_id",
            F_COL_IDX = "col_idx", F_HEADER = "header", F_REF = "ref", F_VALS = "vals", F_SIZE = "size";

    public static final class Options {
        public int maxValueChars = TableReader.DEFAULT_MAX_VALUE_CHARS;
        public boolean forceMerge = true;      // merge to a single segment at the end (stable latencies)
        public boolean storeValues = true;
        public double numericSkipThreshold = 2.0; // skip a column when numericCells/nonNull >= threshold (2.0 = never)
        public double ramBufferMb = 256;
        public boolean verbose = true;
    }

    public record BuildStats(long tables, long columnsSeen, long columnsIndexed, long columnsAllNull,
                             long columnsSkippedNumeric, long malformedLines, long tooLongValuesDropped,
                             long postingsEntries, double seconds, double mergeSeconds, long indexBytes) {}

    private Indexer() {}

    public static BuildStats build(Path tablesFile, Path indexDir, int maxTables, Options opt) throws IOException {
        long t0 = System.nanoTime();
        if (Files.exists(indexDir)) deleteRecursively(indexDir);
        Files.createDirectories(indexDir);
        final long[] c = new long[4];      // indexed, skippedNumeric, postings, tables-progress
        final TableReader.ReadStats[] rs = new TableReader.ReadStats[1];
        double mergeSec;
        try (Directory dir = FSDirectory.open(indexDir)) {
            IndexWriterConfig cfg = new IndexWriterConfig(new KeywordAnalyzer());
            cfg.setOpenMode(IndexWriterConfig.OpenMode.CREATE);
            cfg.setRAMBufferSizeMB(opt.ramBufferMb);
            try (IndexWriter writer = new IndexWriter(dir, cfg)) {
                TableReader.ReadStats stats = TableReader.read(tablesFile, maxTables, opt.maxValueChars, table -> {
                    for (Column col : table.columns()) {
                        if (col.values().isEmpty()) continue;                       // all-null column
                        int nonNull = col.dataCells() - col.nullCells();
                        if (nonNull > 0 && (double) col.numericCells() / nonNull >= opt.numericSkipThreshold) {
                            c[1]++; continue;
                        }
                        try { writer.addDocument(toDocument(col, opt)); }
                        catch (IOException e) { throw new RuntimeException(e); }
                        c[0]++; c[2] += col.values().size();
                    }
                    c[3]++;
                    if (opt.verbose && c[3] % 50_000 == 0)
                        System.err.printf("... %,d tables, %,d columns indexed, %.0f s%n",
                                c[3], c[0], (System.nanoTime() - t0) / 1e9);
                });
                rs[0] = stats;
                long m0 = System.nanoTime();
                if (opt.forceMerge) writer.forceMerge(1);
                writer.commit();
                mergeSec = (System.nanoTime() - m0) / 1e9;
            }
        }
        double secs = (System.nanoTime() - t0) / 1e9;
        TableReader.ReadStats s = rs[0];
        return new BuildStats(s.tables, s.columns, c[0], s.columnsAllNull, c[1], s.malformedLines,
                s.tooLongValuesDropped, c[2], secs, mergeSec, dirSize(indexDir));
    }

    static Document toDocument(Column col, Options opt) {
        Document d = new Document();
        d.add(new StringField(F_COL_ID, col.key(), Field.Store.YES));
        d.add(new StringField(F_TABLE, col.tableId(), Field.Store.YES));
        d.add(new StoredField(F_COL_IDX, col.colIdx()));
        d.add(new StoredField(F_HEADER, col.header()));
        d.add(new StoredField(F_REF, col.refContext()));
        d.add(new NumericDocValuesField(F_SIZE, col.size()));
        if (opt.storeValues) d.add(new StoredField(F_VALS, String.join("\n", col.values())));
        for (String v : col.values()) d.add(new StringField(F_VALUE, v, Field.Store.NO));
        return d;
    }

    public static long dirSize(Path p) throws IOException {
        try (Stream<Path> s = Files.walk(p)) {
            return s.filter(Files::isRegularFile).mapToLong(f -> { try { return Files.size(f); } catch (IOException e) { return 0; } }).sum();
        }
    }

    static void deleteRecursively(Path p) throws IOException {
        try (Stream<Path> s = Files.walk(p)) {
            s.sorted(java.util.Comparator.reverseOrder()).forEach(f -> { try { Files.delete(f); } catch (IOException e) { throw new RuntimeException(e); } });
        }
    }
}

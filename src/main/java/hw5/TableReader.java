package hw5;

import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;

/**
 * Streaming reader of the Mentor "tables" dataset (JSON Lines, mongoexport extended JSON).
 * The file is NEVER loaded in memory: it is read in 1 MiB chunks and split on the byte 0x0A only
 * (not on '\r' or other separators), one table per line. Malformed/truncated lines are skipped and counted.
 */
public final class TableReader {

    /** A parsed table: its data columns (all-null columns are included with empty value sets). */
    public record Table(String tableId, String refContext, int nRows, int nCols, List<Column> columns) {}

    /** Mutable counters filled while reading. */
    public static final class ReadStats {
        public long tables, malformedLines, columns, columnsAllNull, tooLongValuesDropped;
    }

    public static final int DEFAULT_MAX_VALUE_CHARS = 256;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    static {
        MAPPER.getFactory().setStreamReadConstraints(
                StreamReadConstraints.builder().maxStringLength(Integer.MAX_VALUE).build());
    }

    private TableReader() {}

    /** Reads up to maxTables valid tables (0 = all) and hands each one to the sink. */
    public static ReadStats read(Path file, int maxTables, int maxValueChars, Consumer<Table> sink) throws IOException {
        ReadStats stats = new ReadStats();
        try (LineReader lr = new LineReader(Files.newInputStream(file))) {
            while (lr.next()) {
                if (lr.length() == 0) continue;
                Table t;
                try {
                    t = parse(MAPPER.readTree(lr.data(), 0, lr.length()), maxValueChars, stats);
                } catch (Exception e) {
                    stats.malformedLines++;
                    continue;
                }
                if (t == null) { stats.malformedLines++; continue; }
                stats.tables++;
                stats.columns += t.columns().size();
                for (Column c : t.columns()) if (c.values().isEmpty()) stats.columnsAllNull++;
                sink.accept(t);
                if (maxTables > 0 && stats.tables >= maxTables) break;
            }
        }
        return stats;
    }

    /** Parses one JSON document (one table). Returns null if it has no "cells" array. */
    public static Table parse(JsonNode root, int maxValueChars, ReadStats stats) {
        JsonNode cells = root.get("cells");
        if (cells == null || !cells.isArray()) return null;

        String tableId = root.path("_id").path("$oid").asText("");
        if (tableId.isEmpty()) tableId = root.path("_id").isTextual() ? root.path("_id").asText() : "";
        if (tableId.isEmpty()) tableId = root.path("id").asText("");
        String ref = root.path("referenceContext").asText("");

        Map<Integer, Builder> byCol = new HashMap<>();
        int maxRow = -1, maxCol = -1;
        for (JsonNode c : cells) {
            JsonNode co = c.path("Coordinates");
            int r = co.path("row").asInt(0);
            int k = co.path("column").asInt(0);
            maxRow = Math.max(maxRow, r);
            maxCol = Math.max(maxCol, k);
            Builder b = byCol.computeIfAbsent(k, x -> new Builder());
            JsonNode txt = c.get("cleanedText");
            String raw = (txt == null || txt.isNull()) ? null : txt.asText();
            if (c.path("isHeader").asBoolean(false)) {
                if (raw != null && !raw.isBlank()) {
                    String h = raw.trim();
                    if (b.header.length() > 0) b.header.append(" | ");
                    b.header.append(h);
                }
                continue;                      // header cells are never data values
            }
            String type = c.path("type").asText("");
            b.dataCells++;
            String norm = ValueNormalizer.normalize(raw);
            if (type.equals("EMPTY") || norm == null) { b.nullCells++; continue; }
            if (type.equals("NUMERIC")) b.numericCells++;
            if (norm.length() > maxValueChars) { if (stats != null) stats.tooLongValuesDropped++; continue; }
            b.values.add(norm);
        }

        List<Integer> idx = new ArrayList<>();
        for (Map.Entry<Integer, Builder> e : byCol.entrySet()) if (e.getValue().dataCells > 0) idx.add(e.getKey());
        Collections.sort(idx);
        List<Column> cols = new ArrayList<>(idx.size());
        for (int k : idx) {
            Builder b = byCol.get(k);
            cols.add(new Column(tableId, k, b.header.toString(), ref, b.values,
                    b.dataCells, b.nullCells, b.numericCells));
        }
        return new Table(tableId, ref, maxRow + 1, maxCol + 1, cols);
    }

    private static final class Builder {
        final StringBuilder header = new StringBuilder();
        final LinkedHashSet<String> values = new LinkedHashSet<>();
        int dataCells, nullCells, numericCells;
    }

    /** Minimal byte-level line splitter: splits on 0x0A only; reuses its buffers. */
    static final class LineReader implements Closeable {
        private final InputStream in;
        private final byte[] buf = new byte[1 << 20];
        private int pos = 0, lim = 0;
        private byte[] line = new byte[1 << 16];
        private int len = 0;

        LineReader(InputStream in) { this.in = in; }

        byte[] data() { return line; }
        int length() { return len; }

        /** Advances to the next line; false at EOF. */
        boolean next() throws IOException {
            len = 0;
            boolean any = false;
            while (true) {
                if (pos >= lim) {
                    lim = in.read(buf, 0, buf.length);
                    pos = 0;
                    if (lim <= 0) { lim = 0; return any; }
                }
                int start = pos;
                while (pos < lim && buf[pos] != '\n') pos++;
                int n = pos - start;
                if (n > 0) { ensure(len + n); System.arraycopy(buf, start, line, len, n); len += n; any = true; }
                if (pos < lim) { pos++; return true; }   // consumed the '\n'
            }
        }

        private void ensure(int cap) {
            if (cap > line.length) line = Arrays.copyOf(line, Math.max(cap, line.length * 2));
        }

        @Override public void close() throws IOException { in.close(); }
    }

    /** Convenience for tests: parse a single JSON line. */
    public static Table parseLine(String json, int maxValueChars) throws IOException {
        return parse(MAPPER.readTree(json.getBytes(StandardCharsets.UTF_8)), maxValueChars, null);
    }
}

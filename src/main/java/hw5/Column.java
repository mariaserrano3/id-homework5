package hw5;

import java.util.Set;

/**
 * One data column of a table = the unit that is indexed (one Lucene Document).
 * {@code values} holds the DISTINCT, NORMALISED, NON-NULL values (the "set" used for joinability).
 */
public record Column(String tableId, int colIdx, String header, String refContext,
                     Set<String> values, int dataCells, int nullCells, int numericCells) {
    public String key() { return tableId + "#" + colIdx; }
    public int size() { return values.size(); }
}

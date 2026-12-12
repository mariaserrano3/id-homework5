#!/usr/bin/env python3
"""
analyze_dataset.py - Statistics of the Mentor "tables" dataset (Homework 5).

Reads the JSON Lines file in STREAMING mode (one table per line, mongoexport
extended JSON), skips malformed lines (e.g. a truncated last line) and writes:
  - stats_summary.json / stats_summary.txt   (all scalar statistics)
  - one PNG per distribution
Usage (Windows PowerShell):
  python scripts\\analyze_dataset.py --input C:\\path\\tables.json --out stats_out
Optional: --max-tables N            (analyse only the first N valid tables)
          --postings-max-tables N   (value/postings statistics only on the first N
                                     tables, default 100000, 0 = all; saves RAM on
                                     the full 15 GB dataset)
NEVER open the dataset in the VS Code editor (out-of-memory): run this script instead.

Definitions (keep them consistent with the Java indexer!):
  - rows of a table    = max(Coordinates.row) + 1      (header rows included)
  - columns of a table = max(Coordinates.column) + 1
  - null cell          = cell with type "EMPTY" or blank cleanedText
  - data column        = non-header cells grouped by Coordinates.column
  - value normalisation for distinct counts = strip + lowercase, nulls dropped
"""
import argparse
import json
import os
import statistics
import sys
from collections import Counter, defaultdict

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt


def norm(text):
    """Normalise a cell value: None/blank -> None, otherwise strip + lowercase."""
    if text is None:
        return None
    t = " ".join(str(text).split()).lower()
    return t if t else None


def hist_plot(counter, title, xlabel, ylabel, path, cap=40):
    """Bar chart of a frequency distribution (value -> count).
    Values above `cap` are merged in a '>cap' bucket; y axis is logarithmic."""
    xs = list(range(1, cap + 1))
    ys = [counter.get(x, 0) for x in xs]
    tail = sum(c for v, c in counter.items() if v > cap)
    labels = [str(x) for x in xs] + [">%d" % cap]
    ys.append(tail)
    fig, ax = plt.subplots(figsize=(11, 4.8))
    ax.bar(range(len(ys)), ys, color="#1f77b4")
    ax.set_yscale("log")
    ax.set_xticks(range(len(ys)))
    ax.set_xticklabels(labels, rotation=90, fontsize=7)
    ax.set_title(title)
    ax.set_xlabel(xlabel)
    ax.set_ylabel(ylabel + " (log scale)")
    ax.grid(axis="y", alpha=0.3)
    fig.tight_layout()
    fig.savefig(path, dpi=160)
    plt.close(fig)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--input", required=True)
    ap.add_argument("--out", default="stats_out")
    ap.add_argument("--max-tables", type=int, default=0)
    ap.add_argument("--postings-max-tables", type=int, default=100000)
    args = ap.parse_args()
    os.makedirs(args.out, exist_ok=True)

    n_tables = 0
    n_bad = 0
    rows_list, cols_list, nulls_list, cells_list, missing_list = [], [], [], [], []
    rows_dist, cols_dist = Counter(), Counter()
    distinct_dist = Counter()        # #distinct values of a column -> #columns
    colsize_dist = Counter()         # #non-null values of a column -> #columns
    value_df = Counter()             # value -> number of columns containing it
    celltype = Counter()
    n_data_cols = 0
    n_empty_cols = 0
    null_ratio_cols = []

    # newline='\n' is essential: do NOT let Python split on other line separators
    with open(args.input, encoding="utf-8", newline="\n") as f:
        for line in f:
            s = line.strip()
            if not s:
                continue
            try:
                t = json.loads(s)
                cells = t["cells"]
            except Exception:
                n_bad += 1
                continue
            n_tables += 1
            if n_tables % 50000 == 0:
                print("... %d tables processed" % n_tables, file=sys.stderr, flush=True)
            track_values = (args.postings_max_tables == 0 or n_tables <= args.postings_max_tables)
            max_r = max_c = -1
            nulls = 0
            cols = defaultdict(list)   # column index -> normalised non-null values
            col_total = Counter()      # column index -> number of data cells
            for c in cells:
                co = c.get("Coordinates") or {}
                r, k = co.get("row", 0), co.get("column", 0)
                max_r, max_c = max(max_r, r), max(max_c, k)
                celltype[c.get("type")] += 1
                v = norm(c.get("cleanedText"))
                is_null = (c.get("type") == "EMPTY") or v is None
                if is_null:
                    nulls += 1
                if c.get("isHeader"):
                    continue
                col_total[k] += 1
                if not is_null:
                    cols[k].append(v)
            n_rows, n_cols = max_r + 1, max_c + 1
            rows_list.append(n_rows)
            cols_list.append(n_cols)
            nulls_list.append(nulls)
            cells_list.append(len(cells))
            missing_list.append(max(0, n_rows * n_cols - len(cells)))
            rows_dist[n_rows] += 1
            cols_dist[n_cols] += 1
            for k, total in col_total.items():
                vals = cols.get(k, [])
                n_data_cols += 1
                if not vals:
                    n_empty_cols += 1
                    continue
                distinct = set(vals)
                distinct_dist[len(distinct)] += 1
                colsize_dist[len(vals)] += 1
                null_ratio_cols.append(1 - len(vals) / total)
                if track_values:
                    for d in distinct:
                        value_df[d] += 1
            if args.max_tables and n_tables >= args.max_tables:
                break

    if n_tables == 0:
        sys.exit("No valid tables found.")

    mean = statistics.mean
    summary = {
        "valid_tables": n_tables,
        "skipped_malformed_lines": n_bad,
        "avg_rows_per_table": round(mean(rows_list), 2),
        "median_rows_per_table": statistics.median(rows_list),
        "max_rows": max(rows_list),
        "avg_columns_per_table": round(mean(cols_list), 2),
        "median_columns_per_table": statistics.median(cols_list),
        "max_columns": max(cols_list),
        "avg_cells_per_table": round(mean(cells_list), 2),
        "avg_null_cells_per_table": round(mean(nulls_list), 2),
        "avg_missing_grid_cells_per_table": round(mean(missing_list), 2),
        "data_columns_total": n_data_cols,
        "data_columns_all_null": n_empty_cols,
        "data_columns_indexable": n_data_cols - n_empty_cols,
        "columns_with_1_distinct_value": distinct_dist.get(1, 0),
        "avg_distinct_values_per_column": round(
            sum(k * v for k, v in distinct_dist.items()) / max(1, sum(distinct_dist.values())), 2),
        "median_distinct_values_per_column": None,
        "postings_stats_computed_on_first_N_tables": (args.postings_max_tables or n_tables),
        "distinct_values_in_postings_sample": len(value_df),
        "avg_null_ratio_per_data_column": round(mean(null_ratio_cols), 4) if null_ratio_cols else None,
        "cell_types": dict(celltype.most_common()),
        "top_20_most_frequent_values_(value, #columns)": value_df.most_common(20),
    }
    # median of distinct values per column from the distribution
    expanded = sorted(distinct_dist.elements())
    summary["median_distinct_values_per_column"] = expanded[len(expanded) // 2] if expanded else None
    # postings-list length statistics (relevant for MergeList cost)
    df_vals = sorted(value_df.values())
    summary["postings_length_avg"] = round(mean(df_vals), 2)
    summary["postings_length_max"] = df_vals[-1]
    summary["postings_length_p99"] = df_vals[int(0.99 * (len(df_vals) - 1))]
    summary["values_appearing_in_only_1_column"] = sum(1 for d in df_vals if d == 1)

    with open(os.path.join(args.out, "stats_summary.json"), "w", encoding="utf-8") as fo:
        json.dump(summary, fo, indent=2, ensure_ascii=False)
    with open(os.path.join(args.out, "stats_summary.txt"), "w", encoding="utf-8") as fo:
        for k, v in summary.items():
            fo.write("%s: %s\n" % (k, v))

    # ---- plots -----------------------------------------------------------
    p = lambda name: os.path.join(args.out, name)
    hist_plot(rows_dist, "Distribution of the number of rows",
              "number of rows", "number of tables", p("dist_rows.png"))
    hist_plot(cols_dist, "Distribution of the number of columns",
              "number of columns", "number of tables", p("dist_columns.png"))
    hist_plot(distinct_dist, "Distribution of distinct values per column",
              "number of distinct values", "number of columns", p("dist_distinct_values.png"))
    hist_plot(Counter(value_df.values()), "Postings-list length (#columns containing a value)",
              "number of columns containing the value", "number of distinct values",
              p("dist_postings_length.png"))

    fig, ax = plt.subplots(figsize=(6, 4.5))
    labels, vals = zip(*celltype.most_common())
    ax.bar(range(len(vals)), vals, color="#2ca02c")
    ax.set_xticks(range(len(vals)))
    ax.set_xticklabels(labels, rotation=45, ha="right")
    ax.set_title("Cell types")
    ax.set_ylabel("number of cells")
    fig.tight_layout()
    fig.savefig(p("cell_types.png"), dpi=160)
    plt.close(fig)

    # CSV with the raw distributions (handy for the report)
    for name, cnt in (("rows", rows_dist), ("columns", cols_dist),
                      ("distinct_values", distinct_dist), ("postings_length", Counter(value_df.values()))):
        with open(p("dist_%s.csv" % name), "w", encoding="utf-8") as fo:
            fo.write("value,count\n")
            for k in sorted(cnt):
                fo.write("%d,%d\n" % (k, cnt[k]))

    print(open(p("stats_summary.txt"), encoding="utf-8").read())
    print("Output written to:", os.path.abspath(args.out))


if __name__ == "__main__":
    main()

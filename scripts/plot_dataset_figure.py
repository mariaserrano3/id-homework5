#!/usr/bin/env python3
"""
plot_dataset_figure.py - 2x2 figure of the dataset distributions used in Figure 1 of the report.
It only re-draws, with larger fonts, the CSV files written by analyze_dataset.py
(dist_rows.csv, dist_columns.csv, dist_distinct_values.csv, dist_postings_length.csv).
Usage:  python scripts/plot_dataset_figure.py --stats stats_final --out results/figures/fig_dataset.png
"""
import argparse
import os

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import pandas as pd


def panel(ax, stats, name, title, xlabel, ylabel, color, cap=40):
    d = pd.read_csv(os.path.join(stats, "dist_%s.csv" % name))
    c = dict(zip(d.value, d["count"]))
    ys = [c.get(x, 0) for x in range(1, cap + 1)]
    ys.append(sum(v for k, v in c.items() if k > cap))          # last bar: values > cap
    ax.bar(range(len(ys)), ys, color=color)
    ax.set_yscale("log")
    ticks = list(range(0, len(ys), 3))
    ax.set_xticks(ticks)
    ax.set_xticklabels([str(i + 1) if i < cap else ">%d" % cap for i in ticks], fontsize=9)
    ax.set_title(title, fontsize=11)
    ax.set_xlabel(xlabel, fontsize=10)
    ax.set_ylabel(ylabel + " (log)", fontsize=10)
    ax.grid(axis="y", alpha=.3)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--stats", default="stats_final")
    ap.add_argument("--out", default="fig_dataset.png")
    a = ap.parse_args()
    fig, axs = plt.subplots(2, 2, figsize=(11, 7.6))
    panel(axs[0, 0], a.stats, "rows", "(a) Rows per table", "number of rows (last bar: >40)", "tables", "#1f77b4")
    panel(axs[0, 1], a.stats, "columns", "(b) Columns per table", "number of columns (last bar: >40)", "tables", "#ff7f0e")
    panel(axs[1, 0], a.stats, "distinct_values", "(c) Distinct values per column",
          "distinct non-null values (last bar: >40)", "columns", "#2ca02c")
    panel(axs[1, 1], a.stats, "postings_length", "(d) Postings-list length (first 100K tables)",
          "columns containing the value (last bar: >40)", "distinct values", "#d62728")
    fig.tight_layout()
    os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)
    fig.savefig(a.out, dpi=150)
    print("wrote", a.out)


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""
plot_results.py - turns the CSV files written by ExperimentRunner into PNG figures for the report/slides.
Usage:  python scripts/plot_results.py --results results --out results/figures
Requires: pip install matplotlib pandas
"""
import argparse
import os

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import pandas as pd


def save(fig, out, name):
    fig.tight_layout()
    fig.savefig(os.path.join(out, name), dpi=170)
    plt.close(fig)
    print("wrote", name)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--results", default="results")
    ap.add_argument("--out", default="results/figures")
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    p = lambda n: os.path.join(a.results, n)

    if os.path.exists(p("index_build.csv")):
        d = pd.read_csv(p("index_build.csv"))
        fig, ax = plt.subplots(1, 2, figsize=(10, 4))
        ax[0].plot(d.tables_read, d.build_seconds, "o-")
        ax[0].set_xlabel("tables indexed"); ax[0].set_ylabel("build time (s)"); ax[0].set_title("Indexing time")
        ax[1].plot(d.tables_read, d.index_MiB, "o-", color="tab:orange")
        ax[1].set_xlabel("tables indexed"); ax[1].set_ylabel("index size (MiB)"); ax[1].set_title("Index size on disk")
        for x in ax: x.grid(alpha=.3)
        save(fig, a.out, "fig_index_build.png")

    if os.path.exists(p("latency_index_size.csv")):
        d = pd.read_csv(p("latency_index_size.csv"))
        fig, ax = plt.subplots(figsize=(6, 4))
        ax.plot(d["columns"], d.median_ms, "^-", label="median")
        ax.plot(d["columns"], d.mean_ms, "o-", label="mean")
        ax.plot(d["columns"], d.p95_ms, "s--", label="p95")
        ax.set_xscale("log"); ax.set_xlabel("indexed columns (log scale)"); ax.set_ylabel("latency (ms)")
        ax.set_title("MergeList latency vs index size (k=10)"); ax.legend(); ax.grid(alpha=.3)
        save(fig, a.out, "fig_latency_index_size.png")

    if os.path.exists(p("latency_k.csv")):
        d = pd.read_csv(p("latency_k.csv"))
        fig, ax = plt.subplots(figsize=(6, 4))
        ax.plot(d.k, d.median_ms, "^-", label="median")
        ax.plot(d.k, d.mean_ms, "o-", label="mean")
        ax.plot(d.k, d.p95_ms, "s--", label="p95")
        ax.set_xscale("log"); ax.set_xlabel("k (log scale)"); ax.set_ylabel("latency (ms)"); ax.set_title("MergeList latency vs k")
        ax.legend(); ax.grid(alpha=.3)
        save(fig, a.out, "fig_latency_k.png")

    if os.path.exists(p("latency_qsize.csv")):
        d = pd.read_csv(p("latency_qsize.csv"))
        fig, ax = plt.subplots(figsize=(8, 4))
        x = range(len(d)); w = 0.38
        ax.bar([i - w / 2 for i in x], d.median_ms, w, label="median", color="tab:green")
        ax.bar([i + w / 2 for i in x], d.mean_ms, w, label="mean", color="tab:olive")
        ax.set_xticks(list(x)); ax.set_xticklabels(d.query_size_bucket.astype(str))
        ax.set_xlabel("query column size |Q| (distinct values)"); ax.set_ylabel("latency (ms)")
        ax.set_title("MergeList latency vs query size (k=10)"); ax.legend(); ax.grid(axis="y", alpha=.3)
        save(fig, a.out, "fig_latency_qsize.png")

    if os.path.exists(p("tradeoff_maxdf.csv")):
        d = pd.read_csv(p("tradeoff_maxdf.csv"))
        lab = ["exact" if m == 0 else str(m) for m in d.maxdf]
        fig, ax = plt.subplots(1, 2, figsize=(10, 4))
        ax[0].bar(lab, d.mean_ms, color="tab:blue"); ax[0].set_ylabel("mean latency (ms)")
        for i, v in enumerate(d.speedup_vs_exact): ax[0].text(i, d.mean_ms[i], "%.1fx" % v, ha="center", va="bottom")
        ax[0].set_xlabel("max postings length kept (maxdf)"); ax[0].set_title("Latency")
        ax[1].bar(lab, d.recall_at_10, color="tab:red"); ax[1].set_ylim(0, 1.05); ax[1].set_ylabel("recall@10 vs exact")
        ax[1].set_xlabel("max postings length kept (maxdf)"); ax[1].set_title("Effectiveness")
        for x in ax: x.grid(axis="y", alpha=.3)
        save(fig, a.out, "fig_tradeoff_maxdf.png")

    if os.path.exists(p("raw_latency.csv")):
        r = pd.read_csv(p("raw_latency.csv"))
        r = r[(r.experiment == "E4") & (r["index"].astype(str) == "all")]
        if len(r) > 5:
            fig, ax = plt.subplots(figsize=(6, 4.5))
            ax.scatter(r.postings_scanned.clip(lower=1), r.latency_ms, s=12, alpha=.6)
            ax.set_xscale("log"); ax.set_yscale("log")
            ax.set_xlabel("postings entries scanned (log)"); ax.set_ylabel("latency (ms, log)")
            rho = r.postings_scanned.rank().corr(r.latency_ms.rank())
            ax.set_title("Latency vs postings scanned (Spearman rho = %.2f)" % rho); ax.grid(alpha=.3)
            save(fig, a.out, "fig_latency_vs_postings.png")

    if os.path.exists(p("correctness.csv")):
        d = pd.read_csv(p("correctness.csv"))
        fig, ax = plt.subplots(figsize=(6, 4))
        w = 0.35; x = range(len(d))
        ax.bar([i - w / 2 for i in x], d.avg_bruteforce_ms, w, label="brute force")
        ax.bar([i + w / 2 for i in x], d.avg_mergelist_ms, w, label="MergeList")
        ax.set_xticks(list(x)); ax.set_xticklabels(["k=%d" % k for k in d.k]); ax.set_yscale("log")
        ax.set_ylabel("mean latency (ms, log)"); ax.set_title("MergeList vs brute force"); ax.legend()
        save(fig, a.out, "fig_bruteforce_vs_mergelist.png")

    if os.path.exists(p("quality.csv")):
        d = pd.read_csv(p("quality.csv"))
        fig, ax = plt.subplots(figsize=(6, 4))
        ax.plot(d.k, d.avg_top1_containment, "o-", label="top-1 containment")
        ax.plot(d.k, d.avg_mean_containment_topk, "s--", label="mean containment of top-k")
        ax.set_xlabel("k"); ax.set_ylabel("containment |Q∩C|/|Q|"); ax.set_ylim(0, 1)
        ax.set_title("Quality of the joinable columns found"); ax.legend(); ax.grid(alpha=.3)
        save(fig, a.out, "fig_quality.png")


if __name__ == "__main__":
    main()

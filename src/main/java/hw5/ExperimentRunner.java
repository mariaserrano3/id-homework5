package hw5;

import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.store.FSDirectory;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * Benchmarks of MergeList on the real dataset. Every experiment writes a CSV into --out.
 *
 *  E1 index_build.csv          indexing time, index size on disk, #columns/#postings for each corpus size
 *  E2 latency_k.csv            query latency vs k                      (largest index)
 *  E3 latency_qsize.csv        query latency vs |Q| (query column size) (largest index, k=10)
 *  E4 latency_index_size.csv   query latency vs index size             (all indexes, k=10)
 *  E5 tradeoff_maxdf.csv       frequent-value cut-off: latency vs recall@10 against the exact MergeList
 *  E6 correctness.csv          MergeList vs exact brute force (% of identical answers) and speed-up
 *  E7 quality.csv              joinability quality of the answers (containment of the returned columns)
 *  raw_latency.csv             one row per (experiment, query) for any extra plot
 *  environment.txt             Java / hardware used
 *
 * Usage: java -Xmx6g -cp hw5.jar hw5.ExperimentRunner --tables C:\path\tables.json --work work --out results
 *        [--sizes 10000,50000,100000,all] [--baseline-size 50000] [--queries 200] [--per-bucket 40]
 *        [--ks 1,5,10,50,100] [--maxdfs 0,10000,1000,100] [--reps 3] [--pool-tables 10000] [--seed 42] [--skip-build]
 */
public final class ExperimentRunner {

    record Q(String key, String tableId, List<String> values) {}

    static final class Cfg {
        Path tables, work = Paths.get("work"), out = Paths.get("results");
        int[] sizes = {10_000, 50_000, 100_000, 0};     // 0 = all tables
        int baselineSize = 50_000;
        int queries = 200, perBucket = 40, reps = 3, poolTables = 10_000;
        int[] ks = {1, 5, 10, 50, 100};
        int[] maxDfs = {0, 10_000, 1_000, 100};
        long seed = 42;
        boolean skipBuild = false;
        int minQ = 3, maxQ = 1000;
    }

    static final int[] BUCKET_LOW = {3, 6, 11, 21, 51, 101, 501};
    static final String[] BUCKET_LABEL = {"3-5", "6-10", "11-20", "21-50", "51-100", "101-500", "501-1000"};

    static int bucketOf(int size) {
        for (int i = BUCKET_LOW.length - 1; i >= 0; i--) if (size >= BUCKET_LOW[i]) return i;
        return -1;
    }

    public static void main(String[] args) throws Exception {
        System.setOut(new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true, StandardCharsets.UTF_8));
        Cfg cfg = parse(args);
        Files.createDirectories(cfg.out);
        Files.createDirectories(cfg.work);
        writeEnvironment(cfg);

        // ---------- sample the query columns (reproducible, from the first poolTables tables)
        List<Q> uniform = new ArrayList<>();
        List<List<Q>> buckets = new ArrayList<>();
        sampleQueries(cfg, uniform, buckets);
        System.out.printf("Query sample: %d uniform, buckets %s%n", uniform.size(),
                buckets.stream().map(List::size).toList());

        // ---------- E1: build the indexes
        List<String> labels = new ArrayList<>();
        List<Path> dirs = new ArrayList<>();
        List<Integer> requested = new ArrayList<>();
        try (Csv csv = cfg.skipBuild ? null : new Csv(cfg.out.resolve("index_build.csv"),
                "tables_requested,tables_read,columns_indexed,postings_entries,build_seconds,merge_seconds,index_MiB,tables_per_second")) {
            for (int size : cfg.sizes) {
                String label = size == 0 ? "all" : Integer.toString(size);
                Path dir = cfg.work.resolve("idx_" + label);
                if (!cfg.skipBuild) {
                    System.out.println("Building index " + label + " ...");
                    Indexer.Options opt = new Indexer.Options();
                    Indexer.BuildStats s = Indexer.build(cfg.tables, dir, size, opt);
                    csv.row(label, s.tables(), s.columnsIndexed(), s.postingsEntries(), f(s.seconds()), f(s.mergeSeconds()),
                            f(s.indexBytes() / 1048576.0), f(s.tables() / s.seconds()));
                    System.out.printf("  -> %,d tables, %,d columns, %.1f s, %.1f MiB%n", s.tables(), s.columnsIndexed(),
                            s.seconds(), s.indexBytes() / 1048576.0);
                }
                labels.add(label); dirs.add(dir); requested.add(size);
            }
        }

        try (Csv raw = new Csv(cfg.out.resolve("raw_latency.csv"),
                "experiment,index,k,maxdf,query_key,query_size,postings_scanned,candidates,latency_ms");
             Csv e4 = new Csv(cfg.out.resolve("latency_index_size.csv"),
                     "index,columns,queries,mean_ms,median_ms,p95_ms,max_ms,avg_postings_scanned,avg_candidates")) {

            // ---------- E4: latency vs index size (k = 10)
            for (int i = 0; i < dirs.size(); i++) {
                try (FSDirectory d = FSDirectory.open(dirs.get(i)); DirectoryReader r = DirectoryReader.open(d)) {
                    IndexSearcher s = new IndexSearcher(r);
                    measure(s, uniform, 10, 0, 1, null, null, null);           // warm-up
                    Meas m = measure(s, uniform, 10, 0, cfg.reps, raw, "E4", labels.get(i));
                    e4.row(labels.get(i), r.numDocs(), uniform.size(), f(m.mean()), f(m.pct(50)), f(m.pct(95)), f(m.max()),
                            f(avg(m.postings)), f(avg(m.cand)));
                    System.out.printf("E4 index=%s: mean %.2f ms, p95 %.2f ms%n", labels.get(i), m.mean(), m.pct(95));
                }
            }

            // ---------- E2, E3, E5 on the largest index
            int last = dirs.size() - 1;
            try (FSDirectory d = FSDirectory.open(dirs.get(last)); DirectoryReader r = DirectoryReader.open(d);
                 Csv e2 = new Csv(cfg.out.resolve("latency_k.csv"), "k,queries,mean_ms,median_ms,p95_ms,avg_results");
                 Csv e3 = new Csv(cfg.out.resolve("latency_qsize.csv"),
                         "query_size_bucket,queries,mean_query_size,mean_ms,median_ms,p95_ms,avg_postings_scanned,avg_candidates");
                 Csv e5 = new Csv(cfg.out.resolve("tradeoff_maxdf.csv"),
                         "maxdf,queries,mean_ms,p95_ms,speedup_vs_exact,avg_values_skipped,recall_at_10,top1_overlap_ratio")) {
                IndexSearcher s = new IndexSearcher(r);

                for (int k : cfg.ks) {
                    List<MergeList.Result> res = new ArrayList<>();
                    Meas m = measure(s, uniform, k, 0, cfg.reps, raw, "E2", labels.get(last), res);
                    double avgRes = res.stream().mapToInt(x -> x.hits().size()).average().orElse(0);
                    e2.row(k, uniform.size(), f(m.mean()), f(m.pct(50)), f(m.pct(95)), f(avgRes));
                    System.out.printf("E2 k=%d: mean %.2f ms%n", k, m.mean());
                }

                for (int b = 0; b < buckets.size(); b++) {
                    List<Q> qs = buckets.get(b);
                    if (qs.isEmpty()) continue;
                    Meas m = measure(s, qs, 10, 0, cfg.reps, raw, "E3", labels.get(last));
                    e3.row(BUCKET_LABEL[b], qs.size(), f(avg(m.qsize)), f(m.mean()), f(m.pct(50)), f(m.pct(95)),
                            f(avg(m.postings)), f(avg(m.cand)));
                    System.out.printf("E3 |Q| %s: mean %.2f ms%n", BUCKET_LABEL[b], m.mean());
                }

                List<MergeList.Result> exact = new ArrayList<>();
                Meas mExact = measure(s, uniform, 10, 0, cfg.reps, null, null, null, exact);
                for (int maxDf : cfg.maxDfs) {
                    List<MergeList.Result> approx = new ArrayList<>();
                    Meas m = maxDf == 0 ? mExact : measure(s, uniform, 10, maxDf, cfg.reps, raw, "E5", labels.get(last), approx);
                    if (maxDf == 0) approx = exact;
                    double recall = 0, ratio = 0; int n = 0, nr = 0;
                    double skipped = 0;
                    for (int i = 0; i < uniform.size(); i++) {
                        Set<String> e = new HashSet<>(), a = new HashSet<>();
                        exact.get(i).hits().forEach(h -> e.add(h.colId()));
                        approx.get(i).hits().forEach(h -> a.add(h.colId()));
                        skipped += approx.get(i).termsSkippedFrequent();
                        if (!e.isEmpty()) {
                            Set<String> inter = new HashSet<>(e); inter.retainAll(a);
                            recall += (double) inter.size() / e.size(); n++;
                            int eo = exact.get(i).hits().get(0).overlap();
                            int ao = approx.get(i).hits().isEmpty() ? 0 : approx.get(i).hits().get(0).overlap();
                            ratio += (double) ao / eo; nr++;
                        }
                    }
                    e5.row(maxDf, uniform.size(), f(m.mean()), f(m.pct(95)), f(mExact.mean() / m.mean()),
                            f(skipped / uniform.size()), f(n == 0 ? 0 : recall / n), f(nr == 0 ? 0 : ratio / nr));
                    System.out.printf("E5 maxdf=%d: mean %.2f ms, recall@10 %.3f%n", maxDf, m.mean(), n == 0 ? 0 : recall / n);
                }
            }
        }

        // ---------- E6 / E7: correctness against brute force + quality, on the baseline index
        int bi = requested.indexOf(cfg.baselineSize);
        if (bi < 0) {
            System.err.println("baseline-size " + cfg.baselineSize + " is not in --sizes: E6/E7 skipped");
            return;
        }
        System.out.println("Loading baseline columns in memory ...");
        List<Column> cols = new ArrayList<>();
        TableReader.read(cfg.tables, cfg.baselineSize, TableReader.DEFAULT_MAX_VALUE_CHARS, t -> {
            for (Column c : t.columns()) if (!c.values().isEmpty()) cols.add(c);
        });
        try (FSDirectory d = FSDirectory.open(dirs.get(bi)); DirectoryReader r = DirectoryReader.open(d);
             Csv e6 = new Csv(cfg.out.resolve("correctness.csv"),
                     "k,queries,identical_answers,pct_identical,avg_bruteforce_ms,avg_mergelist_ms,speedup");
             Csv e7 = new Csv(cfg.out.resolve("quality.csv"),
                     "k,queries,queries_with_results,avg_top1_containment,avg_mean_containment_topk,pct_queries_top1_containment_ge_0.5,pct_queries_top1_containment_ge_0.8")) {
            IndexSearcher s = new IndexSearcher(r);
            // restrict queries to the baseline corpus (they come from the first poolTables tables, so they are inside)
            double bfMsTotal = 0;
            List<List<BruteForce.Entry>> exactAll = new ArrayList<>();
            for (Q q : uniform) {
                Set<String> qs = new HashSet<>(q.values);
                long t0 = System.nanoTime();
                exactAll.add(BruteForce.rank(cols, qs, 1, q.tableId));
                bfMsTotal += (System.nanoTime() - t0) / 1e6;
            }
            double bfAvg = bfMsTotal / uniform.size();
            for (int k : cfg.ks) {
                int ok = 0, withRes = 0, c50 = 0, c80 = 0;
                double top1 = 0, meanC = 0, mlMs = 0;
                for (int i = 0; i < uniform.size(); i++) {
                    Q q = uniform.get(i);
                    MergeList.Options o = new MergeList.Options(k);
                    o.excludeTableId = q.tableId;
                    MergeList.Result res = MergeList.search(s, q.values, o);
                    mlMs += res.nanos() / 1e6;
                    if (BruteForce.verify(res.hits(), exactAll.get(i), k) == null) ok++;
                    if (!res.hits().isEmpty()) {
                        withRes++;
                        double c1 = res.hits().get(0).containment(res.querySize());
                        top1 += c1;
                        if (c1 >= 0.5) c50++;
                        if (c1 >= 0.8) c80++;
                        meanC += res.hits().stream().mapToDouble(h -> h.containment(res.querySize())).average().orElse(0);
                    }
                }
                int n = uniform.size();
                double mlAvg = mlMs / n;
                e6.row(k, n, ok, f(100.0 * ok / n), f(bfAvg), f(mlAvg), f(bfAvg / mlAvg));
                e7.row(k, n, withRes, f(withRes == 0 ? 0 : top1 / withRes), f(withRes == 0 ? 0 : meanC / withRes),
                        f(100.0 * c50 / n), f(100.0 * c80 / n));
                System.out.printf("E6 k=%d: %d/%d identical to brute force; brute force %.1f ms vs MergeList %.2f ms%n",
                        k, ok, n, bfAvg, mlAvg);
            }
        }
        System.out.println("Done. CSV files are in " + cfg.out.toAbsolutePath());
    }

    // ------------------------------------------------------------------ measurement
    static final class Meas {
        final double[] ms, postings, cand, qsize;
        Meas(int n) { ms = new double[n]; postings = new double[n]; cand = new double[n]; qsize = new double[n]; }
        double mean() { return avg(ms); }
        double max() { return Arrays.stream(ms).max().orElse(0); }
        double pct(int p) {
            double[] c = ms.clone(); Arrays.sort(c);
            if (c.length == 0) return 0;
            return c[Math.min(c.length - 1, (int) Math.ceil(p / 100.0 * c.length) - 1)];
        }
    }

    /** Runs every query `reps` times; stores the MEDIAN latency of the repetitions per query. */
    static Meas measure(IndexSearcher s, List<Q> qs, int k, int maxDf, int reps, Csv raw, String exp,
                        String index) throws IOException { return measure(s, qs, k, maxDf, reps, raw, exp, index, null); }

    static Meas measure(IndexSearcher s, List<Q> qs, int k, int maxDf, int reps, Csv raw, String exp,
                        String index, List<MergeList.Result> sink) throws IOException {
        Meas m = new Meas(qs.size());
        for (int i = 0; i < qs.size(); i++) {
            Q q = qs.get(i);
            double[] t = new double[reps];
            MergeList.Result last = null;
            for (int r = 0; r < reps; r++) {
                MergeList.Options o = new MergeList.Options(k);
                o.maxDocFreq = maxDf;
                o.excludeTableId = q.tableId;
                last = MergeList.search(s, q.values, o);
                t[r] = last.nanos() / 1e6;
            }
            Arrays.sort(t);
            m.ms[i] = t[reps / 2];
            m.postings[i] = last.postingsScanned();
            m.cand[i] = last.candidatesTouched();
            m.qsize[i] = last.querySize();
            if (sink != null) sink.add(last);
            if (raw != null) raw.row(exp, index, k, maxDf, q.key, last.querySize(), last.postingsScanned(),
                    last.candidatesTouched(), f(m.ms[i]));
        }
        return m;
    }

    // ------------------------------------------------------------------ query sampling
    static void sampleQueries(Cfg cfg, List<Q> uniform, List<List<Q>> buckets) throws IOException {
        Random rnd = new Random(cfg.seed);
        long[] seenB = new long[BUCKET_LOW.length];
        for (int i = 0; i < BUCKET_LOW.length; i++) buckets.add(new ArrayList<>());
        long[] seenU = {0};
        TableReader.read(cfg.tables, cfg.poolTables, TableReader.DEFAULT_MAX_VALUE_CHARS, t -> {
            for (Column c : t.columns()) {
                int sz = c.size();
                if (sz < cfg.minQ || sz > cfg.maxQ) continue;
                // uniform reservoir
                seenU[0]++;
                int slot = -1;
                if (uniform.size() < cfg.queries) { slot = uniform.size(); uniform.add(null); }
                else { long j = (long) (rnd.nextDouble() * seenU[0]); if (j < cfg.queries) slot = (int) j; }
                if (slot >= 0) uniform.set(slot, new Q(c.key(), c.tableId(), new ArrayList<>(c.values())));
                // per-size-bucket reservoir
                int b = bucketOf(sz);
                if (b < 0) continue;
                seenB[b]++;
                List<Q> bl = buckets.get(b);
                int bs = -1;
                if (bl.size() < cfg.perBucket) { bs = bl.size(); bl.add(null); }
                else { long j = (long) (rnd.nextDouble() * seenB[b]); if (j < cfg.perBucket) bs = (int) j; }
                if (bs >= 0) bl.set(bs, new Q(c.key(), c.tableId(), new ArrayList<>(c.values())));
            }
        });
    }

    // ------------------------------------------------------------------ misc
    static Cfg parse(String[] a) {
        Cfg c = new Cfg();
        for (int i = 0; i < a.length; i++) {
            switch (a[i]) {
                case "--tables" -> c.tables = Paths.get(a[++i]);
                case "--work" -> c.work = Paths.get(a[++i]);
                case "--out" -> c.out = Paths.get(a[++i]);
                case "--sizes" -> c.sizes = Arrays.stream(a[++i].split(",")).mapToInt(x -> x.equals("all") ? 0 : Integer.parseInt(x.trim())).toArray();
                case "--ks" -> c.ks = Arrays.stream(a[++i].split(",")).mapToInt(x -> Integer.parseInt(x.trim())).toArray();
                case "--maxdfs" -> c.maxDfs = Arrays.stream(a[++i].split(",")).mapToInt(x -> Integer.parseInt(x.trim())).toArray();
                case "--baseline-size" -> c.baselineSize = Integer.parseInt(a[++i]);
                case "--queries" -> c.queries = Integer.parseInt(a[++i]);
                case "--per-bucket" -> c.perBucket = Integer.parseInt(a[++i]);
                case "--reps" -> c.reps = Integer.parseInt(a[++i]);
                case "--pool-tables" -> c.poolTables = Integer.parseInt(a[++i]);
                case "--seed" -> c.seed = Long.parseLong(a[++i]);
                case "--skip-build" -> c.skipBuild = true;
                default -> throw new IllegalArgumentException("Unknown option " + a[i]);
            }
        }
        if (c.tables == null) throw new IllegalArgumentException("--tables <file> is required");
        return c;
    }

    static void writeEnvironment(Cfg c) throws IOException {
        Runtime rt = Runtime.getRuntime();
        String s = "java.version=" + System.getProperty("java.version") + "\nos=" + System.getProperty("os.name") + " "
                + System.getProperty("os.version") + "\ncores=" + rt.availableProcessors() + "\nmax_heap_MiB="
                + rt.maxMemory() / 1048576 + "\nlucene=" + org.apache.lucene.util.Version.LATEST + "\nseed=" + c.seed
                + "\nqueries=" + c.queries + "\nreps=" + c.reps + "\nsizes=" + Arrays.toString(c.sizes) + "\n";
        Files.writeString(c.out.resolve("environment.txt"), s);
    }

    static double avg(double[] a) { return Arrays.stream(a).average().orElse(0); }
    static String f(double v) { return String.format(Locale.ROOT, "%.4f", v); }

    /** Tiny CSV writer. */
    static final class Csv implements AutoCloseable {
        final PrintWriter w;
        Csv(Path p, String header) throws IOException {
            w = new PrintWriter(Files.newBufferedWriter(p, StandardCharsets.UTF_8));
            w.println(header);
        }
        void row(Object... v) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < v.length; i++) { if (i > 0) sb.append(','); sb.append(v[i]); }
            w.println(sb);
        }
        @Override public void close() { w.close(); }
    }
}

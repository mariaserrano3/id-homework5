# Joinable Table Search with MergeList on Apache Lucene

Homework 5 – *Ingegneria dei Dati* (Prof. Paolo Merialdo), 13 December 2026.
Author: María Serrano Vallejera (student ID 675417) – individual submission.

Implementation of the **MergeList** algorithm for **Joinable Table Search** on top of **Apache Lucene 10.5**,
evaluated on the whole [Mentor "tables" dataset](https://gitlab.com/Rm3UofA/Mentor/Datasets) (550,271 Wikipedia tables, ~15 GB).
Every column is a Lucene document; each distinct normalised value is a term; the top-k columns by set overlap
are found by merging the sorted postings lists (`TermsEnum` / `PostingsEnum`) of the query values.

## Main results (whole dataset, laptop i7-1165G7, 16 GB RAM)
| | |
|---|---|
| Index | 2,354,578 columns, 25,087,570 postings, 569.9 MiB, built in 199.5 s |
| Exactness | 200/200 queries identical to brute force (k = 1…100) |
| Latency (k = 10) | median 0.35 ms · mean 4.78 ms · p95 25.4 ms |
| Speed-up vs. brute force | 49.9× – 99.0× |

Full report: [`docs/Homework5_Report_MaríaSerrano.pdf`](docs/Homework5_Report_MaríaSerrano.pdf) · slides: [`docs/Homework5_Slides_MaríaSerrano.pptx`](docs/Homework5_Slides_MaríaSerrano.pptx).

## Repository layout
```
pom.xml                          Maven project (Java 21+, Lucene 10.5.0, Jackson, JUnit 5)
src/main/java/hw5/               ValueNormalizer, Column, TableReader, Indexer, MergeList,
                                 BruteForce, MainCLI (index + interactive console), ExperimentRunner
src/test/java/hw5/               ToyDatasetTest (8 hand-made tables, 13 tests)
scripts/analyze_dataset.py       dataset statistics and distributions (PNG/CSV)
scripts/plot_results.py          figures from the experiment CSVs
stats_final/                     output of analyze_dataset.py on the whole dataset
results/                       CSVs and figures (results/figures) of the experiments E1–E8
data/sample_tables.json          8 real tables (the full dataset is NOT included, see below)
docs/                            report (PDF), slides, Spanish run guide
```

## Quick start (PowerShell)
```
mvn clean package                                           # builds target\hw5.jar and runs the 13 tests
java -Xmx6g -jar target\hw5.jar index <tables.json> idx_all  # index the dataset (≈5 min)
java -Xmx4g -jar target\hw5.jar cli idx_all                  # interactive console
java -Xmx11g -cp target\hw5.jar hw5.ExperimentRunner --tables <tables.json> --work work --out results --pool-tables 0 --baseline-size 0
python scripts\analyze_dataset.py --input <tables.json> --out stats_out
```
The console accepts `q v1; v2; v3`, `col <tableId> <i>`, `random`, `k <n>`, `maxdf <n>`, `exclude on|off`, `info`, `quit`.

## Data
The dataset (`tables.json`, JSON Lines, ~15 GB) is not included: download it from the Mentor repository.
Never open it in a text editor; all code reads it in streaming mode. `data/sample_tables.json` contains 8 real
tables to try the parser.

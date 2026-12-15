# VSK.SR in-place indexing benchmark

This harness compares a batch of stable-ID entry replacements with one full XML upload that applies the same edits. It builds from pinned backend revisions and the plugin in this checkout, seeds a disposable embedded eXist-db, and records commit time, time through a fake Algolia queue, and correctness receipts. No test databases, dictionary XML, or runtime dependency jars are checked into this repository.

**Repeat this benchmark on the replacement server before choosing a production cutoff.** The current data, provisional ceiling, and retest checklist are in the [rollout plan](../../docs/raskovnik/vsk-in-place-rollout.md).

## Prepare once

Use Python 3.6 or newer, sbt, Temurin JDK 21, a backend checkout containing the pinned revisions in `benchmark.py`, and the library directory of a clean eXist-db 6.4.1 distribution. On a Mac the Java directory in the eXist app bundle works. This step may resolve dependencies. It prints the path of a new scratch directory and writes the build log there.

```sh
run_dir=$(python3 benchmarks/vsk-in-place/benchmark.py prepare \
  --backend /path/to/raskovnik-backend \
  --exist-lib /path/to/exist-6.4.1/lib \
  --java-home /path/to/temurin-21)
```

The default sizes cover the current crossover estimates. Pass `--sizes 1000 5000 5500 6000 6500` to prepare just the planned retest cases, or `--smoke` for one- and three-entry pairs on a small subset of the pinned data. Build before timing. If comparing hosts, copy the prepared directory **before running a trial** so the inputs and jars are identical and each host creates its own seed. Preserve the directory basename, which begins with `raskovnik-vsk-bench.`.

## Run on the target host

On macOS, the launcher uses the local Temurin JDK, a network-deny sandbox, and an idle-sleep assertion held only during each JVM. Pass `--java-home` to `run` if needed. On Linux, preload the Java 21 Docker image pinned in `benchmark.py` or specify an already available matching image with `--image`. The launcher starts a fresh container with no network or published ports and only the scratch directory mounted. Do not mount or copy any deployed database data or install this benchmark into the local development eXist service.

```sh
python3 "$run_dir/benchmark.py" run patch:1000 full:1000 \
  full:5000 patch:5000 patch:5500 full:5500 \
  full:6000 patch:6000 patch:6500 full:6500
python3 "$run_dir/benchmark.py" report
```

The first run seeds the offline database. Every timed trial clones that seed. Use `full:6000:2 patch:6000:2` to repeat a close pair in reverse order. A finished trial is reused when you pass its name again. A failed trial keeps logs and any raw receipts, and can be retried by running both methods under a new pair number. For a failed seed, prepare a fresh scratch directory. Keep the host awake and free of unrelated load while timing. Discard samples affected by sleep or other known interference.

The `results/` directory contains the runtime identity, per-trial logs, scope and fake-sink receipts, and `pairs.json` for trials with matching XML and native and Algolia output. The report shows local medians without averaging hosts. Queue timing includes the commit and local extraction and diff, but no live Algolia delivery.

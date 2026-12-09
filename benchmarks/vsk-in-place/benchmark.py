#!/usr/bin/env python3
"""Build a portable, offline Raskovnik benchmark and run matched VSK.SR trials."""
import argparse
import datetime
import fcntl
import hashlib
import json
import os
import platform
import random
import re
import shutil
import statistics
import subprocess
import sys
import tempfile
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
PREFIX = "raskovnik-vsk-bench."
JDK_MAC = "/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home"
LINUX_IMAGE = "eclipse-temurin@sha256:fa4854e6057665066cb79953616671c20f32b96a85d6dd8b78db0762203924c4"
EXIST_VERSION = "6.4.1"
ENTRY_COUNT = 46967
BEFORE = "45593e29b16c73153ab373cab2f69270e9930d16"
AFTER = "5ccf5fb508e1b1f6a15c6f31df07b282874b3e96"
RULES = "data-core-v2026.12.4-1"
VSK_PATH = "dictionaries/VSK.SR/src/main/xar-resources/VSK.SR.pcified.xml"
RULES_PATH = "data-core/src/main/xar-resources/collection.xconf"
INPUTS = {
    "vsk-before.xml": (BEFORE, VSK_PATH, "0f5ab2790b6229fa314ca598c11c90ccef1a96d3243efe7ac476a193b9d12e0b"),
    "vsk-after.xml": (AFTER, VSK_PATH, "7d8e7f3004f239126f1bd3d24c49cd96194f46b4f27585e4b2c4560d6a6433cf"),
    "released-collection.xconf": (RULES, RULES_PATH, "aec1c75dfc85e8957f4be8f03a006bd85762e35b91b1395aca264d3da2b23592"),
}
REAL_ID = "VSK.SR.поткупље"
ENTRY = re.compile(br'<entryFree\b[^>]*\bxml:id="([^"]+)"[^>]*>.*?</entryFree>', re.S)
LEMMA = re.compile(br'<form type="lemma"><orth norm="([^"]+)">([^<&]+)</orth>')
WRAPPER = b'<fixture xmlns="http://www.tei-c.org/ns/1.0" xmlns:r="http://raskovnik.org" xmlns:ras="http://raskovnik.org/ns/1.0">'
SEED_SHA = "57a73bd77eaa1921705e7ec7b55489272dc71e4824a42c694b52294a34f93217"
DEFAULT_SIZES = (1, 1000, 5000, 5500, 6000, 6500, 7000)
TIMES = ("patch_commit_s", "full_commit_s", "patch_queue_s", "full_queue_s")


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def write(path, data):
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    tmp.replace(path)


def git(repo, *args):
    return subprocess.check_output(["git", "-C", str(repo), *args])


def collect_fixtures(backend, folder, sizes, smoke):
    pinned = {}
    for name, (rev, path, digest) in INPUTS.items():
        blob = git(backend, "show", f"{rev}:{path}")
        require(sha(blob) == digest, f"Unexpected bytes for {rev}:{path}")
        pinned[name] = blob
    before, after = pinned["vsk-before.xml"], pinned["vsk-after.xml"]
    entries = list(ENTRY.finditer(before))
    ids = [m[1].decode() for m in entries]
    require(len(entries) == len(set(ids)) == ENTRY_COUNT, "Unexpected entry count or duplicate IDs")
    i = ids.index(REAL_ID)
    real = next(m[0] for m in ENTRY.finditer(after) if m[1].decode() == REAL_ID)
    require(before[:entries[i].start()] + real + before[entries[i].end():] == after,
            "The historical edit must replace exactly one entry")
    candidates = [k for k, m in enumerate(entries) if k != i and LEMMA.search(m[0])]
    random.Random(1208).shuffle(candidates)
    require(max(sizes) <= len(candidates) + 1, "Not enough eligible distinct entries")
    changes = [(i, real, None)]
    for ordinal, k in enumerate(candidates[:max(sizes) - 1]):
        term = "тестизменапојма" + "".join(chr(0x430 + int(d)) for d in str(ordinal))
        new = f'<form type="lemma"><orth norm="{term}">{term}</orth>'.encode()
        changes.append((k, LEMMA.sub(new, entries[k][0], count=1), term))
    keep = {i - 1, i, i + 1, *candidates[:max(sizes) - 1]} if smoke else set(range(ENTRY_COUNT))

    def document(replacements):
        chunks, offset = [], 0
        for k, entry in enumerate(entries):
            chunks.extend((before[offset:entry.start()], replacements.get(k, entry[0]) if k in keep else b""))
            offset = entry.end()
        chunks.append(before[offset:])
        return b"".join(chunks)

    (folder / "seed.xml").write_bytes(document({}))
    (folder / "released-collection.xconf").write_bytes(pinned["released-collection.xconf"])
    (folder / "entry-id.txt").write_text(REAL_ID + "\n", encoding="utf-8")
    (folder / "old-norm.txt").write_bytes(LEMMA.search(entries[i][0])[1] + b"\n")
    (folder / "neighbors.txt").write_text("\n".join(ids[i - 1:i + 2]) + "\n", encoding="utf-8")
    manifest = {}
    for n in sizes:
        case = changes[:n]
        batch = WRAPPER + b"".join(body for _, body, _ in case) + b"</fixture>"
        full = document({k: body for k, body, _ in case})
        (folder / f"batch-{n}.xml").write_bytes(batch)
        (folder / f"full-{n}.xml").write_bytes(full)
        manifest[str(n)] = {"patch_sha256": sha(batch), "full_sha256": sha(full),
                            "edits": [{"id": ids[k], "term": term} for k, _, term in case]}
    return {"entries": len(keep), "seed_sha256": sha((folder / "seed.xml").read_bytes()),
            "smoke": smoke, "cases": manifest, "input_pins": INPUTS}


def build_runtime(args, root):
    runtime = sorted(args.exist_lib.glob("*.jar"))
    for name in ("core", "index-lucene", "index-ngram", "index-range"):
        require(any(p.name == f"exist-{name}-{EXIST_VERSION}.jar" for p in runtime),
                f"Expected eXist {EXIST_VERSION} {name} jar in --exist-lib")
    require(not any("algolia" in p.name.lower() for p in runtime), "Use clean upstream eXist libraries")
    # Compile a pair of scratch-harness sources in the project's existing test build.
    # Only the benchmark classes and the packaged main plugin are copied into the runtime.
    sources = ", ".join(f"file({json.dumps(str(HERE / n))})" for n in ("NativeBench.java", "BatchFakeSink.scala"))
    build = ["sbt", "--batch",
             f"set Test / unmanagedSources ++= Seq({sources})",
             'set Test / javacOptions := Seq("--release", "17", "-proc:none")',
             "Test / compile", "show Compile / packageBin", "export Test / fullClasspath"]
    repo = HERE.parents[1]
    env = dict(os.environ, JAVA_HOME=str(args.java_home), PATH=str(args.java_home / "bin") + os.pathsep + os.environ["PATH"])
    log = root / "build.log"
    with log.open("w", encoding="utf-8") as out:
        proc = subprocess.run(build, cwd=repo, env=env, stdout=out, stderr=subprocess.STDOUT)
    require(proc.returncode == 0, f"Benchmark build failed. See {log}")
    lines = log.read_text(encoding="utf-8").splitlines()
    exports = [line.strip() for line in lines if line.startswith("/") and os.pathsep in line and "/test-classes" in line]
    packages = [Path(line[len("[info] "):].strip()) for line in lines
                if line.startswith("[info] /") and Path(line[len("[info] "):].strip()).name.startswith("exist-algolia-index_") and line.strip().endswith(".jar")]
    require(len(exports) == len(packages) == 1, f"Could not identify the sbt classpath and package in {log}")
    cp = [Path(path) for path in exports[0].split(os.pathsep)]
    test_classes = next(p for p in cp if p.is_dir() and p.name == "test-classes")
    for package, pattern in (("offline/batch", "NativeBench*.class"),
                             ("org/humanistika/exist/index/algolia", "BatchFakeSink*.class")):
        compiled = list((test_classes / package).glob(pattern))
        require(compiled, f"Missing benchmark classes under {test_classes / package}")
        for path in compiled:
            dest = root / "classes" / path.relative_to(test_classes)
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(path, dest)
    shutil.copyfile(packages[0], root / "plugin.jar")
    deps = []
    for i, path in enumerate(p for p in cp if p.is_file() and p.suffix == ".jar"):
        rel = f"deps/{i:03d}-{path.name}"
        shutil.copyfile(path, root / rel)
        deps.append(rel)
    for path in runtime:
        shutil.copyfile(path, root / "runtime" / path.name)
    return dict(plugin_commit=git(repo, "rev-parse", "HEAD").decode().strip(),
                plugin_sha256=sha((root / "plugin.jar").read_bytes()),
                exist_version=EXIST_VERSION, classpath=["classes", "plugin.jar", *deps, "runtime/*"])


def prepare(args):
    require(not args.smoke or args.sizes is None, "--smoke uses one- and three-entry cases")
    sizes = sorted(set((1, 3) if args.smoke else args.sizes or DEFAULT_SIZES))
    require(all(n > 0 for n in sizes), "Batch sizes must be positive")
    root = Path(tempfile.mkdtemp(prefix=PREFIX, dir=args.scratch_parent)).resolve()
    for name in ("fixtures", "deps", "runtime", "classes", "data", "results", "jvm-tmp"):
        (root / name).mkdir()
    try:
        manifest = collect_fixtures(args.backend, root / "fixtures", sizes, args.smoke)
        build = build_runtime(args, root)
        for name in ("benchmark.py", "exist-conf.xml", "log4j2.xml", "replace-batch.xq", "probe.xq"):
            shutil.copyfile(HERE / name, root / name)
        write(root / "benchmark.json", {"fixtures": manifest, "build": build})
    except Exception:
        print(f"Preparation stopped. Scratch files are in {root}", file=sys.stderr)
        raise
    print(root)


def runtime_command(root, args, manifest):
    mac = platform.system() == "Darwin"
    if mac:
        jroot = root
        # The assertion lasts only while this JVM runs and prevents an idle sleep from skewing a trial.
        prefix = ["/usr/bin/caffeinate", "-i", "/usr/bin/sandbox-exec", "-p",
                  "(version 1) (allow default) (deny network*)", str(args.java_home / "bin/java")]
    else:
        require(platform.system() == "Linux", "Run on macOS or Docker on Linux")
        jroot = Path("/bench") / root.name
        prefix = ["docker", "run", "--rm", "--pull", "never", "--network", "none", "--read-only",
                  "--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--pids-limit", "256",
                  "--memory", "6g", "--cpus", "8", "--cpu-shares", "256", "--user", f"{os.getuid()}:{os.getgid()}",
                  "--mount", f"type=bind,source={root},target={jroot}", "--workdir", str(jroot),
                  "--tmpfs", "/tmp:rw,noexec,nosuid,size=64m", "--entrypoint", "java", args.image]
    env = {"PATH": os.defpath + ":/usr/sbin:/sbin", "LANG": "en_US.UTF-8"}
    docker = shutil.which("docker")
    if not mac:
        require(docker is not None, "Docker is required to deny networking to the Linux benchmark")
        prefix[0] = docker
    version = subprocess.check_output(prefix + ["-version"], env=env, stderr=subprocess.STDOUT).decode("utf-8")
    require(re.search(r'version "21[."]', version), "Use Temurin Java 21 for the benchmark")
    opts = ["-Xms1g", "-Xmx4g", "-XX:ActiveProcessorCount=8", "-Dfile.encoding=UTF-8",
            "-Dbenchmark.fake.algolia=true", f"-Dexist.home={jroot}", f"-Djava.io.tmpdir={jroot / 'jvm-tmp'}",
            f"-Dlog4j.configurationFile={jroot / 'log4j2.xml'}", "-cp",
            ":".join(str(jroot / file) for file in manifest["build"]["classpath"]), "offline.batch.NativeBench", str(jroot)]
    return prefix + opts, env, jroot, version.splitlines()[0]


def validate(scope, n, manifest, probe, receipt):
    count = manifest["entries"]
    require(probe["entry_count"] == receipt["records"] == count, "Unexpected XML or Algolia entry count")
    require(receipt["queued_at_commit"] in (0, 1) and len(receipt["batches"]) == 1, "Expected one queued, confirmed delivery")
    batch = receipt["batches"][0]
    require(batch["index"] == "ras", "Unexpected fake index")
    if scope == "seed":
        require(not batch["updates"] and not batch["deletions"] and len(batch["additions"]) == count, "Seed projection mismatch")
        if not manifest["smoke"]:
            require(probe["resource_sha256"] == SEED_SHA, "Unexpected stored seed XML")
        return
    require(not batch["additions"] and not batch["deletions"] and len(batch["updates"]) == n - 1, "Unexpected update delta")
    case = manifest["cases"][str(n)]["edits"]
    seen = set(receipt["native_entry_ids"])
    if scope == "patch":
        require(receipt["native_root_events"] == 0 and seen == {e["id"] for e in case}, "Wrong native update scope")
    else:
        require(receipt["native_root_events"] > 0 and len(seen) == count, "Expected full-document native indexing")
    for item in case[1:3]:
        for field in ("lemma", "range", "ngram"):
            require(item["id"] in probe["lookup"][item["term"]][field], f"{field} did not find {item['id']}")


def run(args):
    root = HERE
    require(root.name.startswith(PREFIX) and (root / "benchmark.json").is_file(), "Run the prepared copy of benchmark.py")
    conf = read(root / "benchmark.json")
    manifest = conf["fixtures"]
    plan = []
    for job in args.jobs:
        m = re.fullmatch(r"(patch|full):([1-9][0-9]*)(?::([1-9][0-9]*))?", job)
        require(m and m[2] in manifest["cases"], f"Unknown or unprepared trial {job}")
        plan.append((m[1], int(m[2]), int(m[3] or 1)))
    data, results = root / "data", root / "results"
    for folder in (data, results, root / "fixtures", root / "jvm-tmp"):
        require(folder.resolve().parent == root, f"Not a local scratch directory: {folder}")
    with (root / "run.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        jcmd, env, jroot, version = runtime_command(root, args, conf)
        trial_path, pair_path = results / "trials.json", results / "pairs.json"
        trials = read(trial_path) if trial_path.exists() else {}
        pairs = read(pair_path) if pair_path.exists() else {}
        identity = dict(host=platform.node(), os=platform.platform(), java=version, **conf["build"])
        identity["container_image"] = None if platform.system() == "Darwin" else args.image
        environment = results / "environment.json"
        require(not environment.exists() or read(environment) == identity, "Do not resume a seed on a different runtime or host")
        require(sha((root / "plugin.jar").read_bytes()) == identity["plugin_sha256"], "Plugin binary changed")
        write(environment, identity)

        def trial(scope, n=0, repeat=0):
            name = "seed" if scope == "seed" else f"{scope}-{n}-{repeat}"
            if name in trials:
                # A manifest entry is written only after the JVM finished and passed scope checks.
                return
            db = data / name
            output, log = results / f"{name}.json", results / f"{name}.log"
            require(not (db.exists() or output.exists() or log.exists()), f"Partial trial {name}. Use a fresh run or a new repeat number.")
            filename = "seed.xml" if scope == "seed" else f"{'batch' if scope == 'patch' else 'full'}-{n}.xml"
            asset = root / "fixtures" / filename
            expected = manifest["seed_sha256"] if scope == "seed" else manifest["cases"][str(n)][scope + "_sha256"]
            require(sha(asset.read_bytes()) == expected, f"Input changed: {filename}")
            if scope != "seed":
                cp = ["/bin/cp", "-cR"] if platform.system() == "Darwin" else ["/bin/cp", "--reflink=auto", "-Rp"]
                subprocess.run(cp + [str(data / "seed"), str(db)], check=True)
            inside = lambda p: str(jroot / p.relative_to(root))
            print(f"START {name}", flush=True)
            start, clock = time.monotonic(), time.time()
            now = datetime.datetime.now(datetime.timezone.utc).isoformat()
            try:
                with log.open("w") as out:
                    proc = subprocess.run(jcmd + [scope, inside(db), inside(asset), inside(output)],
                                          env=env, cwd=root, stdout=out, stderr=subprocess.STDOUT, timeout=3600)
                elapsed, wall = time.monotonic() - start, time.time() - clock
                require(proc.returncode == 0, f"Benchmark failed. See {log}")
                raw = read(results / f"{name}.json.fake.json")
                probe = read(output)
                validate(scope, n, manifest, probe, raw)
                require(abs(wall - elapsed) < 15, f"Host clock or sleep pause during {name}; keep raw receipts but do not use this sample")
                trials[name] = {"size": n, "repeat": repeat, "commit_s": raw["commit_seconds"],
                                "queue_s": raw["commit_plus_drain_seconds"], "started_utc": now,
                                "process_s": elapsed, "wall_s": wall}
                write(trial_path, trials)
                print(f"DONE {name} commit {trials[name]['commit_s']:.2f}s, queue drained {trials[name]['queue_s']:.2f}s", flush=True)
            finally:
                if scope != "seed" and db.exists():
                    shutil.rmtree(db)

        trial("seed")
        require((data / "seed").is_dir() and not (data / "seed").is_symlink(), "Missing offline seed")
        for scope, n, repeat in plan:
            trial(scope, n, repeat)
            names = [f"{mode}-{n}-{repeat}" for mode in ("patch", "full")]
            if not all(name in trials for name in names):
                continue
            patch, full = trials[names[0]], trials[names[1]]
            outputs = [read(results / f"{name}.json") for name in names]
            receipts = [read(results / f"{name}.json.fake.json") for name in names]
            require(outputs[0] == outputs[1], f"{n} edits have different stored XML or native search results")
            for key in ("snapshot_sha256", "batches"):
                require(receipts[0][key] == receipts[1][key], f"{n} edits have different Algolia {key}")
            pairs[f"{n}:{repeat}"] = dict(zip(TIMES, (patch["commit_s"], full["commit_s"], patch["queue_s"], full["queue_s"])),
                                           size=n, repeat=repeat, xml_sha256=outputs[0]["resource_sha256"],
                                           algolia_sha256=receipts[0]["snapshot_sha256"])
            write(pair_path, pairs)
            print(f"PARITY {n} edits, pair {repeat}", flush=True)


def report(_args):
    require((HERE / "benchmark.json").is_file(), "Report from a prepared run")
    pairs = read(HERE / "results/pairs.json")
    print("| Edits | Pairs | In-place commit (s) | Full upload commit (s) | In-place queue (s) | Full upload queue (s) |")
    print("| ---: | ---: | ---: | ---: | ---: | ---: |")
    for n in sorted({p["size"] for p in pairs.values()}):
        group = [p for p in pairs.values() if p["size"] == n]
        cells = [f"{statistics.median(p[k] for p in group):.2f}" for k in TIMES]
        print("| " + " | ".join([f"{n:,}", str(len(group)), *cells]) + " |")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command")
    prepare_cmd = commands.add_parser("prepare", help="build a new portable scratch directory from pinned inputs")
    prepare_cmd.add_argument("--backend", type=Path, required=True)
    prepare_cmd.add_argument("--exist-lib", type=Path, required=True, help="directory with clean eXist 6.4.1 jars")
    prepare_cmd.add_argument("--scratch-parent", type=Path, default=Path("/tmp"))
    prepare_cmd.add_argument("--sizes", type=int, nargs="+")
    prepare_cmd.add_argument("--smoke", action="store_true", help="use a small subset of the pinned data")
    prepare_cmd.set_defaults(func=prepare)
    run_cmd = commands.add_parser("run", help="run a prepared case as patch:SIZE[:PAIR] or full:SIZE[:PAIR]")
    run_cmd.add_argument("jobs", nargs="+")
    run_cmd.add_argument("--image", default=LINUX_IMAGE, help="preloaded Java 21 image for Docker on Linux")
    run_cmd.set_defaults(func=run)
    for cmd in (prepare_cmd, run_cmd):
        cmd.add_argument("--java-home", type=Path, default=Path(os.environ.get("JAVA_HOME", JDK_MAC)))
    commands.add_parser("report", help="print per-size timing medians for verified matched pairs").set_defaults(func=report)
    args = parser.parse_args()
    if args.command is None:
        parser.error("choose prepare, run, or report")
    args.func(args)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        sys.exit(f"Benchmark stopped: {error}")

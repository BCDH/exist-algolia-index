#!/usr/bin/env python3
"""Fail-closed checks for a manually approved, exact-artifact plugin release."""

import argparse
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from urllib.parse import quote
import zipfile

REPO = "BCDH/exist-algolia-index"
API = f"repos/{REPO}"
WORKFLOW = ".github/workflows/release.yml"
SCANNER = "docker.io/aquasec/trivy:0.77.0@sha256:2549d88efbca87517ad102cbd43e741624b5ecd04cb86fa17798774f5a80844c"
CHECKS = {f"Build and Test Assembly ({os_name}, {java})"
          for os_name in ("ubuntu-latest", "macos-26-intel", "windows-latest")
          for java in (17, 21)} | {"Release workflow fixtures"}
VERSION = re.compile(r"(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)")
OID = re.compile(r"[0-9a-f]{40}")
DIGEST = re.compile(r"[0-9a-f]{64}")
DB_NAMES = ("db", "java-db")
# These are known to ship, including when sbt-assembly discards their Maven metadata.
SENTINELS = {
    "com.fasterxml.jackson.core:jackson-core": "com/fasterxml/jackson/core/json/PackageVersion.class",
    "com.fasterxml.jackson.core:jackson-databind": "com/fasterxml/jackson/databind/cfg/PackageVersion.class",
    "org.scala-lang:scala-library": "scala/Option.class",
    "com.algolia:algoliasearch-common": "com/algolia/search/APIClient.class",
}


def need(ok, message):
    if not ok:
        raise ValueError(message)


def run(*argv, **kwargs):
    return subprocess.run(argv, check=True, text=True, **kwargs)


def get(*argv):
    return run(*argv, stdout=subprocess.PIPE).stdout.strip()


def api(path, *, paginate=False, payload=None):
    cmd = ["gh", "api"]
    if paginate:
        cmd += ["--paginate", "--slurp"]
    if payload is not None:
        cmd += ["--method", "POST", "--input", "-"]
    result = run(*cmd, f"{API}/{path}", input=json.dumps(payload) if payload is not None else None,
                 stdout=subprocess.PIPE)
    return json.loads(result.stdout)


def sha256(path):
    digest = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def semver(version):
    need(isinstance(version, str) and VERSION.fullmatch(version), "Expected a stable x.y.z version")
    return tuple(map(int, version.split(".")))


def bump(version, kind):
    major, minor, patch = semver(version)
    need(kind in ("patch", "minor", "major"), "Declare a patch, minor, or major bump in the release PR")
    return {"patch": (major, minor, patch+1), "minor": (major, minor+1, 0), "major": (major+1, 0, 0)}[kind]


def validate_plan(plan, version, base):
    need(isinstance(plan, dict) and set(plan) == {"base_tag", "bump", "rationale", "notes", "staging_required"},
         "release-plan.json must declare base_tag, bump, rationale, notes, and staging_required")
    need(plan["base_tag"] == base, "The release PR baseline is not the latest published stable release")
    need(all(isinstance(plan[key], str) and plan[key].strip() for key in ("rationale", "notes")),
         "The release PR must explain its version and include release notes")
    need(isinstance(plan["staging_required"], bool), "staging_required must be a boolean")
    need(semver(version) == bump(base[1:], plan["bump"]),
         f"Version {version} does not match the reviewed {plan['bump']} bump from {base}")


def read_plan():
    need(Path("release-plan.json").is_file(), "Merge a reviewed release-plan.json before preparing a release")
    plan = json.loads(Path("release-plan.json").read_text())
    version = re.fullmatch(r'\s*ThisBuild\s*/\s*version\s*:=\s*"([^"\n]+)"\s*', Path("version.sbt").read_text())
    need(version is not None, "Missing a literal version in version.sbt")
    return plan, version.group(1)


def stable_releases():
    return [release for page in api("releases?per_page=100", paginate=True) for release in page
            if not release.get("draft") and not release.get("prerelease")
            and release["tag_name"].startswith("v") and VERSION.fullmatch(release["tag_name"][1:])]


def validate_head():
    sha = os.environ.get("GITHUB_SHA", "")
    need(os.environ.get("GITHUB_REPOSITORY") == REPO and os.environ.get("GITHUB_REF") == "refs/heads/main"
         and os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch" and OID.fullmatch(sha),
         "Release operations require manual dispatch on main in the canonical repository")
    need(get("git", "rev-parse", "HEAD") == sha, "Checkout is not the dispatched commit")
    need(api("git/ref/heads/main")["object"]["sha"] == sha, "Release branch moved since dispatch")
    return sha


def check_baseline(plan, version, sha, *, allow_completed=False):
    releases = stable_releases()
    expected = f"v{version}"
    if allow_completed:
        need(releases and max(releases, key=lambda x: semver(x["tag_name"][1:]))["tag_name"] in
             (expected, plan.get("base_tag")), "A newer release superseded this candidate")
        releases = [p for p in releases if p["tag_name"] != expected]
    need(releases, "No published stable release baseline was found")
    base = max(releases, key=lambda x: semver(x["tag_name"][1:]))["tag_name"]
    validate_plan(plan, version, base)
    run("git", "merge-base", "--is-ancestor", f"refs/tags/{base}^{{commit}}", sha)
    changed = get("git", "diff", "--name-only", f"refs/tags/{base}", sha).splitlines()
    need(plan["staging_required"] or not any(p == "build.sbt" or p.startswith(("src/main/", "project/"))
                                              for p in changed),
         "Plugin runtime or build changes require staging validation in the release plan")


def validate_ci(sha):
    runs = [r for page in api(f"actions/workflows/ci.yml/runs?branch=main&event=push&head_sha={sha}&per_page=100",
                              paginate=True) for r in page["workflow_runs"]]
    need(runs and runs[0]["head_sha"] == sha and runs[0]["head_branch"] == "main"
         and runs[0]["event"] == "push" and runs[0]["conclusion"] == "success",
         "The latest main CI push for the exact release commit must pass")
    current = runs[0]
    jobs = [j for page in api(f"actions/runs/{current['id']}/jobs?filter=latest&per_page=100", paginate=True)
            for j in page["jobs"]]
    need(CHECKS <= {j["name"] for j in jobs if j["conclusion"] == "success"},
         "The Java 17/21 CI matrix and release workflow fixtures must all pass")
    return current["id"]


def utc(s):
    v = dt.datetime.fromisoformat(re.sub(r"(\.\d{6})\d+", r"\1", s).replace("Z", "+00:00"))
    need(v.tzinfo is not None, "Missing time zone in scan evidence")
    return v


def fresh_databases(dbs, now):
    need(set(dbs) == set(DB_NAMES), "Both vulnerability and Java database receipts are required")
    for key in DB_NAMES:
        db = dbs[key]
        need(utc(db["UpdatedAt"]) <= now + dt.timedelta(minutes=5) and utc(db["NextUpdate"]) > now,
             f"Scanner database {key} is stale or invalid")


def coordinates(report):
    need(isinstance(report.get("Results"), list), "Missing archive scan output")
    packages = set()
    findings = set()
    for result in report["Results"]:
        for p in result.get("Packages", []):
            packages.add((p["Name"], p["Version"]))
        for v in result.get("Vulnerabilities", []):
            if v.get("Severity") in ("HIGH", "CRITICAL"):
                findings.add(f"{v['PkgName']}@{v['InstalledVersion']}#{v['VulnerabilityID']}")
    return packages, findings


def verify_manifest(jar, version, sha):
    with zipfile.ZipFile(jar) as archive:
        fields = dict(line.split(": ", 1) for line in archive.read("META-INF/MANIFEST.MF").decode().splitlines()
                      if ": " in line)
    need(fields.get("Git-Commit") == sha and fields.get("Implementation-Version") == version,
         "Assembly manifest does not describe the exact release commit and version")


def scan_coverage(assembly_jar, inputs, assembly_report, dependency_report, own_classes):
    need(assembly_report.get("SchemaVersion") == 2 and assembly_report.get("ArtifactType") == "filesystem"
         and Path(assembly_report.get("ArtifactName", "")).name == "assembly", "Missing exact-assembly scan receipt")
    # A flattened JAR can have no Maven metadata. Prove coverage from separately scanned originals.
    direct, findings = coordinates({"Results": assembly_report.get("Results", [])})
    _, extra = coordinates(dependency_report)
    by_archive = {}
    for result in dependency_report["Results"]:
        for p in result.get("Packages", []):
            target = Path(p.get("FilePath", result["Target"])).name
            by_archive.setdefault(target, set()).add((p["Name"], p["Version"]))
    need(all(p.name in by_archive for p in inputs), "Scanner did not identify every runtime and assembly input JAR")
    need(Path(own_classes).is_dir(), "Missing compiled plugin classes for assembly inventory")
    by_class = {}
    versions = {}
    iv = {entry: name for name, entry in SENTINELS.items()}
    for p in inputs:
        with zipfile.ZipFile(p) as dep:
            for entry in dep.namelist():
                if not entry.endswith(".class"):
                    continue
                checksum = hashlib.sha256(dep.read(entry)).digest()
                by_class.setdefault(entry, set()).add(checksum)
                if entry in iv:
                    versions.setdefault((entry, checksum), set()).update(v for n, v in by_archive[p.name] if n == iv[entry])
    for p in Path(own_classes).rglob("*.class"):
        by_class.setdefault(p.relative_to(own_classes).as_posix(), set()).add(hashlib.sha256(p.read_bytes()).digest())
    with zipfile.ZipFile(assembly_jar) as archive:
        verified = {}
        unknown = []
        levels = []
        for entry in archive.namelist():
            if not entry.endswith(".class"):
                continue
            data = archive.read(entry)
            if not entry.startswith("META-INF/"):
                levels.append(int.from_bytes(data[6:8], "big"))
            checksum = hashlib.sha256(data).digest()
            if checksum not in by_class.get(entry, ()):
                unknown.append(entry)
            if entry in iv:
                matching = versions.get((entry, checksum), set())
                need(len(matching) == 1, f"Cannot match bundled {iv[entry]} to exactly one recognized scanned version")
                verified[iv[entry]] = next(iter(matching))
        need(levels and max(levels) <= 52, "Assembly contains root classes that cannot run on Java 8")
        need(not unknown, f"Unaccounted-for assembly classes: {', '.join(unknown[:5])}")
        need(set(verified) == set(SENTINELS), "Missing expected bundled components; review the inventory deliberately")
    return {"assembly_packages": len(direct), "scanned_input_archives": len(by_archive),
            "verified_bundled": verified, "high_critical": sorted(findings | extra)}


def export_jars(commands, build_dir):
    transcript = get("sbt", "--batch", "-Dfile.encoding=UTF-8", "; ".join([*commands, "releaseInputs"]))
    (build_dir / "classpath.log").write_text(transcript + "\n")
    lines = re.sub(r"\033\[[0-?]*[ -/]*[@-~]", "", transcript).splitlines()

    def field(name):
        values = [line[len(name) + 1:] for line in lines if line.startswith(name + "=")]
        need(len(values) == 1 and values[0], f"Missing or duplicate sbt output for {name}")
        return values[0]

    jars = set()
    for name in ("release-runtime", "release-assembly"):
        paths = [Path(value) for value in field(name).split(os.pathsep)]
        need(all(p.suffix == ".jar" and p.is_absolute() and p.is_file() for p in paths),
             f"Incomplete JAR inventory for {name}")
        jars.update(paths)
    classes = Path(field("release-classes"))
    need(classes.is_absolute() and classes.is_dir(), "Missing compiled plugin classes")
    return sorted(jars), classes


def prepare(output):
    sha = validate_head()
    plan, version = read_plan()
    check_baseline(plan, version, sha)
    ci_run = validate_ci(sha)
    recipients = [os.environ.get(k, "") for k in ("MAINTAINER_AGE_RECIPIENT", "PUBLISHER_AGE_RECIPIENT")]
    need(len(set(recipients)) == 2 and all(r.startswith(("age1", "age1pq1")) for r in recipients),
         "Configure two distinct age public recipients before preparing a candidate")
    run("git", "diff", "--check", f"refs/tags/{plan['base_tag']}", sha)
    for helper in ("exist-common", "exist-local", "exist-stage", "exist-stage-remote"):
        run("bash", "-n", f"scripts/{helper}.sh")
    run("./scripts/test-indexing-status-verifier.sh")
    name = f"exist-algolia-index-assembly-{version}.jar"
    output = Path(output)
    output.mkdir()
    with tempfile.TemporaryDirectory() as work:
        work = Path(work).resolve()
        for directory in ("runtime", "assembly"):
            (work / directory).mkdir()
        jars, classes = export_jars(["testFull", "assembly"], work)
        jar = work / "assembly" / name
        shutil.copyfile(Path("target/scala-2.13") / name, jar)
        verify_manifest(jar, version, sha)
        inputs = [work / "runtime" / f"{idx:03d}-{original.name}" for idx, original in enumerate(jars)]
        for original, scan_path in zip(jars, inputs):
            shutil.copyfile(original, scan_path)
        scanner = ["docker", "run", "--rm", "--user", f"{os.getuid()}:{os.getgid()}",
                   "-v", f"{work}:/scan", SCANNER, "--cache-dir", "/scan/cache"]
        for directory in ("assembly", "runtime"):
            run(*scanner, "rootfs", "--scanners", "vuln", "--list-all-pkgs", "--format", "json",
                "--timeout", "10m", "--no-progress", "--output", f"/scan/{directory}.json", f"/scan/{directory}")
        dbs = {k: json.loads((work / "cache" / k / "metadata.json").read_text()) for k in DB_NAMES}
        now = dt.datetime.now(dt.timezone.utc)
        fresh_databases(dbs, now)
        reports = [json.loads((work/f"{d}.json").read_text()) for d in ("assembly", "runtime")]
        coverage = scan_coverage(jar, inputs, *reports, classes)
        evidence = {"sha": sha, "version": version, "ci_run": ci_run, "jar_sha256": sha256(jar), "plan": plan,
                    "scanned_at": now.isoformat(), "scanner": SCANNER, "database": dbs, "coverage": coverage}
        (work / "candidate.json").write_text(json.dumps(evidence, indent=2) + "\n")
        (work / "scanner-version.txt").write_text(get(*scanner, "--version") + "\n")
        (work / "inputs.json").write_text(json.dumps({p.name: sha256(p) for p in inputs}, indent=2) + "\n")
        bundle = work / "candidate.zip"
        with zipfile.ZipFile(bundle, "w", zipfile.ZIP_DEFLATED) as z:
            for filename in ("candidate.json", "assembly.json", "runtime.json", "scanner-version.txt", "inputs.json"):
                z.write(work / filename, filename)
            z.write(jar, name)
        run("age", "-r", recipients[0], "-r", recipients[1], "-o", str(output / "candidate.zip.age"), str(bundle))
    summary = f"Candidate v{version}\n\nCommit `{sha}`\n\nJAR SHA-256 `{evidence['jar_sha256']}`\n"
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as f:
            f.write(summary)
    print(summary)


def validate_review(review, evidence):
    need(isinstance(review, dict) and set(review) == {"security_record_sha256", "staging", "findings"},
         "Supply a review with security_record_sha256, staging, and findings")
    need(isinstance(review["security_record_sha256"], str) and DIGEST.fullmatch(review["security_record_sha256"]),
         "Provide the SHA-256 of the maintainer's completed security review")
    need(review["staging"] == "passed" or (review["staging"] == "not-required"
                                          and not evidence["plan"]["staging_required"]),
         "The exact JAR needs an accepted staging check")
    findings = review["findings"]
    need(isinstance(findings, dict) and set(findings) == set(evidence["coverage"]["high_critical"])
         and all(d in ("not-applicable", "accepted") for d in findings.values()),
         "Every high/critical finding needs a reviewed, exact-candidate disposition")


def validate_prepare_run(data, sha):
    need(data["head_sha"] == sha and data["head_branch"] == "main" and data["event"] == "workflow_dispatch"
         and data["path"] == WORKFLOW and data["conclusion"] == "success"
         and data["head_repository"]["full_name"] == REPO, "The candidate run is not an accepted prepare run on this main commit")


def verify(destination):
    sha = validate_head()
    plan, version = read_plan()
    check_baseline(plan, version, sha, allow_completed=True)
    number, digest = (os.environ.get(k, "") for k in ("PREPARE_RUN_ID", "EXPECTED_JAR_SHA256"))
    need(re.fullmatch(r"[1-9][0-9]{0,20}", number) and DIGEST.fullmatch(digest), "Provide a prepare run ID and exact JAR SHA-256")
    source = api(f"actions/runs/{number}")
    validate_prepare_run(source, sha)
    artifact_name = f"encrypted-candidate-{sha}-{source['run_attempt']}"
    matches = [a for p in api(f"actions/runs/{number}/artifacts?per_page=100", paginate=True) for a in p["artifacts"]
               if a["name"] == artifact_name and not a["expired"]]
    need(len(matches) == 1, "Expected one unexpired encrypted artifact from this prepare attempt")
    identity = os.environ.get("PUBLISHER_AGE_IDENTITY", "")
    need(identity.startswith("AGE-SECRET-KEY-") or identity.startswith("AGE-SECRET-KEY-PQ-"),
         "Protected publisher age identity is missing")
    destination = Path(destination)
    destination.mkdir()
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        encrypted = work / "encrypted.zip"
        with encrypted.open("wb") as stream:
            subprocess.run(["gh", "api", f"{API}/actions/artifacts/{matches[0]['id']}/zip"], check=True, stdout=stream)
        need(matches[0].get("digest") == "sha256:" + sha256(encrypted), "Actions artifact digest mismatch")
        envelope = work / "candidate.zip.age"
        with zipfile.ZipFile(encrypted) as z:
            need(z.namelist() == [envelope.name], "Unexpected encrypted artifact contents")
            envelope.write_bytes(z.read(envelope.name))
        key_file = work / "identity"
        key_file.touch(mode=0o600)
        key_file.write_text(identity.rstrip() + "\n")
        candidate = work / "candidate.zip"
        run("age", "-d", "-i", str(key_file), "-o", str(candidate), str(envelope))
        with zipfile.ZipFile(candidate) as z:
            evidence = json.loads(z.read("candidate.json"))
            jar = destination / f"exist-algolia-index-assembly-{version}.jar"
            jar.write_bytes(z.read(jar.name))
        need(evidence["sha"] == sha and evidence["plan"] == plan and evidence["version"] == version
             and evidence["scanner"] == SCANNER and evidence["jar_sha256"] == digest == sha256(jar),
             "Approved candidate and verified assembly do not match")
        check_evidence(evidence)
        verify_manifest(jar, version, sha)
        review = json.loads(os.environ.get("RELEASE_REVIEW", ""))
        validate_review(review, evidence)
        evidence["review"] = review
        (destination / "verified.json").write_text(json.dumps(evidence, sort_keys=True) + "\n")
    print(f"Verified v{version} candidate {sha} with JAR SHA-256 {digest}")


def check_evidence(evidence):
    now = dt.datetime.now(dt.timezone.utc)
    need(now - dt.timedelta(hours=48) <= utc(evidence["scanned_at"]) <= now,
         "Candidate scan evidence is stale")
    fresh_databases(evidence["database"], now)
    need(set(evidence["coverage"]["verified_bundled"]) == set(SENTINELS), "Incomplete bundled dependency coverage")


def publish_verified(folder):
    sha = validate_head()
    plan, version = read_plan()
    check_baseline(plan, version, sha, allow_completed=True)
    folder = Path(folder)
    evidence = json.loads((folder / "verified.json").read_text())
    jar = folder / f"exist-algolia-index-assembly-{version}.jar"
    need(evidence["sha"] == sha and evidence["version"] == version and evidence["plan"] == plan
         and evidence["jar_sha256"] == sha256(jar), "Verified release candidate changed before publication")
    check_evidence(evidence)
    validate_review(evidence["review"], evidence)
    tag = f"v{version}"
    token = os.environ.get("RELEASE_APP_TOKEN", "")
    need(token.startswith(("ghs_", "ghs-")), "A scoped release App installation token is required")
    publish_release(tag, sha, jar, plan["notes"], token)


def publish_release(tag, sha, jar, notes, token):
    """Use a digest-bearing annotated tag. Never move a tag or overwrite an asset."""
    digest = sha256(jar)
    message = f"Release {tag}\n\nAssembly SHA-256: {digest}"
    env = {**os.environ, "GH_TOKEN": token}

    def gh(*args, **kwargs):
        return run("gh", *args, env=env, **kwargs)

    def write(path, data):
        return json.loads(gh("api", "--method", "POST", "--input", "-", f"{API}/{path}",
                             input=json.dumps(data), stdout=subprocess.PIPE).stdout)

    def get_tag():
        # A ref lookup for an absent tag returns 404. Listing the exact namespace also detects mismatches safely.
        refs = api(f"git/matching-refs/tags/{quote(tag, safe='')}")
        return next((r for r in refs if r["ref"] == f"refs/tags/{tag}"), None)

    def release():
        return next((r for page in list_releases() for r in page if r["tag_name"] == tag), None)

    def list_releases():
        return json.loads(gh("api", "--paginate", "--slurp", f"{API}/releases?per_page=100", stdout=subprocess.PIPE).stdout)

    ref = get_tag()
    existing = release()
    if ref is None:
        need(existing is None, "A release exists without the verified tag; stop for maintainer review")
        validate_head()
        obj = write("git/tags", {"tag": tag, "message": message, "object": sha, "type": "commit",
                                 "tagger": {"name": "BCDH Plugin Release", "email": "bcdh-exist-algolia-release[bot]@users.noreply.github.com"}})
        write("git/refs", {"ref": f"refs/tags/{tag}", "sha": obj["sha"]})
        ref = get_tag()
    need(ref and ref["object"]["type"] == "tag", "Release tag is absent or not annotated")
    obj = api(f"git/tags/{ref['object']['sha']}")
    need(obj["object"]["sha"] == sha and obj["object"]["type"] == "commit" and obj["message"].strip() == message,
         "Existing tag points to different code or JAR bytes; it will not be replaced")
    if existing is None:
        gh("release", "create", tag, "--verify-tag", "--draft", "--title", tag, "--notes-file", "-", "--repo", REPO,
           input=notes)
        existing = release()
    need(existing and not existing["prerelease"] and existing["body"].strip() == notes.strip(),
         "Release metadata differs from the checked release plan")
    assets = existing["assets"]
    if not assets and existing["draft"]:
        gh("release", "upload", tag, str(jar), "--repo", REPO)
        existing = release()
        assets = existing["assets"]
    need(len(assets) == 1 and assets[0]["name"] == jar.name and assets[0]["digest"] == "sha256:" + digest,
         "Draft or published asset differs from the checked JAR; it will not be overwritten")
    if existing["draft"]:
        validate_head()
        gh("release", "edit", tag, "--draft=false", "--latest", "--repo", REPO)
    result = release()
    need(result and not result["draft"] and len(result["assets"]) == 1
         and result["assets"][0]["name"] == jar.name and result["assets"][0]["digest"] == "sha256:" + digest
         and get_tag() == ref, "Published release did not match the verified tag and JAR")
    print(f"Verified published release {result['html_url']} with JAR SHA-256 {digest}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("prepare", "verify", "publish"))
    parser.add_argument("directory")
    args = parser.parse_args()
    try:
        {"prepare": prepare, "verify": verify, "publish": publish_verified}[args.command](args.directory)
    except (ValueError, KeyError, TypeError, OSError, subprocess.CalledProcessError, zipfile.BadZipFile) as exc:
        parser.exit(1, f"Release gate stopped: {exc}\n")


if __name__ == "__main__":
    main()

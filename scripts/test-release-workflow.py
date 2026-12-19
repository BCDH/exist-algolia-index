#!/usr/bin/env python3
"""Exercise release gates and publication retry against a fake GitHub backend."""

import copy
import datetime as dt
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import zipfile

spec = importlib.util.spec_from_file_location("release", Path(__file__).with_name("release-workflow.py"))
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)
SHA = "a" * 40
TAG = "v1.2.0"
PLAN = dict(base_tag="v1.1.9", bump="minor", rationale="Compatible feature", notes="New capability",
            staging_required=True)
FINDING = "example:library@1.2.3#GHSA-g567-r123-r789"


class Gates(unittest.TestCase):
    def test_ci_requires_both_intel_jobs(self):
        run = dict(id=17, head_sha=SHA, head_branch="main", event="push", conclusion="success")
        jobs = [dict(name=f"Build and Test Assembly ({os_name}, {jdk})", conclusion="success")
                for os_name in ("ubuntu-latest", "macos-26-intel", "windows-latest") for jdk in (17, 21)]
        jobs.append(dict(name="Release workflow fixtures", conclusion="success"))

        def check(matrix, **overrides):
            with patch.object(release, "api", side_effect=[[{"workflow_runs": [dict(run, **overrides)]}], [{"jobs": matrix}]]):
                return release.validate_ci(SHA)

        self.assertEqual(check(jobs), run["id"])
        for wrong in (dict(head_branch="master"), dict(head_branch="dev"), dict(event="workflow_dispatch")):
            with self.subTest(wrong=wrong), self.assertRaisesRegex(ValueError, "main CI push"):
                check(jobs, **wrong)
        for jdk in (17, 21):
            with self.subTest(jdk=jdk), self.assertRaisesRegex(ValueError, "matrix"):
                check([dict(j, name=j["name"].replace(f"macos-26-intel, {jdk}", f"macos-26, {jdk}"))
                       for j in jobs])

    def test_release_version(self):
        with self.assertRaisesRegex(ValueError, "reviewed minor bump"):
            release.validate_plan(PLAN, "1.1.10", "v1.1.9")
        release.validate_plan(PLAN, "1.2.0", "v1.1.9")
        for kind, version in (("patch", "1.1.10"), ("major", "2.0.0")):
            release.validate_plan(dict(PLAN, bump=kind), version, "v1.1.9")
        for bad in ("1.2.0-SNAPSHOT", "1.2.0-rc.1", "1.02.0", "1.2.1"):
            with self.assertRaises(ValueError):
                release.validate_plan(PLAN, bad, "v1.1.9")
        with self.assertRaisesRegex(ValueError, "baseline"):
            release.validate_plan(PLAN, "1.2.0", "v1.1.10")

    def test_dispatch_and_main_binding(self):
        env = dict(GITHUB_REPOSITORY=release.REPO, GITHUB_REF="refs/heads/main",
                   GITHUB_EVENT_NAME="workflow_dispatch", GITHUB_SHA=SHA)
        with patch.dict(release.os.environ, env), patch.object(release, "get", return_value=SHA), \
             patch.object(release, "api", return_value={"object": {"sha": SHA}}) as api:
            self.assertEqual(release.validate_head(), SHA)
            api.assert_called_once_with("git/ref/heads/main")
            for k, v in (("GITHUB_REF", "refs/heads/master"), ("GITHUB_REF", "refs/heads/dev"),
                         ("GITHUB_REF", "refs/heads/topic"), ("GITHUB_REPOSITORY", "fork/private"),
                         ("GITHUB_EVENT_NAME", "push")):
                with patch.dict(release.os.environ, {k: v}), self.assertRaisesRegex(ValueError, "manual dispatch"):
                    release.validate_head()
            with patch.object(release, "api", return_value={"object": {"sha": "b" * 40}}), \
                 self.assertRaisesRegex(ValueError, "Release branch moved"):
                release.validate_head()

    def test_requires_matching_successful_prepare(self):
        run = dict(head_sha=SHA, head_branch="main", event="workflow_dispatch", path=release.WORKFLOW,
                   conclusion="success", head_repository={"full_name": release.REPO})
        release.validate_prepare_run(run, SHA)
        for k, v in (("head_sha", "b" * 40), ("head_branch", "master"), ("head_branch", "dev"),
                     ("event", "push"), ("conclusion", "failure"),
                     ("path", ".github/workflows/ci.yml"), ("head_repository", {"full_name": "fork/repo"})):
            with self.assertRaises(ValueError):
                release.validate_prepare_run(dict(run, **{k: v}), SHA)

    def test_stale_database(self):
        now = dt.datetime.now(dt.timezone.utc)
        receipt = dict(UpdatedAt=now.isoformat(), NextUpdate=(now + dt.timedelta(hours=1)).isoformat())
        release.fresh_databases({"db": receipt, "java-db": receipt}, now)
        with self.assertRaisesRegex(ValueError, "stale"):
            release.fresh_databases({"db": receipt, "java-db": dict(receipt, NextUpdate=now.isoformat())}, now)
        with self.assertRaisesRegex(ValueError, "required"):
            release.fresh_databases({"db": receipt}, now)

    def test_requires_explicit_review_and_staging(self):
        candidate = {"plan": PLAN, "coverage": {"high_critical": [FINDING]}}
        review = dict(security_record_sha256="e" * 64, staging="passed", findings={FINDING: "accepted"})
        release.validate_review(review, candidate)
        for wrong in (dict(staging="not-required"), dict(findings={}), dict(security_record_sha256=""),
                      dict(findings={FINDING: "ignored"})):
            with self.assertRaises(ValueError):
                release.validate_review(dict(review, **wrong), candidate)

    def test_classpath_inventory(self):
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp).resolve()
            jar = work / "runtime.jar"
            other = work / "assembly only.jar"
            jar.touch()
            other.touch()
            runtime = f"release-runtime={jar}"
            assembly = f"release-assembly={jar}{os.pathsep}{other}"
            classes = f"release-classes={work}"
            lines = [runtime, assembly, classes]
            with patch.object(release, "get", return_value="\n".join(lines)) as get:
                paths, directory = release.export_jars(["testFull", "assembly"], work)
                self.assertEqual(paths, sorted([jar, other]))
                self.assertEqual(directory, work)
                self.assertEqual(get.call_args.args[-1], "testFull; assembly; releaseInputs")
            for bad in (lines[1:], lines[:2], [runtime, classes], lines + [runtime],
                        [runtime, assembly + os.pathsep + "missing.jar", classes]):
                with patch.object(release, "get", return_value="\n".join(bad)), self.assertRaises(ValueError):
                    release.export_jars([], work)

    @unittest.skipUnless(os.environ.get("CHECK_BUILT_ASSEMBLY") == "1", "requires a built assembly")
    def test_built_assembly(self):
        with tempfile.TemporaryDirectory() as tmp:
            jars, classes = release.export_jars([], Path(tmp))
        self.assertTrue((classes / "org/humanistika/exist/index/algolia/AlgoliaIndex.class").is_file())
        self.assertFalse(any(p.name.startswith("jaxb-xjc-") for p in jars))
        version = Path("version.sbt").read_text().split('"')[1]
        jar = Path("target/scala-2.13") / f"exist-algolia-index-assembly-{version}.jar"
        release.verify_manifest(jar, version, release.get("git", "rev-parse", "HEAD"))

    def test_incomplete_archives_and_java_compatibility(self):
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            app = work / "assembly.jar"
            entries = release.SENTINELS
            java8 = b"\xca\xfe\xba\xbe\x00\x00\x00\x34"
            with zipfile.ZipFile(app, "w") as z:
                for name in entries.values():
                    z.writestr(name, java8)
            inputs, results = [], []
            scanned = {"SchemaVersion": 2, "ArtifactType": "filesystem", "ArtifactName": "/scan/assembly"}
            for n, (pkg, name) in enumerate(entries.items()):
                jar = work / f"input-{n}.jar"
                with zipfile.ZipFile(jar, "w") as z:
                    z.writestr(name, java8)
                inputs.append(jar)
                results.append({"Target": jar.name, "Packages": [{"Name": pkg, "Version": "1.2.3"}]})
            observed = release.scan_coverage(app, inputs, scanned, {"Results": results}, work)
            self.assertEqual(observed["verified_bundled"], dict.fromkeys(entries, "1.2.3"))
            with self.assertRaisesRegex(ValueError, "every runtime"):
                release.scan_coverage(app, inputs, scanned, {"Results": results[:-1]}, work)
            with zipfile.ZipFile(app, "a") as z:
                z.writestr("java11.class", java8[:-1] + b"\x37")
            with self.assertRaisesRegex(ValueError, "Java 8"):
                release.scan_coverage(app, inputs, scanned, {"Results": results}, work)


class Publication(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.jar = Path(self.tmp.name) / "fixture.jar"
        self.jar.write_bytes(b"not a real release")
        self.ref = None
        self.tag = None
        self.rel = None
        self.mutations = []
        self.bad_upload = False
        self.stop_upload = False
        for key, target in (("api", self.read_api), ("run", self.gh), ("validate_head", lambda: SHA)):
            patcher = patch.object(release, key, side_effect=target)
            patcher.start()
            self.addCleanup(patcher.stop)

    def read_api(self, endpoint):
        if endpoint.startswith("git/matching-refs/"):
            return [copy.deepcopy(self.ref)] if self.ref else []
        if endpoint.startswith("git/tags/"):
            return copy.deepcopy(self.tag)
        raise AssertionError(endpoint)

    def gh(self, gh, command, *args, **kw):
        if command == "api" and args[0] == "--paginate":
            return subprocess.CompletedProcess(args, 0, stdout=json.dumps([[self.rel] if self.rel else []]))
        if command == "api":
            data = json.loads(kw["input"])
            self.mutations.append(args[-1])
            if args[-1].endswith("git/tags"):
                self.tag = dict(data, sha="b" * 40, object={"type": "commit", "sha": SHA})
                return subprocess.CompletedProcess(args, 0, stdout=json.dumps(self.tag))
            self.ref = {"ref": data["ref"], "object": {"type": "tag", "sha": data["sha"]}}
            return subprocess.CompletedProcess(args, 0, stdout=json.dumps(self.ref))
        self.assertEqual(command, "release")
        operation = args[0]
        self.mutations.append(operation)
        if operation == "create":
            self.assertIn("--verify-tag", args)
            self.assertIn("--draft", args)
            self.rel = dict(tag_name=TAG, draft=True, prerelease=False, body=kw["input"], assets=[], html_url="fixture")
        elif operation == "upload":
            self.assertNotIn("--clobber", args)
            if self.stop_upload:
                raise subprocess.CalledProcessError(1, args)
            digest = "0" * 64 if self.bad_upload else release.sha256(self.jar)
            self.rel["assets"] = [dict(name=self.jar.name, digest=f"sha256:{digest}")]
        elif operation == "edit":
            self.rel["draft"] = False
        else:
            raise AssertionError(args)
        return subprocess.CompletedProcess(args, 0)

    def publish(self):
        release.publish_release(TAG, SHA, self.jar, PLAN["notes"], "fixture-token")

    def test_success_and_idempotent_retry(self):
        self.publish()
        self.assertFalse(self.rel["draft"])
        self.assertEqual(self.mutations[-3:], ["create", "upload", "edit"])
        before = self.mutations.copy()
        self.publish()
        self.assertEqual(self.mutations, before)

    def test_retry_after_upload_failure(self):
        self.stop_upload = True
        with self.assertRaises(subprocess.CalledProcessError):
            self.publish()
        self.assertTrue(self.rel["draft"])
        previous = len(self.mutations)
        self.stop_upload = False
        self.publish()
        self.assertEqual(self.mutations[previous:], ["upload", "edit"])

    def test_wrong_digest_blocks_publication_and_retry(self):
        self.bad_upload = True
        with self.assertRaisesRegex(ValueError, "asset differs"):
            self.publish()
        self.assertTrue(self.rel["draft"])
        previous = self.mutations.copy()
        with self.assertRaisesRegex(ValueError, "asset differs"):
            self.publish()
        self.assertEqual(self.mutations, previous)

    def test_wrong_tag_target_is_never_replaced(self):
        self.publish()
        self.tag["object"]["sha"] = "c" * 40
        previous = self.mutations.copy()
        with self.assertRaisesRegex(ValueError, "will not be replaced"):
            self.publish()
        self.assertEqual(self.mutations, previous)


if __name__ == "__main__":
    unittest.main()

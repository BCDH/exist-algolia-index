import os
from pathlib import Path
import tempfile
import unittest

from ci_scope import EXCLUDED, decide, git


class ScopeTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.addCleanup(os.chdir, Path.cwd())
        os.chdir(tmp.name)
        git("init", "-q", "-b", "dev")
        git("config", "user.name", "CI")
        git("config", "user.email", "ci@example.invalid")
        Path("AGENTS.md").write_text("guide\n")
        Path("module.py").write_text("pass\n")
        Path("docs").mkdir()
        self.base = self.commit()

    def commit(self):
        git("add", "-A")
        git("-c", "commit.gpgsign=false", "commit", "-qm", "test")
        return git("rev-parse", "HEAD").decode().strip()

    def push(self, **changes):
        data = dict(ref="refs/heads/dev", forced=False, before=self.base,
                    after=git("rev-parse", "HEAD").decode().strip())
        return decide("dev", "push", {**data, **changes})[0]

    def test_guides(self):
        Path("AGENTS.md").unlink()
        Path("docs/nested").mkdir()
        Path("docs/nested/space and\nnewline.md").write_text("text")
        self.commit()
        Path("readme.md").write_text("guide")
        self.commit()
        self.assertTrue(self.push())

    def test_mixed_push(self):
        Path("module.py").unlink()
        self.commit()
        Path("AGENTS.md").write_text("docs")
        self.commit()
        self.assertFalse(self.push())

    def test_rename(self):
        Path("module.py").rename("docs/example.md")
        self.commit()
        self.assertFalse(self.push())

    def test_modes(self):
        git("update-index", "--chmod=+x", "AGENTS.md")
        git("-c", "commit.gpgsign=false", "commit", "-qm", "mode")
        self.assertFalse(self.push())
        self.base = git("rev-parse", "HEAD").decode().strip()
        Path("docs/link.md").symlink_to("../module.py")
        self.commit()
        self.assertFalse(self.push())

    def test_exclusions(self):
        for name in sorted(EXCLUDED | {"ci.yml", "pom.xml", ".github/workflows/job.md",
                                       "resources/help.md", "docs/config.xml"}):
            with self.subTest(path=name):
                path = Path(name)
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("test")
                after = self.commit()
                self.assertFalse(self.push())
                self.base = after

    def test_fallbacks(self):
        self.assertFalse(self.push())
        Path("README.md").write_text("docs")
        self.commit()
        self.assertTrue(self.push())
        for override in (dict(forced=True), dict(before="0"*40), dict(before="f"*40),
                         dict(after=self.base), dict(ref="refs/tags/v1"), dict(ref="refs/heads/master"),
                         dict(ref="refs/heads/main")):
            self.assertFalse(self.push(**override))
        for event in ("workflow_dispatch", "push", "pull_request", "unknown"):
            self.assertFalse(decide("dev", event, {})[0])

    def test_pr_merge(self):
        git("switch", "-qc", "topic")
        Path("AGENTS.md").write_text("docs")
        tip = self.commit()
        git("switch", "-q", "dev")
        git("-c", "commit.gpgsign=false", "merge", "--no-ff", "-qm", "merge", "topic")

        def pr(base="dev", head="topic", sha=tip):
            return decide("dev", "pull_request", {"pull_request": {
                "base": {"ref": base, "sha": self.base}, "head": {"ref": head, "sha": sha}}})[0]

        self.assertTrue(pr())
        self.assertFalse(pr(base="stage"))
        self.assertFalse(pr(base="master"))
        self.assertFalse(pr(base="main"))
        self.assertFalse(pr(head="release/1"))
        self.assertFalse(pr(head="hotfix/test"))
        self.assertFalse(pr(sha=self.base))


if __name__ == "__main__":
    unittest.main()

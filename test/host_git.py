#!/usr/bin/env python3
"""Exercise Git CLI contracts against isolated repositories, with no network."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class GitContracts(unittest.TestCase):
    def setUp(self):
        self.workspace = tempfile.TemporaryDirectory()
        self.addCleanup(self.workspace.cleanup)
        self.root = Path(self.workspace.name)
        self.project = self.root / "project"
        self.project.mkdir()
        self.environment = {
            "PATH": os.environ["PATH"],
            "HOME": str(self.root),
            "GIT_CONFIG_NOSYSTEM": "1",
            "GIT_CONFIG_GLOBAL": os.devnull,
            "GIT_AUTHOR_NAME": "Host Fixture",
            "GIT_AUTHOR_EMAIL": "fixture@example.invalid",
            "GIT_COMMITTER_NAME": "Host Fixture",
            "GIT_COMMITTER_EMAIL": "fixture@example.invalid",
        }
        self.git("init", "--template=", "--initial-branch=main")

    def git(self, *args, cwd=None, accept=(0,)):
        result = subprocess.run(
            ["git", "--no-pager", "--literal-pathspecs", *args],
            cwd=cwd or self.project,
            env=self.environment,
            capture_output=True,
            timeout=15,
            check=False,
        )
        self.assertIn(result.returncode, accept, result.stderr.decode(errors="replace"))
        return result.stdout

    def status(self):
        output = self.git("status", "--porcelain=v2", "-z", "--branch",
                          "--untracked-files=all", "--ahead-behind", "--no-ignored")
        return output.rstrip(b"\x00").split(b"\x00")

    def commit(self, message):
        self.git("add", "-A", "--", ".")
        self.git("commit", "-m", message)

    def test_unusual_paths_and_initial_index(self):
        literal = "--literal 中\t data\nfilename"
        (self.project / literal).write_text("first\n")
        self.assertIn(("? " + literal).encode(), self.status())
        self.git("add", "-A", "--", literal)
        self.assertIn(b"+first", self.git("diff", "--cached", "--no-ext-diff", "--", literal))
        self.git("rm", "--cached", "-f", "-r", "--", literal)
        self.assertIn(("? " + literal).encode(), self.status())
        self.commit("first")
        (self.project / literal).write_text("staged\n")
        self.git("add", "--", literal)
        (self.project / literal).write_text("saved later\n")
        self.assertTrue(any(row.startswith(b"1 MM") for row in self.status()))

    def test_local_bare_remote_fetch_pull_push(self):
        bare = self.root / "disposable.git"
        self.git("init", "--bare", "--initial-branch=main", str(bare))
        (self.project / "package.json").write_text('{"type":"module"}\n')
        self.commit("initial")
        self.git("remote", "add", "--", "origin", bare.as_uri())
        self.git("push", "--porcelain", "--recurse-submodules=no", "--set-upstream", "--",
                 "origin", "refs/heads/main:refs/heads/main")
        peer = self.root / "peer"
        self.git("clone", "--no-checkout", "--depth", "1", "--no-recurse-submodules", "--",
                 bare.as_uri(), str(peer))
        self.git("restore", "--source=HEAD", "--staged", "--worktree", "--", ".", cwd=peer)
        self.assertEqual(b"true\n", self.git("rev-parse", "--is-shallow-repository", cwd=peer))
        (peer / "package.json").write_text('{"type":"commonjs"}\n')
        self.git("add", "--", "package.json", cwd=peer)
        self.git("commit", "-m", "change manifest", cwd=peer)
        self.git("push", "--", "origin", "main", cwd=peer)
        self.git("fetch", "--no-recurse-submodules", "--no-tags", "--", "origin")
        self.assertIn(b"# branch.ab +0 -1", self.status())
        self.git("merge", "--ff-only", "--no-edit", "refs/remotes/origin/main")
        self.assertIn("commonjs", (self.project / "package.json").read_text())

    def test_conflict_stash_and_history_transport_formats(self):
        path = self.project / "main.js"
        path.write_text("initial\n")
        self.commit("initial")
        self.git("branch", "--", "feature")
        self.git("switch", "--no-guess", "--", "feature")
        path.write_text("incoming\n")
        self.commit("incoming")
        self.git("switch", "--no-guess", "--", "main")
        path.write_text("current\n")
        self.commit("current")
        self.git("merge", "--no-commit", "--no-edit", "feature", accept=(1,))
        self.assertTrue(any(row.startswith(b"u UU") for row in self.status()))
        self.assertEqual(b"incoming\n", self.git("cat-file", "blob", ":3:main.js"))
        self.git("checkout", "--theirs", "--", "main.js")
        self.commit("resolve")
        path.write_text("stashed\n")
        self.git("stash", "push", "-m", "stash fixture")
        stash = self.git("stash", "list", "-z", "--max-count=100", "--format=%gd%x00%H%x00%gs")
        self.assertIn(b"stash@{0}\x00", stash)
        self.git("stash", "pop", "stash@{0}")
        self.assertEqual("stashed\n", path.read_text())
        history = self.git("log", "-z", "--format=%H%x00%P%x00%an%x00%aI%x00%s%x00%D", "--")
        self.assertEqual(24, len(history.split(b"\x00")[:-1]))


if __name__ == "__main__":
    unittest.main()

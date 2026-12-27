package com.nodehost.git

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class GitPolicyTest {
    @Test fun rejectsUnsupportedUrlsAndEmbeddedCredentials() {
        for (url in listOf("http://host/repo", "ssh://host/repo", "file:///tmp/repo",
            "ext::/bin/sh", "https://token@host/repo", "https://host/repo?token=secret",
            "https://host/a/%2e%2e/repo", "https://host/repo#fragment", "https://host/../repo")) {
            assertEquals("GIT_UNSUPPORTED_PROTOCOL", assertThrows(GitFailure::class.java) { GitPolicy.url(url) }.code)
        }
        assertEquals("https://github.com/user/project.git", GitPolicy.url("https://GitHub.COM:443/user/project.git"))
    }

    @Test fun refusesTraversalAndAcceptsLiteralFilenames() {
        val literal = "-leading option\t中\nfilename"
        assertEquals(literal, GitPolicy.path(literal))
        for (path in listOf("/absolute", "a/../../escape", ".git/config", "test/.GiT/x", "x\u0000z", ".nodehost/file")) {
            assertEquals("GIT_PATH_INVALID", assertThrows(GitFailure::class.java) { GitPolicy.path(path) }.code)
        }
        for (branch in listOf("-D", "HEAD", "../secret", "@{-1}", "a/.hidden", "a.lock")) {
            assertThrows(GitFailure::class.java) { GitPolicy.ref(branch) }
        }
    }

    @Test fun rejectsExternalRepositoryConfiguration() {
        val valid = listOf(
            "core.repositoryformatversion\n0",
            "core.bare\nfalse",
            "remote.origin.url\nhttps://example.com/owner/repo.git",
            "remote.origin.fetch\n+refs/heads/main:refs/remotes/origin/main",
            "branch.main.remote\norigin", "branch.main.merge\nrefs/heads/main",
        )
        assertEquals("origin", GitPolicy.configuration(valid)["branch.main.remote"])
        for (entry in listOf("include.path\n../../config", "core.worktree\n/tmp/elsewhere",
            "core.fsmonitor\nexternal-hook", "filter.foo.process\ncommand", "credential.helper\nsave",
            "remote.origin.pushurl\nhttps://other.example/repo", "url.unsafe.insteadof\nhttps://example.com")) {
            assertThrows(GitFailure::class.java) { GitPolicy.configuration(valid + entry) }
        }
    }

    @Test fun rejectsExternalGitDirectoryAndSymlink() {
        val root = Files.createTempDirectory("nodehost-git-policy").toFile()
        try {
            val metadata = File(root, ".git")
            metadata.writeText("gitdir: /external/repository")
            assertThrows(GitFailure::class.java) { GitPolicy.metadata(root) }
            assertTrue(metadata.delete())
            Files.createSymbolicLink(metadata.toPath(), File(root, "missing-target").toPath())
            assertThrows(GitFailure::class.java) { GitPolicy.metadata(root) }
        } finally {
            Files.deleteIfExists(File(root, ".git").toPath())
            root.delete()
        }
    }

    @Test fun parsedStatusPreservesMixedChangesAndNames() {
        val unusual = "space \t 中\nfilename"
        val status = GitStatus((listOf(
            "# branch.oid ${"4".repeat(40)}", "# branch.head feature", "# branch.upstream origin/feature", "# branch.ab +3 -2",
            "1 MM N... 100644 100644 100644 abc def $unusual",
            "2 R. N... 100644 100644 100644 abc def R100 renamed path", "original\tpath",
            "u UU N... 100644 100644 100644 100644 a b c unresolved",
            "? -literal", "! tests/.env.synthetic",
        ).joinToString("\u0000") + "\u0000").toByteArray())
        assertEquals("feature", status.branch)
        assertEquals("origin/feature", status.upstream)
        assertEquals(3, status.ahead)
        assertEquals(2, status.behind)
        assertEquals(unusual, status.changes.first().path)
        assertEquals("M", status.changes.first().index)
        assertEquals("M", status.changes.first().worktree)
        assertEquals("original\tpath", status.changes[1].original)
        assertEquals("conflict", status.changes[2].kind)
        assertEquals(1, status.wire(false, 0, 50, unusual)["count"])
        assertEquals(listOf("field", ""), "field\u0000\u0000".toByteArray().gitRecords())
    }

    @Test fun statusTokenChangesWhenSameFileRemainsModified() {
        val root = Files.createTempDirectory("nodehost-git-status").toFile()
        try {
            val file = File(root, "file.js").apply { writeText("one") }
            val records = "? file.js\u0000".toByteArray()
            val before = GitStatus(records, root).token
            file.writeText("different length")
            assertNotEquals(before, GitStatus(records, root).token)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun processErrorsKeepRemoteDiagnosticsPrivate() {
        val token = "synthetic_fixture_secret"
        val result = GitResult(128, byteArrayOf(), "fatal: Authentication failed: $token", false)
        val error = assertThrows(GitFailure::class.java) { result.require() }
        assertEquals("GIT_AUTH_FAILED", error.code)
        assertFalse(error.message!!.contains(token))
        assertEquals(1, GitResult(1, byteArrayOf(), "", false).require(1).exit)
    }
}

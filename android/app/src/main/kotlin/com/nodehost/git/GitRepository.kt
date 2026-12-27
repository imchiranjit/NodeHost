package com.nodehost.git

import java.io.File

internal class GitRepository(
    private val root: File, private val executor: GitExecutor, private val control: GitJobControl,
    private val project: String? = null, private val job: String? = null,
    private val credential: (String, Any?) -> Map<String, String> = { _, _ -> emptyMap() },
    private val progress: ((String) -> Unit)? = null,
) {
    private fun cmd(vararg args: String, cap: Int = MAX_OUTPUT, timeout: Long = 20) =
        executor.run(root, args.toList(), control, project, job, timeout = timeout, cap = cap)

    private fun net(args: List<String>, url: String, ref: Any?, storage: File? = null) =
        executor.run(root, args, control, project, job, timeout = 180, extra = credential(url, ref),
            storage = storage, progress = progress).require()

    private fun readConfig(metadata: File): Map<String, String> {
        // Reading a specific configuration file without includes does not set up a repository.
        val parsed = executor.run(requireNotNull(root.parentFile), listOf("config", "--file",
            File(metadata, "config").path, "--no-includes", "--null", "--list"), control, project, job)
        return GitPolicy.configuration(parsed.require().records())
    }

    private var configuration: Map<String, String>? = null

    fun config(refresh: Boolean = false): Map<String, String> {
        if (!refresh) configuration?.let { return it }
        return readConfig(GitPolicy.metadata(root)
            ?: gitError("GIT_REPOSITORY_NOT_FOUND", "Initialize Git in this project first.")).also { configuration = it }
    }

    fun head(): String? = cmd("rev-parse", "--verify", "-q", "HEAD").require(1).let {
        if (it.exit == 0) GitPolicy.revision(it.text().trim()) else null
    }

    private fun status(ignored: Boolean = false) = GitStatus(cmd("status", "--porcelain=v2", "-z", "--branch",
        "--untracked-files=all", "--ahead-behind",
        "--ignore-submodules=all", if (ignored) "--ignored=matching" else "--no-ignored").require().let {
        if (it.truncated) gitError("GIT_OUTPUT_LIMIT", "Too many changes to display. Narrow the worktree first.")
        it.out
    }, root)

    private fun current(args: Map<*, *>, ignored: Boolean = false): GitStatus {
        val value = status(ignored)
        if (args["token"] !is String || args["token"] != value.token)
            gitError("GIT_STATUS_STALE", "Repository status changed. Refresh and review the selection.")
        return value
    }

    private fun merging() = File(root, ".git/MERGE_HEAD").isFile

    fun readStatus(args: Map<*, *>): Map<String, Any?> {
        val metadata = GitPolicy.metadata(root) ?: return mapOf("initialized" to false)
        readConfig(metadata)
        return status(args["ignored"] == true).wire(merging(), args.number("offset", 0, 0..100_000),
            args.number("limit", 250, 1..500), args["path"]?.let(GitPolicy::path), args["directory"] == true)
    }

    fun clone(url: String, destination: File, args: Map<*, *>) {
        GitExecutor.checkStorage(destination)
        val requested = (args["branch"] as? String)?.takeIf(String::isNotEmpty)?.let(GitPolicy::ref)
        val depth = args["depth"]?.let { args.number("depth", 1, 1..1000) }
        val command = buildList {
            addAll(listOf("clone", "--progress", "--no-checkout", "--no-recurse-submodules", "--template=", "--origin", "origin"))
            if (requested != null) addAll(listOf("--branch", requested))
            if (depth != null) addAll(listOf("--depth", depth.toString()))
            addAll(listOf("--", url, destination.path))
        }
        net(command, url, args["credentialRef"], destination)
        val checkout = GitRepository(destination, executor, control, project, job)
        checkout.config()
        checkout.head()?.let { revision ->
            checkout.validateTree(revision, true)
            executor.run(destination, listOf("restore", "--progress", "--source=HEAD", "--staged", "--worktree", "--", "."),
                control, project, job, timeout = 90, storage = destination, progress = progress).require()
        }
    }

    fun execute(method: String, args: Map<*, *>): Any? {
        if (method == "status") return readStatus(args)
        if (method == "init") return init(args)
        val settings = config()
        return when (method) {
            "identity" -> identity(settings)
            "identity.set" -> setIdentity(args)
            "ignore.preview" -> ignorePreview()
            "ignore.apply" -> applyIgnore(args)
            "stage", "unstage" -> stage(method == "stage", args)
            "commit" -> commit(args)
            "diff" -> diff(args)
            "history", "fileHistory" -> history(args, method == "fileHistory")
            "commitDetails" -> commitDetails(args)
            "fileRevision" -> fileRevision(args)
            "branches.list" -> branches()
            "branches.create", "branches.switch", "branches.rename", "branches.delete", "branches.upstream" ->
                branch(method, args)
            "remotes.list" -> remotes(settings)
            "remotes.add", "remotes.update", "remotes.rename", "remotes.remove" -> remote(method, settings, args)
            "remotes.test", "remotes.refs", "fetch", "pull", "push.preview", "push", "deploy.preview" ->
                sync(method, settings, args)
            "merge", "merge.preview", "mergeStatus", "mergeContinue", "mergeAbort", "conflict.read",
            "conflict.resolve" -> merge(method, args)
            "stash.list", "stash.diff", "stash.create", "stash.apply", "stash.pop", "stash.delete" -> stash(method, args)
            else -> gitError("GIT_OPERATION_UNSUPPORTED", "This Git operation is unavailable.")
        }
    }

    private fun init(args: Map<*, *>): Map<String, Any?> {
        if (GitPolicy.metadata(root) != null) gitError("GIT_REPOSITORY_INVALID", "This project is already a Git repository.")
        val branch = GitPolicy.ref(args["branch"] ?: "main")
        val author = args["name"] != null || args["email"] != null
        if (author) author(args)
        val remote = (args["url"] as? String)?.takeIf(String::isNotBlank)?.let(GitPolicy::url)
        cmd("init", "--template=", "--initial-branch=$branch").require()
        if (author) setIdentity(args)
        if (remote != null) cmd("remote", "add", "origin", remote).require()
        return readStatus(emptyMap<String, Any>())
    }

    private fun author(args: Map<*, *>): Pair<String, String> {
        val name = args.string("name", 128).trim()
        val email = args.string("email", 254).trim()
        if (name.isEmpty() || name.any { it == '<' || it == '>' || it.isISOControl() } ||
            !Regex("[^<>\\s@]+@[^<>\\s@]+").matches(email) || email.any(Char::isISOControl))
            gitError("GIT_AUTHOR_INVALID", "Enter a Git author name and email address.")
        return name to email
    }

    private fun identity(settings: Map<String, String>) = mapOf("name" to settings["user.name"], "email" to settings["user.email"])

    private fun setIdentity(args: Map<*, *>): Any {
        val (name, email) = author(args)
        cmd("config", "set", "--local", "--", "user.name", name).require()
        cmd("config", "set", "--local", "--", "user.email", email).require()
        return mapOf("name" to name, "email" to email)
    }

    private fun ignorePreview(): Map<String, Any> {
        val file = File(root, ".gitignore")
        val current = if (java.nio.file.Files.exists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            com.nodehost.files.ProjectPathResolver.read(file).use {
                val bytes = it.readGitBytes(128 * 1024 + 1)
                if (bytes.size > 128 * 1024) gitError("GIT_OUTPUT_LIMIT", ".gitignore exceeds 128 KiB.")
                bytes.gitText()
            }
        } else ""
        val lines = listOf("node_modules/", ".env", ".env.*", ".npmrc", "npm-debug.log*", "build/", "dist/")
        val append = lines.filterNot(current.lineSequence().toSet()::contains).joinToString("\n")
        val proposed = if (append.isEmpty()) current else current.trimEnd('\r', '\n').let {
            (if (it.isEmpty()) "" else "$it\n") + append + "\n"
        }
        return mapOf("current" to current, "proposed" to proposed)
    }

    private fun applyIgnore(args: Map<*, *>): Any {
        args.confirm()
        val preview = ignorePreview()
        if (preview["current"] != args["current"] || preview["proposed"] != args["proposed"])
            gitError("GIT_STATUS_STALE", ".gitignore changed. Review the updated preview.")
        val temporary = java.nio.file.Files.createTempFile(root.toPath(), ".nh-gitignore-", ".tmp").toFile()
        try {
            temporary.writeText(preview.getValue("proposed") as String)
            java.nio.file.Files.move(temporary.toPath(), File(root, ".gitignore").toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally { temporary.delete() }
        return preview
    }

    private fun stage(add: Boolean, args: Map<*, *>): Any {
        val force = add && args["forceIgnored"] == true
        val status = current(args, args["ignored"] == true)
        val eligible = status.changes.filter {
            if (add) it.kind != "conflict" && (it.kind != "ignored" || force) && it.worktree != "." &&
                "node_modules" !in it.path.split('/')
            else it.index != "." && it.kind != "conflict"
        }
        val paths = if (args["all"] == true) {
            eligible.filterNot { add && (it.kind == "ignored" || GitPolicy.sensitive(it.path) ||
                it.original?.let(GitPolicy::sensitive) == true) }.map(GitChange::path)
        } else args.paths()
        val selected = paths.map { path ->
            eligible.firstOrNull { it.path == path }
                ?: gitError("GIT_STATUS_STALE", "A selected path is unavailable for this operation.")
        }
        if (selected.any { it.kind == "ignored" || GitPolicy.sensitive(it.path) || it.original?.let(GitPolicy::sensitive) == true })
            args.confirm()
        val pathspec = selected.flatMap { change ->
            listOfNotNull(change.path, change.original.takeIf { change.kind == "renamed" })
        }.distinct().map(GitPolicy::path)
        if (pathspec.isEmpty()) gitError("GIT_NO_CHANGES", "There are no eligible changes to update.")
        val command = if (add) listOf("add", "-A") + if (force) listOf("-f") else emptyList()
            else if (status.head == null) listOf("rm", "--cached", "-f", "-r")
            else listOf("restore", "--staged")
        cmd(*(command + "--" + pathspec).toTypedArray()).require()
        return status(args["ignored"] == true).wire(merging(), 0, 250)
    }

    private fun commit(args: Map<*, *>): Any {
        args.confirm()
        val status = current(args, args["ignored"] == true)
        if (merging()) gitError("GIT_MERGE_CONFLICT", "Use Continue merge to create the merge commit.")
        if (status.changes.none { it.index != "." } || status.changes.any { it.kind == "conflict" })
            gitError("GIT_NO_CHANGES", "Stage changes and resolve conflicts before committing.")
        if (status.changes.any { it.index != "." && (GitPolicy.sensitive(it.path) || it.original?.let(GitPolicy::sensitive) == true) } &&
            args["confirmSensitive"] != true) gitError("GIT_SENSITIVE_FILES", "Review recognized sensitive files before committing.")
        return makeCommit(args)
    }

    private fun makeCommit(args: Map<*, *>): Any {
        val message = args.string("message", 1024).trim()
        val description = (args["description"] as? String)?.also {
            if (it.length > 8_000 || '\u0000' in it) gitError("GIT_ARGUMENT_INVALID", "Commit description is too long.")
        }.orEmpty()
        if (message.isEmpty()) gitError("GIT_ARGUMENT_INVALID", "Enter a commit message.")
        val identity = if (args["name"] != null || args["email"] != null) author(args)
            else config().let { author(mapOf("name" to it["user.name"], "email" to it["user.email"])) }
        val command = listOf("-c", "user.name=${identity.first}", "-c", "user.email=${identity.second}",
            "commit", "--no-gpg-sign", "-m", message) + if (description.isBlank()) emptyList() else listOf("-m", description)
        cmd(*command.toTypedArray()).require()
        return mapOf("head" to head())
    }

    private fun diff(args: Map<*, *>): Map<String, Any?> {
        val selection = args["path"]?.let(GitPolicy::path)
        val options = listOf("--no-ext-diff", "--no-textconv", "--no-color", "--find-renames", "--unified=3")
        val command = when (args["mode"]) {
            "staged" -> listOf("diff", "--cached") + options
            "commit" -> listOf("show", "--format=", "--first-parent") + options + GitPolicy.revision(args["revision"])
            "range" -> listOf("diff") + options + listOf(GitPolicy.revision(args["from"]), GitPolicy.revision(args["to"]))
            else -> {
                if (selection != null && status().changes.any { it.path == selection && it.kind == "untracked" })
                    return diffResult(cmd("diff", "--no-index", "--no-ext-diff", "--no-color", "--",
                        "/dev/null", selection, cap = DIFF_OUTPUT).require(1))
                listOf("diff") + options
            }
        }
        return diffResult(cmd(*(command + "--" + listOfNotNull(selection)).toTypedArray(), cap = DIFF_OUTPUT).require())
    }

    private fun diffResult(result: GitResult) = mapOf("text" to result.text(), "truncated" to result.truncated)

    private fun history(args: Map<*, *>, file: Boolean): Any {
        val limit = args.number("limit", 30, 1..100)
        val offset = args.number("offset", 0, 0..100_000)
        if (head() == null) return mapOf("commits" to emptyList<Any>(), "nextOffset" to null)
        val options = buildList {
            addAll(listOf("log", "-z", "--format=%H%x00%P%x00%an%x00%aI%x00%s%x00%D",
                "--max-count=${limit + 1}", "--skip=$offset", "--fixed-strings"))
            (args["query"] as? String)?.takeIf(String::isNotBlank)?.let { add("--grep=${args.string("query", 256)}") }
            (args["author"] as? String)?.takeIf(String::isNotBlank)?.let { add("--author=${args.string("author", 128)}") }
            if (file) add("--follow")
            add("--")
            if (file) add(GitPolicy.path(args["path"]))
        }
        val rows = cmd(*options.toTypedArray()).require().records().chunked(6)
            .filter { it.size == 6 }.map {
                mapOf("hash" to it[0], "parents" to it[1].split(' ').filter(String::isNotBlank), "author" to it[2],
                    "date" to it[3], "subject" to it[4], "refs" to it[5])
            }
        return mapOf("commits" to rows.take(limit), "nextOffset" to (offset + limit).takeIf { rows.size > limit })
    }

    private fun commitDetails(args: Map<*, *>): Any {
        val hash = GitPolicy.revision(args["revision"])
        val details = cmd("show", "-s", "--format=%H%x00%P%x00%an%x00%aI%x00%B%x00", hash, "--").require().records()
        val records = cmd("diff-tree", "--root", "--first-parent", "-r", "--no-commit-id",
            "--name-status", "-z", "-M", hash, "--").require().records().iterator()
        val changes = buildList {
            while (records.hasNext()) {
                val type = records.next()
                val old = if (type.startsWith('R') || type.startsWith('C')) records.next() else null
                add(mapOf("kind" to type, "path" to records.next(), "originalPath" to old))
            }
        }
        return mapOf("hash" to details[0], "parents" to details[1], "author" to details[2], "date" to details[3],
            "message" to details[4].trimEnd(), "changes" to changes)
    }

    private fun fileRevision(args: Map<*, *>): Any {
        val path = GitPolicy.path(args["path"])
        val hash = GitPolicy.revision(args["revision"])
        return blob("$hash:$path")
    }

    private fun blob(revision: String): Map<String, Any?> {
        val result = cmd("cat-file", "blob", revision, cap = DIFF_OUTPUT)
        val binary = 0.toByte() in result.out
        return mapOf("available" to (result.exit == 0), "binary" to binary,
            "text" to result.text().takeIf { result.exit == 0 && !binary }, "truncated" to result.truncated)
    }

    private fun branches() = cmd("for-each-ref", "--format=%(refname)%00%(objectname)%00%(upstream:short)%00%(HEAD)%00",
        "refs/heads", "refs/remotes", "refs/tags").require().records().chunked(4).filter { it.size == 4 }.map {
        val ref = it[0].trimStart('\n')
        val scope = ref.substringAfter("refs/").substringBefore('/')
        mapOf("ref" to ref, "name" to ref.removePrefix("refs/$scope/"), "hash" to it[1],
            "kind" to scope, "upstream" to it[2].takeIf(String::isNotEmpty), "current" to (it[3] == "*"))
    }

    private fun branch(method: String, args: Map<*, *>): Any {
        val name = GitPolicy.ref(args["branch"])
        val command = when (method) {
            "branches.create" -> listOf("branch", "--", name) + listOfNotNull(args["revision"]?.let(GitPolicy::revision))
            "branches.switch" -> {
                args.confirm()
                val state = current(args)
                if (merging() || state.changes.any { it.kind == "conflict" })
                    gitError("GIT_MERGE_CONFLICT", "Finish or abort the merge before switching branches.")
                if (state.dirty && args["allowDirty"] != true)
                    gitError("GIT_WORKTREE_DIRTY", "Commit, stash, or explicitly ask Git to switch without discarding changes.")
                validateTree(resolve("refs/heads/$name"))
                listOf("switch", "--no-guess", "--", name)
            }
            "branches.rename" -> listOf("branch", "-m", "--", name, GitPolicy.ref(args["newBranch"]))
            "branches.delete" -> {
                args.confirm()
                listOf("branch", "-d", "--", name)
            }
            else -> listOf("branch", "--set-upstream-to=${GitPolicy.remote(args["remote"])}/${GitPolicy.ref(args["upstreamBranch"])}", "--", name)
        }
        cmd(*command.toTypedArray()).require()
        return branches()
    }

    private fun resolve(ref: String): String =
        GitPolicy.revision(cmd("rev-parse", "--verify", "$ref^{commit}").require().text().trim())

    private fun validateTree(revision: String, import: Boolean = false) {
        val result = cmd("ls-tree", "-r", "-z", "-l", revision, cap = 6 * 1024 * 1024)
        var size = 0L
        val entries = result.require().records()
        if (entries.size > 50_000) gitError("GIT_STORAGE_LIMIT", "The selected tree contains too many files.")
        for (record in entries) {
            val metadata = record.substringBefore('\t').split(' ').filter(String::isNotEmpty)
            GitPolicy.path(record.substringAfter('\t'))
            if (metadata.first() !in setOf("100644", "100755"))
                gitError("GIT_REPOSITORY_INVALID", "Managed checkout supports regular files without symlinks or submodules.")
            size += metadata.last().toLongOrNull() ?: 0
            if (import && size > 512L * 1024 * 1024)
                gitError("GIT_STORAGE_LIMIT", "The selected tree expands beyond the managed clone limit.")
        }
    }

    private fun remotes(config: Map<String, String>) = config.filterKeys {
        it.startsWith("remote.") && it.endsWith(".url")
    }.map { (key, value) -> mapOf("name" to key.removePrefix("remote.").removeSuffix(".url"), "url" to value) }

    private fun address(config: Map<String, String>, name: String) = config["remote.$name.url"]
        ?: gitError("GIT_REMOTE_INVALID", "Select a configured HTTPS remote.")

    private fun remote(method: String, settings: Map<String, String>, args: Map<*, *>): Any {
        val name = GitPolicy.remote(args["remote"])
        if (method != "remotes.add") address(settings, name)
        val command = when (method) {
            "remotes.add" -> listOf("remote", "add", "--", name, GitPolicy.url(args["url"]))
            "remotes.update" -> listOf("remote", "set-url", "--", name, GitPolicy.url(args["url"]))
            "remotes.rename" -> listOf("remote", "rename", "--", name, GitPolicy.remote(args["newRemote"]))
            else -> {
                args.confirm()
                listOf("remote", "remove", "--", name)
            }
        }
        cmd(*command.toTypedArray()).require()
        return remotes(config(refresh = true))
    }

    private data class Tracking(val remote: String, val branch: String, val destination: String)

    private fun tracking(status: GitStatus, settings: Map<String, String>): Tracking {
        val branch = status.branch ?: gitError("GIT_BRANCH_NOT_FOUND", "Switch to a local branch with an upstream.")
        val remote = settings["branch.$branch.remote"]?.let(GitPolicy::remote)
            ?: gitError("GIT_REMOTE_INVALID", "Configure upstream tracking before pulling.")
        val target = settings["branch.$branch.merge"]?.removePrefix("refs/heads/")?.let(GitPolicy::ref)
            ?: gitError("GIT_BRANCH_NOT_FOUND", "Configure an upstream branch before pulling.")
        return Tracking(remote, target, "refs/remotes/$remote/$target")
    }

    private fun sync(method: String, settings: Map<String, String>, args: Map<*, *>): Any {
        if (method == "deploy.preview" || method == "pull") {
            val state = if (method == "pull") current(args) else status()
            val upstream = tracking(state, settings)
            address(settings, upstream.remote)
            if (args["remote"] != null && args["remote"] != upstream.remote ||
                args["branch"] != null && args["branch"] != upstream.branch)
                gitError("GIT_REMOTE_INVALID", "The branch’s configured upstream changed. Review it again.")
            if (method == "deploy.preview") {
                val target = cmd("rev-parse", "--verify", "-q", upstream.destination).require(1)
                    .text().trim().ifEmpty { null }
                val incoming = if (target != null && state.head != null) cmd("log", "-z",
                    "--max-count=50", "--format=%H%x00%s", "${state.head}..$target", "--").require()
                    .records().chunked(2).filter { it.size == 2 }.map { mapOf("hash" to it[0], "subject" to it[1]) }
                    else emptyList()
                return mapOf("remote" to upstream.remote, "branch" to upstream.branch, "ahead" to state.ahead,
                    "behind" to state.behind, "from" to state.head, "to" to target, "dirty" to state.dirty,
                    "merging" to merging(), "token" to state.token, "incoming" to incoming)
            }
            args.confirm()
            if (merging() || state.dirty) gitError("GIT_WORKTREE_DIRTY", "Commit or stash all changes before pulling.")
            if (args["approvedTarget"] == null) {
                fetch(upstream.remote, address(settings, upstream.remote), args, false)
            }
            val revision = resolve(upstream.destination)
            if (args["approvedTarget"] != null && GitPolicy.revision(args["approvedTarget"]) != revision)
                gitError("GIT_STATUS_STALE", "Upstream changed since the deployment preview.")
            validateTree(revision)
            cmd("merge", "--ff-only", "--no-edit", revision).require()
            return mapOf("previous" to state.head, "head" to head())
        }
        val name = GitPolicy.remote(args["remote"])
        val url = address(settings, name)
        return when (method) {
            "remotes.test", "remotes.refs" -> {
                val rows = net(listOf("ls-remote", "--symref", "--", url), url, args["credentialRef"]).text()
                    .lineSequence().take(500).mapNotNull { row ->
                        val columns = row.split('\t', limit = 2)
                        if (columns.size == 2 && (columns[1].startsWith("refs/heads/") ||
                            columns[1].startsWith("refs/tags/")) && !columns[1].endsWith("^{}"))
                            mapOf("ref" to columns[1], "hash" to columns[0]) else null
                    }.toList()
                mapOf("reachable" to true, "refs" to rows)
            }
            "fetch" -> {
                fetch(name, url, args, args["tags"] == true)
                mapOf("branches" to branches())
            }
            else -> push(method, name, url, args)
        }
    }

    private fun fetch(name: String, url: String, args: Map<*, *>, tags: Boolean) {
        net(listOf("fetch", "--progress", "--no-recurse-submodules",
            if (tags) "--tags" else "--no-tags", "--", name), url, args["credentialRef"], File(root, ".git"))
    }

    private fun push(method: String, name: String, url: String, args: Map<*, *>): Any {
        val branch = GitPolicy.ref(args["branch"])
        val source = "refs/heads/$branch"
        val local = resolve(source)
        val remote = "refs/remotes/$name/$branch"
        val known = cmd("rev-parse", "--verify", "-q", remote).require(1).text().trim().ifEmpty { null }
        val range = if (known == null) local else "$known..$local"
        val count = cmd("rev-list", "--count", range, "--").require().text().trim().toIntOrNull()
        val tracked = cmd("ls-tree", "-r", "-z", "--name-only", local, "--").require().records()
        val outgoing = cmd("log", "-m", "--format=", "--name-only", "-z", range, "--").require().records()
        val recognizable = cmd("grep", "-I", "-l", "-z", "-E", "--no-textconv",
            "-e", "^-----BEGIN ([A-Z0-9]+ )*PRIVATE KEY-----",
            "-e", "(github_pat_[A-Za-z0-9_]{20,}|gh[pousr]_[A-Za-z0-9]{30,})", local, "--")
            .require(1).records().map { it.removePrefix("$local:") }
        val sensitive = (tracked + outgoing).filter(GitPolicy::sensitive).plus(recognizable).distinct().take(100)
        if (method == "push.preview") return mapOf("remote" to name, "url" to url, "branch" to branch,
            "head" to local, "knownRemoteHead" to known, "outgoing" to count, "sensitive" to sensitive)
        args.confirm()
        if (args["head"] != local || args["url"] != url || args["knownRemoteHead"] != known)
            gitError("GIT_STATUS_STALE", "The branch or remote changed after the push preview.")
        if (sensitive.isNotEmpty() && args["confirmSensitive"] != true)
            gitError("GIT_SENSITIVE_FILES", "Review the recognized sensitive paths before pushing.")
        val command = listOf("push", "--porcelain", "--recurse-submodules=no") +
            if (args["setUpstream"] == true) listOf("--set-upstream") else emptyList()
        // The selected local branch stays locked against managed operations while the push runs.
        net(command + listOf("--", name, "$source:$source"), url, args["credentialRef"])
        return mapOf("head" to local, "remote" to name, "branch" to branch)
    }

    private fun conflictPaths() = status().changes.filter { it.kind == "conflict" }

    private fun merge(method: String, args: Map<*, *>): Any {
        when (method) {
            "mergeStatus" -> return mapOf("merging" to merging(), "conflicts" to conflictPaths().map(GitChange::wire))
            "conflict.read" -> {
                val path = GitPolicy.path(args["path"])
                if (conflictPaths().none { it.path == path })
                    gitError("GIT_STATUS_STALE", "This path no longer has an unresolved conflict.")
                val file = File(root, path)
                val worktree = runCatching {
                    if (file.canonicalFile != file.absoluteFile) null else
                        com.nodehost.files.ProjectPathResolver.read(file).use { stream ->
                            val bytes = stream.readGitBytes(DIFF_OUTPUT + 1)
                            mapOf("text" to bytes.copyOf(minOf(bytes.size, DIFF_OUTPUT)).toString(Charsets.UTF_8)
                                .takeUnless { 0.toByte() in bytes }, "truncated" to (bytes.size > DIFF_OUTPUT))
                        }
                }.getOrNull()
                return mapOf("base" to blob(":1:$path"), "current" to blob(":2:$path"),
                    "incoming" to blob(":3:$path"), "worktree" to worktree)
            }
            "conflict.resolve" -> {
                args.confirm()
                val path = GitPolicy.path(args["path"])
                if (current(args).changes.none { it.path == path && it.kind == "conflict" })
                    gitError("GIT_STATUS_STALE", "This path no longer has an unresolved conflict.")
                when (args["resolution"]) {
                    "current", "incoming" -> {
                        val ours = args["resolution"] == "current"
                        val version = blob(":${if (ours) 2 else 3}:$path")
                        if (version["available"] != true) cmd("rm", "--", path).require()
                        else {
                            cmd("checkout", if (ours) "--ours" else "--theirs", "--", path).require()
                            cmd("add", "--", path).require()
                        }
                    }
                    "edited" -> {
                        val file = File(root, path)
                        if (!file.isFile || file.canonicalFile != file.absoluteFile)
                            gitError("GIT_PATH_INVALID", "Save the resolved file in the editor first.")
                        com.nodehost.files.ProjectPathResolver.read(file).use { input ->
                            val bytes = input.readGitBytes(DIFF_OUTPUT + 1)
                            if (bytes.size > DIFF_OUTPUT ||
                                bytes.toString(Charsets.UTF_8).lineSequence().any { CONFLICT_MARKER.containsMatchIn(it) })
                                gitError("GIT_MERGE_CONFLICT", "Review the full file and remove the conflict markers before staging.")
                        }
                        cmd("add", "--", path).require()
                    }
                    else -> gitError("GIT_ARGUMENT_INVALID", "Choose a conflict resolution.")
                }
            }
            "mergeContinue" -> {
                args.confirm()
                if (!merging() || current(args, args["ignored"] == true).changes.any { it.kind == "conflict" })
                    gitError("GIT_MERGE_CONFLICT", "Resolve every conflict before continuing the merge.")
                return makeCommit(args)
            }
            "mergeAbort" -> {
                args.confirm()
                if (!merging()) gitError("GIT_STATUS_STALE", "There is no active merge.")
                cmd("merge", "--abort").require()
            }
            else -> {
                val name = GitPolicy.ref(args["branch"])
                val target = resolve("refs/heads/$name")
                val state = if (method == "merge") current(args) else status()
                val canFastForward = state.head?.let {
                    cmd("merge-base", "--is-ancestor", it, target).require(1).exit == 0
                } ?: false
                if (method == "merge.preview") return mapOf("target" to target, "fastForward" to canFastForward,
                    "dirty" to state.dirty, "token" to state.token, "head" to state.head)
                args.confirm()
                if (args["target"] != target) gitError("GIT_STATUS_STALE", "The merge target changed. Review it again.")
                if (merging() || state.dirty) gitError("GIT_WORKTREE_DIRTY", "Commit or stash all changes before merging.")
                validateTree(target)
                val result = cmd("merge", "--no-commit", "--no-edit", target)
                if (result.exit != 0 && conflictPaths().isEmpty()) result.require()
            }
        }
        return mapOf("merging" to merging(), "conflicts" to conflictPaths().map(GitChange::wire), "head" to head())
    }

    private fun stash(method: String, args: Map<*, *>): Any {
        val index = args.number("index", 0, 0..499)
        val ref = "stash@{$index}"
        return when (method) {
            "stash.list" -> cmd("stash", "list", "-z", "--max-count=100", "--format=%gd%x00%H%x00%gs").require()
                .records().chunked(3).filter { it.size == 3 }.mapIndexed { i, row ->
                    mapOf("index" to i, "ref" to row[0], "hash" to row[1], "message" to row[2])
                }
            "stash.diff" -> diffResult(cmd("stash", "show", "-p", "--include-untracked", "--no-ext-diff", "--no-textconv",
                "--no-color", ref, cap = DIFF_OUTPUT).require())
            "stash.create" -> {
                args.confirm()
                val state = current(args)
                if (merging() || state.changes.any { it.kind == "conflict" })
                    gitError("GIT_MERGE_CONFLICT", "Finish the active merge before stashing.")
                val untracked = args["includeUntracked"] == true
                if (state.changes.any { GitPolicy.sensitive(it.path) && (untracked || it.kind != "untracked") } &&
                    args["confirmSensitive"] != true) gitError("GIT_SENSITIVE_FILES", "This stash would capture recognized sensitive paths.")
                val message = (args["message"] as? String)?.let { args.string("message", 256) } ?: "NodeHost stash"
                val options = listOf("stash", "push", "-m", message) +
                    if (untracked) listOf("--include-untracked") else emptyList()
                cmd(*options.toTypedArray()).require()
                status().wire(merging(), 0, 250)
            }
            else -> {
                args.confirm()
                val hash = cmd("rev-parse", "--verify", ref).require().text().trim()
                if (hash != args["hash"]) gitError("GIT_STATUS_STALE", "The stash list changed. Select the stash again.")
                val action = method.substringAfter('.')
                if (action != "delete" && current(args).dirty)
                    gitError("GIT_WORKTREE_DIRTY", "Use a clean worktree before applying a stash.")
                val result = cmd("stash", if (action == "delete") "drop" else action, ref)
                if (result.exit != 0 && conflictPaths().isEmpty()) result.require()
                status().wire(merging(), 0, 250)
            }
        }
    }

    companion object {
        private const val MAX_OUTPUT = 2 * 1024 * 1024
        private const val DIFF_OUTPUT = 384 * 1024
        private val CONFLICT_MARKER = Regex("^(<{7}|={7}|>{7}|\\|{7})(\\s|$)")
    }
}

internal fun Map<*, *>.confirm() {
    if (this["confirmed"] != true) gitError("GIT_PERMISSION_DENIED", "Confirm this operation before continuing.")
}

internal fun Map<*, *>.string(key: String, limit: Int): String =
    (this[key] as? String)?.takeIf { it.length <= limit && '\u0000' !in it }
        ?: gitError("GIT_ARGUMENT_INVALID", "Enter a valid $key.")

internal fun Map<*, *>.number(key: String, default: Int, range: IntRange): Int {
    val value = this[key] ?: return default
    return (value as? Number)?.toLong()?.takeIf { it in range.first.toLong()..range.last.toLong() && value.toDouble() == it.toDouble() }
        ?.toInt() ?: gitError("GIT_ARGUMENT_INVALID", "Choose a supported $key.")
}

private fun Map<*, *>.paths(): List<String> = (this["paths"] as? List<*>)?.takeIf { it.size <= 1_000 }
    ?.map(GitPolicy::path)?.distinct() ?: gitError("GIT_ARGUMENT_INVALID", "Select up to 1,000 paths.")

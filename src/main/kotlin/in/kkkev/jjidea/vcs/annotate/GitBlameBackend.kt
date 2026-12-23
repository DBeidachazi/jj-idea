package `in`.kkkev.jjidea.vcs.annotate

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import `in`.kkkev.jjidea.jj.cli.contextCancelled
import `in`.kkkev.jjidea.jj.cli.runCancellably
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Resolves the underlying Git directory for a `jj` repository backed by Git (supporting both
 * colocated `.git`, non-colocated `.jj/repo/store/git`, and secondary workspaces where `.jj/repo`
 * is a pointer file) and runs `git blame --porcelain` for fast line attribution.
 */
object GitBlameBackend {
    private val COMMIT_SHA_REGEX = Regex("^[0-9a-f]{40,64}$")
    private val DEFAULT_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(30).toInt()

    /**
     * Returns the canonical `.git` (or bare git store) directory if [repoDir] is a `jj` repo using
     * the Git backend, or `null` otherwise.
     */
    fun findGitDir(repoDir: File): File? = runCatching {
        val jjRepoEntry = File(repoDir, ".jj/repo")
        val jjRepoDir = when {
            jjRepoEntry.isDirectory -> jjRepoEntry
            jjRepoEntry.isFile -> {
                val target = jjRepoEntry.readText(StandardCharsets.UTF_8).trim()
                if (target.isEmpty()) return null
                File(jjRepoEntry.parentFile, target)
            }
            else -> return null
        }

        val storeDir = File(jjRepoDir, "store")
        val typeFile = File(storeDir, "type")
        if (!typeFile.isFile) return null
        if (typeFile.readText(StandardCharsets.UTF_8).trim() != "git") return null

        val gitTargetFile = File(storeDir, "git_target")
        val gitDir = if (gitTargetFile.isFile) {
            val rel = gitTargetFile.readText(StandardCharsets.UTF_8).trim()
            if (rel.isEmpty()) return null
            val target = File(rel)
            if (target.isAbsolute) target else File(storeDir, rel)
        } else {
            File(storeDir, "git")
        }.canonicalFile

        if (!gitDir.isDirectory) return null
        if (!File(gitDir, "HEAD").exists() && !File(gitDir, "objects").isDirectory) return null
        gitDir
    }.getOrNull()

    /** True if [value] looks like a full Git commit SHA (SHA-1 40 hex or SHA-256 64 hex). */
    fun isFullCommitSha(value: String): Boolean = COMMIT_SHA_REGEX.matches(value)

    /**
     * Runs `git --git-dir=<gitDir> blame --porcelain <commitSha> -- <relativePath>` and returns
     * stdout on exit 0, or `null` on failure/timeout.
     */
    fun blamePorcelain(
        gitDir: File,
        commitSha: String,
        relativePath: String,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS
    ): String? {
        if (!isFullCommitSha(commitSha)) return null
        val cmd = GeneralCommandLine("git")
            .withParameters("--git-dir=${gitDir.path}", "blame", "--porcelain", commitSha, "--", relativePath)
            .withWorkDirectory(gitDir.parentFile ?: gitDir)
            .withCharset(StandardCharsets.UTF_8)
        return runCatching {
            val handler = CapturingProcessHandler(cmd)
            val output = handler.runCancellably(timeoutMs, ::contextCancelled)
            if (output.isCancelled || output.isTimeout || output.exitCode != 0) null else output.stdout
        }.getOrNull()
    }
}

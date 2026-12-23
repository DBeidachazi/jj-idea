package `in`.kkkev.jjidea.jj.cli

import `in`.kkkev.jjidea.jj.AnnotationLine
import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.CommitId
import `in`.kkkev.jjidea.jj.Description
import `in`.kkkev.jjidea.vcs.VcsUserImpl
import kotlinx.datetime.Instant

/**
 * Parses jj file annotate output into structured annotation lines.
 * Uses null byte (\0) as the field separator within a record, and newline as the record
 * separator.
 *
 * The trailing `content` field is arbitrary file text and may itself contain a `\0` byte
 * (jj-idea-3191) — so records are split on newline first, and each record's fields are split
 * with a limit so any embedded `\0` in `content` doesn't shift later fields. Newline is safe as
 * the record separator because a single annotated source line's content can't contain one, and
 * the description is flattened onto one line via `escape_json()`.
 *
 * Expected template format:
 * change_id ++ "\0" ++ change_id.shortest() ++ "\0" ++ commit_id ++ "\0" ++
 * author.name() ++ "\0" ++ author.email() ++ "\0" ++ description.escape_json() ++ "\0" ++ line
 */
object AnnotationParser {
    private const val FIELD_SEPARATOR = "\u0000" // Null byte

    // Splits *after* each "\n" (lookbehind) so the separator stays attached to the end of the
    // preceding record instead of being consumed — see [parse].
    private val RECORD_SEPARATOR_KEEP_DELIMITER = Regex("(?<=\n)")
    private const val PARENT_SEPARATOR = ","
    private const val FIELDS_PER_LINE = 12

    /**
     * Template to use with `jj file annotate -T`
     * Outputs one record per source line, fields separated by null bytes, records separated by
     * the newline that `content` already ends with:
     * 1. full change id
     * 2. short change id
     * 3. divergence offset
     * 4. full commit hash
     * 5. short commit hash
     * 6. author name
     * 7. author email
     * 8. author timestamp
     * 9. description, JSON-escaped onto a single line (decoded by [unescapeJson])
     * 10. comma-separated parent change ids
     * 11. comma-separated parent commit ids (reads address commits, not changes - jj-idea-wiz0)
     * 12. line content (may contain any byte, including \0 — must be split with a limit)
     *
     * Note: In annotate context, use `commit` instead of `commit_id`
     */
    val TEMPLATE =
        """
        commit.change_id() ++ "\0" ++
        commit.change_id().shortest() ++ "\0" ++
        if(commit.divergent(), commit.change_offset(), "") ++ "\0" ++
        commit.commit_id() ++ "\0" ++
        commit.commit_id().shortest() ++ "\0" ++
        commit.author().name() ++ "\0" ++
        commit.author().email() ++ "\0" ++
        commit.author().timestamp().utc().format("%s") ++ "\0" ++
        commit.description().escape_json() ++ "\0" ++
        commit.parents().map(|c| c.change_id()).join(",") ++ "\0" ++
        commit.parents().map(|c| c.commit_id()).join(",") ++ "\0" ++
        content
        """.trimIndent().replace("\n", "")

    /**
     * Parse jj file annotate output into annotation lines
     * @param annotateOutput Raw output from `jj file annotate -T <template>`
     * @return List of annotation lines with metadata
     */
    fun parse(annotateOutput: String): List<AnnotationLine> {
        if (annotateOutput.isEmpty()) return emptyList()

        // Split into one record per source line, keeping each record's trailing "\n" attached
        // (the lookbehind splits *after* the separator instead of consuming it) rather than
        // stripping it: `content` is expected downstream (e.g. MergeAnnotationReconciler) to
        // retain the line terminator, matching jj's own `content` keyword convention. The final
        // record separator produces a trailing empty element; drop it. Blank source lines are
        // non-empty records (their content field is empty but the preceding \0-delimited
        // metadata fields are still present).
        val records = annotateOutput.split(RECORD_SEPARATOR_KEEP_DELIMITER).dropLastWhile { it.isEmpty() }
        if (records.isEmpty()) return emptyList()

        return records
            // limit: keeps any \0 embedded in the trailing `content` field inside the last chunk
            // instead of splitting it into extra fields (jj-idea-3191).
            .map { it.split(FIELD_SEPARATOR, limit = FIELDS_PER_LINE) }
            .filter { it.size == FIELDS_PER_LINE } // Only complete lines
            .mapIndexed { index, chunk ->
                parseAnnotationLine(chunk, index + 1)
            }
    }

    /**
     * Parse a single annotation line from chunked fields
     * @param chunk Array of 12 fields: [fullChangeId, shortChangeId, changeOffset, fullCommitId, shortCommitId,
     *   authorName, authorEmail, authorTimestamp, description, parentIds, parentCommitIds, lineContent]
     * @param lineNumber Line number (1-indexed)
     * @return Parsed annotation line
     */
    private fun parseAnnotationLine(chunk: List<String>, lineNumber: Int): AnnotationLine {
        require(chunk.size == FIELDS_PER_LINE) {
            "Invalid annotation line: expected $FIELDS_PER_LINE fields, got ${chunk.size}"
        }

        val fullChangeId = chunk[0]
        val shortChangeId = chunk[1]
        val changeOffset = chunk[2]
        val fullCommitId = chunk[3]
        val shortCommitId = chunk[4]
        val authorName = chunk[5]
        val authorEmail = chunk[6]
        val authorTimestamp = chunk[7].toLongOrNull()?.let(Instant::fromEpochSeconds)
        val description = Description(unescapeJson(chunk[8]))
        val parentIds = chunk[9].split(PARENT_SEPARATOR).filter { it.isNotEmpty() }.map { ChangeId(it) }
        val parentCommitIds = chunk[10].split(PARENT_SEPARATOR).filter { it.isNotEmpty() }.map { CommitId(it) }
        val lineContent = chunk[11]

        return AnnotationLine(
            id = ChangeId(fullChangeId, shortChangeId, changeOffset),
            commitId = CommitId(fullCommitId, shortCommitId),
            author = VcsUserImpl(authorName, authorEmail),
            authorTimestamp = authorTimestamp,
            description = description,
            parentIds = parentIds,
            parentCommitIds = parentCommitIds,
            lineContent = lineContent,
            lineNumber = lineNumber
        )
    }

    /**
     * Decode a JSON string literal produced by jj's `escape_json()` template method, e.g.
     * `"line1\nline2"` -> `line1` + newline + `line2`. Dependency-free since no JSON library is
     * on the plugin's compile classpath.
     */
    internal fun unescapeJson(jsonString: String): String {
        val inner = jsonString.removeSurrounding("\"")
        val result = StringBuilder(inner.length)
        var i = 0
        while (i < inner.length) {
            val c = inner[i]
            if (c != '\\' || i == inner.length - 1) {
                result.append(c)
                i++
                continue
            }
            when (val next = inner[i + 1]) {
                '"' -> result.append('"')
                '\\' -> result.append('\\')
                '/' -> result.append('/')
                'b' -> result.append('\b')
                'f' -> result.append('\u000C')
                'n' -> result.append('\n')
                'r' -> result.append('\r')
                't' -> result.append('\t')
                'u' -> {
                    val hex = inner.substring(i + 2, minOf(i + 6, inner.length))
                    hex.toIntOrNull(16)?.let { result.append(it.toChar()) }
                    i += 4
                }
                else -> result.append(next)
            }
            i += 2
        }
        return result.toString()
    }

    /** Minimal per-line template for the fallback `jj file annotate` path (paired with [METADATA_TEMPLATE]). */
    val MINIMAL_TEMPLATE = """commit.commit_id() ++ "\0" ++ content"""

    private const val METADATA_FIELDS_PER_COMMIT = 11

    /**
     * Batch metadata template for `jj log --no-graph --ignore-working-copy -r 'present(c1)|...'`.
     * Evaluates heavy fields (`change_id().shortest()`, `divergent`, `commit_id().shortest()`,
     * `description.escape_json()`, `parents.map(...)`) once per unique commit instead of once per line.
     */
    val METADATA_TEMPLATE =
        """
        commit_id ++ "\0" ++
        commit_id.shortest() ++ "\0" ++
        change_id ++ "\0" ++
        change_id.shortest() ++ "\0" ++
        if(divergent, change_offset, "") ++ "\0" ++
        author.name() ++ "\0" ++
        author.email() ++ "\0" ++
        author.timestamp().utc().format("%s") ++ "\0" ++
        description.escape_json() ++ "\0" ++
        parents.map(|c| c.change_id()).join(",") ++ "\0" ++
        parents.map(|c| c.commit_id()).join(",") ++ "\n"
        """.trimIndent().replace("\n", "")

    data class CommitAnnotationMeta(
        val id: ChangeId,
        val commitId: CommitId,
        val author: VcsUserImpl,
        val authorTimestamp: Instant?,
        val description: Description,
        val parentIds: List<ChangeId>,
        val parentCommitIds: List<CommitId>
    )

    data class PreviousFileRef(val commitSha: String, val filename: String)

    data class GitBlameLine(val commitSha: String, val lineContent: String, val lineNumber: Int)

    data class GitBlameResult(
        val lines: List<GitBlameLine>,
        /**
         * Maps each commit SHA observed in the blame output to the `previous <parentSha> <filename>`
         * entry git emitted for it, or `null` when git emitted no `previous` line (meaning the
         * commit was a root/boundary commit or added the file).
         */
        val previousByCommit: Map<String, PreviousFileRef?>
    ) {
        fun uniqueCommitShas(): Set<String> = lines.mapTo(LinkedHashSet()) { it.commitSha }
    }

    /**
     * Parse [MINIMAL_TEMPLATE] output into `(commitId, lineContent)` pairs.
     * Uses `limit = 2` so any embedded `\0` inside `content` stays intact.
     */
    fun parseMinimal(annotateOutput: String): List<Pair<String, String>> {
        if (annotateOutput.isEmpty()) return emptyList()
        val records = annotateOutput.split(RECORD_SEPARATOR_KEEP_DELIMITER).dropLastWhile { it.isEmpty() }
        return records.mapNotNull { record ->
            val parts = record.split(FIELD_SEPARATOR, limit = 2)
            if (parts.size == 2) parts[0] to parts[1] else null
        }
    }

    /** Parse [METADATA_TEMPLATE] output into a map keyed by full commit ID. */
    fun parseCommitMetadata(logOutput: String): Map<String, CommitAnnotationMeta> {
        if (logOutput.isEmpty()) return emptyMap()
        val result = HashMap<String, CommitAnnotationMeta>()
        for (rawLine in logOutput.lineSequence()) {
            if (rawLine.isEmpty()) continue
            val chunk = rawLine.split(FIELD_SEPARATOR, limit = METADATA_FIELDS_PER_COMMIT)
            if (chunk.size != METADATA_FIELDS_PER_COMMIT) continue
            val fullCommitId = chunk[0]
            val shortCommitId = chunk[1]
            val fullChangeId = chunk[2]
            val shortChangeId = chunk[3]
            val changeOffset = chunk[4]
            val authorName = chunk[5]
            val authorEmail = chunk[6]
            val authorTimestamp = chunk[7].toLongOrNull()?.let(Instant::fromEpochSeconds)
            val description = Description(unescapeJson(chunk[8]))
            val parentIds = chunk[9].split(PARENT_SEPARATOR).filter { it.isNotEmpty() }.map { ChangeId(it) }
            val parentCommitIds = chunk[10].split(PARENT_SEPARATOR).filter { it.isNotEmpty() }.map { CommitId(it) }
            result[fullCommitId] = CommitAnnotationMeta(
                id = ChangeId(fullChangeId, shortChangeId, changeOffset),
                commitId = CommitId(fullCommitId, shortCommitId),
                author = VcsUserImpl(authorName, authorEmail),
                authorTimestamp = authorTimestamp,
                description = description,
                parentIds = parentIds,
                parentCommitIds = parentCommitIds
            )
        }
        return result
    }

    /**
     * Parse `git blame --porcelain` output, capturing commit SHAs, line content (with trailing
     * newline matching `jj file annotate` convention), and per-commit `previous <sha> <path>`
     * references so `getPreviousRevision()` can resolve in O(1) without spawning `jj file show`.
     */
    fun parseGitBlamePorcelain(blameOutput: String): GitBlameResult {
        if (blameOutput.isEmpty()) return GitBlameResult(emptyList(), emptyMap())
        val lines = ArrayList<GitBlameLine>()
        val previousByCommit = HashMap<String, PreviousFileRef?>()

        var currentSha: String? = null
        var currentPrevious: PreviousFileRef? = null
        var sawHeaderDetails = false
        var pos = 0
        val len = blameOutput.length
        while (pos < len) {
            val nl = blameOutput.indexOf('\n', pos)
            val rawLine = if (nl == -1) blameOutput.substring(pos) else blameOutput.substring(pos, nl)
            pos = if (nl == -1) len else nl + 1

            if (rawLine.startsWith('\t')) {
                val sha = currentSha ?: continue
                if (sawHeaderDetails) {
                    previousByCommit.putIfAbsent(sha, currentPrevious)
                }
                val content = rawLine.substring(1) + "\n"
                lines.add(GitBlameLine(sha, content, lines.size + 1))
                currentPrevious = null
                sawHeaderDetails = false
            } else if (rawLine.startsWith("previous ")) {
                sawHeaderDetails = true
                val rest = rawLine.substring("previous ".length)
                val spaceIdx = rest.indexOf(' ')
                if (spaceIdx > 0) {
                    val prevSha = rest.substring(0, spaceIdx)
                    val prevFile = rest.substring(spaceIdx + 1)
                    currentPrevious = PreviousFileRef(prevSha, prevFile)
                }
            } else if (rawLine.startsWith("filename ") ||
                rawLine.startsWith("author ") ||
                rawLine.startsWith("boundary")
            ) {
                sawHeaderDetails = true
            } else {
                val spaceIdx = rawLine.indexOf(' ')
                if (spaceIdx in 40..64) {
                    val candidate = rawLine.substring(0, spaceIdx)
                    if (candidate.all { it in '0'..'9' || it in 'a'..'f' }) {
                        currentSha = candidate
                        currentPrevious = null
                        sawHeaderDetails = false
                    }
                }
            }
        }
        return GitBlameResult(lines, previousByCommit)
    }

    /**
     * Merges per-line `(commitSha, content)` pairs with batch-fetched [metadata].
     * Returns `null` if any commit SHA is missing so callers can fall back safely.
     */
    fun mergeWithMetadata(
        lines: List<Pair<String, String>>,
        metadata: Map<String, CommitAnnotationMeta>
    ): List<AnnotationLine>? {
        val result = ArrayList<AnnotationLine>(lines.size)
        for ((index, pair) in lines.withIndex()) {
            val (sha, content) = pair
            val meta = metadata[sha] ?: return null
            result.add(
                AnnotationLine(
                    id = meta.id,
                    commitId = meta.commitId,
                    author = meta.author,
                    authorTimestamp = meta.authorTimestamp,
                    description = meta.description,
                    parentIds = meta.parentIds,
                    parentCommitIds = meta.parentCommitIds,
                    lineContent = content,
                    lineNumber = index + 1
                )
            )
        }
        return result
    }
}

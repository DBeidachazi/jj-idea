package `in`.kkkev.jjidea.vcs.annotate

import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vcs.annotate.AnnotationProvider
import com.intellij.openapi.vcs.annotate.FileAnnotation
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vcs.history.VcsFileRevision
import com.intellij.openapi.vcs.history.VcsRevisionNumber
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.vcs.AnnotationProviderEx
import com.intellij.vcs.CacheableAnnotationProvider
import `in`.kkkev.jjidea.JujutsuBundle
import `in`.kkkev.jjidea.jj.AnnotationLine
import `in`.kkkev.jjidea.jj.CommandExecutor
import `in`.kkkev.jjidea.jj.CommitId
import `in`.kkkev.jjidea.jj.ContentLocator
import `in`.kkkev.jjidea.jj.Expression
import `in`.kkkev.jjidea.jj.FileAtVersion
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.MergeParentOf
import `in`.kkkev.jjidea.jj.Revision
import `in`.kkkev.jjidea.jj.WorkingCopy
import `in`.kkkev.jjidea.jj.cli.AnnotationParser
import `in`.kkkev.jjidea.jj.reconstructMergeParentContent
import `in`.kkkev.jjidea.jj.relativePathOf
import `in`.kkkev.jjidea.jj.resolveCommitId
import `in`.kkkev.jjidea.jj.stateModel
import `in`.kkkev.jjidea.ui.services.JujutsuNotifications
import `in`.kkkev.jjidea.vcs.JujutsuVcsBase
import `in`.kkkev.jjidea.vcs.changes.contentLocator
import `in`.kkkev.jjidea.vcs.contentLocator
import `in`.kkkev.jjidea.vcs.diffbase.DiffbaseService
import `in`.kkkev.jjidea.vcs.diffbase.isAbsentAt
import `in`.kkkev.jjidea.vcs.filePath
import `in`.kkkev.jjidea.vcs.history.JujutsuFileRevision
import `in`.kkkev.jjidea.vcs.jujutsuRepositoryFor
import java.io.File
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Provides file annotations (blame) for Jujutsu files
 */
class JujutsuAnnotationProvider(
    private val project: Project,
    private val vcs: JujutsuVcsBase,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val notifyAbsentAtBase: (Project, String) -> Unit = { project, fileName ->
        JujutsuNotifications.notify(
            project,
            JujutsuBundle.message("annotation.absentAtBase.title"),
            JujutsuBundle.message("annotation.absentAtBase.content", fileName),
            NotificationType.INFORMATION
        )
    },
    private val gitDirResolver: (File) -> File? = GitBlameBackend::findGitDir,
    private val gitBlameRunner: (File, String, String) -> String? = { gitDir, sha, relPath ->
        GitBlameBackend.blamePorcelain(gitDir, sha, relPath)
    }
) : AnnotationProvider,
    AnnotationProviderEx,
    CacheableAnnotationProvider {
    private val log = Logger.getInstance(javaClass)

    internal data class CachedAnnotation(
        val repoPath: String?,
        val baseCommitId: String?,
        val annotation: FileAnnotation
    )

    // Written from background preloader threads (jj-idea-a921): must be thread-safe.
    // Keyed by VirtualFile and tagged with (repoPath, baseCommitId) so editing @ (which changes
    // working-copy snapshot without changing @-) keeps cached annotations hot.
    private val cache = ConcurrentHashMap<VirtualFile, CachedAnnotation>()

    // Per-repository rolling average of annotate durations (jj-idea-1sza), keyed by
    // repo.directory.path. Also thread-safe: populated from background preloader threads.
    private val annotateTimings = ConcurrentHashMap<String, AnnotateTiming>()

    // Subscribed lazily (on first actual cache use, not in the constructor) so unit tests can
    // build a provider around a bare mock Project without stubbing the whole state-model service
    // lookup chain. AtomicBoolean.compareAndSet makes the one-time subscription thread-safe.
    private val invalidationSubscribed = AtomicBoolean(false)

    private fun ensureCacheInvalidationSubscribed() {
        if (invalidationSubscribed.compareAndSet(false, true)) {
            project.stateModel.workingCopies.connect(project) { workingCopies ->
                cache.entries.removeIf { (_, cached) ->
                    val baseId = cached.baseCommitId ?: return@removeIf true
                    val repoPath = cached.repoPath ?: return@removeIf true
                    val wc = workingCopies[repoPath] ?: return@removeIf true
                    val currentParentCommitId = wc.parentCommitIds.singleOrNull()?.full
                    currentParentCommitId != baseId
                }
            }
            // jj-idea-fwea: every cached FileAnnotation for @ is computed against the
            // configured diff base and would otherwise go stale silently when it changes.
            project.stateModel.diffbaseChanged.connect(project) {
                cache.clear()
                closeOpenAnnotations()
            }
        }
    }

    // Annotations handed out by annotate(file) that may still be open in an editor gutter. Weak so
    // an abandoned annotation is collectable; guarded by its own monitor.
    private val openAnnotations: MutableSet<FileAnnotation> =
        Collections.newSetFromMap(WeakHashMap<FileAnnotation, Boolean>())

    /**
     * jj-idea-bia2: an annotation already shown in a gutter was computed against the old diff base,
     * so after a base change it no longer lines up with the gutter markers (e.g. blame left on one
     * line of a file that is now entirely "added"). Close them; [FileAnnotation.close] makes the
     * platform remove the gutter columns and untick the Annotate toggle. The user can re-annotate
     * against the new base.
     */
    private fun closeOpenAnnotations() {
        val toClose = synchronized(openAnnotations) { openAnnotations.toList().also { openAnnotations.clear() } }
        toClose.forEach { it.close() }
    }

    /** Test seam: annotations from [annotate] not yet closed by a base change. */
    internal fun openAnnotationsForTest(): List<FileAnnotation> = synchronized(openAnnotations) {
        openAnnotations.toList()
    }

    override fun populateCache(file: VirtualFile) {
        if (project.isDisposed) return
        // Skip files that have no jj history: ignored files and unversioned files both lack
        // a parent-revision entry, so jj annotate fails with "No such path".
        val status = ChangeListManager.getInstance(project).getStatus(file)
        if (status == FileStatus.IGNORED || status == FileStatus.UNKNOWN) return
        ensureCacheInvalidationSubscribed()
        try {
            // jj-idea-1sza: on a repo where annotate is consistently slow, eagerly preloading
            // every opened file burns a long-running jj process the user may never need (the
            // gutter is opened on demand via annotate(file) below, which is never gated by this
            // check).
            val repo = project.jujutsuRepositoryFor(file)
            if (isPreloadBackedOff(repo)) {
                log.debug("Skipping annotation preload for ${file.path}: annotate has been slow on this repository")
                return
            }
            // Background preload: a user who never asked to annotate must not get the
            // "nothing to annotate" balloon, and the closed placeholder must not be cached (the
            // platform would then reuse it on a real Annotate click, which would never notify).
            val cached = annotateWorkingFileWithBase(file, notifyIfAbsent = false)
            if (cached.annotation.isClosed) return
            synchronized(openAnnotations) { openAnnotations.add(cached.annotation) }
            cache[file] = cached
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            log.warn("Failed to populate annotation cache for ${file.path}", e)
        }
    }

    override fun getFromCache(file: VirtualFile): FileAnnotation? {
        ensureCacheInvalidationSubscribed()
        return cache[file]?.annotation
    }

    /**
     * Test seam (jj-idea-a921): exposes the underlying cache map keyed by VirtualFile.
     */
    internal fun cacheEntriesForTest(): MutableMap<VirtualFile, CachedAnnotation> = cache

    /**
     * Annotate a file at the working copy parent (@-), matching the LineStatusTracker base.
     * Lines changed in @ appear unannotated; IntelliJ's UpToDateLineNumberProvider handles the mapping.
     *
     * When a custom diff base is configured (jj-idea-fwea / GitHub #43), annotate at that
     * revision instead, via [DiffbaseService] — the same service [in.kkkev.jjidea.vcs.diffbase.DiffbaseContentLoader]
     * uses for the LineStatusTracker base, so the two never disagree and blame lines stay aligned.
     * A file absent at that base yields a closed, empty annotation plus a notification (see [nothingToAnnotate]).
     * Limitation: a file renamed after the base also counts as absent (jj-idea-i2e2).
     */
    override fun annotate(file: VirtualFile): FileAnnotation {
        val cached = annotateWorkingFileWithBase(file, notifyIfAbsent = true)
        if (invalidationSubscribed.get() && !cached.annotation.isClosed && cached.baseCommitId != null) {
            cache[file] = cached
        }
        synchronized(openAnnotations) { openAnnotations.add(cached.annotation) }
        return cached.annotation
    }

    private fun annotateWorkingFileWithBase(file: VirtualFile, notifyIfAbsent: Boolean): CachedAnnotation {
        val repo = project.jujutsuRepositoryFor(file)
        val repoPath = runCatching { repo.directory.path }.getOrNull()

        // 1. Find the content locator
        val contentLocator = file.contentLocator

        if (contentLocator is WorkingCopy) {
            DiffbaseService.getInstance(project).resolve(repo)?.let { base ->
                repo.getVirtualFile(FileAtVersion(file.filePath, base))?.let { baseFile ->
                    return try {
                        val ann = annotateInternal(baseFile, base, repo)
                        CachedAnnotation(repoPath, base.full, ann)
                    } catch (e: VcsException) {
                        // jj-idea-bia2: a file added after the base fails `jj file annotate` with
                        // "No such path". Every line is "added" relative to the base (the gutter
                        // shows that, jj-idea-zf1j), so there is nothing to attribute: tell the user
                        // instead of raising an error.
                        if (repo.isAbsentAt(file.filePath, base)) {
                            CachedAnnotation(repoPath, null, nothingToAnnotate(baseFile, repo, notifyIfAbsent))
                        } else {
                            throw e
                        }
                    }
                }
            }
        }

        // 2. Find the change object
        val change = repo.logService.getFileChanges(repo.getLogEntry(contentLocator) ?: repo.workingCopy, file.filePath)
            .getOrNull()?.firstOrNull()

        // 3. Locate the revision and file path of the before
        // TODO: If we can't find the log entry, it's probably a merge parent - so default to parent for now
        // If there is no change, then can just use the parent
        val before = change?.before ?: FileAtVersion(file.filePath, repo.workingCopy.parentContentLocator)
        val beforeFile = repo.getVirtualFile(before)
            ?: throw VcsException("Cannot find virtual file for $before")

        // TODO Or for a rename, the filename would have changed
        // If we get this information from a change... that's great... but we can annotate files too
        // In that case, we need to find the change object from a working copy virtual file
        (before.contentLocator as? MergeParentOf)?.let { mergeParentOf ->
            annotateMerge(beforeFile, mergeParentOf, repo)?.let {
                return CachedAnnotation(repoPath, null, it)
            }
        }

        val beforeRevision = beforeRevisionFor(before.contentLocator, contentLocator, repo)
        val baseCommitId = (beforeRevision as? CommitId)?.full
            ?: (before.contentLocator as? CommitId)?.full
            ?: runCatching { repo.workingCopy.parentCommitIds.singleOrNull()?.full }.getOrNull()
        return CachedAnnotation(repoPath, baseCommitId, annotateInternal(beforeFile, beforeRevision, repo))
    }

    /**
     * Annotates a merge commit's auto-merged parent tree by annotating each real parent and
     * reconciling their blame via [MergeAnnotationReconciler], so the resulting line count
     * matches the actual resolved file (only genuine conflict-resolution edits show as
     * unattributed, rather than the whole file diverging from one arbitrary parent).
     *
     * A parent that doesn't have the file at all (e.g. it was added on only one side of a
     * criss-cross merge) is skipped rather than aborting the whole reconciliation — jj correctly
     * reports "No such path" for that parent, but the *other* parent(s) can still supply blame.
     *
     * Returns null if reconstructing the merge tree fails, or if *no* parent could be annotated,
     * so the caller can fall back to [beforeRevisionFor]'s arbitrary-first-parent behavior rather
     * than failing outright.
     */
    internal fun annotateMerge(
        file: VirtualFile,
        mergeParentOf: MergeParentOf,
        repo: JujutsuRepository
    ): FileAnnotation? {
        val childRevision = mergeParentOf.childRevision
        return try {
            val mergeCommit = repo.getLogEntry(childRevision)
            val mergeContent = repo.reconstructMergeParentContent(childRevision, file.filePath)
            val parentAnnotations = mergeCommit.parentCommitIds.ifEmpty {
                mergeCommit.parentIds
            }.mapNotNull { parentId ->
                annotationLinesOrNull(file, parentId, repo, childRevision)
            }
            if (parentAnnotations.isEmpty()) {
                log.warn("No parent of merge $childRevision could be annotated for $file, falling back to first parent")
                return null
            }
            val annotationLines = MergeAnnotationReconciler.reconcile(mergeContent, mergeCommit, parentAnnotations)

            JujutsuFileAnnotation(
                project = project,
                repo = repo,
                file = file,
                annotationLines = annotationLines,
                vcsKey = vcs.keyInstanceMethod,
                workingCopyChangeId = repo.workingCopy.id
            )
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Failed to reconcile merge annotation for $childRevision, falling back to first parent", e)
            null
        }
    }

    /** [getAnnotationLines], but null (rather than throwing) if this specific parent lacks the file. */
    private fun annotationLinesOrNull(
        file: VirtualFile,
        parentId: Revision,
        repo: JujutsuRepository,
        childRevision: Revision
    ): List<AnnotationLine>? = try {
        getAnnotationLines(file, parentId, repo)
    } catch (e: VcsException) {
        log.warn("Failed to annotate parent $parentId of merge $childRevision, treating as absent in that parent", e)
        null
    }

    /**
     * `jj file annotate` requires a single revision, but a merge commit's "before" is
     * [MergeParentOf] — a synthetic reconstruction of the auto-merged tree, not a real revision
     * jj can annotate against. Used as a fallback (arbitrary first parent) when
     * [annotateMerge] can't reconcile a full multi-parent annotation.
     */
    internal fun beforeRevisionFor(
        beforeLocator: ContentLocator,
        contentLocator: ContentLocator,
        repo: JujutsuRepository
    ): Revision {
        (beforeLocator as? Revision)?.let { return it }
        (beforeLocator as? MergeParentOf)?.let { mergeParent ->
            repo.getLogEntry(mergeParent.childRevision).let {
                it.parentCommitIds.firstOrNull()
                    ?: it.parentIds.firstOrNull()
            }
                ?.let { return it }
        }
        return ((contentLocator as? Revision) ?: WorkingCopy).parent
    }

    /** Annotate a file at a specific revision (used for "Annotate This/Previous Revision"). */
    override fun annotate(file: VirtualFile, revision: VcsFileRevision?): FileAnnotation {
        val repo = project.jujutsuRepositoryFor(file)
        val revisionId = (revision as? JujutsuFileRevision)?.entry?.readRevision
            // A change id or a commit id (e.g. the working copy's parent, or "previous revision" of a line)
            ?: (revision?.revisionNumber?.contentLocator as? Revision)
            ?: repo.workingCopy.id
        return annotateInternal(file, revisionId, repo)
    }

    override fun isAnnotationValid(rev: VcsFileRevision) = true

    /**
     * Entry point for the platform's built-in Annotate action on a [com.intellij.openapi.vcs.vfs.VcsVirtualFile]
     * (e.g. a file opened from the log or the File History panel) — see [com.intellij.vcs.AnnotationProviderEx].
     * Unlike [annotate], which deliberately annotates at `@-` to match the LineStatusTracker base, this
     * annotates *at* the given revision, matching [annotate]'s revision-argument overload above.
     */
    override fun annotate(path: FilePath, revision: VcsRevisionNumber): FileAnnotation {
        val repo = project.jujutsuRepositoryFor(path)
        val locator = revision.contentLocator
        val file = repo.getVirtualFile(FileAtVersion(path, locator))
            ?: throw VcsException("Cannot find virtual file for $path at $locator")

        (locator as? MergeParentOf)?.let { mergeParentOf ->
            annotateMerge(file, mergeParentOf, repo)?.let { return it }
        }

        return annotateInternal(file, (locator as? Revision) ?: repo.workingCopy.id, repo)
    }

    internal data class AnnotationData(
        val lines: List<AnnotationLine>,
        val previousByCommit: Map<String, AnnotationParser.PreviousFileRef?> = emptyMap(),
        val relativeFilePath: String? = null
    )

    private fun getAnnotationLines(
        file: VirtualFile,
        revision: Revision,
        repo: JujutsuRepository
    ): List<AnnotationLine> = getAnnotationData(file, revision, repo).lines

    /**
     * Resolves file annotation using:
     * 1. Fast path: `git --git-dir=<gitDir> blame --porcelain` + single batched `jj log` for
     *    deduplicated commit metadata (10–100× faster on deep histories, plus O(1) `previous` info).
     * 2. Fallback: minimal `jj file annotate -T 'commit.commit_id() ++ "\0" ++ content'` + batched
     *    `jj log` metadata (or full 12-field parse if legacy output is returned).
     */
    internal fun getAnnotationData(
        file: VirtualFile,
        revision: Revision,
        repo: JujutsuRepository
    ): AnnotationData {
        val startMs = nowMs()
        tryGitBlameFastPath(file, revision, repo)?.let { data ->
            runCatching { repo.directory.path }.getOrNull()?.let { repoPath ->
                annotateTimings.computeIfAbsent(repoPath) { AnnotateTiming() }.record(nowMs() - startMs)
            }
            return data
        }

        val result = repo.commandExecutor.annotate(file, revision, AnnotationParser.MINIMAL_TEMPLATE)
        // Record even on failure/timeout (but not if the call above threw, e.g. cancellation): a
        // timed-out annotate's CommandResult is the honest ~120s cost and should count toward the
        // preload backoff decision (jj-idea-1sza) just as much as a slow success would.
        annotateTimings.computeIfAbsent(repo.directory.path) { AnnotateTiming() }.record(nowMs() - startMs)
        if (result !is CommandExecutor.CommandResult.Success) {
            val message = if (result is CommandExecutor.CommandResult.Failure.TimedOut) {
                JujutsuBundle.message("annotation.error.timeout", file.name)
            } else {
                JujutsuBundle.message("annotation.error.failed", file.name, result.stderr)
            }
            log.warn(message)
            throw VcsException(message)
        }
        val stdout = result.stdout
        if (stdout.isEmpty()) return AnnotationData(emptyList())

        val minimal = AnnotationParser.parseMinimal(stdout)
        if (minimal.isNotEmpty()) {
            // Check whether stdout is already legacy 12-field format (used by some older stubs/tests)
            // before attempting a batch jj log lookup.
            val firstContent = minimal.first().second
            if (firstContent.count { it == '\u0000' } >= 10) {
                val legacy = AnnotationParser.parse(stdout)
                if (legacy.isNotEmpty()) return AnnotationData(legacy)
            }
            val uniqueIds = minimal.mapTo(LinkedHashSet()) { it.first }
            val metadata = fetchCommitMetadata(repo, uniqueIds)
            if (metadata != null) {
                val merged = AnnotationParser.mergeWithMetadata(minimal, metadata)
                if (merged != null) {
                    return AnnotationData(merged)
                }
            }
        }
        return AnnotationData(AnnotationParser.parse(stdout))
    }

    private fun tryGitBlameFastPath(
        file: VirtualFile,
        revision: Revision,
        repo: JujutsuRepository
    ): AnnotationData? {
        val repoPath = runCatching { repo.directory.path }.getOrNull() ?: return null
        val gitDir = gitDirResolver(File(repoPath)) ?: return null
        val relativePath = runCatching { repo.relativePathOf(file) }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val commitSha = when {
            revision is CommitId && GitBlameBackend.isFullCommitSha(revision.full) -> revision.full
            else -> runCatching { repo.resolveCommitId(revision)?.full }.getOrNull()
        } ?: return null
        if (!GitBlameBackend.isFullCommitSha(commitSha)) return null

        val blameOutput = gitBlameRunner(gitDir, commitSha, relativePath) ?: return null
        if (blameOutput.isEmpty()) return AnnotationData(emptyList(), emptyMap(), relativePath)

        val parsed = AnnotationParser.parseGitBlamePorcelain(blameOutput)
        if (parsed.lines.isEmpty()) return AnnotationData(emptyList(), parsed.previousByCommit, relativePath)

        val metadata = fetchCommitMetadata(repo, parsed.uniqueCommitShas()) ?: return null
        val merged = AnnotationParser.mergeWithMetadata(
            parsed.lines.map { it.commitSha to it.lineContent },
            metadata
        ) ?: return null
        return AnnotationData(merged, parsed.previousByCommit, relativePath)
    }

    private fun fetchCommitMetadata(
        repo: JujutsuRepository,
        commitIds: Set<String>
    ): Map<String, AnnotationParser.CommitAnnotationMeta>? {
        if (commitIds.isEmpty()) return emptyMap()
        val combined = HashMap<String, AnnotationParser.CommitAnnotationMeta>(commitIds.size)
        for (chunk in commitIds.chunked(METADATA_BATCH_SIZE)) {
            val revset = Expression(chunk.joinToString(" | ") { "present($it)" })
            val result = repo.commandExecutor.log(
                revset = revset,
                template = AnnotationParser.METADATA_TEMPLATE,
                quiet = true
            )
            if (result !is CommandExecutor.CommandResult.Success) return null
            combined.putAll(AnnotationParser.parseCommitMetadata(result.stdout))
        }
        return combined
    }

    /**
     * True once [repo]'s rolling average `jj file annotate` duration has crossed the preload
     * backoff threshold (jj-idea-1sza). Narrow seam so the scale test can assert on the preload
     * decision without driving the full [annotate] resolution path (content locator, log
     * service, etc.) — see contributing.md's "Writing a scale test".
     */
    internal fun isPreloadBackedOff(repo: JujutsuRepository) = annotateTimings[repo.directory.path]?.isSlow == true

    /**
     * Tracks a rolling (exponential moving) average of `jj file annotate` durations for one
     * repository, so [populateCache] can back off eager preloading once annotate is consistently
     * slow (jj-idea-1sza). An EMA (rather than a cumulative mean) lets the tracker recover and
     * resume preloading if annotate later speeds up. Thread-safe: recorded from background
     * preloader threads.
     */
    private class AnnotateTiming {
        @Volatile private var averageMs = 0.0

        @Volatile private var samples = 0

        @Synchronized
        fun record(durationMs: Long) {
            averageMs = if (samples == 0) {
                durationMs.toDouble()
            } else {
                EMA_ALPHA * durationMs + (1 - EMA_ALPHA) * averageMs
            }
            samples++
        }

        val isSlow: Boolean get() = samples > 0 && averageMs >= PRELOAD_BACKOFF_THRESHOLD_MS
    }

    companion object {
        // A healthy `jj file annotate` is ~1s; 5s sustained means each opened file costs 5s+ of a
        // jj process, not worth eager preloading when the gutter may never be opened. Well below
        // the 120s annotateTimeout (CliExecutor.kt), so any timeout trivially trips backoff.
        private const val PRELOAD_BACKOFF_THRESHOLD_MS = 5_000.0

        // Weight new samples equally with history so backoff engages/recovers within a couple of
        // file opens rather than being dragged out by a long history of fast samples.
        private const val EMA_ALPHA = 0.5

        // Chunk size for batched `jj log -r 'present(c1)|...'` metadata lookups to avoid overly
        // long command lines on files with hundreds of distinct commits.
        private const val METADATA_BATCH_SIZE = 150
    }

    /**
     * Returns an already-closed, empty annotation and notifies the user. The platform's
     * `AnnotateToggleAction.doAnnotate` registers no gutter columns for a closed annotation, so the
     * Annotate toggle stays unticked. An open zero-line annotation instead leaves zero-width columns
     * registered: the strip vanishes on the next tracker refresh while the toggle stays ticked.
     */
    private fun nothingToAnnotate(file: VirtualFile, repo: JujutsuRepository, notify: Boolean): FileAnnotation {
        if (notify) notifyAbsentAtBase(project, file.name)
        return JujutsuFileAnnotation(
            project = project,
            repo = repo,
            file = file,
            annotationLines = emptyList(),
            vcsKey = vcs.keyInstanceMethod,
            workingCopyChangeId = repo.workingCopy.id
        ).also { it.close() }
    }

    internal fun annotateInternal(
        file: VirtualFile,
        revision: Revision,
        repo: JujutsuRepository
    ): FileAnnotation = try {
        val data = getAnnotationData(file, revision, repo)

        JujutsuFileAnnotation(
            project = project,
            repo = repo,
            file = file,
            annotationLines = data.lines,
            vcsKey = vcs.keyInstanceMethod,
            workingCopyChangeId = repo.workingCopy.id,
            previousByCommit = data.previousByCommit,
            relativeFilePath = data.relativeFilePath
        )
    } catch (e: VcsException) {
        throw e
    } catch (e: ProcessCanceledException) {
        throw e
    } catch (e: CancellationException) {
        // ContainerDisposedException (raised when the working copy / state model is queried while the
        // project is being disposed on window close) is a CancellationException, not a
        // ProcessCanceledException. Rethrow control-flow exceptions rather than logging them —
        // Logger.error() rethrows them anyway and reports a spurious error in the process.
        throw e
    } catch (e: Exception) {
        log.error("Error during annotation", e)
        throw VcsException("Failed to annotate file: ${e.message}", e)
    }
}

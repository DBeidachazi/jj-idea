package `in`.kkkev.jjidea.vcs.annotate

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.colors.ColorKey
import com.intellij.openapi.progress.util.ProgressIndicatorUtils
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.IssueNavigationConfiguration
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vcs.VcsKey
import com.intellij.openapi.vcs.annotate.FileAnnotation
import com.intellij.openapi.vcs.annotate.LineAnnotationAspect
import com.intellij.openapi.vcs.annotate.LineAnnotationAspectAdapter
import com.intellij.openapi.vcs.history.VcsFileRevision
import com.intellij.openapi.vcs.history.VcsFileRevisionEx
import com.intellij.openapi.vcs.history.VcsRevisionNumber
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.vcs.log.util.VcsUserUtil
import com.intellij.vcsUtil.VcsUtil
import `in`.kkkev.jjidea.JujutsuBundle
import `in`.kkkev.jjidea.jj.*
import `in`.kkkev.jjidea.ui.common.JujutsuColors
import `in`.kkkev.jjidea.ui.components.DateTimeFormatter
import `in`.kkkev.jjidea.ui.components.IssueLinkifier
import `in`.kkkev.jjidea.ui.log.JujutsuCustomLogTabManager
import `in`.kkkev.jjidea.util.runInBackground
import `in`.kkkev.jjidea.vcs.changes.ChangeIdRevisionNumber
import `in`.kkkev.jjidea.vcs.changes.CommitIdRevisionNumber
import `in`.kkkev.jjidea.vcs.filePath
import kotlinx.datetime.Instant
import java.util.*
import java.util.concurrent.ConcurrentHashMap

/**
 * File annotation for Jujutsu, showing line-by-line change information
 */
class JujutsuFileAnnotation(
    project: Project,
    private val repo: JujutsuRepository,
    private val file: VirtualFile,
    private val annotationLines: List<AnnotationLine>,
    private val vcsKey: VcsKey,
    private val workingCopyChangeId: ChangeId? = null,
    private val previousByCommit: Map<String, `in`.kkkev.jjidea.jj.cli.AnnotationParser.PreviousFileRef?> = emptyMap(),
    private val relativeFilePath: String? = null
) : FileAnnotation(project) {
    private val log = Logger.getInstance(javaClass)

    // Cached derived structures so repeated platform queries never re-sort or rebuild allocations.
    private val cachedAnnotatedContent: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        annotationLines.joinToString("\n") { it.lineContent }
    }

    private val uniqueLinesByTimestamp: List<AnnotationLine> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        annotationLines
            .distinctBy { it.id }
            .sortedByDescending { it.authorTimestamp }
    }

    private val cachedRevisions: List<VcsFileRevision> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        uniqueLinesByTimestamp.map { AnnotationFileRevision(it, file, repo) }
    }

    private val cachedAuthorsMapping: Map<VcsRevisionNumber, String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        annotationLines
            .distinctBy { it.id }
            .associate { ChangeIdRevisionNumber(it.id) as VcsRevisionNumber to it.author.name }
    }

    private val cachedRevisionsOrder: List<List<VcsRevisionNumber>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        uniqueLinesByTimestamp.map { listOf(ChangeIdRevisionNumber(it.id) as VcsRevisionNumber) }
    }

    // Fallback existence cache for non-git-blame annotations so context menu update() never
    // spawns repeated `jj file show` subprocesses for the same parent revision.
    private val fileExistenceCache = ConcurrentHashMap<String, Boolean>()

    // Per-commit HTML tooltip cache keyed by (commitId, issueLinkCount) to avoid rebuilding HTML on mousemove.
    private val tooltipCache = ConcurrentHashMap<String, String>()

    @Volatile
    private var cachedLinkSignature: Int = -1

    private val cachedPreviousProvider: PreviousFileRevisionProvider by lazy(LazyThreadSafetyMode.PUBLICATION) {
        object : PreviousFileRevisionProvider {
            override fun getPreviousRevision(lineNumber: Int): VcsFileRevision? {
                val line = getAnnotationLine(lineNumber) ?: return null
                val parentId = line.parentIds.singleOrNull() ?: return null
                val parentCommitId = line.parentCommitIds.singleOrNull()
                if (previousByCommit.containsKey(line.commitId.full)) {
                    val prev = previousByCommit[line.commitId.full] ?: return null
                    if (relativeFilePath == null || prev.filename == relativeFilePath) {
                        return ParentFileRevision(parentId, parentCommitId, file, repo)
                    }
                }
                return ParentFileRevision(parentId, parentCommitId, file, repo)
                    .takeIf { fileExistsAt(parentCommitId ?: parentId) }
            }

            override fun getLastRevision(): VcsFileRevision? =
                workingCopyChangeId?.let { ParentFileRevision(it, null, file, repo) } ?: getRevisions().firstOrNull()
        }
    }

    override fun getFile() = file

    override fun getLineRevisionNumber(lineNumber: Int) = getAnnotationLine(lineNumber)
        ?.id
        ?.let(::ChangeIdRevisionNumber)

    override fun getToolTip(lineNumber: Int): String? = null

    override fun getHtmlToolTip(lineNumber: Int): String? {
        val line = getAnnotationLine(lineNumber) ?: return null
        val config = IssueNavigationConfiguration.getInstance(project)
        val signature = config.links.hashCode()
        if (signature != cachedLinkSignature) {
            tooltipCache.clear()
            cachedLinkSignature = signature
        }
        return tooltipCache.computeIfAbsent(line.commitId.full) {
            line.getHtmlTooltip(IssueLinkifier(config))
        }
    }

    override fun getLineDate(lineNumber: Int) = getAnnotationLine(lineNumber)?.authorTimestamp?.toJavaDate()

    override fun getVcsKey() = vcsKey

    override fun getAspects(): Array<LineAnnotationAspect> = arrayOf(
        ChangeIdAspect(),
        AuthorAspect(),
        AuthorInstantAspect(),
        DescriptionAspect()
    )

    override fun getLineCount() = annotationLines.size

    override fun getAnnotatedContent() = cachedAnnotatedContent

    override fun getCurrentRevision() = workingCopyChangeId?.let(::ChangeIdRevisionNumber)

    override fun getRevisions(): List<VcsFileRevision> = cachedRevisions

    override fun getAuthorsMappingProvider() = AuthorsMappingProvider { cachedAuthorsMapping }

    override fun getRevisionsOrderProvider() = RevisionsOrderProvider { cachedRevisionsOrder }

    /**
     * "Previous" is the ancestrally correct parent of the line's own change, not merely the
     * next entry in some ordering (the platform default, which the line-order/timestamp-order
     * of [getRevisions] cannot support correctly). A merge commit has multiple parents with no
     * single correct "previous", so those lines decline (return null) rather than guess.
     */
    override fun getPreviousFileRevisionProvider() = cachedPreviousProvider

    /**
     * True if [file] has content at [revision], cached per revision to prevent repeated blocking
     * `jj file show` invocations during right-click menu `update()`.
     */
    private fun fileExistsAt(revision: Revision): Boolean {
        val key = (revision as? CommitId)?.full ?: revision.toString()
        fileExistenceCache[key]?.let { return it }
        val future = runInBackground { repo.commandExecutor.show(file.filePath, revision) }
        val exists = ProgressIndicatorUtils.awaitWithCheckCanceled(future) is CommandExecutor.CommandResult.Success
        fileExistenceCache[key] = exists
        return exists
    }

    /**
     * Override to prevent EDT slow operations.
     * The default implementation calls ProjectLevelVcsManager.getVcsFor() which performs
     * slow file system checks (like isIgnored()) on EDT, causing SlowOperations warnings.
     * Returning null disables the "Show Diff" feature from annotation gutter.
     */
    override fun getRevisionsChangesProvider(): Nothing? = null

    /**
     * Handle click on annotation - open the change in the VCS Log tool window
     */
    fun handleAnnotationClick(lineNumber: Int) {
        getAnnotationLine(lineNumber)?.let { line ->
            log.info("Annotation clicked for line $lineNumber, change ID: ${line.id}")
            val key = ChangeKey(repo, line.id)
            val tabManager = JujutsuCustomLogTabManager.getInstance(project)
            // Activate first: a selection notified while no log panel exists is lost (jj-idea-7rxm).
            if (tabManager.activateLogTab()) {
                project.stateModel.changeSelection.notify(key)
            } else {
                tabManager.openCustomLogTab(activate = true) { project.stateModel.changeSelection.notify(key) }
            }
        }
    }

    /**
     * Get annotation line by line number (0-indexed)
     */
    private fun getAnnotationLine(lineNumber: Int) = annotationLines.getOrNull(lineNumber)

    private fun getAnnotationDetail(
        lineNumber: Int,
        defaultValue: String? = null,
        extractor: (AnnotationLine) -> String?
    ) = getAnnotationLine(lineNumber)?.let(extractor)?.ifEmpty { defaultValue }

    private abstract inner class Aspect(
        id: String,
        displayName: String,
        showByDefault: Boolean = false,
        private val extractor: (AnnotationLine) -> String?,
        private val defaultValue: String? = null
    ) : LineAnnotationAspectAdapter(id, displayName, showByDefault) {
        override fun getValue(line: Int) = getAnnotationDetail(line, defaultValue, extractor)

        override fun showAffectedPaths(lineNum: Int) = handleAnnotationClick(lineNum)
    }

    private inner class ChangeIdAspect : Aspect(
        "change-id",
        JujutsuBundle.message("annotation.aspect.change"),
        true,
        { it.id.short }
    ) {
        override fun getColor(line: Int) = CHANGE_ID_COLOR_KEY
    }

    companion object {
        val CHANGE_ID_COLOR_KEY: ColorKey = ColorKey.createColorKey(
            "JUJUTSU_ANNOTATION_CHANGE_ID",
            JujutsuColors.WORKING_COPY
        )
    }

    private inner class AuthorAspect : Aspect(
        AUTHOR,
        JujutsuBundle.message("annotation.aspect.author"),
        true,
        { VcsUserUtil.toExactString(it.author) }
    )

    private inner class AuthorInstantAspect : Aspect(
        "author-instant",
        JujutsuBundle.message("annotation.aspect.authordate"),
        true,
        { it.authorTimestamp?.let(DateTimeFormatter::formatAbsolute) }
    )

    private inner class DescriptionAspect : Aspect(
        "description",
        JujutsuBundle.message("annotation.aspect.description"),
        false,
        { it.description.summary },
        JujutsuBundle.message("description.empty")
    )
}

private class AnnotationFileRevision(
    private val line: AnnotationLine,
    private val virtualFile: VirtualFile,
    private val repo: JujutsuRepository
) : VcsFileRevisionEx() {
    override fun getRevisionNumber(): VcsRevisionNumber = ChangeIdRevisionNumber(line.id)
    override fun getRevisionDate() = line.authorTimestamp?.toJavaDate()
    override fun getAuthorDate() = line.authorTimestamp?.toJavaDate()
    override fun getAuthor() = line.author.name
    override fun getAuthorEmail() = line.author.email
    override fun getCommitMessage() = line.description.display
    override fun getBranchName(): String? = null
    override fun getCommitterName(): String? = null
    override fun getCommitterEmail(): String? = null
    override fun getChangedRepositoryPath() = null
    override fun getPath() = VcsUtil.getFilePath(virtualFile)
    override fun isDeleted() = false

    @Throws(VcsException::class)
    override fun loadContent(): ByteArray {
        val future = runInBackground { repo.commandExecutor.show(virtualFile.filePath, line.commitId) }
        val result = ProgressIndicatorUtils.awaitWithCheckCanceled(future)
        if (result !is CommandExecutor.CommandResult.Success) {
            throw VcsException(
                "Failed to load content at ${line.id}: ${result.stderr}"
            )
        }
        return result.stdout.toByteArray()
    }

    @Throws(VcsException::class)
    @Suppress("OVERRIDE_DEPRECATION")
    override fun getContent(): ByteArray = loadContent()
}

/**
 * A revision known only by its [ChangeId] (e.g. a parent change with no annotation metadata
 * of its own). Used as the "previous revision" target for re-annotation.
 */
private class ParentFileRevision(
    private val changeId: ChangeId,
    private val commitId: CommitId?,
    private val virtualFile: VirtualFile,
    private val repo: JujutsuRepository
) : VcsFileRevisionEx() {
    override fun getRevisionNumber(): VcsRevisionNumber =
        commitId?.let(::CommitIdRevisionNumber) ?: ChangeIdRevisionNumber(changeId)
    override fun getRevisionDate(): Date? = null
    override fun getAuthorDate(): Date? = null
    override fun getAuthor(): String? = null
    override fun getAuthorEmail(): String? = null
    override fun getCommitMessage(): String? = null
    override fun getBranchName(): String? = null
    override fun getCommitterName(): String? = null
    override fun getCommitterEmail(): String? = null
    override fun getChangedRepositoryPath() = null
    override fun getPath() = VcsUtil.getFilePath(virtualFile)
    override fun isDeleted() = false

    @Throws(VcsException::class)
    override fun loadContent(): ByteArray {
        val future = runInBackground { repo.commandExecutor.show(virtualFile.filePath, commitId ?: changeId) }
        val result = ProgressIndicatorUtils.awaitWithCheckCanceled(future)
        if (result !is CommandExecutor.CommandResult.Success) {
            throw VcsException(
                "Failed to load content at $changeId: ${result.stderr}"
            )
        }
        return result.stdout.toByteArray()
    }

    @Throws(VcsException::class)
    @Suppress("OVERRIDE_DEPRECATION")
    override fun getContent(): ByteArray = loadContent()
}

fun Instant.toJavaDate() = Date(this.toEpochMilliseconds())

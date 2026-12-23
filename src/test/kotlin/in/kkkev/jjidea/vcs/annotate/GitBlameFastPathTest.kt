package `in`.kkkev.jjidea.vcs.annotate

import com.intellij.mock.MockVirtualFile
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.VcsKey
import `in`.kkkev.jjidea.jj.AnnotationLine
import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.CommandExecutor
import `in`.kkkev.jjidea.jj.CommitId
import `in`.kkkev.jjidea.jj.Description
import `in`.kkkev.jjidea.jj.Expression
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.cli.AnnotationParser
import `in`.kkkev.jjidea.jj.commandResult
import `in`.kkkev.jjidea.vcs.JujutsuVcs
import `in`.kkkev.jjidea.vcs.VcsUserImpl
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.datetime.Instant
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

class GitBlameFastPathTest {
    private val sha1 = "a".repeat(40)
    private val sha2 = "b".repeat(40)
    private val shaParent = "c".repeat(40)

    @Test
    fun `findGitDir resolves colocated git repo`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        File(root, ".git/objects").mkdirs()
        File(root, ".git/HEAD").writeText("ref: refs/heads/main\n")
        val store = File(root, ".jj/repo/store").apply { mkdirs() }
        File(store, "type").writeText("git")
        File(store, "git_target").writeText("../../../.git")

        GitBlameBackend.findGitDir(root)?.canonicalFile shouldBe File(root, ".git").canonicalFile
    }

    @Test
    fun `findGitDir resolves non-colocated git store`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        val store = File(root, ".jj/repo/store").apply { mkdirs() }
        val internalGit = File(store, "git")
        File(internalGit, "objects").mkdirs()
        File(internalGit, "HEAD").writeText("ref: refs/heads/main\n")
        File(store, "type").writeText("git")
        File(store, "git_target").writeText("git")

        GitBlameBackend.findGitDir(root)?.canonicalFile shouldBe internalGit.canonicalFile
    }

    @Test
    fun `findGitDir resolves workspace pointer file`(@TempDir tempDir: Path) {
        val mainRoot = tempDir.resolve("main").toFile()
        val wsRoot = tempDir.resolve("ws").toFile()
        File(mainRoot, ".git/objects").mkdirs()
        File(mainRoot, ".git/HEAD").writeText("ref: refs/heads/main\n")
        val mainRepo = File(mainRoot, ".jj/repo")
        val store = File(mainRepo, "store").apply { mkdirs() }
        File(store, "type").writeText("git")
        File(store, "git_target").writeText("../../../.git")

        File(wsRoot, ".jj").mkdirs()
        File(wsRoot, ".jj/repo").writeText("../../main/.jj/repo")

        GitBlameBackend.findGitDir(wsRoot)?.canonicalFile shouldBe File(mainRoot, ".git").canonicalFile
    }

    @Test
    fun `findGitDir returns null for non-git store`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        val store = File(root, ".jj/repo/store").apply { mkdirs() }
        File(store, "type").writeText("simple")

        GitBlameBackend.findGitDir(root).shouldBeNull()
    }

    @Test
    fun `parseMinimal preserves embedded null byte in content`() {
        val output = "$sha1\u0000val sep = '\\u0000'\n$sha2\u0000val next = 1\n"
        val parsed = AnnotationParser.parseMinimal(output)
        parsed shouldHaveSize 2
        parsed[0] shouldBe (sha1 to "val sep = '\\u0000'\n")
        parsed[1] shouldBe (sha2 to "val next = 1\n")
    }

    @Test
    fun `parseGitBlamePorcelain tracks repeated commits, boundary commits, and previous refs`() {
        val blame = buildString {
            appendLine("$sha1 1 1 2")
            appendLine("author Alice")
            appendLine("author-mail <alice@example.com>")
            appendLine("author-time 1700000000")
            appendLine("summary init")
            appendLine("boundary")
            appendLine("filename src/App.kt")
            appendLine("\tline 1")
            appendLine("$sha1 2 2")
            appendLine("\tline 2")
            appendLine("$sha2 3 3 1")
            appendLine("author Bob")
            appendLine("author-mail <bob@example.com>")
            appendLine("author-time 1700001000")
            appendLine("summary update")
            appendLine("previous $shaParent src/OldApp.kt")
            appendLine("filename src/App.kt")
            appendLine("\tline 3")
        }

        val parsed = AnnotationParser.parseGitBlamePorcelain(blame)
        parsed.lines shouldHaveSize 3
        parsed.lines[0].commitSha shouldBe sha1
        parsed.lines[0].lineContent shouldBe "line 1\n"
        parsed.lines[1].commitSha shouldBe sha1
        parsed.lines[1].lineContent shouldBe "line 2\n"
        parsed.lines[2].commitSha shouldBe sha2
        parsed.lines[2].lineContent shouldBe "line 3\n"
        parsed.uniqueCommitShas() shouldBe setOf(sha1, sha2)
        parsed.previousByCommit[sha1].shouldBeNull()
        parsed.previousByCommit[sha2] shouldBe AnnotationParser.PreviousFileRef(shaParent, "src/OldApp.kt")
    }

    @Test
    fun `parseCommitMetadata and mergeWithMetadata produce exact AnnotationLines`() {
        val metaOutput = listOf(
            listOf(
                sha1,
                "aaa",
                "change1full",
                "change1",
                "",
                "Alice",
                "alice@example.com",
                "1700000000",
                "\"Init\\nBody\"",
                "",
                ""
            ).joinToString("\u0000"),
            listOf(
                sha2,
                "bbb",
                "change2full",
                "change2",
                "1",
                "Bob",
                "bob@example.com",
                "1700001000",
                "\"Update\"",
                "change1full",
                sha1
            ).joinToString("\u0000")
        ).joinToString("\n") + "\n"

        val metadata = AnnotationParser.parseCommitMetadata(metaOutput)
        metadata.size shouldBe 2
        val merged = AnnotationParser.mergeWithMetadata(
            listOf(sha1 to "a\n", sha2 to "b\n"),
            metadata
        )
        merged.shouldNotBeNull()
        merged shouldHaveSize 2
        merged[0].id.short shouldBe "change1"
        merged[0].description.display shouldBe "Init\nBody"
        merged[0].lineNumber shouldBe 1
        merged[1].id.short shouldBe "change2/1"
        merged[1].parentIds.map { it.full } shouldBe listOf("change1full")
        merged[1].parentCommitIds.map { it.full } shouldBe listOf(sha1)
        merged[1].lineNumber shouldBe 2

        AnnotationParser.mergeWithMetadata(listOf("missing" to "x\n"), metadata).shouldBeNull()
    }

    @Test
    fun `provider uses git blame fast path with a single batched jj log call`() {
        val project = mockk<Project>()
        val vcs = JujutsuVcs(project)
        val repo = mockk<JujutsuRepository>()
        val commandExecutor = mockk<CommandExecutor>()
        val file = mockk<com.intellij.openapi.vfs.VirtualFile> {
            every { path } returns "/repo/src/App.kt"
            every { name } returns "App.kt"
        }
        val fakeGitDir = File("/fake/.git")

        every { repo.commandExecutor } returns commandExecutor
        every { repo.directory } returns mockk { every { path } returns "/repo" }

        val blame =
            """
            $sha1 1 1 2
            author Alice
            boundary
            filename src/App.kt
            	line1
            $sha1 2 2
            	line2
            $sha2 3 3 1
            author Bob
            previous $shaParent src/App.kt
            filename src/App.kt
            	line3
            """.trimIndent() + "\n"

        val metaOutput = listOf(
            listOf(sha1, "aaa", "ch1", "ch1", "", "Alice", "a@x.com", "100", "\"init\"", "", "")
                .joinToString("\u0000"),
            listOf(sha2, "bbb", "ch2", "ch2", "", "Bob", "b@x.com", "200", "\"upd\"", "ch1", sha1)
                .joinToString("\u0000")
        ).joinToString("\n") + "\n"

        every {
            commandExecutor.log(
                Expression("present($sha1) | present($sha2)"),
                AnnotationParser.METADATA_TEMPLATE,
                emptyList(),
                null,
                true,
                null
            )
        } returns commandResult(exitCode = 0, stdout = metaOutput)

        val provider = JujutsuAnnotationProvider(
            project = project,
            vcs = vcs,
            gitDirResolver = { fakeGitDir },
            gitBlameRunner = { _, _, _ -> blame }
        )

        val data = provider.getAnnotationData(file, CommitId(sha2), repo)
        data.lines shouldHaveSize 3
        data.previousByCommit[sha1].shouldBeNull()
        data.previousByCommit[sha2] shouldBe AnnotationParser.PreviousFileRef(shaParent, "src/App.kt")

        // Fast path never invokes jj file annotate, and batches all unique commits into 1 jj log call.
        verify(exactly = 0) { commandExecutor.annotate(any(), any(), any()) }
        verify(exactly = 1) {
            commandExecutor.log(
                Expression("present($sha1) | present($sha2)"),
                AnnotationParser.METADATA_TEMPLATE,
                emptyList(),
                null,
                true,
                null
            )
        }
    }

    @Test
    fun `provider falls back to minimal jj annotate when git blame returns null`() {
        val project = mockk<Project>()
        val vcs = JujutsuVcs(project)
        val repo = mockk<JujutsuRepository>()
        val commandExecutor = mockk<CommandExecutor>()
        val file = mockk<com.intellij.openapi.vfs.VirtualFile> {
            every { path } returns "/repo/src/App.kt"
            every { name } returns "App.kt"
        }

        every { repo.commandExecutor } returns commandExecutor
        every { repo.directory } returns mockk { every { path } returns "/repo" }
        every { commandExecutor.annotate(file, CommitId(sha2), AnnotationParser.MINIMAL_TEMPLATE) } returns
            commandResult(exitCode = 0, stdout = "$sha1\u0000line1\n")
        val metaOutput = listOf(
            sha1,
            "aaa",
            "ch1",
            "ch1",
            "",
            "Alice",
            "a@x.com",
            "100",
            "\"init\"",
            "",
            ""
        ).joinToString("\u0000") + "\n"
        every {
            commandExecutor.log(
                Expression("present($sha1)"),
                AnnotationParser.METADATA_TEMPLATE,
                emptyList(),
                null,
                true,
                null
            )
        } returns commandResult(exitCode = 0, stdout = metaOutput)

        val provider = JujutsuAnnotationProvider(
            project = project,
            vcs = vcs,
            gitDirResolver = { File("/fake/.git") },
            gitBlameRunner = { _, _, _ -> null }
        )

        val data = provider.getAnnotationData(file, CommitId(sha2), repo)
        data.lines shouldHaveSize 1
        data.lines[0].author.name shouldBe "Alice"
        verify(exactly = 1) { commandExecutor.annotate(file, CommitId(sha2), AnnotationParser.MINIMAL_TEMPLATE) }
    }

    @Test
    fun `JujutsuFileAnnotation caches derived views and resolves previous revision in O(1) without CLI calls`() {
        val repo = mockk<JujutsuRepository>()
        val commandExecutor = mockk<CommandExecutor>()
        every { repo.commandExecutor } returns commandExecutor

        val lines = listOf(
            AnnotationLine(
                id = ChangeId("ch1", "ch1"),
                commitId = CommitId(sha1, "aaa"),
                author = VcsUserImpl("Alice", "a@x.com"),
                authorTimestamp = Instant.fromEpochSeconds(100),
                description = Description("init"),
                parentIds = listOf(ChangeId("parent0", "par")),
                parentCommitIds = listOf(CommitId(shaParent, "ccc")),
                lineContent = "line 1\n",
                lineNumber = 1
            ),
            AnnotationLine(
                id = ChangeId("ch2", "ch2"),
                commitId = CommitId(sha2, "bbb"),
                author = VcsUserImpl("Bob", "b@x.com"),
                authorTimestamp = Instant.fromEpochSeconds(200),
                description = Description("edit"),
                parentIds = listOf(ChangeId("ch1", "ch1")),
                parentCommitIds = listOf(CommitId(sha1, "aaa")),
                lineContent = "line 2\n",
                lineNumber = 2
            )
        )
        val prevMap = mapOf(
            sha1 to null, // added file -> no previous revision
            sha2 to AnnotationParser.PreviousFileRef(sha1, "src/App.kt")
        )
        val annotation = JujutsuFileAnnotation(
            project = mockk<Project>(),
            repo = repo,
            file = MockVirtualFile(false, "App.kt"),
            annotationLines = lines,
            vcsKey = mockk<VcsKey>(),
            previousByCommit = prevMap,
            relativeFilePath = "src/App.kt"
        )

        // Lazy caches return exact same instances across repeated platform queries.
        annotation.getAnnotatedContent() shouldBeSameInstanceAs annotation.getAnnotatedContent()
        annotation.getRevisions() shouldBeSameInstanceAs annotation.getRevisions()
        annotation.getAuthorsMappingProvider().authors shouldBeSameInstanceAs
            annotation.getAuthorsMappingProvider().authors
        annotation.getRevisionsOrderProvider().orderedRevisions shouldBeSameInstanceAs
            annotation.getRevisionsOrderProvider().orderedRevisions

        // Repeated right-click menu checks resolve purely in memory with zero jj file show calls.
        val provider = annotation.getPreviousFileRevisionProvider()
        repeat(10) {
            provider.getPreviousRevision(0).shouldBeNull()
            provider.getPreviousRevision(1)?.revisionNumber shouldBe
                `in`.kkkev.jjidea.vcs.changes.CommitIdRevisionNumber(CommitId(sha1, "aaa"))
        }
        verify(exactly = 0) { commandExecutor.show(any(), any()) }
    }
}

package `in`.kkkev.jjidea.ui.components

import `in`.kkkev.jjidea.jj.Bookmark
import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.CommitId
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.LogEntry
import `in`.kkkev.jjidea.jj.Tag
import `in`.kkkev.jjidea.ui.common.JujutsuIcons
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.mockk
import kotlinx.datetime.Instant
import org.junit.jupiter.api.Test

class IdeaRefLabelAndDateFormatTest {
    private val repo = mockk<JujutsuRepository>(relaxed = true)

    private fun entry(bookmarks: List<Bookmark> = emptyList(), tags: List<Tag> = emptyList()) = LogEntry(
        repo = repo,
        id = ChangeId("qpvuntsm", "qp", null),
        commitId = CommitId("abc123def456"),
        underlyingDescription = "Test",
        bookmarks = bookmarks,
        tags = tags
    )

    @Test
    fun `synced local and remote bookmark merge into single stacked-icon origin & develop label`() {
        val e = entry(
            bookmarks = listOf(
                Bookmark("develop"),
                Bookmark("develop@origin", tracked = true),
                Bookmark("develop@git", tracked = true)
            )
        )
        val chips = bookmarkRefChips(e)
        chips shouldHaveSize 1

        val canvas = FragmentRecordingCanvas()
        chips.single().build(canvas)
        val icons = canvas.fragments.filterIsInstance<FragmentRecordingCanvas.Fragment.Icon>()
        val texts = canvas.fragments.filterIsInstance<FragmentRecordingCanvas.Fragment.Text>()
            .joinToString("") { it.text }
            .trim()

        icons.single().icon.name shouldBe icon(JujutsuIcons::LabelLocalRemote).name
        texts shouldBe "origin & develop"
    }

    @Test
    fun `local-only bookmark renders green outline icon and local name`() {
        val e = entry(bookmarks = listOf(Bookmark("private-local")))
        val chips = bookmarkRefChips(e)
        chips shouldHaveSize 1

        val canvas = FragmentRecordingCanvas()
        chips.single().build(canvas)
        val icons = canvas.fragments.filterIsInstance<FragmentRecordingCanvas.Fragment.Icon>()
        val texts = canvas.fragments.filterIsInstance<FragmentRecordingCanvas.Fragment.Text>()
            .joinToString("") { it.text }
            .trim()

        icons.single().icon.name shouldBe icon(JujutsuIcons::LabelLocal).name
        texts shouldBe "private-local"
    }

    @Test
    fun `remote-only bookmark renders purple outline icon and origin slash name`() {
        val e = entry(bookmarks = listOf(Bookmark("develop@origin", tracked = true)))
        val chips = bookmarkRefChips(e)
        chips shouldHaveSize 1

        val canvas = FragmentRecordingCanvas()
        chips.single().build(canvas)
        val icons = canvas.fragments.filterIsInstance<FragmentRecordingCanvas.Fragment.Icon>()
        val texts = canvas.fragments.filterIsInstance<FragmentRecordingCanvas.Fragment.Text>()
            .joinToString("") { it.text }
            .trim()

        icons.single().icon.name shouldBe icon(JujutsuIcons::LabelRemote).name
        texts shouldBe "origin/develop"
    }

    @Test
    fun `tag chip uses IDEA-style tag icon`() {
        val e = entry(tags = listOf(Tag("v1.0.0")))
        val chips = tagRefChips(e)
        chips shouldHaveSize 1

        val canvas = FragmentRecordingCanvas()
        chips.single().build(canvas)
        val icons = canvas.fragments.filterIsInstance<FragmentRecordingCanvas.Fragment.Icon>()
        val texts = canvas.fragments.filterIsInstance<FragmentRecordingCanvas.Fragment.Text>()
            .joinToString("") { it.text }
            .trim()

        icons.single().icon.name shouldBe icon(JujutsuIcons::LabelTag).name
        texts shouldBe "v1.0.0"
    }

    @Test
    fun `formatDate returns date only without clock time`() {
        val formatted = DateTimeFormatter.formatDate(Instant.parse("2025-01-01T00:00:00Z"))
        formatted shouldNotContain ":"
        formatted shouldNotContain "AM"
        formatted shouldNotContain "PM"
    }
}

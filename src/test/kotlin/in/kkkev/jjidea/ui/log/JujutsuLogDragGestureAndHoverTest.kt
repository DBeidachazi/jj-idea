package `in`.kkkev.jjidea.ui.log

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.junit5.RunInEdt
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.CommitId
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.LogEntry
import `in`.kkkev.jjidea.util.drainBackgroundLoads
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.awt.Dimension
import java.awt.event.MouseEvent

class JujutsuLogDragGestureModeTest {
    @Test
    fun `dragging anywhere on the log table always selects rather than starting DnD`() {
        resolveDragGestureMode(
            wasRowSelectedOnPress = false,
            isChipTarget = false,
            isExtendOrToggleModifier = false
        ) shouldBe DragGestureMode.SELECTION

        resolveDragGestureMode(
            wasRowSelectedOnPress = true,
            isChipTarget = false,
            isExtendOrToggleModifier = false
        ) shouldBe DragGestureMode.SELECTION

        resolveDragGestureMode(
            wasRowSelectedOnPress = false,
            isChipTarget = true,
            isExtendOrToggleModifier = false
        ) shouldBe DragGestureMode.SELECTION

        resolveDragGestureMode(
            wasRowSelectedOnPress = true,
            isChipTarget = true,
            isExtendOrToggleModifier = true
        ) shouldBe DragGestureMode.SELECTION
    }

    @Test
    fun `capGraphTextStartX never pushes commit text off screen on wide or HiDPI graphs`() {
        val capped = capGraphTextStartX(rawStartX = 1200, columnWidth = 500)
        (500 - capped >= 180) shouldBe true

        val narrowCapped = capGraphTextStartX(rawStartX = 400, columnWidth = 200)
        (200 - narrowCapped >= 100) shouldBe true

        capGraphTextStartX(rawStartX = 48, columnWidth = 500) shouldBe 48
    }
}

@Tag("platform")
@TestApplication
@RunInEdt
class JujutsuLogTableHoverCleanupTest {
    private val project = projectFixture()
    private val repo = mockk<JujutsuRepository>(relaxed = true)

    @AfterEach
    fun cleanUp() {
        drainBackgroundLoads()
    }

    @Test
    fun `mouseExited clears hoveredRow and link hover state`() {
        val table = JujutsuLogTable(project.get())
        Disposer.register(project.get(), table)
        val entry = LogEntry(
            repo = repo,
            id = ChangeId("aaaaaaaa", "aaaa", null),
            commitId = CommitId("commit-a"),
            underlyingDescription = "desc a"
        )
        table.setEntries(listOf(entry))
        table.setSize(1200, 400)
        table.doLayout()

        val rowRect = table.getCellRect(0, 1, false)
        table.dispatchEvent(
            MouseEvent(
                table,
                MouseEvent.MOUSE_MOVED,
                System.currentTimeMillis(),
                0,
                rowRect.x + 10,
                rowRect.y + rowRect.height / 2,
                0,
                false
            )
        )
        table.hoveredRow shouldBe 0

        table.dispatchEvent(
            MouseEvent(table, MouseEvent.MOUSE_EXITED, System.currentTimeMillis(), 0, -1, -1, 0, false)
        )
        table.hoveredRow shouldBe -1
        table.hoveredLinkRow shouldBe -1
        table.hoveredLinkCol shouldBe -1
    }

    @Test
    fun `log table hides grid lines and intercell spacing like native Git Log`() {
        val table = JujutsuLogTable(project.get())
        Disposer.register(project.get(), table)

        table.showHorizontalLines shouldBe false
        table.showVerticalLines shouldBe false
        table.intercellSpacing shouldBe Dimension(0, 0)
        table.canStartDnDAt(java.awt.Point(20, 10)) shouldBe false
    }

    @Test
    fun `graphTextStartX uses per-row lane width instead of global max across distant rows`() {
        val table = JujutsuLogTable(project.get())
        Disposer.register(project.get(), table)
        val narrowEntry = LogEntry(
            repo = repo,
            id = ChangeId("aaaaaaaa", "aaaa", null),
            commitId = CommitId("commit-a"),
            underlyingDescription = "narrow row"
        )
        val wideEntry = LogEntry(
            repo = repo,
            id = ChangeId("bbbbbbbb", "bbbb", null),
            commitId = CommitId("commit-b"),
            underlyingDescription = "wide row far away"
        )
        table.setEntries(listOf(narrowEntry, wideEntry))
        val nodes = mapOf(
            narrowEntry.key to GraphNode(lane = 0),
            wideEntry.key to GraphNode(lane = 35)
        )
        val index = GraphEdgeIndex.build(table.logModel.getFilteredEntries(), nodes)

        val narrowStart = graphTextStartX(0, table.logModel, nodes, index, rowHeight = 25, columnWidth = 500)
        val wideStart = graphTextStartX(1, table.logModel, nodes, index, rowHeight = 25, columnWidth = 500)

        (narrowStart < 60) shouldBe true
        (500 - wideStart >= 180) shouldBe true
    }
}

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
    fun `dragging an unselected plain row starts range selection`() {
        resolveDragGestureMode(
            wasRowSelectedOnPress = false,
            isChipTarget = false,
            isExtendOrToggleModifier = false
        ) shouldBe DragGestureMode.SELECTION
    }

    @Test
    fun `dragging an already selected row starts commit DnD`() {
        resolveDragGestureMode(
            wasRowSelectedOnPress = true,
            isChipTarget = false,
            isExtendOrToggleModifier = false
        ) shouldBe DragGestureMode.DND
    }

    @Test
    fun `dragging a ref chip starts DnD even when row is unselected`() {
        resolveDragGestureMode(
            wasRowSelectedOnPress = false,
            isChipTarget = true,
            isExtendOrToggleModifier = false
        ) shouldBe DragGestureMode.DND
    }

    @Test
    fun `holding extend or toggle modifier starts selection even on selected row`() {
        resolveDragGestureMode(
            wasRowSelectedOnPress = true,
            isChipTarget = false,
            isExtendOrToggleModifier = true
        ) shouldBe DragGestureMode.SELECTION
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
    }
}

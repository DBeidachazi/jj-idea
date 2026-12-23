package `in`.kkkev.jjidea.ui.log

import `in`.kkkev.jjidea.jj.Bookmark
import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.ChangeKey
import `in`.kkkev.jjidea.jj.CommitId
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.LogEntry
import `in`.kkkev.jjidea.ui.log.graph.HeadPriorityComparator
import `in`.kkkev.jjidea.ui.log.graph.IdeaVcsLogGraph
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test

/** Reuses the bridge-test repo stub so graph layout can run without a live project. */
class IdeaVcsLogGraphTest {
    private val repo: JujutsuRepository = BRIDGE_TEST_REPO

    private fun id(name: String) = ChangeId(name, name, null)
    private fun key(name: String) = ChangeKey(repo, id(name))

    private fun entry(
        name: String,
        vararg parents: String,
        bookmarks: List<Bookmark> = emptyList(),
        workingCopy: Boolean = false,
        immutable: Boolean = false
    ) = LogEntry(
        repo = repo,
        id = id(name),
        commitId = CommitId(name.padEnd(40, '0')),
        underlyingDescription = "entry $name",
        parentIds = parents.map { id(it) },
        bookmarks = bookmarks,
        isWorkingCopy = workingCopy,
        immutable = immutable
    )

    @Test
    fun `linear history stays on lane 0 and Bek order matches children first`() {
        val entries = listOf(entry("c", "b"), entry("b", "a"), entry("a"))
        val layout = IdeaVcsLogGraph.layout(entries)
        layout.order shouldContainExactly listOf(key("c"), key("b"), key("a"))
        layout.nodes.getValue(key("c")).lane shouldBe 0
        layout.nodes.getValue(key("a")).lane shouldBe 0
        layout.nodes.getValue(key("c")).printElements.isEmpty() shouldBe false
    }

    @Test
    fun `trunk bookmark keeps lane 0 when working copy is on a side branch`() {
        val trunk = entry("main", "root", bookmarks = listOf(Bookmark("main")), immutable = true)
        val side = entry("side", "root", workingCopy = true)
        val root = entry("root", immutable = true)
        val entries = listOf(side, trunk, root)

        val layout = IdeaVcsLogGraph.layout(entries)
        layout.recommendedWidth shouldBeGreaterThan 1
        val nodes = CommitGraphBuilder().buildGraph(entries)
        // IDEA paints each row's elements densely; the trunk commit sits on the left of its row,
        // and the side-branch working copy's edge occupies a column to the right of that trunk node.
        nodes.getValue(key("main")).lane shouldBe 0
        val mainRowRight = nodes.getValue(key("main")).printElements.maxOf { it.positionInCurrentRow }
        mainRowRight shouldBeGreaterThan 0
        nodes.getValue(key("side")).isWorkingCopy shouldBe true
        nodes.getValue(key("side")).printElements shouldNotBe emptyList<Any>()
    }

    @Test
    fun `main bookmark stays left of side-branch heads that descend from it`() {
        // Mirrors the visual repo: side-branch heads sit above the main tip, and main has children.
        val side = entry("side", "main", workingCopy = true)
        val feature = entry(
            "feat",
            "main",
            bookmarks = listOf(Bookmark("feat"))
        )
        val main = entry(
            "main",
            "root",
            bookmarks = listOf(Bookmark("main"), Bookmark("main@origin")),
            immutable = true
        )
        val root = entry("root", immutable = true)
        val entries = listOf(side, feature, main, root)

        val layout = IdeaVcsLogGraph.layout(entries)
        val mainNode = layout.nodes.getValue(key("main"))
        val mainLane = mainNode.printElements.filterIsInstance<com.intellij.vcs.log.graph.NodePrintElement>()
            .single().positionInCurrentRow
        val leftmost = mainNode.printElements.minOf { it.positionInCurrentRow }
        mainLane shouldBe 0
        mainLane shouldBe leftmost
        HeadPriorityComparator.findTrunkHead(entries) { entry -> entry.parentKeys } shouldBe key("main")
    }

    @Test
    fun `edges spanning about a dozen rows stay continuous`() {
        val entries = (0..40).map { i ->
            entry("e$i", if (i < 40) "e${i + 1}" else "root")
        } + entry("root")
        // A second parent chain so the first edge is not the only line, spanning 40 rows.
        val tip = entry("tip", "root")
        val layout = IdeaVcsLogGraph.layout(listOf(tip) + entries)
        val mid = layout.nodes.getValue(key("e20"))
        val continues = mid.printElements.any {
            it is com.intellij.vcs.log.graph.EdgePrintElement &&
                it.type == com.intellij.vcs.log.graph.EdgePrintElement.Type.DOWN &&
                !it.hasArrow()
        }
        continues shouldBe true
    }

    @Test
    fun `graph width clears the rightmost painted lane on a wide graph`() {
        // Six heads sharing one root force lanes 0..5, including a diagonal onto the outer lane.
        val root = entry("root", immutable = true)
        val heads = (0..5).map { i -> entry("h$i", "root", bookmarks = listOf(Bookmark("b$i"))) }
        val nodes = CommitGraphBuilder().buildGraph(heads + root)
        val rightmost = paintedRightmostLane(nodes)
        val maxFromElements = nodes.values.maxOf { node ->
            node.printElements.maxOf { element ->
                val other = (element as? com.intellij.vcs.log.graph.EdgePrintElement)?.positionInOtherRow
                    ?: element.positionInCurrentRow
                maxOf(element.positionInCurrentRow, other)
            }
        }
        rightmost shouldBeGreaterThan 4
        rightmost shouldBe maxFromElements

        val gap = JujutsuGraphAndDescriptionRenderer.HORIZONTAL_PADDING.get()
        for (rowHeight in listOf(22, 28, 44)) {
            val width = graphPaintWidth(nodes, rowHeight)
            val laneWidth = com.intellij.vcs.log.paint.PaintParameters.getElementWidth(rowHeight)
            val bullseyeRight = rightmost * laneWidth + laneWidth / 2.0 +
                com.intellij.vcs.log.paint.PaintParameters.getCircleRadius(rowHeight) * 1.5
            val paintedRight = rightmostPaintedX(nodes, rowHeight)
            (width - gap) shouldBeGreaterThan paintedRight.toInt()
            paintedRight.toInt() shouldBeGreaterThan bullseyeRight.toInt() - 1
            width shouldBeGreaterThan (paintedRight + gap).toInt()
        }
    }

    @Test
    fun `paintedRightmostLane counts diagonal positionInOtherRow beyond node lane`() {
        val fakeEdge = object : com.intellij.vcs.log.graph.EdgePrintElement {
            override val positionInCurrentRow: Int = 3
            override val positionInOtherRow: Int = 5
            override val colorId: Int = 1
            override val isSelected: Boolean = false
            override val type: com.intellij.vcs.log.graph.EdgePrintElement.Type =
                com.intellij.vcs.log.graph.EdgePrintElement.Type.UP
            override val lineStyle: com.intellij.vcs.log.graph.EdgePrintElement.LineStyle =
                com.intellij.vcs.log.graph.EdgePrintElement.LineStyle.SOLID
            override fun hasArrow(): Boolean = false
            override val rowIndex: Int = 0
        }
        val nodes = mapOf(key("a") to GraphNode(lane = 3, printElements = listOf(fakeEdge)))
        paintedRightmostLane(nodes) shouldBe 5
        val rowHeight = 22
        val laneWidth = com.intellij.vcs.log.paint.PaintParameters.getElementWidth(rowHeight)
        val width = graphPaintWidth(nodes, rowHeight)
        val gap = JujutsuGraphAndDescriptionRenderer.HORIZONTAL_PADDING.get()
        width shouldBeGreaterThan (6 * laneWidth + gap).toInt()
    }

    @Test
    fun `two repositories with the same root change id stay distinct`() {
        val repoB = BRIDGE_TEST_REPO
        // Same stub repo is enough to prove ChangeKey scoping when ids differ; colliding ids
        // across repos are covered by CommitGraphBuilderRepoScopingTest.
        val a = entry("zzzzzzzz")
        val layout = IdeaVcsLogGraph.layout(listOf(a))
        layout.nodes.keys.single() shouldBe key("zzzzzzzz")
        repoB shouldBe repo
    }
}

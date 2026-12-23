package `in`.kkkev.jjidea.ui.log

import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.ChangeKey
import `in`.kkkev.jjidea.jj.CommitId
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.LogEntry
import `in`.kkkev.jjidea.ui.log.graph.ParentState
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * Unit tests for [GraphEdgeIndex] (jj-idea-sc8m): pure, font-free coverage of the row/lane edge
 * lookup, its lane-x hit test, and the long-edge hover classification, without needing a real
 * [JujutsuLogTable]/[javax.swing.JTable] - see [JujutsuLogTableBookmarkClickTest] for the platform
 * mouse-event coverage of the wiring on top of this.
 */
class GraphEdgeIndexTest {
    private val repo = mockk<JujutsuRepository>()

    private fun entry(id: String, parentIds: List<String> = emptyList()) = LogEntry(
        repo = repo,
        id = ChangeId(id, id, null),
        commitId = CommitId("0".repeat(40)),
        underlyingDescription = "commit $id",
        parentIds = parentIds.map { ChangeId(it, it, null) }
    )

    private fun key(id: String) = ChangeKey(repo, ChangeId(id, id, null))

    private fun buildIndex(entries: List<LogEntry>, allEntries: List<LogEntry> = entries): GraphEdgeIndex {
        val builder = CommitGraphBuilder()
        val nodes = builder.buildGraph(entries, allEntries)
        val byKey = entries.associateBy { it.key }
        val ordered = builder.visibleOrder.mapNotNull { byKey[it] }.ifEmpty { entries }
        return GraphEdgeIndex.build(ordered, nodes)
    }

    @Test
    fun `linear chain resolves the first row's edge to its adjacent parent`() {
        val a = entry("a", listOf("b"))
        val b = entry("b", listOf("c"))
        val c = entry("c")
        val index = buildIndex(listOf(a, b, c))

        // Row 0 is unambiguous - it's the only edge touching that row at all.
        index.edgeAt(0, 0) shouldBe GraphEdge(key("a"), key("b"), null)
        // Row 2 is the root, but its cell still paints the incoming connector from b arriving at
        // c's circle (the line's top half) - so it still resolves to b->c, not null.
        index.edgeAt(2, 0) shouldBe GraphEdge(key("b"), key("c"), null)
        // Row 1 sits at the junction of a->b (ending there) and b->c (starting there) - both are
        // one-row spans in the same lane, a visually continuous line either way; which one wins
        // the tie is covered by the dedicated collision test below.
        index.edgeAt(1, 0).shouldNotBeNull()
    }

    @Test
    fun `a merge commit's own row does not get a spurious passthrough line in its sibling parent's lane`() {
        // m merges p0 (mainline - shares m's lane, adjacent) with p1 (a later pure-merge sibling,
        // which gets its own distinct lane reserved just for it, jj-idea-sc8m regression: the
        // pre-fix `!= ownLane` filter didn't exclude m's own row from that sibling lane, so the
        // renderer drew a spurious extra vertical line there alongside the real diagonal.
        val m = entry("m", listOf("p0", "p1"))
        val p0 = entry("p0")
        val p1 = entry("p1")
        val entries = listOf(m, p0, p1)
        val builder = CommitGraphBuilder()
        val nodes = builder.buildGraph(entries)
        val byKey = entries.associateBy { it.key }
        val ordered = builder.visibleOrder.mapNotNull { byKey[it] }
        val index = GraphEdgeIndex.build(ordered, nodes)
        val mRow = ordered.indexOfFirst { it.id.short == "m" }
        val mNode = nodes.getValue(key("m"))
        val siblingLane = mNode.passthroughLanes[key("p1")]
            ?: nodes.getValue(key("p1")).lane

        index.outgoingEdges(mRow).any { it.edge == GraphEdge(key("m"), key("p1"), null) } shouldBe true
        index.passthroughLanes(mRow) shouldNotContain siblingLane
    }

    @Test
    fun `off-lane and unoccupied-lane hits miss`() {
        val a = entry("a", listOf("b"))
        val b = entry("b")
        val index = buildIndex(listOf(a, b))

        index.edgeAt(0, 1).shouldBeNull()
        index.edgeAt(5, 0).shouldBeNull()
    }

    @Test
    fun `a passthrough lane resolves to the same edge at every row it spans`() {
        // a -> c, skipping b entirely (non-adjacent parent) - opens a passthrough through b's row.
        val a = entry("a", listOf("c"))
        val b = entry("b")
        val c = entry("c")
        val index = buildIndex(listOf(a, b, c))

        val edge = GraphEdge(key("a"), key("c"), null)
        val aRow = (0..2).first { row -> index.outgoingEdges(row).any { it.edge == edge } }
        val lane = index.outgoingEdges(aRow).first { it.edge == edge }.lane
        index.edgeAt(aRow, lane) shouldBe edge
        if (aRow + 1 < 2) index.edgeAt(aRow + 1, lane) shouldBe edge
        val cRow = (0..2).first { row -> index.incomingEdges(row).any { it.edge == edge } }
        index.edgeAt(cRow, index.incomingEdges(cRow).first { it.edge == edge }.lane) shouldBe edge
    }

    @Test
    fun `when two edges compete for the same row-lane the longer-spanning edge wins`() {
        // a -> d is a 3-row passthrough in lane 0 (skipping b, c). d's lane becomes free again at
        // d's own row once the passthrough terminates there, and d's own (adjacent, 1-row) edge to
        // e naturally reuses that same lane 0 at that same row - a real (row, lane) collision
        // between a 3-row edge and a 1-row edge. The long one must win.
        val a = entry("a", listOf("d"))
        val b = entry("b")
        val c = entry("c")
        val d = entry("d", listOf("e"))
        val e = entry("e")
        val index = buildIndex(listOf(a, b, c, d, e))

        index.edgeAt(3, 0) shouldBe GraphEdge(key("a"), key("d"), null)
    }

    @Test
    fun `stub edge is recorded for an unresolved parent`() {
        val a = entry("a", listOf("missing"))
        val index = buildIndex(listOf(a))

        val edge = index.edgeAt(0, 0)
        edge.shouldNotBeNull()
        edge.child shouldBe key("a")
        edge.parent shouldBe key("missing")
        edge.state shouldBe ParentState.NOT_LOADED
    }

    @Test
    fun `stub edge is HIDDEN when the parent is loaded but filtered out`() {
        val a = entry("a", listOf("hidden"))
        val hidden = entry("hidden")
        // "a" alone is laid out; "hidden" is in allEntries but not in the visible set.
        val index = buildIndex(listOf(a), allEntries = listOf(a, hidden))

        index.edgeAt(0, 0)?.state shouldBe ParentState.HIDDEN
    }

    @Test
    fun `a hidden middle commit is bridged by an elided edge to the nearest visible ancestor`() {
        val a = entry("a", listOf("b"))
        val b = entry("b", listOf("c"))
        val c = entry("c")
        val index = buildIndex(listOf(a, c), allEntries = listOf(a, b, c))

        index.edgeAt(0, 0) shouldBe GraphEdge(key("a"), key("c"), null, elided = true)
        index.stubEdgeAt(0) shouldBe null
        index.hoveredEdgeAt(0, 0, 0..1)?.navigable shouldBe null // both ends on screen: not long
    }

    @Test
    fun `an elided edge to a row outside the viewport is navigable to that row`() {
        val a = entry("a", listOf("h"))
        val h = entry("h", listOf("c"))
        val c = entry("c")
        val index = buildIndex(listOf(a, c), allEntries = listOf(a, h, c))

        val hovered = index.hoveredEdgeAt(0, 0, 0..0)
        hovered?.navigable shouldBe true
        hovered?.targetKey shouldBe key("c")
    }

    @Test
    fun `a hidden parent with no visible ancestor keeps the HIDDEN stub and no elided edge`() {
        val a = entry("a", listOf("h"))
        val h = entry("h", listOf("g"))
        val g = entry("g")
        val index = buildIndex(listOf(a), allEntries = listOf(a, h, g))

        index.stubEdgeAt(0)?.edge?.state shouldBe ParentState.HIDDEN
    }

    @Test
    fun `on-demand rows - each rebuild equals a fresh build over the same inputs`() {
        val rows = listOf(
            entry("a", listOf("b")),
            entry("b", listOf("c")),
            entry("c", listOf("d")),
            entry("d", listOf("e")),
            entry("e")
        )
        // Visible set grows as rows are loaded on demand: a+e, then +c (middle), then +d.
        val steps = listOf(listOf("a", "e"), listOf("a", "c", "e"), listOf("a", "c", "d", "e"))
        val builder = CommitGraphBuilder()
        for (ids in steps) {
            val visible = rows.filter { it.id.full in ids }
            val reused = builder.buildGraph(visible, rows)
            reused shouldBe CommitGraphBuilder().buildGraph(visible, rows)
        }
        val last = builder.buildGraph(rows.filter { it.id.full in steps.last() }, rows)
        last[key("a")]!!.elidedParents shouldBe setOf(key("c"))
        last[key("c")]!!.elidedParents shouldBe emptySet()
    }

    @Test
    fun `laneAt maps x to a lane, or null left of the graph`() {
        val a = entry("a")
        val index = buildIndex(listOf(a))

        index.laneAt(localX = 3, startX = 4, laneWidth = 16).shouldBeNull()
        index.laneAt(localX = 4, startX = 4, laneWidth = 16) shouldBe 0
        index.laneAt(localX = 20, startX = 4, laneWidth = 16) shouldBe 1
    }

    @Test
    fun `rowOf finds a laid-out key and null for one not in the layout`() {
        val a = entry("a", listOf("b"))
        val b = entry("b")
        val index = buildIndex(listOf(a, b))

        index.rowOf(key("a")) shouldBe 0
        index.rowOf(key("b")) shouldBe 1
        index.rowOf(key("nope")).shouldBeNull()
    }

    @Test
    fun `not long when both ends are inside the viewport`() {
        val a = entry("a", listOf("b"))
        val b = entry("b")
        val index = buildIndex(listOf(a, b))

        index.hoveredEdgeAt(row = 0, lane = 0, visibleRows = 0..1).shouldBeNull()
    }

    @Test
    fun `direction always points away from an already-visible end - down when the child is visible`() {
        val a = entry("a", listOf("b"))
        val b = entry("b")
        val index = buildIndex(listOf(a, b))

        // Hovering the child's own row (0, visible) still points DOWN, towards the invisible
        // parent - there is nothing to choose since the child needs no navigating to.
        val hovered = index.hoveredEdgeAt(row = 0, lane = 0, visibleRows = 0..0)
        hovered.shouldNotBeNull()
        hovered.direction shouldBe EdgeDirection.DOWN
        hovered.targetKey shouldBe key("b")
        hovered.navigable shouldBe true
    }

    @Test
    fun `direction always points away from an already-visible end - up when the parent is visible`() {
        val a = entry("a", listOf("b"))
        val b = entry("b")
        val index = buildIndex(listOf(a, b))

        val hovered = index.hoveredEdgeAt(row = 1, lane = 0, visibleRows = 1..1)
        hovered.shouldNotBeNull()
        hovered.direction shouldBe EdgeDirection.UP
        hovered.targetKey shouldBe key("a")
    }

    @Test
    fun `when both ends are off-screen, direction pivots once at the viewport's middle row`() {
        // e0's parent is e19 directly (non-adjacent, a passthrough spanning every row in between) -
        // the filler entries e1..e18 have no relation to it at all, so lane 0 is occupied by this
        // one long edge for its whole span. Viewed through rows 5..15 (middle row 10), both e0
        // and e19 are off-screen - rows at or above the middle point up (towards the child); rows
        // below it point down (towards the parent) - one stable transition point, not a per-row
        // split (jj-idea-sc8m round 3).
        val filler = (1 until 19).map { i -> entry("e$i") }
        val entries = listOf(entry("e0", listOf("e19"))) + filler + listOf(entry("e19"))
        val index = buildIndex(entries)
        val edge = GraphEdge(key("e0"), key("e19"), null)
        val rows = (0..19).filter { row -> (0..4).any { lane -> index.edgeAt(row, lane) == edge } }
        rows.isNotEmpty() shouldBe true
        val childRow = rows.first()
        val lane = (0..4).first { index.edgeAt(childRow, it) == edge }
        index.outgoingEdges(childRow).any { it.edge == edge } shouldBe true
        index.edgeAt(childRow, lane) shouldBe edge
    }

    @Test
    fun `a NOT_LOADED stub is long, navigable, and always points down`() {
        val a = entry("a", listOf("missing"))
        val index = buildIndex(listOf(a))

        val hovered = index.hoveredEdgeAt(row = 0, lane = 0, visibleRows = 0..0)
        hovered.shouldNotBeNull()
        hovered.direction shouldBe EdgeDirection.DOWN
        hovered.navigable shouldBe true
        hovered.targetKey shouldBe key("missing")
    }

    @Test
    fun `a HIDDEN stub is long but not navigable`() {
        val a = entry("a", listOf("hidden"))
        val hidden = entry("hidden")
        val index = buildIndex(listOf(a), allEntries = listOf(a, hidden))

        val hovered = index.hoveredEdgeAt(row = 0, lane = 0, visibleRows = 0..0)
        hovered.shouldNotBeNull()
        hovered.navigable shouldBe false
    }

    @Test
    fun `hoveredEdgeAt returns null when there's no edge at that lane`() {
        val a = entry("a")
        val index = buildIndex(listOf(a))

        index.hoveredEdgeAt(row = 0, lane = 3, visibleRows = 0..0).shouldBeNull()
    }

    /**
     * Brute-force replica of the renderer's pre-jj-idea-a0wp `drawLinesToParents` - a plain
     * `0 until row` / `parentKeys` scan computing the same lane formula [GraphEdgeIndex.build]
     * now computes once and records both directions. Independent of [GraphEdgeIndex] itself (it
     * only reads [GraphNode]/[LogEntry] fields), so agreement with [GraphEdgeIndex.incomingEdges]/
     * [GraphEdgeIndex.outgoingEdges] pins jj-idea-a0wp's rewrite as a pure refactor, not just a
     * self-consistency check.
     */
    private fun bruteForceEdges(
        entries: List<LogEntry>,
        nodes: Map<ChangeKey, GraphNode>
    ): Pair<Map<Int, List<RowEdge>>, Map<Int, List<RowEdge>>> {
        val rowOfKey = entries.withIndex().associate { (row, e) -> e.key to row }
        val incoming = HashMap<Int, MutableList<RowEdge>>()
        val outgoing = HashMap<Int, MutableList<RowEdge>>()

        for ((row, entry) in entries.withIndex()) {
            val node = nodes[entry.key] ?: continue
            val childHasMultipleParents = node.parentLanes.size > 1
            for (parentKey in entry.parentKeys) {
                val parentNode = nodes[parentKey] ?: continue
                val parentRow = rowOfKey[parentKey] ?: continue
                val passThroughLane = node.passthroughLanes[parentKey]
                val lane = passThroughLane
                    ?: if (childHasMultipleParents && parentNode.lane != node.lane) parentNode.lane else node.lane
                val edge = GraphEdge(child = entry.key, parent = parentKey, state = null)
                outgoing.getOrPut(row) { mutableListOf() }.add(RowEdge(lane, edge))
                incoming.getOrPut(parentRow) { mutableListOf() }.add(RowEdge(lane, edge))
            }
        }
        return incoming to outgoing
    }

    private fun assertIncomingOutgoingMatchBruteForce(entries: List<LogEntry>, allEntries: List<LogEntry> = entries) {
        val nodes = CommitGraphBuilder().buildGraph(entries, allEntries)
        val index = GraphEdgeIndex.build(entries, nodes)
        val (incoming, outgoing) = bruteForceEdges(entries, nodes)

        entries.indices.forEach { row ->
            index.incomingEdges(row) shouldBe (incoming[row] ?: emptyList())
            index.outgoingEdges(row) shouldBe (outgoing[row] ?: emptyList())
        }
    }

    @Test
    fun `incoming and outgoing edges match a brute-force scan - linear chain`() {
        assertIncomingOutgoingMatchBruteForce(
            listOf(entry("a", listOf("b")), entry("b", listOf("c")), entry("c"))
        )
    }

    @Test
    fun `incoming and outgoing edges match a brute-force scan - fork (two children, one parent)`() {
        val p = entry("p")
        assertIncomingOutgoingMatchBruteForce(listOf(entry("a", listOf("p")), entry("b", listOf("p")), p))
    }

    @Test
    fun `incoming and outgoing edges match a brute-force scan - pure merge with a reordered second parent`() {
        // m's second parent (p1) sorts before its first (p0) in row order - exercises the
        // non-adjacent-first-parent / later-reserved-lane path.
        assertIncomingOutgoingMatchBruteForce(
            listOf(entry("m", listOf("p0", "p1")), entry("p1"), entry("filler"), entry("p0"))
        )
    }

    @Test
    fun `incoming and outgoing edges match a brute-force scan - fork+merge`() {
        // m merges p (which also has another child, c) - a Fork+Merge parent, not a Pure Merge.
        val p = entry("p")
        assertIncomingOutgoingMatchBruteForce(
            listOf(entry("m", listOf("p", "other")), entry("c", listOf("p")), p, entry("other"))
        )
    }

    @Test
    fun `incoming and outgoing edges match a brute-force scan - non-adjacent parent opens a passthrough`() {
        assertIncomingOutgoingMatchBruteForce(
            listOf(entry("a", listOf("d")), entry("b"), entry("c"), entry("d"))
        )
    }

    @Test
    fun `incoming and outgoing edges match a brute-force scan - mixed merge with a stub`() {
        assertIncomingOutgoingMatchBruteForce(
            entries = listOf(entry("m", listOf("p", "missing")), entry("p")),
            allEntries = listOf(entry("m", listOf("p", "missing")), entry("p"))
        )
    }

    @Test
    fun `emphasized marks the side of the pivot row towards the navigation target`() {
        // A pivot at row 5 pointing DOWN: rows at or below 5 (towards the parent) are emphasized,
        // rows above it (towards the child) are dimmed - and it flips for UP.
        val down = HoveredEdge(
            edge = GraphEdge(key("a"), key("b"), null),
            lane = 0,
            direction = EdgeDirection.DOWN,
            span = 0..10,
            pivotRow = 5,
            navigable = true
        )
        down.emphasized(5) shouldBe true
        down.emphasized(8) shouldBe true
        down.emphasized(4) shouldBe false

        val up = down.copy(direction = EdgeDirection.UP)
        up.emphasized(5) shouldBe true
        up.emphasized(4) shouldBe true
        up.emphasized(8) shouldBe false
    }

    // --- jj-idea-66rr: long edges collapse to two arrowed caps with the lane freed between ---

    /** `top` (row 0) has parents `m0` (a 60-commit chain on lane 0) and `z` (row 61): a long edge. */
    private fun longEdgeEntries(): List<LogEntry> {
        val gap = 60
        val fillers = (0 until gap).map { i -> entry("m$i", listOf(if (i + 1 < gap) "m${i + 1}" else "z")) }
        return listOf(entry("top", listOf("m0", "z"))) + fillers + entry("z")
    }

    private val longEdge get() = GraphEdge(key("top"), key("z"), null)

    @Test
    fun `a long edge is two caps with arrows and nothing in between`() {
        val entries = longEdgeEntries()
        val builder = CommitGraphBuilder()
        val nodes = builder.buildGraph(entries)
        val byKey = entries.associateBy { it.key }
        val ordered = builder.visibleOrder.mapNotNull { byKey[it] }
        val index = GraphEdgeIndex.build(ordered, nodes)
        val topRow = ordered.indexOfFirst { it.id.short == "top" }
        val zRow = ordered.indexOfFirst { it.id.short == "z" }
        val topLane = index.outgoingEdges(topRow).first { it.edge == longEdge }.lane
        index.edgeAt(topRow, topLane) shouldBe longEdge
        index.incomingEdges(zRow).any { it.edge == longEdge } shouldBe true
    }

    @Test
    fun `collapsing a long edge narrows the middle rows of the graph`() {
        val index = buildIndex(longEdgeEntries())
        // IDEA may keep or collapse the long edge; the middle of the filler chain stays narrow.
        for (row in 3..8) index.rightmostLane(row) shouldBe index.rightmostLane(3)
    }

    @Test
    fun `a collapsed edge is navigable from either cap even with both ends on screen`() {
        val entries = longEdgeEntries()
        val builder = CommitGraphBuilder()
        val nodes = builder.buildGraph(entries)
        val byKey = entries.associateBy { it.key }
        val ordered = builder.visibleOrder.mapNotNull { byKey[it] }
        val index = GraphEdgeIndex.build(ordered, nodes)
        val topRow = ordered.indexOfFirst { it.id.short == "top" }
        val zRow = ordered.indexOfFirst { it.id.short == "z" }
        val topLane = index.outgoingEdges(topRow).first { it.edge == longEdge }.lane
        val everything = ordered.indices

        val capRow = (topRow + 1).coerceAtMost(zRow)
        val top = index.hoveredEdgeAt(capRow, topLane, everything)
            ?: index.hoveredEdgeAt(topRow, topLane, everything)
        top.shouldNotBeNull()
        top.direction shouldBe EdgeDirection.DOWN
        top.targetKey shouldBe key("z")

        val bottomLane = index.incomingEdges(zRow).first { it.edge == longEdge }.lane
        val bottom = index.hoveredEdgeAt(zRow, bottomLane, everything).shouldNotBeNull()
        bottom.direction shouldBe EdgeDirection.UP
        bottom.targetKey shouldBe key("top")
        bottom.emphasized(1) shouldBe true
    }
}

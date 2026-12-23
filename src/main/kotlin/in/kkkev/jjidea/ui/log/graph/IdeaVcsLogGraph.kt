package `in`.kkkev.jjidea.ui.log.graph

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.vcs.log.VcsLogHighlighter
import com.intellij.vcs.log.graph.EdgePrintElement
import com.intellij.vcs.log.graph.GraphColorManager
import com.intellij.vcs.log.graph.GraphCommitImpl
import com.intellij.vcs.log.graph.NodePrintElement
import com.intellij.vcs.log.graph.PermanentGraph
import com.intellij.vcs.log.graph.PrintElement
import com.intellij.vcs.log.graph.VisibleGraph
import com.intellij.vcs.log.graph.impl.facade.PermanentGraphImpl
import com.intellij.vcs.log.graph.impl.print.GraphColorGetterByHeadFactory
import com.intellij.vcs.log.paint.ColorGenerator
import com.intellij.vcs.log.paint.SimpleGraphCellPainter
import `in`.kkkev.jjidea.jj.ChangeKey
import `in`.kkkev.jjidea.jj.LogEntry
import `in`.kkkev.jjidea.ui.log.GraphableEntry
import java.awt.Color
import kotlin.math.abs

/**
 * Builds IntelliJ's official Git Log graph (`PermanentGraphImpl` + `VisibleGraph` with
 * [PermanentGraph.SortType.Bek]) from jj log entries.
 *
 * Commit ids are repo-scoped [ChangeKey]s so two repositories whose root change ids collide
 * stay distinct. Parents missing from [entries] become IntelliJ not-loaded nodes automatically.
 */
internal object IdeaVcsLogGraph {
    private val log = Logger.getInstance(IdeaVcsLogGraph::class.java)

    data class Layout(
        val nodes: Map<ChangeKey, IdeaGraphNode>,
        val order: List<ChangeKey>,
        val recommendedWidth: Int
    )

    data class IdeaGraphNode(
        val lane: Int,
        val printElements: Collection<PrintElement>,
        val parentLanes: List<Int>,
        val childLanes: List<Int>,
        val passthroughLanes: Map<ChangeKey, Int>,
        val longEdgeCapLanes: Map<ChangeKey, Int>
    )

    fun layout(
        entries: List<GraphableEntry>,
        parentsOf: (GraphableEntry) -> List<ChangeKey> = { it.parentKeys },
        matched: Set<ChangeKey>? = null
    ): Layout {
        if (entries.isEmpty()) return Layout(emptyMap(), emptyList(), 1)

        val byKey = entries.associateBy { it.key }
        val sorted = topologicalChildrenFirst(entries, parentsOf)
        val commits = sorted.map { entry ->
            val parents = parentsOf(entry)
            GraphCommitImpl.createCommit(entry.key, parents, timestampOf(entry))
        }
        val heads = headsOf(sorted, parentsOf)
        val branches = branchIds(sorted)
        val comparator = HeadPriorityComparator(sorted, parentsOf, heads)

        val permanent = PermanentGraphImpl.newInstance(
            commits,
            GraphColorGetterByHeadFactory(BookmarkGraphColorManager(sorted)),
            comparator,
            branches
        )
        val visible = permanent.createVisibleGraph(
            PermanentGraph.SortType.Bek,
            null,
            matched
        )
        // Official Git Log keeps ordinary branch edges continuous. VisibleGraphImpl hides
        // long edges by default, which collapses them to arrows; match the log UI that
        // shows those edges unless the user turns them off.
        visible.actionController.setLongEdgesHidden(false)
        return snapshot(visible, byKey)
    }

    private fun snapshot(
        visible: VisibleGraph<ChangeKey>,
        byKey: Map<ChangeKey, GraphableEntry>
    ): Layout {
        val order = ArrayList<ChangeKey>(visible.visibleCommitCount)
        val nodes = HashMap<ChangeKey, IdeaGraphNode>(visible.visibleCommitCount * 2)
        val rowOf = HashMap<ChangeKey, Int>(visible.visibleCommitCount * 2)
        for (row in 0 until visible.visibleCommitCount) {
            val info = visible.getRowInfo(row)
            val key = info.commit
            if (key !in byKey) continue
            order += key
            rowOf[key] = row
        }
        for (row in 0 until visible.visibleCommitCount) {
            val info = visible.getRowInfo(row)
            val key = info.commit
            if (key !in byKey) continue
            val printElements = info.printElements
            val nodeElement = printElements.filterIsInstance<NodePrintElement>().firstOrNull()
            val lane = nodeElement?.positionInCurrentRow ?: 0
            val parentRows = info.getAdjacentRows(true)
            val childRows = info.getAdjacentRows(false)
            val parentLanes = parentRows.mapNotNull { parentRow ->
                visible.getRowInfo(parentRow).printElements
                    .filterIsInstance<NodePrintElement>().firstOrNull()?.positionInCurrentRow
            }
            val childLanes = childRows.mapNotNull { childRow ->
                visible.getRowInfo(childRow).printElements
                    .filterIsInstance<NodePrintElement>().firstOrNull()?.positionInCurrentRow
            }
            val passthrough = HashMap<ChangeKey, Int>()
            val entry = byKey.getValue(key)
            val downEdges = printElements.filterIsInstance<EdgePrintElement>()
                .filter { it.type == EdgePrintElement.Type.DOWN }
            for (parent in entry.parentKeys) {
                val parentRow = rowOf[parent] ?: continue
                if (parentRow > row + 1) {
                    val parentLane = visible.getRowInfo(parentRow).printElements
                        .filterIsInstance<NodePrintElement>().firstOrNull()?.positionInCurrentRow
                    val down = downEdges.firstOrNull { edge ->
                        parentLane != null &&
                            (
                                edge.positionInCurrentRow == parentLane ||
                                    edge.positionInOtherRow == parentLane
                            )
                    } ?: downEdges.firstOrNull { it.positionInCurrentRow != lane }
                        ?: downEdges.firstOrNull()
                    passthrough[parent] = down?.positionInCurrentRow ?: lane
                }
            }
            nodes[key] = IdeaGraphNode(lane, printElements, parentLanes, childLanes, passthrough, emptyMap())
        }
        // Long edges: IDEA collapses them to arrowed caps. Record the parent's bottom-cap lane.
        for (row in 0 until visible.visibleCommitCount) {
            val info = visible.getRowInfo(row)
            val key = info.commit
            val child = nodes[key] ?: continue
            for (parentRow in info.getAdjacentRows(true)) {
                val parentKey = visible.getRowInfo(parentRow).commit
                val parent = nodes[parentKey] ?: continue
                val arrow = child.printElements.filterIsInstance<EdgePrintElement>()
                    .firstOrNull { it.type == EdgePrintElement.Type.DOWN && it.hasArrow() }
                    ?: continue
                val bottom = parent.printElements.filterIsInstance<EdgePrintElement>()
                    .firstOrNull { it.type == EdgePrintElement.Type.UP && it.hasArrow() }
                nodes[parentKey] = parent.copy(
                    longEdgeCapLanes = parent.longEdgeCapLanes + (key to (bottom?.positionInCurrentRow ?: parent.lane))
                )
                nodes[key] = child.copy(
                    passthroughLanes = child.passthroughLanes + (parentKey to arrow.positionInCurrentRow)
                )
            }
        }
        log.debug("Idea graph laid out ${nodes.size} commits, width=${visible.recommendedWidth}")
        return Layout(nodes, order, visible.recommendedWidth.coerceAtLeast(1))
    }

    private fun timestampOf(entry: GraphableEntry): Long {
        val logEntry = entry as? LogEntry ?: return 0L
        val instant = logEntry.authorTimestamp ?: logEntry.committerTimestamp
        return instant?.toEpochMilliseconds() ?: 0L
    }

    private fun headsOf(
        entries: List<GraphableEntry>,
        parentsOf: (GraphableEntry) -> List<ChangeKey>
    ): Set<ChangeKey> {
        val keys = entries.mapTo(HashSet()) { it.key }
        val hasChild = HashSet<ChangeKey>()
        for (entry in entries) {
            for (parent in parentsOf(entry)) {
                if (parent in keys) hasChild += parent
            }
        }
        return keys - hasChild
    }

    private fun branchIds(entries: List<GraphableEntry>): Set<ChangeKey> {
        val ids = HashSet<ChangeKey>()
        for (entry in entries) {
            val logEntry = entry as? LogEntry ?: continue
            if (logEntry.bookmarks.isNotEmpty() || logEntry.isWorkingCopy) ids += entry.key
        }
        return ids
    }

    /**
     * PermanentGraphImpl requires children before parents. Kahn with the input index as the
     * ready-queue priority keeps a single repo's jj order when the input is already topological.
     */
    internal fun topologicalChildrenFirst(
        entries: List<GraphableEntry>,
        parentsOf: (GraphableEntry) -> List<ChangeKey>
    ): List<GraphableEntry> {
        if (entries.size <= 1) return entries
        val indexByKey = HashMap<ChangeKey, Int>(entries.size * 2)
        entries.forEachIndexed { i, e -> indexByKey[e.key] = i }
        val childCount = IntArray(entries.size)
        for (entry in entries) {
            for (parent in parentsOf(entry)) {
                indexByKey[parent]?.let { childCount[it]++ }
            }
        }
        val ready = java.util.PriorityQueue<Int>()
        for (i in entries.indices) if (childCount[i] == 0) ready.add(i)
        val result = ArrayList<GraphableEntry>(entries.size)
        val seen = BooleanArray(entries.size)
        while (ready.isNotEmpty()) {
            val i = ready.poll()
            if (seen[i]) continue
            seen[i] = true
            val entry = entries[i]
            result += entry
            for (parent in parentsOf(entry)) {
                val p = indexByKey[parent] ?: continue
                childCount[p]--
                if (childCount[p] == 0) ready.add(p)
            }
        }
        if (result.size != entries.size) {
            // Cycle or disconnected leftover: append remaining in input order so layout still runs.
            for (i in entries.indices) if (!seen[i]) result += entries[i]
        }
        return result
    }
}

/**
 * Lower rank is more important (laid out further left). Trunk / immutable mainline wins lane 0;
 * a working copy sitting on a side branch is ranked last so it cannot steal that lane.
 */
internal class HeadPriorityComparator(
    entries: List<GraphableEntry>,
    parentsOf: (GraphableEntry) -> List<ChangeKey>,
    @Suppress("UNUSED_PARAMETER") heads: Set<ChangeKey>
) : Comparator<ChangeKey> {
    private val byKey = entries.associateBy { it.key }
    private val parentsOf = parentsOf
    private val trunkHead: ChangeKey? = findTrunkHead(entries, parentsOf)

    override fun compare(a: ChangeKey, b: ChangeKey): Int {
        if (a == b) return 0
        return try {
            val rank = rank(a).compareTo(rank(b))
            if (rank != 0) return rank
            val ta = timestamp(a)
            val tb = timestamp(b)
            if (ta != tb) return tb.compareTo(ta) // newer first
            a.revision.short.compareTo(b.revision.short)
        } catch (_: RuntimeException) {
            // PermanentGraphImpl drops the whole sort if the comparator throws, which
            // leaves branch heads in hash order and can push main to the right.
            0
        }
    }

    private fun rank(head: ChangeKey): Int {
        if (head == trunkHead) return 0
        val entry = byKey[head] as? LogEntry ?: return 3
        val trunkBookmark = entry.bookmarks.any {
            !it.deleted && it.localName.lowercase() in HeadPriorityComparator.TRUNK_NAMES
        }
        if (trunkBookmark) return 0
        if (entry.immutable) return 1
        if (entry.bookmarks.any { !it.deleted }) return 2
        if (entry.isWorkingCopy) return 4
        return 3
    }

    private fun timestamp(key: ChangeKey): Long {
        val entry = byKey[key] as? LogEntry ?: return 0L
        return (entry.authorTimestamp ?: entry.committerTimestamp)?.toEpochMilliseconds() ?: 0L
    }

    companion object {
        internal val TRUNK_NAMES = setOf("main", "master", "trunk")

        internal fun findTrunkHead(
            entries: List<GraphableEntry>,
            parentsOf: (GraphableEntry) -> List<ChangeKey>
        ): ChangeKey? {
            val logs = entries.mapNotNull { it as? LogEntry }
            if (logs.isEmpty()) return entries.firstOrNull()?.key
            val byKey = logs.associateBy { it.key }
            val children = HashMap<ChangeKey, MutableList<ChangeKey>>()
            for (entry in logs) {
                for (parent in parentsOf(entry)) {
                    children.getOrPut(parent) { mutableListOf() }.add(entry.key)
                }
            }
            val markers = logs.filter { entry ->
                entry.bookmarks.any { !it.deleted && it.localName.lowercase() in TRUNK_NAMES }
            }
            val start = when {
                markers.isNotEmpty() -> markers.maxBy { timestampOf(it) }
                else -> logs.filter { it.immutable }.maxByOrNull { timestampOf(it) }
            } ?: return null

            var current = start.key
            val seen = HashSet<ChangeKey>()
            while (seen.add(current)) {
                val kids = children[current].orEmpty()
                if (kids.isEmpty()) return current
                // Side branches often start as children of the main tip. Following the child
                // with the most descendants would treat that side branch as the trunk and
                // lay main out to the right.
                val mainline = kids.filter { kid -> isMainlineChild(kid, byKey, kids.size) }
                if (mainline.isEmpty()) return current
                current = pickTrunkChild(mainline, byKey, children) ?: return current
            }
            return current
        }

        private fun isMainlineChild(kid: ChangeKey, byKey: Map<ChangeKey, LogEntry>, siblingCount: Int): Boolean {
            val entry = byKey[kid] ?: return false
            val names = entry.bookmarks.filter { !it.deleted }.map { it.localName.lowercase() }
            if (names.any { it in TRUNK_NAMES }) return true
            if (names.isNotEmpty()) return false
            // An unbookmarked working copy continues main only when it is the only child.
            // A side-branch working copy sitting next to other children must not become the trunk.
            if (entry.isWorkingCopy) return siblingCount == 1
            return entry.immutable
        }

        private fun pickTrunkChild(
            kids: List<ChangeKey>,
            byKey: Map<ChangeKey, LogEntry>,
            children: Map<ChangeKey, List<ChangeKey>>
        ): ChangeKey? {
            if (kids.size == 1) return kids.single()
            val immutable = kids.filter { byKey[it]?.immutable == true }
            if (immutable.size == 1) return immutable.single()
            val bookmarked = kids.filter { kid ->
                byKey[kid]?.bookmarks?.any { !it.deleted && it.localName.lowercase() in TRUNK_NAMES } == true
            }
            if (bookmarked.size == 1) return bookmarked.single()
            // Prefer the child that itself has further descendants (the continuing mainline)
            // over a working-copy leaf on a side branch.
            return kids.maxByOrNull { descendantCount(it, children) }
        }

        private fun descendantCount(start: ChangeKey, children: Map<ChangeKey, List<ChangeKey>>): Int {
            val seen = HashSet<ChangeKey>()
            val stack = ArrayDeque<ChangeKey>()
            stack.add(start)
            while (stack.isNotEmpty()) {
                val key = stack.removeLast()
                if (!seen.add(key)) continue
                children[key]?.let { stack.addAll(it) }
            }
            return seen.size
        }

        private fun timestampOf(entry: LogEntry): Long =
            (entry.authorTimestamp ?: entry.committerTimestamp)?.toEpochMilliseconds() ?: 0L
    }
}

/** Same colour ids IntelliJ's Git Log uses: hash the best ref name on the branch head. */
internal class BookmarkGraphColorManager(
    entries: List<GraphableEntry>
) : GraphColorManager<ChangeKey> {
    private val nameByHead = HashMap<ChangeKey, String>()

    init {
        for (entry in entries) {
            val logEntry = entry as? LogEntry ?: continue
            val name = logEntry.bookmarks.firstOrNull { !it.deleted }?.localName
                ?: if (logEntry.isWorkingCopy) "@" else null
            if (name != null) nameByHead[entry.key] = name
        }
    }

    override fun getColor(headCommit: ChangeKey, headFragmentIndex: Int, fragmentIndex: Int): Int {
        if (headFragmentIndex == fragmentIndex) {
            val name = nameByHead[headCommit] ?: return 0
            return name.hashCode()
        }
        return fragmentIndex
    }
}

/** Working-copy node painted as IntelliJ's HEAD bullseye. */
internal class WorkingCopyNodePrintElement(
    private val element: NodePrintElement
) : NodePrintElement by element {
    override fun getNodeType(): NodePrintElement.Type = NodePrintElement.Type.OUTLINE_AND_FILL
}

internal fun Collection<PrintElement>.withWorkingCopyHead(isWorkingCopy: Boolean): Collection<PrintElement> {
    if (!isWorkingCopy || isEmpty()) return this
    val node = filterIsInstance<NodePrintElement>().singleOrNull() ?: return this
    val head = WorkingCopyNodePrintElement(node)
    return map { if (it is NodePrintElement) head else it }
}

internal object IdeaGraphPainting {
    fun painter(rowHeight: Int): SimpleGraphCellPainter =
        object : SimpleGraphCellPainter(colorGenerator()) {
            override val rowHeight: Int get() = rowHeight
        }

    fun commitStyle(background: Color, foreground: Color): VcsLogHighlighter.VcsCommitStyle =
        object : VcsLogHighlighter.VcsCommitStyle {
            override fun getForeground(): Color = foreground
            override fun getBackground(): Color = background
            override fun getTextStyle(): VcsLogHighlighter.TextStyle = VcsLogHighlighter.TextStyle.NORMAL
        }

    fun colorGenerator(): ColorGenerator {
        val app = ApplicationManager.getApplication()
        if (app != null) {
            runCatching { app.getService(com.intellij.vcs.log.graph.DefaultColorGenerator::class.java) }
                .getOrNull()
                ?.let { return it }
        }
        return FallbackColorGenerator
    }

    /**
     * Same HSB mapping as [com.intellij.vcs.log.graph.DefaultColorGenerator], used when the
     * application service is unavailable (plain unit tests).
     */
    private object FallbackColorGenerator : ColorGenerator {
        private val cache = HashMap<Int, Color>()

        override fun getColor(colorId: Int): Color {
            if (colorId == 0) return Color.BLACK
            return cache.getOrPut(colorId) { calc(colorId) }
        }

        private fun calc(colorId: Int): Color {
            val r = colorId * 200 + 30
            val g = colorId * 130 + 50
            val b = colorId * 90 + 100
            val hsb = Color.RGBtoHSB(rangeFix(r), rangeFix(g), rangeFix(b), null)
            return Color.getHSBColor(hsb[0], 0.4f, 0.65f)
        }

        private fun rangeFix(n: Int) = abs(n % 100) + 70
    }
}

@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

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
import com.intellij.vcs.log.paint.GraphCellPainter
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
        val count = visible.visibleCommitCount
        val order = ArrayList<ChangeKey>(count)
        val nodes = HashMap<ChangeKey, IdeaGraphNode>(count * 2)
        val rowOf = HashMap<ChangeKey, Int>(count * 2)
        val rowKeys = arrayOfNulls<ChangeKey>(count)
        val rowPrintElements = arrayOfNulls<Collection<PrintElement>>(count)
        val rowLanes = IntArray(count) { -1 }
        val rowParentRows = arrayOfNulls<List<Int>>(count)
        val rowChildRows = arrayOfNulls<List<Int>>(count)
        for (row in 0 until count) {
            val info = visible.getRowInfo(row)
            val key = info.commit
            rowKeys[row] = key
            if (key !in byKey) continue
            val printElements = info.printElements
            val nodeElement = printElements.filterIsInstance<NodePrintElement>().firstOrNull()
            order += key
            rowOf[key] = row
            rowPrintElements[row] = printElements
            rowLanes[row] = nodeElement?.positionInCurrentRow ?: 0
            rowParentRows[row] = info.getAdjacentRows(true)
            rowChildRows[row] = info.getAdjacentRows(false)
        }
        val arrowDownLane = IntArray(count) { -1 }
        val arrowUpLane = IntArray(count) { -1 }
        for (row in 0 until count) {
            val key = rowKeys[row] ?: continue
            val printElements = rowPrintElements[row] ?: continue
            val lane = rowLanes[row]
            val parentRows = rowParentRows[row].orEmpty()
            val childRows = rowChildRows[row].orEmpty()
            val parentLanes = parentRows.mapNotNull { parentRow -> rowLanes[parentRow].takeIf { it >= 0 } }
            val childLanes = childRows.mapNotNull { childRow -> rowLanes[childRow].takeIf { it >= 0 } }
            val entry = byKey.getValue(key)
            var downEdges: List<EdgePrintElement>? = null
            for (element in printElements) {
                if (element is EdgePrintElement && element.hasArrow()) {
                    if (element.type == EdgePrintElement.Type.DOWN && arrowDownLane[row] < 0) {
                        arrowDownLane[row] = element.positionInCurrentRow
                    } else if (element.type == EdgePrintElement.Type.UP && arrowUpLane[row] < 0) {
                        arrowUpLane[row] = element.positionInCurrentRow
                    }
                }
            }
            val passthrough = HashMap<ChangeKey, Int>()
            for (parent in entry.parentKeys) {
                val parentRow = rowOf[parent] ?: continue
                if (parentRow > row + 1) {
                    val edges = downEdges ?: printElements.filterIsInstance<EdgePrintElement>()
                        .filter { it.type == EdgePrintElement.Type.DOWN }
                        .also { downEdges = it }
                    val parentLane = rowLanes[parentRow].takeIf { it >= 0 }
                    val down = edges.firstOrNull { edge ->
                        parentLane != null &&
                            (
                                edge.positionInCurrentRow == parentLane ||
                                    edge.positionInOtherRow == parentLane
                            )
                    } ?: edges.firstOrNull { it.positionInCurrentRow != lane }
                        ?: edges.firstOrNull()
                    passthrough[parent] = down?.positionInCurrentRow ?: lane
                }
            }
            nodes[key] = IdeaGraphNode(lane, printElements, parentLanes, childLanes, passthrough, emptyMap())
        }
        // Long edges: IDEA collapses them to arrowed caps. Record the parent's bottom-cap lane.
        for (row in 0 until count) {
            val arrowLane = arrowDownLane[row]
            if (arrowLane < 0) continue
            val key = rowKeys[row] ?: continue
            val child = nodes[key] ?: continue
            val parentRows = rowParentRows[row].orEmpty()
            var updatedChild = child
            for (parentRow in parentRows) {
                val parentKey = rowKeys[parentRow] ?: continue
                val parent = nodes[parentKey] ?: continue
                val bottomLane = arrowUpLane[parentRow].takeIf { it >= 0 } ?: parent.lane
                nodes[parentKey] = parent.copy(
                    longEdgeCapLanes = parent.longEdgeCapLanes + (key to bottomLane)
                )
                updatedChild = updatedChild.copy(
                    passthroughLanes = updatedChild.passthroughLanes + (parentKey to arrowLane)
                )
            }
            nodes[key] = updatedChild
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

/**
 * Working-copy node painted as IntelliJ's HEAD bullseye.
 *
 * `NodePrintElement.Type` does not exist on 2025.1 and lacks `OUTLINE_AND_FILL` on 2025.2, so we
 * attach `OUTLINE_AND_FILL` via a dynamic proxy only when the host IDE defines it.
 */
internal fun Collection<PrintElement>.withWorkingCopyHead(isWorkingCopy: Boolean): Collection<PrintElement> {
    if (!isWorkingCopy || isEmpty() || !IdeaGraphPainting.supportsOutlineAndFill) return this
    val node = filterIsInstance<NodePrintElement>().singleOrNull() ?: return this
    val head = IdeaGraphPainting.asWorkingCopyNode(node)
    return map { if (it is NodePrintElement) head else it }
}

internal object IdeaGraphPainting {
    private val outlineAndFillType: Any? = runCatching {
        val typeClass = Class.forName("com.intellij.vcs.log.graph.NodePrintElement\$Type")
        typeClass.getMethod("valueOf", String::class.java).invoke(null, "OUTLINE_AND_FILL")
    }.getOrNull()

    val supportsOutlineAndFill: Boolean get() = outlineAndFillType != null

    private val paintThreeArgMethod: java.lang.reflect.Method? = runCatching {
        SimpleGraphCellPainter::class.java.getMethod(
            "paint",
            java.awt.Graphics2D::class.java,
            VcsLogHighlighter.VcsCommitStyle::class.java,
            Collection::class.java
        )
    }.getOrNull()

    private val paintTwoArgMethod: java.lang.reflect.Method? = runCatching {
        SimpleGraphCellPainter::class.java.getMethod(
            "paint",
            java.awt.Graphics2D::class.java,
            Collection::class.java
        )
    }.getOrNull()

    fun asWorkingCopyNode(element: NodePrintElement): NodePrintElement {
        val headType = outlineAndFillType ?: return element
        return java.lang.reflect.Proxy.newProxyInstance(
            NodePrintElement::class.java.classLoader,
            arrayOf(NodePrintElement::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "getNodeType" -> headType
                "equals" -> proxy === args?.firstOrNull() || element == args?.firstOrNull()
                "hashCode" -> element.hashCode()
                "toString" -> "WorkingCopyNodePrintElement($element)"
                else -> if (args == null) method.invoke(element) else method.invoke(element, *args)
            }
        } as NodePrintElement
    }

    fun painter(rowHeight: Int): GraphCellPainter =
        object : SimpleGraphCellPainter(colorGenerator()) {
            override val rowHeight: Int get() = rowHeight
        }

    fun paint(
        g2: java.awt.Graphics2D,
        rowHeight: Int,
        background: Color,
        foreground: Color,
        printElements: Collection<PrintElement>,
        isWorkingCopy: Boolean = false
    ) {
        val painter = painter(rowHeight)
        val threeArg = paintThreeArgMethod
        if (threeArg != null) {
            threeArg.invoke(painter, g2, commitStyle(background, foreground), printElements)
            return
        }
        val twoArg = paintTwoArgMethod ?: return
        twoArg.invoke(painter, g2, printElements)
        if (isWorkingCopy && !supportsOutlineAndFill) {
            paintWorkingCopyBullseyeFallback(g2, rowHeight, background, printElements)
        }
    }

    /**
     * Paints the concentric HEAD bullseye on pre-253 IDEs (2025.1 / 2025.2 IC) whose
     * [SimpleGraphCellPainter] only draws solid node circles. Geometry mirrors `HeadNodePainter`.
     */
    private fun paintWorkingCopyBullseyeFallback(
        g2: java.awt.Graphics2D,
        rowHeight: Int,
        background: Color,
        printElements: Collection<PrintElement>
    ) {
        val node = printElements.filterIsInstance<NodePrintElement>().firstOrNull() ?: return
        val scaleContext = com.intellij.ui.scale.ScaleContext.create(g2)
        val elementWidth = com.intellij.ui.paint.PaintUtil.alignToInt(
            com.intellij.vcs.log.paint.PaintParameters.getElementWidth(rowHeight),
            scaleContext,
            com.intellij.ui.paint.PaintUtil.RoundingMode.FLOOR,
            com.intellij.ui.paint.PaintUtil.ParityMode.ODD
        )
        val elementCenter = com.intellij.ui.paint.PaintUtil.alignToInt(
            com.intellij.vcs.log.paint.PaintParameters.getElementWidth(rowHeight) / 2.0,
            scaleContext,
            com.intellij.ui.paint.PaintUtil.RoundingMode.FLOOR,
            null
        )
        val rowCenter = com.intellij.ui.paint.PaintUtil.alignToInt(
            rowHeight / 2.0,
            scaleContext,
            com.intellij.ui.paint.PaintUtil.RoundingMode.FLOOR,
            com.intellij.ui.paint.PaintUtil.ParityMode.ODD
        )
        val outerDiameter = com.intellij.ui.paint.PaintUtil.alignToInt(
            2.0 * (6.0 * rowHeight / 22.0),
            scaleContext,
            com.intellij.ui.paint.PaintUtil.RoundingMode.FLOOR,
            com.intellij.ui.paint.PaintUtil.ParityMode.ODD
        )
        val outerRadius = com.intellij.ui.paint.PaintUtil.alignToInt(
            outerDiameter / 2.0,
            scaleContext,
            com.intellij.ui.paint.PaintUtil.RoundingMode.FLOOR,
            null
        )
        val gap = com.intellij.ui.paint.PaintUtil.alignToInt(
            2.0 * rowHeight / 22.0,
            scaleContext,
            com.intellij.ui.paint.PaintUtil.RoundingMode.FLOOR,
            null
        )
        val cx = node.positionInCurrentRow * elementWidth + elementCenter
        val cy = rowCenter
        val nodeColor = colorGenerator().getColor(node.colorId)
        val oldColor = g2.color
        try {
            if (node.isSelected) {
                g2.color = nodeColor
                g2.fill(
                    java.awt.geom.Ellipse2D.Double(
                        cx - outerRadius,
                        cy - outerRadius,
                        outerDiameter,
                        outerDiameter
                    )
                )
                return
            }
            val midDiameter = (outerDiameter - gap * 2.0).coerceAtLeast(3.0)
            val midRadius = midDiameter / 2.0
            val innerDiameter = (midDiameter - gap * 2.0).coerceAtLeast(2.0)
            val innerRadius = innerDiameter / 2.0
            g2.color = nodeColor
            g2.fill(
                java.awt.geom.Ellipse2D.Double(
                    cx - outerRadius,
                    cy - outerRadius,
                    outerDiameter,
                    outerDiameter
                )
            )
            g2.color = background
            g2.fill(
                java.awt.geom.Ellipse2D.Double(
                    cx - midRadius,
                    cy - midRadius,
                    midDiameter,
                    midDiameter
                )
            )
            g2.color = nodeColor
            g2.fill(
                java.awt.geom.Ellipse2D.Double(
                    cx - innerRadius,
                    cy - innerRadius,
                    innerDiameter,
                    innerDiameter
                )
            )
        } finally {
            g2.color = oldColor
        }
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

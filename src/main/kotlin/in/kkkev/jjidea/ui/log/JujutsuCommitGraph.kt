package `in`.kkkev.jjidea.ui.log

import com.intellij.openapi.diagnostic.Logger
import com.intellij.vcs.log.graph.PrintElement
import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.ChangeIdentity
import `in`.kkkev.jjidea.jj.ChangeKey
import `in`.kkkev.jjidea.jj.LogEntry
import `in`.kkkev.jjidea.ui.log.graph.ElidedAncestors
import `in`.kkkev.jjidea.ui.log.graph.GraphEntry
import `in`.kkkev.jjidea.ui.log.graph.IdeaVcsLogGraph
import `in`.kkkev.jjidea.ui.log.graph.ParentState
import `in`.kkkev.jjidea.util.PerfReport
import `in`.kkkev.jjidea.util.measurePerf
import java.awt.Color

/*
 * Commit graph layout using IntelliJ's official Git Log engine
 * (`PermanentGraphImpl` + `VisibleGraph` / `SortType.Bek`).
 */

/**
 * Represents a commit's position in the graph.
 *
 * @property lane Horizontal position (0 = leftmost)
 * @property color Color for this commit's line
 * @property parentLanes Lanes where parent commits are located
 * @property childLanes Lanes where child commits are located (for fork detection)
 * @property passthroughLanes For each non-adjacent parent, the passthrough lane used (parent ChangeKey → lane)
 */
data class GraphNode(
    val lane: Int,
    val parentLanes: List<Int> = emptyList(),
    val childLanes: List<Int> = emptyList(),
    val passthroughLanes: Map<ChangeKey, Int> = emptyMap(),
    /** Optional row highlight for preview (e.g., source/destination highlighting in rebase dialog). */
    val highlightColor: Color? = null,
    /** See [in.kkkev.jjidea.ui.log.graph.RowLayout.unresolvedParents]. */
    val unresolvedParents: Map<ChangeKey, ParentState> = emptyMap(),
    /** See [in.kkkev.jjidea.ui.log.graph.RowLayout.stubLane]. */
    val stubLane: Int? = null,
    /** See [in.kkkev.jjidea.ui.log.graph.RowLayout.longEdgeCapLanes]. */
    val longEdgeCapLanes: Map<ChangeKey, Int> = emptyMap(),
    /**
     * Parents whose edge from this node bridges one or more filter-hidden commits (jj-idea-hlu3) -
     * drawn wavy. Always a subset of this node's laid-out parents.
     */
    val elidedParents: Set<ChangeKey> = emptySet(),
    /** Print elements from IntelliJ's [com.intellij.vcs.log.graph.VisibleGraph] for this row. */
    val printElements: Collection<PrintElement> = emptyList(),
    /** Working copy (`@`) is painted as IntelliJ's HEAD bullseye. */
    val isWorkingCopy: Boolean = false
) {
    /** Always [lane]'s color - there is no case where a node's line color differs from its own
     * lane's, so this is derived rather than a separate field callers could pass out of sync with
     * [lane] (jj-idea-a0wp: [CommitGraphBuilder] used to carry its own byte-identical copy of
     * [JujutsuGraphAndDescriptionRenderer]'s lane palette just to compute this once). */
    val color: Color get() = JujutsuGraphAndDescriptionRenderer.colorForLane(lane)

    /**
     * [printElements] are freshly allocated by IntelliJ's graph on every layout, so they are
     * excluded from equality: two layouts of the same commits must compare equal for append /
     * relayout tests.
     */
    override fun equals(other: Any?) =
        when {
            this === other -> true
            other !is GraphNode -> false
            else ->
                lane == other.lane &&
                    parentLanes == other.parentLanes &&
                    childLanes == other.childLanes &&
                    passthroughLanes == other.passthroughLanes &&
                    highlightColor == other.highlightColor &&
                    unresolvedParents == other.unresolvedParents &&
                    stubLane == other.stubLane &&
                    longEdgeCapLanes == other.longEdgeCapLanes &&
                    elidedParents == other.elidedParents &&
                    isWorkingCopy == other.isWorkingCopy
        }

    override fun hashCode(): Int {
        var result = lane
        result = 31 * result + parentLanes.hashCode()
        result = 31 * result + childLanes.hashCode()
        result = 31 * result + passthroughLanes.hashCode()
        result = 31 * result + (highlightColor?.hashCode() ?: 0)
        result = 31 * result + unresolvedParents.hashCode()
        result = 31 * result + (stubLane ?: 0)
        result = 31 * result + longEdgeCapLanes.hashCode()
        result = 31 * result + elidedParents.hashCode()
        result = 31 * result + isWorkingCopy.hashCode()
        return result
    }
}

/**
 * Interface for entries that can be laid out in a commit graph.
 * This allows testing without depending on full LogEntry with IntelliJ Platform classes.
 * Extends [ChangeIdentity] so entries are unique even across multiple repos, adding only the
 * parent-linkage a graph layout needs on top of plain repo-scoped identity.
 */
interface GraphableEntry : ChangeIdentity {
    val parentIds: List<ChangeId>
    val parentKeys: List<ChangeKey> get() = parentIds.map { ChangeKey(repo, it) }
}

/**
 * Builds graph layout for a list of commits using IntelliJ's official Git Log engine.
 *
 * Paging rebuilds the [com.intellij.vcs.log.graph.VisibleGraph] from every loaded commit so
 * Bek ordering stays consistent. Same locking contract as before: one instance, one graph
 * at a time, serialized by `UnifiedJujutsuLogDataLoader.mergeLock`.
 */
class CommitGraphBuilder {
    private val log = Logger.getInstance(javaClass)

    /** VisibleGraph row order from the last layout - table rows must follow this 1-to-1. */
    var visibleOrder: List<ChangeKey> = emptyList()
        private set

    /** [VisibleGraph.recommendedWidth] from the last layout, in graph elements. */
    var recommendedWidth: Int = 1
        private set

    /** Rightmost painted lane across every row, so description text clears the whole graph. */
    var paintedRightmostLane: Int = 0
        private set

    /** Kept for scale tests that previously counted incremental work. */
    val incrementalOperationCount: Long get() = lastOperationCount

    private var lastOperationCount: Long = 0

    private val loadedKeys = HashSet<ChangeKey>()
    private val elidedByKey = HashMap<ChangeKey, Set<ChangeKey>>()
    private val accumulated = ArrayList<GraphableEntry>()
    private val remappedParents = HashMap<ChangeKey, List<ChangeKey>>()

    /** Parent visits made by the last [remapExcluded] call - for the scale test. */
    var remapOperationCount: Long = 0
        private set

    /**
     * jj-idea-5syz (GitHub #131): re-points parents the log *revset* excludes (never loaded) at their [bridges] -
     * the nearest in-revset ancestors jj draws a `~` edge to. A parent that is loaded, unbridged or bridged to
     * nothing is left alone (so it still classifies NOT_LOADED and draws the stub). Bridge targets need not be
     * loaded: the layout stubs them until their page arrives. A target that is already a direct parent is not
     * marked elided. O(parent edges of [entries]).
     */
    private fun remapExcluded(
        entries: List<GraphableEntry>,
        isLoaded: (ChangeKey) -> Boolean,
        bridges: Map<ChangeKey, List<ChangeKey>>
    ): Pair<List<GraphEntry<ChangeKey>>, Map<ChangeKey, Set<ChangeKey>>> {
        var ops = 0L
        val elided = HashMap<ChangeKey, Set<ChangeKey>>()
        val graphEntries = entries.map { entry ->
            val parents = entry.parentKeys
            ops += parents.size
            if (bridges.isEmpty() || parents.all { isLoaded(it) || bridges[it].isNullOrEmpty() }) {
                return@map GraphEntry(entry.key, parents)
            }
            val result = LinkedHashSet<ChangeKey>()
            val viaBridge = LinkedHashSet<ChangeKey>()
            val direct = parents.filterTo(HashSet()) { isLoaded(it) || bridges[it].isNullOrEmpty() }
            for (parent in parents) {
                if (parent in direct) {
                    result += parent
                    continue
                }
                for (target in bridges.getValue(parent)) {
                    ops++
                    if (result.add(target) && target !in direct) viaBridge += target
                }
            }
            if (viaBridge.isNotEmpty()) elided[entry.key] = viaBridge
            GraphEntry(entry.key, result.toList())
        }
        remapOperationCount = ops
        return graphEntries to elided
    }

    /**
     * Build graph layout for [entries], with no filter concept - every unresolved parent is
     * classified [ParentState.NOT_LOADED] (see the two-arg overload for the filtered case).
     *
     * @param entries List of commits (newest first, as returned by jj log)
     * @return Map of ChangeKey -> GraphNode. Keyed by repo-scoped [ChangeKey], not bare [ChangeId],
     *   so entries from different repos whose ids coincidentally collide (e.g. the root commit's
     *   id) are never treated as the same graph node (jj-idea-1ra9).
     */
    fun buildGraph(
        entries: List<GraphableEntry>,
        bridges: Map<ChangeKey, List<ChangeKey>> = emptyMap()
    ): Map<ChangeKey, GraphNode> = buildGraph(entries, entries, bridges)

    /**
     * Build graph layout for the filtered/visible [entries], distinguishing a parent that's
     * merely filtered out of [allEntries] ([ParentState.HIDDEN]) from one not loaded at all
     * ([ParentState.NOT_LOADED]) - see docs/design/jj-idea-hlu3-xi58-elided-ancestor-rendering.md.
     *
     * @param entries the visible/rendered subset to lay out (newest first)
     * @param allEntries the full loaded set [entries] was filtered from; pass the same list as
     *   [entries] when there's no filter
     * @param bridges jj-idea-5syz: for each parent the log revset excludes, its nearest in-revset ancestors -
     *   see [remapExcluded]
     */
    fun buildGraph(
        entries: List<GraphableEntry>,
        allEntries: List<GraphableEntry>,
        bridges: Map<ChangeKey, List<ChangeKey>> = emptyMap()
    ): Map<ChangeKey, GraphNode> =
        log.measurePerf("graph-layout") { report ->
            report.count("rows", entries.size.toLong())
            val elided: Map<ChangeKey, Set<ChangeKey>>
            val parentsOverride: Map<ChangeKey, List<ChangeKey>>
            val allIds: Set<ChangeKey>
            if (entries === allEntries) {
                loadedKeys.clear()
                entries.mapTo(loadedKeys) { it.key }
                val (graphEntries, bridged) = remapExcluded(entries, loadedKeys::contains, bridges)
                elidedByKey.clear()
                elidedByKey += bridged
                elided = bridged
                remappedParents.clear()
                graphEntries.forEach { remappedParents[it.current] = it.parents }
                parentsOverride = remappedParents
                allIds = loadedKeys
                accumulated.clear()
                accumulated.addAll(entries)
            } else {
                val visibleIds = entries.mapTo(HashSet()) { it.key }
                allIds = allEntries.mapTo(HashSet()) { it.key }
                val parentsByKey = allEntries.associate { it.key to it.parentKeys }
                val remap = ElidedAncestors(
                    entries.map { it.key },
                    { parentsByKey[it] ?: bridges[it] }
                ) { it in visibleIds }
                report.count("elided-remap-operations", remap.operationCount)
                elided = remap.elided
                parentsOverride = entries.associate { entry ->
                    entry.key to (remap.effectiveParents[entry.key] ?: entry.parentKeys)
                }
            }
            layoutToNodes(entries, parentsOverride, allIds, elided, report)
        }

    /**
     * Re-lays out [entries] - the full unfiltered list, replacing what [buildGraph]/[appendGraph] last
     * laid out - reusing the previous layout below the part that changed (jj-idea-2570.14). The post-write
     * path: `jj new` prepends a row, so everything below it keeps its lanes. Same result as [buildGraph],
     * at a layout cost of the changed rows plus about one checkpoint window instead of every loaded row;
     * see [IncrementalLayout.replace]. Same locking contract as [appendGraph].
     */
    fun relayoutGraph(
        entries: List<GraphableEntry>,
        bridges: Map<ChangeKey, List<ChangeKey>> = emptyMap()
    ): Map<ChangeKey, GraphNode> = buildGraph(entries, bridges)

    /** Discards [appendGraph]'s accumulated state - see that field's doc. */
    fun resetIncremental() {
        loadedKeys.clear()
        elidedByKey.clear()
        accumulated.clear()
        remappedParents.clear()
        visibleOrder = emptyList()
        recommendedWidth = 1
        paintedRightmostLane = 0
    }

    /**
     * Appends [delta] to the entries previously passed to [appendGraph] since the last
     * [resetIncremental] (jj-idea-jnqi), and returns the updated node map for the whole
     * accumulated set. [delta] must be in valid topological order relative to what came
     * before it (children before parents, and never a child of an already-appended entry) -
     * the caller (`UnifiedJujutsuLogDataLoader`'s append guard) is responsible for that; see
     * [IncrementalLayout.append]'s doc for the full contract and the algorithm itself.
     *
     * The returned map is a fresh linear pass over every row (same shape and cost as
     * [buildGraph]'s own `associate` - one hashmap insert per row, safe to publish to a
     * different thread) - what's *not* redone from scratch is the actual layout algorithm:
     * [IncrementalLayout.append] costs O(delta + a bounded checkpoint window), not O(total
     * rows), where the old choke point re-ran the whole passthrough/lane bookkeeping (and a
     * fresh `topologicalSort`) on every call.
     */
    fun appendGraph(
        delta: List<GraphableEntry>,
        bridges: Map<ChangeKey, List<ChangeKey>> = emptyMap()
    ): Map<ChangeKey, GraphNode> =
        log.measurePerf("graph-layout-append") { report ->
            report.count("delta", delta.size.toLong())
            // Rebuild from every loaded commit so Bek ordering stays consistent after a page.
            accumulated.addAll(delta)
            delta.mapTo(loadedKeys) { it.key }
            val (graphEntries, bridged) = remapExcluded(accumulated, loadedKeys::contains, bridges)
            elidedByKey += bridged
            remappedParents.clear()
            graphEntries.forEach { remappedParents[it.current] = it.parents }
            layoutToNodes(accumulated, remappedParents, loadedKeys, elidedByKey, report)
        }

    fun orderEntries(entries: List<LogEntry>): List<LogEntry> {
        if (visibleOrder.isEmpty() || entries.isEmpty()) return entries
        val byKey = entries.associateBy { it.key }
        val ordered = visibleOrder.mapNotNull { byKey[it] }
        if (ordered.size == entries.size) return ordered
        val seen = ordered.mapTo(HashSet()) { it.key }
        return ordered + entries.filter { it.key !in seen }
    }

    private fun layoutToNodes(
        entries: List<GraphableEntry>,
        parentsOverride: Map<ChangeKey, List<ChangeKey>>,
        allIds: Set<ChangeKey>,
        elided: Map<ChangeKey, Set<ChangeKey>>,
        report: PerfReport
    ): Map<ChangeKey, GraphNode> {
        val layout = IdeaVcsLogGraph.layout(
            entries,
            parentsOf = { entry -> parentsOverride[entry.key] ?: entry.parentKeys }
        )
        lastOperationCount = entries.size.toLong() + layout.nodes.size
        report.count("operations", lastOperationCount)
        visibleOrder = layout.order
        recommendedWidth = layout.recommendedWidth
        paintedRightmostLane = layout.nodes.values.maxOfOrNull { node ->
            node.printElements.maxOfOrNull { element ->
                val other = (element as? com.intellij.vcs.log.graph.EdgePrintElement)?.positionInOtherRow
                    ?: element.positionInCurrentRow
                maxOf(element.positionInCurrentRow, other)
            } ?: node.lane
        } ?: 0
        val loaded = entries.mapTo(HashSet()) { it.key }
        val entriesByKey = entries.associateBy { it.key }
        val rowOf = HashMap<ChangeKey, Int>(layout.order.size * 2)
        layout.order.forEachIndexed { index, key -> rowOf[key] = index }
        val capsByParent = HashMap<ChangeKey, MutableMap<ChangeKey, Int>>()
        for ((key, idea) in layout.nodes) {
            val entry = entriesByKey.getValue(key)
            val parents = parentsOverride[key] ?: entry.parentKeys
            val row = rowOf[key] ?: -1
            for (parent in parents) {
                val parentRow = rowOf[parent] ?: -1
                if (row >= 0 && parentRow - row >= 30) {
                    capsByParent.getOrPut(parent) { HashMap() }[key] =
                        idea.longEdgeCapLanes[key] ?: layout.nodes[parent]?.lane ?: idea.lane
                }
            }
        }
        return layout.nodes.mapValues { (key, idea) ->
            val entry = entriesByKey.getValue(key)
            val parents = parentsOverride[key] ?: entry.parentKeys
            val unresolved = LinkedHashMap<ChangeKey, ParentState>()
            for (parent in parents) {
                if (parent in loaded) continue
                unresolved[parent] = if (parent in allIds) ParentState.HIDDEN else ParentState.NOT_LOADED
            }
            GraphNode(
                lane = idea.lane,
                parentLanes = idea.parentLanes,
                childLanes = idea.childLanes,
                passthroughLanes = idea.passthroughLanes,
                longEdgeCapLanes = capsByParent[key].orEmpty() + idea.longEdgeCapLanes,
                unresolvedParents = unresolved,
                elidedParents = elided[key].orEmpty(),
                printElements = idea.printElements,
                isWorkingCopy = (entry as? LogEntry)?.isWorkingCopy == true
            )
        }
    }
}

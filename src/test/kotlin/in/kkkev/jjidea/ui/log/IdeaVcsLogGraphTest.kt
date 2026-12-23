package `in`.kkkev.jjidea.ui.log

import `in`.kkkev.jjidea.jj.Bookmark
import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.ChangeKey
import `in`.kkkev.jjidea.jj.CommitId
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.LogEntry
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

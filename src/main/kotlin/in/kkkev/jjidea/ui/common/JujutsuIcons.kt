package `in`.kkkev.jjidea.ui.common

import com.intellij.ui.JBColor
import java.awt.Color
import javax.swing.Icon

object JujutsuIcons {
    private val GREY = JBColor(Color(0x6c707e), Color(0xced0d6))
    private val CONTRAST_GREY = JBColor(Color(0xebecf0), Color(0x43454a))
    private val RED = JBColor(Color(0xFF0000), Color(0xFF6464))
    private val GREEN = JBColor(Color(0x498C38), Color(0x59A869))
    private val LABEL_GREEN = JBColor(Color(0x2A9244), Color(0x3FB950))
    private val LABEL_PURPLE = JBColor(Color(0x8E5EA2), Color(0xB07FD6))
    private val LABEL_AMBER = JBColor(Color(0x9A7420), Color(0xC9A255))

    private fun load(path: String) = SvgIcon.load(path, javaClass)

    private fun strokeIcon(path: String, color: Color) =
        load(path).recolored(mapOf("primary" to ("stroke" to color)))

    private fun strokeFillIcon(path: String, primaryColor: Color, contrastColor: Color? = null) =
        load(path).recolored(mapOf("primary" to ("stroke" to primaryColor), "primary-fill" to ("fill" to primaryColor)))
            .recolored(
                listOfNotNull(
                    "primary" to ("stroke" to primaryColor),
                    "primary-fill" to ("fill" to primaryColor),
                    contrastColor?.let { "contrast" to ("stroke" to it) },
                    contrastColor?.let { "contrast-fill" to ("fill" to it) }
                ).toMap()
            )

    private fun fillIcon(path: String, color: Color) =
        load(path).recolored(mapOf("primary-fill" to ("fill" to color)))

    @JvmField
    val Bookmark: Icon = load("/icons/bookmark.svg").accented(GREY)

    @JvmField
    val Tag: Icon = load("/icons/tag.svg").accented(GREY)

    @JvmField
    val TagAdd: Icon = load("/icons/tagAdd.svg").accented(GREY)

    @JvmField
    val BookmarkTracked: Icon = load("/icons/bookmarkTracked.svg").accented(GREY)

    @JvmField
    val BookmarkAction: Icon = load("/icons/bookmarkAction.svg").accented(GREY)

    @JvmField
    val BookmarkTrackedAction: Icon = load("/icons/bookmarkTrackedAction.svg").accented(GREY)

    @JvmField
    val Conflict: Icon = fillIcon("/icons/conflict.svg", RED)

    @JvmField
    val BookmarkAdd: Icon = load("/icons/bookmarkAdd.svg").accented(GREY)

    @JvmField
    val BookmarkDelete: Icon = load("/icons/bookmarkDelete.svg").accented(GREY)

    @JvmField
    val BookmarkForget: Icon = load("/icons/bookmarkForget.svg").accented(GREY)

    @JvmField
    val BookmarkDeleted: Icon = load("/icons/bookmarkDeleted.svg").accented(GREY)

    @JvmField
    val BookmarkConflict: Icon = strokeIcon("/icons/bookmarkConflict.svg", RED)

    /** A visible head with no bookmark on it (jj-idea-lig7, GitHub #107) - see [in.kkkev.jjidea.jj.DanglingHead]. */
    @JvmField
    val BookmarkNone: Icon = strokeIcon("/icons/bookmarkNone.svg", GREY)

    @JvmField
    val Describe: Icon = strokeIcon("/icons/describe.svg", GREY)

    @JvmField
    val Immutable: Icon = strokeFillIcon("/icons/immutable.svg", RED)

    @JvmField
    val Mutable: Icon = strokeFillIcon("/icons/mutable.svg", GREEN)

    @JvmField
    val NewChange: Icon = strokeFillIcon("/icons/newChange.svg", GREY)

    @JvmField
    val Rebase: Icon = strokeFillIcon("/icons/rebase.svg", GREY)

    @JvmField
    val Split: Icon = strokeFillIcon("/icons/split.svg", GREY)

    @JvmField
    val Squash: Icon = strokeFillIcon("/icons/squash.svg", GREY)

    @JvmField
    val Repo: Icon = strokeFillIcon("/icons/repo.svg", GREY, CONTRAST_GREY)

    /** IDEA Git Log style hollow tilted tag icon for local-only bookmarks. */
    @JvmField
    val LabelLocal: Icon = strokeFillIcon("/icons/labelLocal.svg", LABEL_GREEN)

    /** IDEA Git Log style hollow tilted tag icon for remote-only bookmarks. */
    @JvmField
    val LabelRemote: Icon = strokeFillIcon("/icons/labelRemote.svg", LABEL_PURPLE)

    /** IDEA Git Log style stacked purple+green tilted tag icon for synced local+remote bookmarks. */
    @JvmField
    val LabelLocalRemote: Icon = load("/icons/labelLocalRemote.svg").recolored(
        mapOf(
            "remote" to ("stroke" to LABEL_PURPLE),
            "local" to ("stroke" to LABEL_GREEN),
            "local-fill" to ("fill" to LABEL_GREEN)
        )
    )

    /** IDEA Git Log style hollow tilted tag icon for tags. */
    @JvmField
    val LabelTag: Icon = strokeFillIcon("/icons/labelTag.svg", LABEL_AMBER)
}

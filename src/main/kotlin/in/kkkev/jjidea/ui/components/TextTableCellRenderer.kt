package `in`.kkkev.jjidea.ui.components

import com.intellij.ui.ColoredTableCellRenderer
import `in`.kkkev.jjidea.ui.log.JujutsuLogTable
import `in`.kkkev.jjidea.ui.log.JujutsuLogTableModel
import javax.swing.JTable

abstract class TextTableCellRenderer<T> : ColoredTableCellRenderer() {
    val canvas = object : StyledTextCanvas() {
        override fun append(text: String) {
            this@TextTableCellRenderer.append(text, style)
        }
    }

    protected var isWorkingCopyRow = false
    protected var isSelectedRow = false
    protected var isMergeRow = false

    /**
     * True when this exact (row, column) cell is the one [JujutsuLogTable.hoveredLinkRow]/
     * [JujutsuLogTable.hoveredLinkCol] point at — i.e. the pointer is over this cell's clickable
     * link. Renderers that contain a [TextCanvas.linked] element (e.g. `UserCellRenderer`'s
     * mailto link) use this to apply [TextCanvas.underlined] only while hovered, matching the
     * "colored always, underlined on hover" link convention (jj-idea-iesq).
     */
    protected var isHoveredLinkCell = false

    override fun customizeCellRenderer(
        table: JTable,
        value: Any?,
        selected: Boolean,
        hasFocus: Boolean,
        row: Int,
        column: Int
    ) {
        // Check if this row is the working copy
        val model = table.model as? JujutsuLogTableModel
        val entry = model?.getEntry(row)
        isWorkingCopyRow = entry?.isWorkingCopy ?: false
        isMergeRow = (entry?.parentIds?.size ?: 0) > 1
        isSelectedRow = selected

        val hoverTable = table as? JujutsuLogTable
        isHoveredLinkCell =
            hoverTable != null &&
            hoverTable.hoveredLinkRow == row &&
            hoverTable.hoveredLinkCol == column

        // Uniform full-row hover highlight matching IDEA native Git Log.
        if (!selected && hoverTable != null && hoverTable.hoveredRow == row) {
            background = `in`.kkkev.jjidea.ui.log.logTableHoverBackground(table)
        }

        // ColoredTableCellRenderer.clear() (called by the platform before this method runs)
        // resets fragments/icon but not toolTipText, so a null value here (e.g. a pending log
        // entry's null author/date) would otherwise silently keep showing the *previous* row's
        // toolTipText - clear it up front and let render(), below, set a fresh one when there's a
        // real value.
        toolTipText = null

        @Suppress("UNCHECKED_CAST")
        (value as? T)?.let { render(it) }
    }

    abstract fun render(value: T)
}

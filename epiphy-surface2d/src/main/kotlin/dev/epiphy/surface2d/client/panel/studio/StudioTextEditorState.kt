// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import kotlin.math.max
import kotlin.math.min

/**
 * Studio 单行文本与数值直输编辑器无头状态机（零渲染与 GL 依赖，可直接由单元测试验证）。
 *
 * 支持特性：
 * - 左右光标移动、`Home` / `End` 跳转及 `Shift` 扩展选区；
 * - 全选（`Ctrl+A`）、复制（`Ctrl+C`）、剪切（`Ctrl+X`）、粘贴（`Ctrl+V`）与多步撤销（`Ctrl+Z`）；
 * - `Backspace` 与 `Delete` 对选区或单字符的原子删除，严格遵守 [maxLength] 长度上限。
 */
class StudioTextEditorState(
    initialText: String = "",
    initialMaxLength: Int = 256
) {

    private data class Snapshot(
        val text: String,
        val cursor: Int,
        val anchor: Int
    )

    var maxLength: Int = initialMaxLength.coerceAtLeast(1)
        private set

    var text: String = initialText.take(maxLength)
        private set

    var cursor: Int = text.length
        private set

    var selectionAnchor: Int = text.length
        private set

    private val undoStack = ArrayDeque<Snapshot>(32)

    val hasSelection: Boolean
        get() = cursor != selectionAnchor

    val selectionStart: Int
        get() = min(cursor, selectionAnchor)

    val selectionEnd: Int
        get() = max(cursor, selectionAnchor)

    fun reset(newText: String, newMaxLength: Int = maxLength, selectAllOnFocus: Boolean = false) {
        maxLength = newMaxLength.coerceAtLeast(1)
        val sanitized = newText.replace('\r', ' ').replace('\n', ' ').take(maxLength)
        text = sanitized
        undoStack.clear()
        if (selectAllOnFocus) {
            selectionAnchor = 0
            cursor = sanitized.length
        } else {
            cursor = sanitized.length
            selectionAnchor = cursor
        }
    }

    fun syncExternalTextIfChanged(externalText: String, newMaxLength: Int = maxLength) {
        maxLength = newMaxLength.coerceAtLeast(1)
        val sanitized = externalText.replace('\r', ' ').replace('\n', ' ').take(maxLength)
        if (sanitized != text) {
            text = sanitized
            cursor = cursor.coerceIn(0, text.length)
            selectionAnchor = cursor
        }
    }

    fun selectedText(): String =
        if (hasSelection) text.substring(selectionStart, selectionEnd) else ""

    fun selectAll() {
        selectionAnchor = 0
        cursor = text.length
    }

    fun moveLeft(extendSelection: Boolean) {
        if (!extendSelection && hasSelection) {
            cursor = selectionStart
            selectionAnchor = cursor
            return
        }
        cursor = (cursor - 1).coerceAtLeast(0)
        if (!extendSelection) {
            selectionAnchor = cursor
        }
    }

    fun moveRight(extendSelection: Boolean) {
        if (!extendSelection && hasSelection) {
            cursor = selectionEnd
            selectionAnchor = cursor
            return
        }
        cursor = (cursor + 1).coerceAtMost(text.length)
        if (!extendSelection) {
            selectionAnchor = cursor
        }
    }

    fun moveHome(extendSelection: Boolean) {
        cursor = 0
        if (!extendSelection) {
            selectionAnchor = 0
        }
    }

    fun moveEnd(extendSelection: Boolean) {
        cursor = text.length
        if (!extendSelection) {
            selectionAnchor = cursor
        }
    }

    fun insertText(
        rawInserted: String,
        charFilter: (Char) -> Boolean = { it >= ' ' && it != '\u007f' }
    ): Boolean {
        val filtered = buildString(rawInserted.length) {
            for (ch in rawInserted) {
                if (ch == '\r' || ch == '\n') {
                    append(' ')
                } else if (charFilter(ch)) {
                    append(ch)
                }
            }
        }
        if (filtered.isEmpty() && !hasSelection) return false

        val start = selectionStart
        val end = selectionEnd
        val remainingBudget = (maxLength - (text.length - (end - start))).coerceAtLeast(0)
        val accepted = filtered.take(remainingBudget)
        if (accepted.isEmpty() && start == end) return false

        pushUndoSnapshot()
        text = text.substring(0, start) + accepted + text.substring(end)
        cursor = (start + accepted.length).coerceIn(0, text.length)
        selectionAnchor = cursor
        return true
    }

    fun backspace(): Boolean {
        if (hasSelection) {
            return deleteSelectionInternal()
        }
        if (cursor <= 0) return false
        pushUndoSnapshot()
        val delIdx = cursor - 1
        text = text.removeRange(delIdx, cursor)
        cursor = delIdx
        selectionAnchor = cursor
        return true
    }

    fun deleteForward(): Boolean {
        if (hasSelection) {
            return deleteSelectionInternal()
        }
        if (cursor >= text.length) return false
        pushUndoSnapshot()
        text = text.removeRange(cursor, cursor + 1)
        selectionAnchor = cursor
        return true
    }

    fun copy(): String? = if (hasSelection) selectedText() else null

    fun cut(): String? {
        if (!hasSelection) return null
        val copied = selectedText()
        deleteSelectionInternal()
        return copied
    }

    fun undo(): Boolean {
        val prev = undoStack.removeLastOrNull() ?: return false
        text = prev.text.take(maxLength)
        cursor = prev.cursor.coerceIn(0, text.length)
        selectionAnchor = prev.anchor.coerceIn(0, text.length)
        return true
    }

    /**
     * 生成包含可见光标与选区标记的紧凑渲染切片，确保光标始终处于滚动可视窗口内。
     */
    fun buildVisibleDisplayText(measureWidth: (String) -> Int, maxPixelWidth: Int): String {
        val safeWidth = maxPixelWidth.coerceAtLeast(8)
        val decorated = if (hasSelection) {
            text.substring(0, selectionStart) + "[" + text.substring(selectionStart, selectionEnd) + "]" + text.substring(selectionEnd)
        } else {
            text.substring(0, cursor) + "|" + text.substring(cursor)
        }
        if (measureWidth(decorated) <= safeWidth) {
            return decorated
        }
        val caretPosInDecorated = if (hasSelection) selectionEnd + 1 else cursor
        var left = caretPosInDecorated.coerceIn(0, decorated.length)
        var right = (left + 1).coerceAtMost(decorated.length)
        while (left > 0 || right < decorated.length) {
            var expanded = false
            if (left > 0 && measureWidth(decorated.substring(left - 1, right)) <= safeWidth) {
                left--
                expanded = true
            }
            if (right < decorated.length && measureWidth(decorated.substring(left, right + 1)) <= safeWidth) {
                right++
                expanded = true
            }
            if (!expanded) break
        }
        return decorated.substring(left, right)
    }

    private fun deleteSelectionInternal(): Boolean {
        if (!hasSelection) return false
        val start = selectionStart
        val end = selectionEnd
        pushUndoSnapshot()
        text = text.removeRange(start, end)
        cursor = start
        selectionAnchor = start
        return true
    }

    private fun pushUndoSnapshot() {
        val snap = Snapshot(text, cursor, selectionAnchor)
        if (undoStack.lastOrNull() == snap) return
        if (undoStack.size >= 32) {
            undoStack.removeFirst()
        }
        undoStack.addLast(snap)
    }
}

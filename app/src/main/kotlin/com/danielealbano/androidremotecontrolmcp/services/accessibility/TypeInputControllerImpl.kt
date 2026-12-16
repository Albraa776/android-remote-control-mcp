package com.danielealbano.androidremotecontrolmcp.services.accessibility

import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import javax.inject.Inject

/**
 * Node-action based implementation of [TypeInputController] that works on every supported API level
 * (Android 9 / API 28 and newer).
 *
 * The upstream implementation delegated to `AccessibilityService.InputMethod` (API 33+). That API does not
 * exist on Android 9, so this implementation reads the focused editable node through the accessibility
 * tree and edits it with `ACTION_SET_TEXT` / `ACTION_SET_SELECTION`, which have existed since API 21/18.
 * The method contract (read-back verification, selection handling, password detection) is preserved.
 *
 * Some fields (for example Samsung's Settings search box) do not implement `ACTION_SET_SELECTION`. For them the
 * controller remembers the last requested selection for the current text as a virtual selection so insert,
 * delete and select-all still operate at the right position.
 */
class TypeInputControllerImpl
    @Inject
    constructor(
        private val accessibilityServiceProvider: AccessibilityServiceProvider,
    ) : TypeInputController {
        private data class FieldState(
            val text: String,
            val selectionStart: Int,
            val selectionEnd: Int,
        )

        @Volatile
        private var pendingText: String? = null

        @Volatile
        private var pendingStart: Int = -1

        @Volatile
        private var pendingEnd: Int = -1

        private inline fun <T> withFocusedNode(block: (AccessibilityNodeInfo?) -> T): T {
            val node = focusedEditableNode()
            return try {
                block(node)
            } finally {
                @Suppress("DEPRECATION")
                node?.recycle()
            }
        }

        private fun focusedEditableNode(): AccessibilityNodeInfo? {
            val service =
                accessibilityServiceProvider.getContext() as? android.accessibilityservice.AccessibilityService
                    ?: return null
            val focused = runCatching { service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            if (focused != null) {
                if (isEditableNode(focused)) return focused
                @Suppress("DEPRECATION")
                focused.recycle()
            }
            val root = runCatching { service.rootInActiveWindow }.getOrNull() ?: return null
            val found = findFocusedEditable(root, 0)
            if (found !== root) {
                @Suppress("DEPRECATION")
                root.recycle()
            }
            return found
        }

        private fun findFocusedEditable(
            node: AccessibilityNodeInfo,
            depth: Int,
        ): AccessibilityNodeInfo? {
            if (depth > MAX_TREE_SEARCH_DEPTH) return null
            if (node.isFocused && isEditableNode(node)) return node
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val found = findFocusedEditable(child, depth + 1)
                if (found != null) {
                    if (found !== child) {
                        @Suppress("DEPRECATION")
                        child.recycle()
                    }
                    return found
                }
                @Suppress("DEPRECATION")
                child.recycle()
            }
            return null
        }

        private fun isEditableNode(node: AccessibilityNodeInfo): Boolean =
            node.isEditable || node.className?.toString()?.contains("EditText") == true

        private fun rememberSelection(
            text: String,
            start: Int,
            end: Int,
        ) {
            pendingText = text
            pendingStart = start
            pendingEnd = end
        }

        private fun readState(node: AccessibilityNodeInfo): FieldState {
            val text = node.text?.toString().orEmpty()
            val length = text.length
            var start: Int
            var end: Int
            if (pendingText == text && pendingStart in 0..length && pendingEnd in 0..length) {
                start = pendingStart
                end = pendingEnd
            } else {
                start = node.textSelectionStart
                end = node.textSelectionEnd
                if (start < 0 || start > length || end < 0 || end > length) {
                    start = length
                    end = length
                }
            }
            if (start > end) {
                val swap = start
                start = end
                end = swap
            }
            return FieldState(text, start, end)
        }

        private fun setSelectionOnNode(
            node: AccessibilityNodeInfo,
            start: Int,
            end: Int,
        ): Boolean {
            val arguments =
                Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
                }
            return runCatching {
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, arguments)
            }.getOrDefault(false)
        }

        private fun applyText(
            node: AccessibilityNodeInfo,
            newText: String,
            cursor: Int,
        ): Boolean {
            val arguments =
                Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        newText,
                    )
                }
            val applied = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
            if (applied) {
                val position = cursor.coerceIn(0, newText.length)
                setSelectionOnNode(node, position, position)
                rememberSelection(newText, position, position)
            }
            return applied
        }

        override fun isReady(): Boolean = withFocusedNode { it != null }

        override fun commitText(
            text: CharSequence,
            newCursorPosition: Int,
        ): Boolean =
            withFocusedNode { node ->
                if (node == null) return@withFocusedNode false
                val state = readState(node)
                val start = state.selectionStart.coerceIn(0, state.text.length)
                val end = state.selectionEnd.coerceIn(start, state.text.length)
                val newText = state.text.substring(0, start) + text + state.text.substring(end)
                val cursor = (start + text.length + (newCursorPosition - 1)).coerceIn(0, newText.length)
                applyText(node, newText, cursor)
            }

        override fun setSelection(
            start: Int,
            end: Int,
        ): Boolean =
            withFocusedNode { node ->
                if (node == null) return@withFocusedNode false
                val text = node.text?.toString().orEmpty()
                val length = text.length
                val clampedStart = start.coerceIn(0, length)
                val clampedEnd = end.coerceIn(0, length)
                setSelectionOnNode(node, clampedStart, clampedEnd)
                // Also remembered as a virtual selection for fields that do not implement ACTION_SET_SELECTION.
                rememberSelection(text, clampedStart, clampedEnd)
                true
            }

        override fun getSurroundingText(
            beforeLength: Int,
            afterLength: Int,
            flags: Int,
        ): SurroundingTextData? =
            withFocusedNode { node ->
                if (node == null) return@withFocusedNode null
                val state = readState(node)
                val length = state.text.length
                val before = beforeLength.coerceAtLeast(0)
                val after = afterLength.coerceAtLeast(0)
                val windowStart = (state.selectionStart - before).coerceAtLeast(0)
                val windowEnd = (state.selectionEnd + after).coerceAtMost(length)
                if (windowStart > windowEnd) {
                    return@withFocusedNode SurroundingTextData("", 0, 0, windowStart)
                }
                SurroundingTextData(
                    text = state.text.substring(windowStart, windowEnd),
                    selectionStart = state.selectionStart - windowStart,
                    selectionEnd = state.selectionEnd - windowStart,
                    offset = windowStart,
                )
            }

        override fun performContextMenuAction(id: Int): Boolean =
            withFocusedNode { node ->
                if (node == null) return@withFocusedNode false
                if (id == android.R.id.selectAll) {
                    val text = node.text?.toString().orEmpty()
                    setSelectionOnNode(node, 0, text.length)
                    rememberSelection(text, 0, text.length)
                    true
                } else {
                    false
                }
            }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action != KeyEvent.ACTION_DOWN) return true
            return when (event.keyCode) {
                KeyEvent.KEYCODE_DEL -> deleteSurroundingText(1, 0)
                KeyEvent.KEYCODE_FORWARD_DEL -> deleteSurroundingText(0, 1)
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> commitText("\n", 1)
                else -> false
            }
        }

        override fun deleteSurroundingText(
            beforeLength: Int,
            afterLength: Int,
        ): Boolean =
            withFocusedNode { node ->
                if (node == null) return@withFocusedNode false
                val state = readState(node)
                val length = state.text.length
                val start: Int
                val end: Int
                if (state.selectionEnd > state.selectionStart) {
                    start = state.selectionStart
                    end = state.selectionEnd
                } else {
                    start = (state.selectionStart - beforeLength).coerceAtLeast(0)
                    end = (state.selectionEnd + afterLength).coerceAtMost(length)
                }
                if (start >= end) return@withFocusedNode true
                val newText = state.text.removeRange(start, end)
                applyText(node, newText, start)
            }

        override fun isPasswordInput(): Boolean = withFocusedNode { it?.isPassword == true }

        companion object {
            private const val MAX_TREE_SEARCH_DEPTH = 60
        }
    }

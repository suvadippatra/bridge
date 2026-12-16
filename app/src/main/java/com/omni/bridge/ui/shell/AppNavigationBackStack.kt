package com.omni.bridge.ui.shell

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Unified desktop & mobile back-navigation stack so the clickable top-left `[← Back]` button,
 * hardware mouse `MotionEvent.BUTTON_BACK`, keyboard `Esc` / `Alt+Left`, and Android system Back
 * all pop the exact same route history cleanly.
 */
data class AppNavEntry(
    val sectionId: String,
    val label: String,
    val detailKey: String? = null
)

class AppNavigationBackStack(
    initialEntry: AppNavEntry = AppNavEntry(sectionId = "MESSAGES", label = "Messages")
) {
    private val stack = ArrayDeque<AppNavEntry>().apply { addLast(initialEntry) }
    private val _entries = MutableStateFlow<List<AppNavEntry>>(stack.toList())
    val entries: StateFlow<List<AppNavEntry>> = _entries.asStateFlow()

    val current: AppNavEntry get() = stack.last()
    val canGoBack: Boolean get() = stack.size > 1

    fun breadcrumbText(): String {
        if (stack.isEmpty()) return "Bridge"
        return stack.takeLast(3).joinToString(" › ") { it.label }
    }

    /**
     * Switches top-level section while keeping a single navigable previous section on the stack
     * so clicking `[← Back]` or mouse Side-Back returns to the previously viewed section.
     */
    fun switchSection(sectionId: String, label: String) {
        val top = stack.lastOrNull()
        if (top != null && top.sectionId == sectionId && top.detailKey == null) return
        val next = AppNavEntry(sectionId = sectionId, label = label, detailKey = null)
        // Collapse any detail entries of the current section, keep at most 6 history entries
        while (stack.size > 1 && stack.last().detailKey != null) {
            stack.removeLast()
        }
        if (stack.lastOrNull()?.sectionId != sectionId) {
            stack.addLast(next)
            while (stack.size > 6) {
                stack.removeFirst()
            }
        }
        publish()
    }

    /**
     * Pushes a detail screen (e.g., an SMS conversation, a nested remote folder, or live file viewer).
     */
    fun pushDetail(sectionId: String, label: String, detailKey: String) {
        val top = stack.lastOrNull()
        if (top != null && top.sectionId == sectionId && top.detailKey == detailKey) return
        stack.addLast(AppNavEntry(sectionId = sectionId, label = label, detailKey = detailKey))
        while (stack.size > 12) {
            stack.removeFirst()
        }
        publish()
    }

    /**
     * Pops the current entry if possible and returns the popped entry, or null if at root.
     */
    fun pop(): AppNavEntry? {
        if (stack.size <= 1) return null
        val popped = stack.removeLast()
        publish()
        return popped
    }

    fun clearTo(entry: AppNavEntry) {
        stack.clear()
        stack.addLast(entry)
        publish()
    }

    private fun publish() {
        _entries.value = stack.toList()
    }
}

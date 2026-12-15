package com.dayforge.domain.service

import com.dayforge.data.local.LocalDataSession
import androidx.annotation.MainThread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Presentation only. A live editor can defer an already recoverable goal to its named Stop entry. */
internal object ForegroundMetricEditors {
    private class Editor(val session: LocalDataSession, val isFocusedWindow: () -> Boolean)
    private val editors = mutableSetOf<Editor>()

    @MainThread
    fun register(session: LocalDataSession, isFocusedWindow: () -> Boolean): AutoCloseable {
        val editor = Editor(session, isFocusedWindow)
        editors.add(editor)
        return AutoCloseable { editors.remove(editor) }
    }

    suspend fun launchUnlessEditing(session: LocalDataSession, canReopen: suspend () -> Boolean, launch: () -> Unit) {
        withContext(Dispatchers.Main.immediate) {
            fun editing() = editors.any { it.session == session && it.isFocusedWindow() }
            // The receipt read can suspend. Sample the actual window again in the same main turn as launch.
            if (editing() && canReopen() && editing()) return@withContext
            launch()
        }
    }
}

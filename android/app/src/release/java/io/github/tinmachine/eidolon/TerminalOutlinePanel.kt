package io.github.tinmachine.eidolon

import android.content.Context
import android.content.Intent
import com.meta.spatial.core.Pose
import com.meta.spatial.toolkit.PanelRegistration

@Suppress("UNUSED_PARAMETER")
internal class TerminalOutlinePanel(context: Context, viewer: () -> Pose?, focused: () -> Boolean) {
    val registrations = emptyList<PanelRegistration>()
    fun accept(intent: Intent?) = Unit
    fun show() = Unit
    fun setVisible(value: Boolean) = Unit
    fun close() = Unit
}

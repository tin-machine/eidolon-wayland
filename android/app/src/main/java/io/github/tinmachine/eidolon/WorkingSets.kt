package io.github.tinmachine.eidolon

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import org.json.JSONObject

internal enum class WorkingSet(val label: String) {
    Work("作業"), Monitor("監視"),
}

// Window IDs belong to a runtime and a transport session. Scene recreation and
// replacement surfaces change the render key without changing this identity.
internal data class WorkingWindow(val runtime: Long, val session: String, val window: String) {
    companion object {
        fun from(runtime: Long, target: JSONObject) =
            WorkingWindow(runtime, target.getString("session"), target.getString("window"))
    }
}

internal data class WorkingWindowRow(val key: WorkingWindow, val label: String)

internal data class WorkingSets(
    val active: WorkingSet = WorkingSet.Work,
    val assignments: Map<WorkingWindow, WorkingSet> = emptyMap(),
) {
    fun visible(window: WorkingWindow): Boolean = (assignments[window] ?: WorkingSet.Work) == active

    fun assign(window: WorkingWindow, set: WorkingSet): WorkingSets =
        copy(assignments = if (set == WorkingSet.Work) assignments - window else assignments + (window to set))
}

@Composable
internal fun WorkingSetControls() {
    val sets = NativeSessionHost.workingSets.value
    val windows = NativeSessionHost.workingSetWindows.value
    Text("作業セット", color = Color.White)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (set in WorkingSet.entries) FilterChip(
            selected = sets.active == set,
            onClick = { NativeSessionHost.changeWorkingSet(set) },
            label = { Text(set.label) },
        )
    }
    for (window in windows) {
        val set = sets.assignments[window.key] ?: WorkingSet.Work
        val other = if (set == WorkingSet.Work) WorkingSet.Monitor else WorkingSet.Work
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(window.label + " · " + set.label, color = Color.White)
            TextButton(onClick = { NativeSessionHost.changeWorkingSet(other, window.key) }) { Text(other.label + "に移す") }
        }
    }
    NativeSessionHost.workingSetMessage.value?.let { Text(it, color = Color(0xFFFFD59E)) }
}

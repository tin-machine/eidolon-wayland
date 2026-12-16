package io.github.tinmachine.eidolon

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.icu.text.BreakIterator
import android.text.Selection
import android.text.Spannable
import android.widget.TextView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

internal class TerminalHistoryText(context: Context) : TextView(context) {
    init {
        setTextIsSelectable(true)
        isVerticalScrollBarEnabled = true
        typeface = Typeface.MONOSPACE
        textSize = 16f
        setTextColor(android.graphics.Color.WHITE)
        setBackgroundColor(android.graphics.Color.rgb(30, 34, 40))
        contentDescription = "端末の履歴本文"
    }

    private var installed: String? = null
    private var query = ""

    fun install(value: String) {
        if (installed === value) return
        installed = value
        query = ""
        setText(value, BufferType.SPANNABLE)
        post { if (installed === value) bringPointIntoView(value.length) }
    }

    fun findMatch(needle: String, forward: Boolean): Boolean {
        val value = installed ?: return false
        val span = text as? Spannable ?: return false
        if (needle.isEmpty()) return false
        val start =
            if (query != needle || selectionStart < 0) {
                if (forward) 0 else value.length
            } else if (forward) selectionEnd else selectionStart - 1
        query = needle
        val pos =
            if (forward) {
                value.indexOf(needle, start, true).takeIf { it >= 0 }
                    ?: value.indexOf(needle, ignoreCase = true)
            } else {
                value.lastIndexOf(needle, start, true).takeIf { it >= 0 }
                    ?: value.lastIndexOf(needle, ignoreCase = true)
            }
        if (pos < 0) return false
        requestFocus()
        Selection.setSelection(span, pos, pos + needle.length)
        bringPointIntoView(pos)
        return true
    }

    fun copySelection(): Boolean {
        val value = installed ?: return false
        val a = minOf(selectionStart, selectionEnd)
        val b = maxOf(selectionStart, selectionEnd)
        if (a < 0 || a == b || b > value.length) return false
        val breaks = BreakIterator.getCharacterInstance().apply { setText(value) }
        val start = if (breaks.isBoundary(a)) a else breaks.preceding(a)
        val end = if (breaks.isBoundary(b)) b else breaks.following(b)
        context
            .getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("Eidolon", value.substring(start, end)))
        return true
    }
}

@Composable
internal fun TerminalHistory(value: String?, refresh: () -> Unit, paste: () -> Unit, activate: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var result by remember { mutableStateOf("") }
    var view by remember { mutableStateOf<TerminalHistoryText?>(null) }
    Column(Modifier.fillMaxSize().pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            activate()
        }
    }.background(Color(0xff25292e)).padding(6.dp)) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            OutlinedTextField(
                query,
                {
                    query = it
                    result = ""
                },
                Modifier.weight(1f),
                label = { Text("履歴を検索") },
                singleLine = true,
            )
            for ((label, forward) in listOf("前へ" to false, "次へ" to true)) {
                TextButton(
                    enabled = query.isNotEmpty(),
                    onClick = {
                        result = if (view?.findMatch(query, forward) == true) "" else "見つかりません"
                    },
                ) {
                    Text(label)
                }
            }
        }
        Row {
            TextButton(
                onClick = {
                    result = if (view?.copySelection() == true) "コピーしました" else "範囲を選択してください"
                }
            ) {
                Text("コピー")
            }
            TextButton(onClick = paste) { Text("貼り付け") }
            TextButton(
                onClick = {
                    refresh()
                    result = ""
                }
            ) {
                Text("履歴を更新")
            }
            Text(result, color = Color.White)
        }
        if (value == null) Text("読み込み中", color = Color.White)
        else
            AndroidView(
                factory = { TerminalHistoryText(it).also { t -> view = t } },
                update = { it.install(value) },
                modifier = Modifier.fillMaxSize(),
            )
    }
}

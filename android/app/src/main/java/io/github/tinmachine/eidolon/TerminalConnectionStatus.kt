package io.github.tinmachine.eidolon

internal data class TerminalConnectionStatus(
    val label: String,
    val reason: String? = null,
    val reconnect: Boolean = false,
    val shellExited: Boolean = false,
) {
    companion object {
        val Opening = TerminalConnectionStatus("接続中")
        val Ready = TerminalConnectionStatus("接続済み")
        val OpenTimeout = openTimeout("Termux")
        fun openTimeout(host: String) = TerminalConnectionStatus("接続できません", "${host} の端末接続を準備できませんでした（時間切れ）", reconnect = true)

        fun fromWire(code: String, host: String = "Termux"): TerminalConnectionStatus {
            if (code == "ready") return Ready
            if (code == "opening") return Opening
            if (code.startsWith("exit ")) {
                val exit = code.removePrefix("exit ").toUIntOrNull()
                if (exit != null) return TerminalConnectionStatus("終了 $exit", reconnect = true, shellExited = true)
            }
            val reason = when (code) {
                "channel_open_failed" -> "SSH チャネルを開けませんでした"
                "channel_rejected" -> "接続先が SSH チャネルを拒否しました"
                "channel_open_timeout" -> "SSH チャネルの開始が時間切れになりました"
                "setup_timeout" -> "端末またはシェルの開始応答が時間切れになりました"
                "pty_rejected" -> "接続先が仮想端末の割り当てを拒否しました"
                "shell_rejected" -> "接続先がシェルの起動を拒否しました"
                "disconnected" -> "${host} との SSH セッションが終了しました"
                "missing_exit_status" -> "シェルの終了コードを受け取る前に SSH チャネルが閉じました"
                "exit_signal" -> "シェルがシグナルで終了しました"
                "channel_failure" -> "SSH チャネルからエラー応答を受け取りました"
                "write_failed" -> "SSH チャネルに入力またはサイズ変更を送れませんでした"
                "output_queue_full" -> "端末の送信バッファが上限に達しました"
                else -> "端末接続でエラーが発生しました（原因不明）"
            }
            return TerminalConnectionStatus("接続終了", reason, reconnect = true)
        }
    }
}

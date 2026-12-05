package io.github.tinmachine.eidolon

import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

class TermuxStartDiagnosticTest {
    private val started = 1795902626000L
    private val stopped = 1795902329933L
    private fun message(code: Int?, stdout: String? = null, since: Long = 0) =
        TermuxStartDiagnostic.describe(code, stdout, started, since, ZoneOffset.ofHours(9))

    @Test fun reportsSeparateTimesAndStages() {
        val result = message(13, "eidolon-termux-exit-v1 $stopped 3\n")
        assertTrue(result.contains("11/29 06:50:26 の起動要求"))
        assertTrue(result.contains("SSH サービスの起動を確認できません"))
        assertTrue(result.contains("前回終了（11/29 06:45:29）"))
        assertTrue(result.contains("空きメモリ不足"))
    }

    @Test fun legacyHelperStillIdentifiesEachFailedStep() {
        for ((code, part) in mapOf(10 to "設定ファイル", 11 to "設定検査", 12 to "サービス監視", 13 to "SSH サービスの起動")) {
            assertTrue(message(code).contains(part))
        }
        assertTrue(message(1).contains("終了コード 1"))
        assertTrue(message(null).contains("終了コードを取得できません"))
    }

    @Test fun ignoresUnrelatedOrUntrustedOutput() {
        val expected = message(13)
        val known = "eidolon-termux-exit-v1 $stopped 3"
        for (raw in listOf("", "private", "$known\nunrelated", "unrelated\n$known",
                known.repeat(4), "eidolon-termux-exit-v1 ${started + 1} 3",
                "eidolon-termux-exit-v1 $stopped 2", "eidolon-termux-exit-v1 $stopped 99")) {
            assertEquals(expected, message(13, raw))
        }
        assertEquals(expected, message(13, known, since = stopped))
        assertEquals(expected, message(13, known, since = started))
    }
}

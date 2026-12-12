package io.github.tinmachine.eidolon

import java.io.IOException

internal data class QuestChildProcessUsage(val active: Int, val limit: Int) {
    val remainingArc: Float get() = remainingHudArc(limit.toDouble() - active, limit.toDouble())
}

internal object QuestChildProcesses {
    private val limitLine = Regex("""max_phantom_processes=(\d+)""")
    private val recordLine = Regex("""proc #\d+: PhantomProcessRecord .*""")

    fun read(): QuestChildProcessUsage? {
        val limit = activityDump("settings", ::parseLimit) ?: return null
        val active = activityDump("processes", ::parseActiveCount) ?: return null
        return QuestChildProcessUsage(active, limit)
    }

    fun parseLimit(lines: Sequence<String>): Int? {
        var limit: Int? = null
        for (line in lines) {
            if (dumpInterrupted(line)) return null
            limitLine.matchEntire(line.trim())?.let { limit = it.groupValues[1].toIntOrNull() }
        }
        return limit
    }

    fun parseActiveCount(lines: Sequence<String>): Int? {
        var sawHeader = false
        var sectionIndent: Int? = null
        var count = 0
        for (line in lines) {
            if (dumpInterrupted(line)) return null
            val text = line.trimStart()
            if (text.isEmpty()) continue
            val indent = line.length - text.length
            if (sectionIndent?.let { indent <= it } == true) sectionIndent = null
            when {
                text == "ACTIVITY MANAGER RUNNING PROCESSES (dumpsys activity processes)" -> sawHeader = true
                text == "All Active App Child Processes:" -> sectionIndent = indent
                sectionIndent != null && recordLine.matches(text) -> count++
            }
        }
        // ActivityManager omits the child-process section when its list is empty.
        return count.takeIf { sawHeader }
    }

    private fun dumpInterrupted(line: String): Boolean =
        line.startsWith("Permission Denial:") ||
            (line.startsWith("*** SERVICE ") && ("DUMP TIMEOUT" in line || "DUMP ABORTED" in line))

    private fun <T> activityDump(section: String, parse: (Sequence<String>) -> T?): T? {
        val process = try {
            ProcessBuilder("/system/bin/dumpsys", "-t", "2", "activity", section)
                .redirectErrorStream(true)
                .start()
        } catch (_: IOException) {
            return null
        }
        return try {
            val reading = process.inputStream.bufferedReader().useLines(parse)
            reading.takeIf { process.waitFor() == 0 }
        } catch (_: IOException) {
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } finally {
            process.destroyForcibly()
        }
    }
}

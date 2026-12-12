package io.github.tinmachine.eidolon

import java.io.IOException

internal data class QuestTemperatures(val cpu: Double? = null, val gpu: Double? = null, val battery: Double? = null) {
    companion object {
        private val sensor = Regex("""Temperature\{mValue=([^,]+), mType=(\d+), mName=([^,]+),.*""")

        fun parse(lines: Sequence<String>): QuestTemperatures {
            var current = false
            var cpu: Double? = null
            var gpu: Double? = null
            var battery: Double? = null
            for (line in lines) {
                if (line.startsWith("*** SERVICE") || line.startsWith("Permission Denial")) return QuestTemperatures()
                if (line.isNotBlank() && !line.first().isWhitespace()) {
                    current = line.trim() == "Current temperatures from HAL:"
                    continue
                }
                if (!current) continue
                val match = sensor.matchEntire(line.trim()) ?: continue
                val temp = match.groupValues[1].toDoubleOrNull()?.takeIf(Double::isFinite) ?: continue
                when (match.groupValues[2]) {
                    "0" -> cpu = maxOf(cpu ?: temp, temp)
                    "1" -> gpu = maxOf(gpu ?: temp, temp)
                    "2" -> if (match.groupValues[3] == "battery") battery = temp
                }
            }
            return QuestTemperatures(cpu, gpu, battery)
        }

        fun read(): QuestTemperatures {
            val empty = QuestTemperatures()
            val process = try {
                ProcessBuilder("/system/bin/dumpsys", "-t", "2", "thermalservice").redirectErrorStream(true).start()
            } catch (_: IOException) { return empty }
            return try {
                val sample = process.inputStream.bufferedReader().useLines(::parse)
                if (process.waitFor() == 0) sample else empty
            } catch (_: IOException) { empty }
            catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                empty
            } finally { process.destroyForcibly() }
        }
    }
}

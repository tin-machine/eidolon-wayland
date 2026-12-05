package io.github.tinmachine.eidolon

import org.json.JSONObject

/** A configure, its committed image, and the SDK geometry receipt are separate steps. */
internal class TwoHandResizeCommit(
    private val initial: TwoHandWindowResize.Window,
    private val logicalRequest: String,
    private val baselineFrame: Long,
    private val deadline: Long,
) {
    companion object {
        fun timeoutMs(size: TwoHandWindowResize.Size): Long =
            if (size.width.toLong() * size.height > 2048L * 2048) 25_000 else 8_000
    }

    sealed interface Step {
        data object Wait : Step
        data object Cancel : Step
        data class SetGeometry(val size: WindowPhysicalSize) : Step
        data object Complete : Step
    }

    private var matchingRequestSeen = false
    private var physicalRequest: String? = null
    var currentTarget = initial.key
        private set

    fun expired(now: Long): Boolean = now >= deadline

    fun followReplacement(key: InputWindowKey, oldReleased: Boolean): Boolean {
        if (!oldReleased || currentTarget != initial.key || physicalRequest != null ||
            !initial.key.sameWindow(key) || (key.generation.toLongOrNull() ?: 0L) <=
                (initial.key.generation.toLongOrNull() ?: Long.MAX_VALUE)) return false
        currentTarget = key
        return true
    }

    fun geometrySubmitted(request: String) {
        check(physicalRequest == null)
        physicalRequest = request
    }

    fun observe(now: Long, key: InputWindowKey, window: JSONObject?, rendered: JSONObject?): Step {
        if (expired(now) || key != currentTarget || window?.optString("life") != "Mapped") return Step.Cancel
        val resize = window.optJSONObject("resize") ?: return Step.Cancel
        val owner = resize.optJSONObject("request")
        if (owner?.optString("request_id") != logicalRequest) {
            return if (matchingRequestSeen) Step.Cancel else Step.Wait
        }
        val target = owner.optJSONObject("target") ?: return Step.Cancel
        if (InputWindowKey(key.runtime, target.optString("session"), target.optString("window"),
                target.optString("scene"), target.optString("generation")) != initial.key) return Step.Cancel
        matchingRequestSeen = true
        val phase = resize.optString("phase")
        if (phase == "timed_out" || !resize.isNull("error")) return Step.Cancel
        if (phase != "applied" && phase != "adjusted") return Step.Wait
        val receipt = resize.optJSONObject("request_commit") ?: return Step.Wait
        if (receipt.opt("serial") !is Number) return Step.Wait
        val logical = window.optJSONObject("logical_size") ?: return Step.Wait
        val width = logical.optInt("width")
        val height = logical.optInt("height")
        val frame = window.optString("frame").toLongOrNull() ?: return Step.Wait
        val displayed = rendered?.optString("content_frame")?.toLongOrNull() ?: return Step.Wait
        if (frame <= baselineFrame || displayed < frame ||
            !sameSize(receipt.optJSONObject("size"), width, height) ||
            !sameSize(rendered.optJSONObject("content_size"), width, height)) return Step.Wait

        val size = initial.size
        val physical = WindowPhysicalSize(size.physical.width * (width.toFloat() / size.width),
            size.physical.height * (height.toFloat() / size.height))
        if (width <= 0 || height <= 0 || !physical.valid()) return Step.Cancel
        val request = physicalRequest ?: return Step.SetGeometry(physical)
        val sizing = window.optJSONObject("sizing") ?: return Step.Wait
        if (sizing.optString("size_command") != request) return Step.Wait
        val applied = sizing.optJSONObject("applied_physical_size_m") ?: return Step.Wait
        val measured = WindowPhysicalSize(applied.optDouble("width_m").toFloat(), applied.optDouble("height_m").toFloat())
        return if (physical.near(measured)) Step.Complete else Step.Wait
    }

    private fun sameSize(value: JSONObject?, width: Int, height: Int): Boolean =
        value?.optInt("width") == width && value.optInt("height") == height
}

package io.github.tinmachine.eidolon

import android.content.Context
import org.json.JSONObject

/** JNI入口。未実装の入口は呼ばず、版整合が取れた時だけnative readyとする。 */
object NativeBridge {
    const val ACCEPTED = 0
    const val STALE = 1
    const val BUSY = 2
    const val INVALID_ARGUMENT = 3
    const val NOT_READY = 4
    const val FAILED = 5
    @JvmStatic external fun nativeAnchorScope(instance: Long, procAddr: Long): Boolean
    @JvmStatic external fun nativeAnchorStep(
        instance: Long, session: Long, procAddr: Long, owner: String, command: String, uuid: String, poseJson: String,
    ): String
    @JvmStatic external fun nativeAnchorRequiredExtensions(application: Context): String
    @JvmStatic external fun nativeSampleHands(instance: Long, session: Long, procAddr: Long,
        unobstructed: Boolean, output: FloatArray): Boolean
    @JvmStatic external fun nativeCloseHands(instance: Long, session: Long)
    @JvmStatic external fun nativeBuildInfo(): String
    @JvmStatic external fun nativeCreate(configJson: String): Long
    /** 正のハンドル、または負のStatusコード。 */
    @JvmStatic external fun nativeCreateCompanion(primary: Long, slot: Int): Long
    @JvmStatic external fun nativeCreateLinuxHost(primary: Long, slot: Int, profile: String, systemd: String): Long
    @JvmStatic external fun nativeCreateTermux(primary: Long, slot: Int): Long
    @JvmStatic external fun nativeCommand(handle: Long, commandJson: String): Int
    @JvmStatic external fun nativeLinuxEnrollment(request: String, secret: ByteArray): String
    @JvmStatic external fun nativeGenerateIdentity(): ByteArray
    @JvmStatic external fun nativePublicKey(privateKey: ByteArray): String
    /** captureした接続owner用。返り値を通常diagnostics/logへ保存しない。 */
    @JvmStatic external fun nativeCredentialScope(handle: Long): String
    @JvmStatic external fun nativeProvideCredentialFor(handle: Long, session: Long, requestId: Long, binding: String, privateKey: ByteArray): Int
    @JvmStatic external fun nativeProvideCredential(handle: Long, session: Long, requestId: Long, privateKey: ByteArray): Int
    @JvmStatic external fun nativeAttachSurface(handle: Long, session: Long, window: Long, scene: Long, generation: Long,
        surface: android.view.Surface, widthPx: Int, heightPx: Int): Int
    @JvmStatic external fun nativeAttachWindowSurface(handle: Long, session: Long, window: Long, scene: Long, generation: Long,
        surface: android.view.Surface, widthPx: Int, heightPx: Int): Int
    @JvmStatic external fun nativeWaitForUiChange(previous: Long): Long
    @JvmStatic external fun nativePoll(handle: Long, maxEvents: Int): String
    @JvmStatic external fun nativeSnapshot(handle: Long): String
    @JvmStatic external fun nativeUiSnapshot(handle: Long, panel: Boolean): String
    @JvmStatic external fun nativeCandidateOverflow(handle: Long, revision: Long): ByteArray?
    @JvmStatic external fun nativeCatalogUi(handle: Long): String
    /** 本文を含むUI専用。DiagnosticsStore・logへ渡さない。 */
    @JvmStatic external fun nativeTerminalSetFont(slot: Int, path: String): Int
    @JvmStatic external fun nativeTerminalGlyph(slot: Int, code: Int, size: Int): ByteArray?
    @JvmStatic external fun nativePtyOpen(source: Long, linux: Boolean, cols: Int, rows: Int, width: Int, height: Int): Long
    @JvmStatic external fun nativePtyImage(id: Long, index: Int): ByteArray?
    @JvmStatic external fun nativePtyPoll(id: Long): String?
    @JvmStatic external fun nativePtyResize(id: Long, cols: Int, rows: Int, width: Int, height: Int): Int
    @JvmStatic external fun nativePtyKey(id: Long, code: Int, mods: Int): Int
    @JvmStatic external fun nativePtyText(id: Long, text: String, paste: Int): Int
    @JvmStatic external fun nativePtyHistory(id: Long): String?
    @JvmStatic external fun nativePtyClose(id: Long)
    @JvmStatic external fun nativeTerminalImeSocket(source: Long): Int
    @JvmStatic external fun nativeRouteTermuxIme(handle: Long, source: Long, session: Long, window: Long, token: Long, epoch: Long): Int
    @JvmStatic external fun nativeImeUi(handle: Long): String
    @JvmStatic external fun nativeClipboardUi(handle: Long, command: String): String
    @JvmStatic external fun nativeRequestStop(handle: Long): Int
    @JvmStatic external fun nativeDestroy(handle: Long): Int

    data class Status(val ready: Boolean, val info: String?, val error: String?)

    val status: Status by lazy {
        try {
            System.loadLibrary("eidolon_native")
            val info = nativeBuildInfo()
            val actual = JSONObject(info)
            val expected = JSONObject(BuildConfig.NATIVE_BUILD_INFO_JSON)
            check(actual.keys().asSequence().toSet() == expected.keys().asSequence().toSet())
            expected.keys().forEach { key -> check(actual.get(key) == expected.get(key)) { "Native identity mismatch: $key" } }
            check(actual.getInt("schema") == 1 && actual.getInt("apk_version_code") == BuildConfig.VERSION_CODE)
            Status(true, info, null)
        } catch (error: Exception) {
            Status(false, null, error.javaClass.simpleName)
        } catch (error: LinkageError) {
            Status(false, null, error.javaClass.simpleName)
        }
    }
}

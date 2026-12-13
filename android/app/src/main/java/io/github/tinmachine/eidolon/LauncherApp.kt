package io.github.tinmachine.eidolon

internal enum class FootBackground(val wire: String, val label: String) {
    Default("default", "既定背景を透明にして開く"),
    Matching("matching", "同じ背景色も透明にして開く"),
    All("all", "すべてのセル背景を透明にして開く"),
    Translucent("translucent", "既定背景を半透明で開く（40% 不透明）"),
}

/** The selected identity and its last displayed metadata. No runtime or catalog revision is retained. */
internal class LauncherTarget(
    val ref: AppRef, val source: LauncherSource, val hostLabel: String, val fallback: LauncherEntry,
    val termuxBinding: String? = null, val catalogPath: String? = null, val footBackground: FootBackground? = null,
) {
    fun matches(entry: LauncherEntry): Boolean =
        (fallback.desktopId == null) == (entry.desktopId == null) &&
            when (ref) {
                is AppRef.BuiltIn -> entry.id == ref.route
                is AppRef.Hosted -> (entry.desktopId ?: entry.id) == ref.app
            }

    companion object {
        fun from(source: LauncherSource, state: LauncherUi, entry: LauncherEntry, background: FootBackground? = null) =
            LauncherTarget(AppRef.forEntry(source, entry), source, hostName(source), entry,
                if (source == LauncherSource.TERMUX) NativeSessionHost.connectionUi.value.savedToken else null,
                state.path.takeIf { source == LauncherSource.TERMUX }, background)
    }
}

internal class ResolvedLauncherApp(
    val target: LauncherTarget, val source: LauncherSource, val state: LauncherUi,
    val entry: LauncherEntry, val host: String, val refusal: String?, val needsConnection: Boolean = false,
) {
    val title get() = "${entry.label} · $host"
    val connection = (target.ref as? AppRef.Hosted)?.connection ?: LauncherSource.EIDOLON.profile
    val key by lazy { launcherAppKey(source, state, entry, connection) }
    fun runState(): LauncherRunState? = if (target.ref is AppRef.BuiltIn && NativeSessionHost.settingIsVisible(target.ref.route))
        LauncherRunState.Running else NativeSessionHost.appFailures.runState(key)
}

/** Cached entries can supply artwork while offline. Only the current host's live list authorizes opening. */
internal fun LauncherTarget.resolve(
    current: LauncherSource?, connection: String?, hostName: String?, state: LauncherUi,
    cached: List<LauncherEntry>, binding: String?, capacity: LauncherCapacity,
): ResolvedLauncherApp {
    val sameHost = current != null && when (ref) {
        is AppRef.BuiltIn -> current == LauncherSource.EIDOLON
        is AppRef.Hosted -> current.profile == source.profile && connection == ref.connection
    } && (termuxBinding == null || termuxBinding.isNotEmpty() && termuxBinding == binding)
    val sameCatalog = sameHost && (catalogPath == null || catalogPath == state.path)
    val live = if (sameCatalog) state.entries.singleOrNull(::matches) else null
    val entry = live ?: cached.takeIf { sameCatalog && !state.catalogComplete }?.singleOrNull(::matches) ?: fallback
    val host = if (sameHost) hostName ?: hostLabel else hostLabel
    val reason = when {
        !sameHost -> "$host 未接続"
        state.recoveryWait != null -> state.recoveryWait
        current != null && !current.linux && current != LauncherSource.TERMUX && current != LauncherSource.EIDOLON ->
            launchUnavailableReason(entry.error) ?: state.message
        state.menuRefreshFailed -> "$host のアプリ一覧を確認できません"
        !state.connected -> "$host 未接続"
        !sameCatalog -> "$host の登録ファイルが変更されています"
        state.menuRefreshing -> "$host のアプリ一覧を更新しています"
        live == null && !state.catalogComplete -> "$host のアプリ一覧を確認できません"
        live == null -> "$host で対象のアプリが見つかりません"
        !live.available -> launchUnavailableReason(live.error) ?: live.error?.let(LauncherMessages::error) ?: "このアプリは起動できません"
        state.busy -> "$host で別の操作を実行中です"
        else -> capacity.refusal(current)
    }
    val reconnect = sameHost && ref is AppRef.Hosted && (source.linux || source == LauncherSource.TERMUX) &&
        state.recoveryWait == null && (!state.connected || sameCatalog &&
            (state.menuRefreshFailed || state.menuRefreshing || !state.catalogComplete && live == null))
    return ResolvedLauncherApp(this, current ?: source, state, entry, host, reason, reconnect)
}

/** Re-read the same target on every press, including a retry from a failure dialog. */
internal fun openResolvedLauncherApp(
    target: LauncherTarget, resolve: (LauncherTarget) -> ResolvedLauncherApp,
    expectedKey: String? = null, dispatch: (ResolvedLauncherApp) -> Unit,
): String? {
    val app = resolve(target)
    app.refusal?.let { return it }
    if (expectedKey != null && app.key != expectedKey) return "${app.host} の起動対象が変更されています"
    dispatch(app)
    return null
}

/** Keeps a cold launch tied to the identity originally pressed, never to a stale launch token. */
internal class PendingLauncherOpen(val target: LauncherTarget, val onShelf: Boolean, val runtime: Long,
                                   val scene: Long, private val deadline: Long, private val initial: LauncherUi) {
    enum class Outcome { WAIT, OPEN, FAILED, REFUSED, TIMEOUT }
    private var fresh = false

    fun observe(state: LauncherUi) {
        if (state != initial) fresh = true
    }

    fun evaluate(app: ResolvedLauncherApp, now: Long): Outcome {
        val state = app.state
        observe(state)
        val failed = !state.busy && !state.menuRefreshing && (state.menuRefreshFailed || state.firstFailure != null)
        return when {
            !app.needsConnection && app.refusal != null -> Outcome.REFUSED
            failed && (fresh || now >= deadline) -> Outcome.FAILED
            now >= deadline -> Outcome.TIMEOUT
            app.needsConnection -> Outcome.WAIT
            else -> Outcome.OPEN
        }
    }
}

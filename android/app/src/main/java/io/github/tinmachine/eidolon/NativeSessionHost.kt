package io.github.tinmachine.eidolon

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.json.JSONArray

/** Application scopeの所有者。Activity、SDK Entity、Surfaceを保管しない。 */
object NativeSessionHost {
    private val worker = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "eidolon-host").apply { isDaemon = true } }
    private val hostDispatcher = worker.asCoroutineDispatcher()
    private val ui = Handler(Looper.getMainLooper())
    private val scenes = AtomicLong(0)
    private val activityScenes = ActivitySceneOwnership()
    internal val sdkRetirement = SdkRetirementHub()
    private val requests = AtomicLong(0)
    @Volatile private var handle = 0L // 作成・停止はworker、短いenqueueは任意threadから。
    private val xrState = AtomicReference("IDLE")
    private val activityVisible = AtomicBoolean(false)
    private var application: Context? = null
    private var store: DiagnosticsStore? = null
    private var paths: JSONObject? = null
    private var preferencesDir: String? = null
    private var selectedWindow: Pair<String,String>? = null
    private var lastFocusedWindow: String? = null
    private val editing = AtomicBoolean(false)
    private val poseCompletions = WindowPoseRequests()
    private val lastStop = AtomicReference<String?>(null)
    fun stopReceipt(): JSONObject? = lastStop.get()?.let { JSONObject(it) }
    val layoutEditing = mutableStateOf(false)
    val workloadObservation = mutableStateOf(true)
    val workspaceSummary = mutableStateOf("配置設定を確認中")
    internal data class ThemeUi(val selection: String = "off", val reduced: Boolean = false, val imported: Boolean = false,
        val loading: Boolean = false, val message: String = "装飾なし", internal val importedHud: HudTheme? = null, val sakura: SakuraParameters = SakuraParameters(), val motion: List<MotionPreset> = emptyList())
    internal val themeUi = mutableStateOf(ThemeUi())
    internal val summonPreferences = mutableStateOf(SummonPreferences())
    private var summonStorage: android.content.SharedPreferences? = null
    internal fun setSummonPreferences(value: SummonPreferences) {
        if (!value.valid) return
        val storage = summonStorage ?: return
        storage.edit().putInt("distance_cm", value.distanceCm).putInt("below_eye_cm", value.belowEyeCm).apply()
        summonPreferences.value = value
    }
    private var importedHudJson: String? = null
    private var importedHud: HudTheme? = null
    private val themeRequests = linkedMapOf<String, (String) -> Unit>()
    @Volatile private var themeImportToken: String? = null
    private var themeImportMessage: String? = null
    private var credentials: CredentialStore? = null
    private val probeRecovery = ProbeRuntimeRecovery()
    private val debugSdkLease = DebugSdkRuntimeLease()
    private val runtimeAdmission = RuntimeAdmission()
    private val productWorker = DebugSdkProductExecutor(debugSdkLease, { command ->
        worker.execute { try { command.run() } finally { requestTick() } }
    }, runtimeAdmission)
    private var debugSdkCapture: ProbeCredentialCapture? = null
    @Volatile private var debugSdkFailure: String? = null
    @Volatile private var debugSdkMode = "pattern"
    @Volatile private var debugSdkRemoteStarted=false
    @Volatile private var debugSdkInputScope: DebugSdkInputScope? = null
    private var identity: CredentialStore.Identity? = null
    private var profiles = JSONArray()
    private var selectedProfileId = "termux-local" // 保存された選択だけ。接続/起動時の暗黙切替は禁止。
    private var linuxCredentials: CredentialStore? = null
    private var linuxIdentity: CredentialStore.Identity? = null
    private var linuxProfileStore: LinuxProfileStore? = null
    private var linuxPinsStore: LinuxDesktopPinsStore? = null
    private var linuxSettingsStore: LinuxDesktopSettingsStore? = null
    private var linuxSettings: LinuxDesktopSettingsRepository.Snapshot? = null
    private var runtimeSettingsCapture: String? = null
    private var everAllocatedRuntime = false
    private var settingsRequest: LinuxDesktopSettingsRepository.SaveRequest? = null
    private var settingsCompletedEpoch = -1L
    private var settingsProgressStamp: String? = null
    private var lastSaveSnapshot: JSONObject? = null
    private val linuxProfile get() = linuxSettings?.profile
    private val linuxSavedPins get() = linuxSettings?.v2Pins
    private var linuxCredentialCapture: LinuxCredentialCapture? = null
    private var linuxCatalog: LinuxDesktopCatalog? = null
    private var automaticRecoveryScope: Pair<Long, String>? = null
    private val automaticRecovery = DesktopRecoveryRetry()
    private var linuxV3Catalog: LinuxDesktopV3Catalog? = null
    private val linuxV3LaunchAdmission = LinuxDesktopV3LaunchAdmission()
    private var mainAppObservation: LinuxAppObservation? = null
    private data class SystemdAppLaunch(
        val session: String, val request: String, val desktopId: String, val attempt: LauncherFailures.Attempt,
    )
    private var systemdAppLaunch: SystemdAppLaunch? = null

    private fun finishSystemdAppLaunch(failure: String? = null, disconnected: Boolean = false) {
        val launch = systemdAppLaunch ?: return
        if (failure != null) appFailures.record(launch.attempt, AppFailure(failure, "Ubuntu · systemd の起動要求"))
        if (disconnected) appFailures.unconfirmed(launch.attempt) else appFailures.finish(launch.attempt)
        systemdAppLaunch = null
    }
    private var linuxV3FirstFailure: String? = null
    private data class LinuxAction(val kind: String, val session: String, val request: String,
        val deadline: Long = SystemClock.elapsedRealtime()+30000)
    private var linuxAction: LinuxAction? = null
    private data class LauncherPlacement(
        val scene: Long, val session: String, val request: String,
        val pose: String, val deadline: Long, val epoch: Long,
    )
    private val launcherPlacements = ConcurrentHashMap<Long, LauncherPlacement>()
    private val placementEpoch = java.util.concurrent.atomic.AtomicLong()
    internal val launcherCapacity = mutableStateOf(LauncherCapacity())
    private var publishedCapacity = launcherCapacity.value
    private val linuxSessions = LauncherCapacity.workspaces.map { number ->
        CompanionLinuxSession(number, { requests.incrementAndGet().toString() }) { runtime, capture, event ->
            runCatching { provideLinuxCredential(runtime, capture, event) == NativeBridge.ACCEPTED }.getOrDefault(false)
        }
    }
    private val companionLinux get() = linuxSessions.first()
    private var launcherConnectionStore: LauncherConnectionStore? = null
    private var launcherConnections = emptyList<LauncherConnection>()
    private var launcherConnectionsReadable = false
    private val additionalShelf = mutableStateOf<Map<String, LauncherUi>>(emptyMap())
    private var handSlots: HandTapAssignments? = null
    internal fun handTapAssignments(context: Context): HandTapAssignments = handSlots ?: HandTapAssignments(
        context.getSharedPreferences("spatial_launcher", Context.MODE_PRIVATE),
    ).also { handSlots = it }

    internal val connectionDirectoryReady = mutableStateOf(false)
    internal val launcherConnectionsUi = mutableStateOf<List<LauncherConnection>>(emptyList())
    internal val launcherConnectionMessage = mutableStateOf("")
    internal val pendingSettings = mutableStateOf<SettingsRoute?>(null)
    internal val pendingTerminal = mutableStateOf<TerminalLauncher?>(null)
    internal val shownSettings = mutableStateOf<SettingsRoute?>(null)
    internal val handTapSettingsShown = mutableStateOf(false)

    internal fun settingIsVisible(id: String): Boolean {
        val route = shownSettings.value
        val handTap = handTapSettingsShown.value
        return when (id) {
            SettingsRoute.TOP.id -> route != null || handTap
            SettingsRoute.HAND_TAP.id -> handTap
            else -> route?.id == id
        }
    }
    internal val linuxLauncherPublicKey get() = linuxIdentity?.publicKey.orEmpty()

    private fun primaryKeys() = checkNotNull(application).getSharedPreferences("linux_primary_keys", Context.MODE_PRIVATE)

    internal fun renewPrimaryKey(binding: String, expectedId: String?, id: String, publicKey: String, done: (Boolean) -> Unit) {
        productWorker.execute {
            val success = runCatching {
                val profile = checkNotNull(linuxProfile)
                check(profile.binding() == binding && settingsCanSave() && handle != 0L &&
                    canChangeConnection(snapshot().getJSONObject("runtime")))
                val owner = LinuxStorageIdentity.hostUserBinding(profile)
                val keys = primaryKeys()
                check(keys.getString(owner, null) == expectedId)
                check(keys.edit().putString(owner, id).putString("public.$owner", publicKey).commit())
                refreshLinuxConnection("新しいクライアント鍵に切り替えました")
            }.isSuccess
            ui.post { done(success) }
        }
    }

    internal val shelfHostFilter = mutableStateOf<String?>(null)
    private fun registeredConnections() = launcherConnectionsUi.value.map { it.source }
    internal fun launcherSources() = registeredConnections() + LauncherSource.EIDOLON
    internal fun connectionName(source: LauncherSource) =
        launcherConnectionsUi.value.firstOrNull { it.id == source.profile }?.name ?: source.title
    private fun registered(profile: String) = launcherConnections.any { it.id == profile }

    internal fun renameConnection(source: LauncherSource, name: String) {
        productWorker.execute {
            val ok = runCatching {
                require(LauncherConnection.validName(name))
                val current = launcherConnections.single { it.id == source.profile }
                saveLauncherConnections(launcherConnections.map { if (it.id == current.id) current.updated(name = name) else it })
            }.isSuccess
            ui.post { launcherConnectionMessage.value = if (ok) "表示名を保存しました" else "表示名を保存できませんでした" }
        }
    }

    private fun registerLocalProfile(source: LauncherSource) {
        if (registered(source.profile)) return
        val name = when (source) {
            LauncherSource.TERMUX -> { check(profiles.length() > 0); source.title }
            LauncherSource.UBUNTU -> checkNotNull(linuxProfile).displayName
            else -> error("UNKNOWN_LOCAL_PROFILE")
        }
        saveLauncherConnections(launcherConnections + LauncherConnection.LocalProfile(source, name))
    }

    internal fun restoreRegistration(source: LauncherSource, done: (Boolean) -> Unit) {
        productWorker.execute {
            val ok = runCatching { registerLocalProfile(source) }.isSuccess
            ui.post {
                launcherConnectionMessage.value = if (ok) "接続先を再登録しました" else "接続先を再登録できませんでした"
                done(ok)
            }
        }
    }

    internal fun openSettings(route: SettingsRoute) {
        launcherExpanded.value = false
        pendingSettings.value = route
        resetInput()
    }

    private fun loadLauncherConnections(app: Context, linuxLoaded: Boolean) {
        val store = LauncherConnectionStore(app.noBackupFilesDir, checkNotNull(identity).installation)
        launcherConnectionStore = store
        try {
            launcherConnections = store.load { additional ->
                check(linuxLoaded && linuxSettings?.status !in setOf(LinuxDesktopSettingsRepository.Status.BLOCKED,
                    LinuxDesktopSettingsRepository.Status.SAVE_PENDING)) { "CONNECTION_MIGRATION_PENDING" }
                val startup = launcherPreferences?.getStringSet("startup_connections", emptySet()).orEmpty()
                val paired = checkNotNull(credentials).profile(checkNotNull(identity)) != null
                migrateRegisteredConnections(paired, linuxProfile, additional, startup)
            }
            launcherConnectionsReadable = true
            publishLauncherConnections()
        } catch (_: Exception) {
            launcherConnectionsReadable = false
            launcherConnections = emptyList()
            publishLauncherConnections()
            ui.post { launcherConnectionMessage.value = "接続先を読み込めませんでした。保存済み設定と回収状態を確認してください。" }
        }
    }

    internal fun retryConnectionDirectory() { productWorker.execute { safely {
        val app = application ?: return@safely
        if (handle == 0L) { initialize(app); return@safely }
        checkNotNull(launcherConnectionStore).finishRemoval { it.purge(app) }
        val loaded = runCatching { reloadLinuxSettings() }.isSuccess
        loadLauncherConnections(app, loaded)
        if (launcherConnectionsReadable) ui.post { launcherConnectionMessage.value = "" }
    } } }

    private fun publishLauncherConnections() {
        val rows = launcherConnections
        val ready = launcherConnectionsReadable
        val app = checkNotNull(application)
        ui.post {
            val ids = rows.map { it.id }.toSet()
            handTapAssignments(app).updateConnections(ids.takeIf { ready })
            connectionDirectoryReady.value = ready
            val removed = launcherConnectionsUi.value.map { it.id }.toSet() - ids
            removed.forEach { id ->
                if (id == LauncherSource.UBUNTU.profile) shelfCatalogs.keys.filter { it.startsWith("ubuntu:") }.forEach(shelfCatalogs::remove)
                else shelfCatalogs.remove(id)
            }
            launcherConnectionsUi.value = rows
        }
    }

    internal fun saveLinuxLauncherConnection(draft: LinuxConnectionDraft, path: String, sha256: String, confirmed: Boolean,
                                            previous: LauncherConnection.Linux? = null, clientKeyId: String? = previous?.clientKeyId, startup: Boolean = previous?.startup ?: false,
                                            completed: (Boolean) -> Unit = {}) {
        productWorker.execute {
            val success = runCatching {
                check(launcherConnectionsReadable && runtimeAdmission.open() && (clientKeyId != null || linuxIdentity != null))
                require(confirmed && LauncherConnection.validName(draft.displayName))
                if (previous != null) requireEditableConnection(previous)
                val slot = previous?.slot ?: LauncherConnectionStore.Slots.firstOrNull { number ->
                    launcherConnections.none { it is LauncherConnection.Linux && it.slot == number } &&
                        linuxSessions[number - 2].handle == 0L && additionalTermux[number - 2].handle == 0L
                } ?: error("NO_CONNECTION_SLOT")
                val installation = checkNotNull(identity).installation
                val candidate = LinuxConnectionProfile.propose(draft, installation, previous?.profile)
                require(LinuxConnectionProfile.endpointSupport(candidate) == LinuxConnectionProfile.EndpointSupport.IPV4)
                val binding = LinuxStorageIdentity.hostUserBinding(candidate)
                require(linuxProfile?.let(LinuxStorageIdentity::hostUserBinding) != binding)
                require(previous == null || binding == previous.storage.hostUserBinding) { "CONNECTION_IDENTITY_CHANGED" }
                val profile = previous?.profile?.takeIf { it.host == candidate.host && it.port == candidate.port } ?: candidate
                val capture = StorageCapture.from(installation, profile)
                val id = previous?.id ?: LauncherConnection.newId()
                val storage = LinuxStorageRecord.from(capture, previous?.storage?.installationId ?: StorageInstallationId.generate(),
                    ProfileStorageId(id))
                val target = LauncherConnection.Linux(id, draft.displayName, slot, profile, storage, UbuntuSystemdPin(path, sha256), clientKeyId, startup)
                val rows = if (previous == null) launcherConnections + target
                    else launcherConnections.map { if (it.id == id) target else it }
                saveLauncherConnections(rows)
            }.isSuccess
            ui.post {
                launcherConnectionMessage.value = when {
                    !success -> "保存できませんでした。接続・回収状態と IPv4、SSH ホスト鍵、Waypipe の確認情報を確認してください。"
                    previous != null -> "Linux 接続先を更新しました"
                    else -> "Linux 接続先を追加しました"
                }
                completed(success)
            }
        }
    }

    internal fun addWindowsLauncherConnection(name: String, host: String, port: Int, username: String, certificate: String?,
                                               apps: List<LauncherConnection.RemoteApp>, previous: LauncherConnection.Windows? = null, completed: (Boolean) -> Unit) {
        productWorker.execute {
            val success = runCatching {
                if (previous != null) check(launcherConnections.any { it === previous })
                val target = LauncherConnection.Windows(previous?.id ?: LauncherConnection.newId(), name, host, port, username, certificate, apps)
                saveLauncherConnections(if (previous == null) launcherConnections + target else launcherConnections.map { if (it.id == target.id) target else it })
            }.isSuccess
            ui.post {
                launcherConnectionMessage.value = if (success) "Windows の接続先と公開アプリを保存しました"
                else "保存できませんでした。接続先と公開アプリの入力を確認してください。"
                completed(success)
            }
        }
    }

    internal data class RemovalStatus(val ready: Boolean, val connections: Map<LauncherSource, Boolean> = emptyMap(),
                                      val pending: Int = 0, val error: String? = null)

    private fun removalStorage(target: LauncherConnection): LinuxStorageRecord? = when {
        target is LauncherConnection.Linux -> target.storage
        target.source == LauncherSource.UBUNTU -> linuxSettings?.storageRecord
        else -> null
    }

    private fun localRemovalIdle(runtime: JSONObject) = canChangeConnection(runtime) &&
        termuxShelf.handle == 0L && otherWorkspaceRuntimes().isEmpty()

    // Only the confirmation page observes this. A shelf can be closed while an app still owns a workspace.
    internal suspend fun removalStatus(target: LauncherConnection): RemovalStatus = withContext(hostDispatcher) {
        if (!launcherConnectionsReadable) return@withContext RemovalStatus(false)
        if (target is LauncherConnection.Windows) return@withContext RemovalStatus(true)
        if (handle == 0L || !runtimeAdmission.open() || debugSdkLease.blocksProduct()) return@withContext RemovalStatus(false)
        val connections = mutableMapOf<LauncherSource, Boolean>()
        fun active(source: LauncherSource, stopping: Boolean) {
            connections[source] = connections[source] != false && stopping
        }
        val files = checkNotNull(application).filesDir.canonicalFile
        val storage = removalStorage(target)
        val pending = try {
            ConnectionRemoval.pendingSystemd(files, storage?.hostUserBinding, storage?.profileStorageId?.value).size
        } catch (_: Exception) { return@withContext RemovalStatus(false, error = "終了記録を読み取れません。保存状態を確認してください。") }
        val local = target is LauncherConnection.LocalProfile || pending > 0
        for (session in linuxSessions) {
            if (session.handle != 0L && (local || session.slot == (target as? LauncherConnection.Linux)?.slot))
                active(session.connection?.source ?: LauncherSource.UBUNTU, session.stopping)
        }
        if (!local) return@withContext RemovalStatus(connections.isEmpty(), connections)
        val runtime = snapshot().getJSONObject("runtime")
        val transport = runtime.getJSONObject("transport")
        if (connectPending || pendingDisconnect != null || terminalOpen != null || linuxAction != null ||
            ConnectionAdmission.hasActiveSession(transport)) {
            active(if (selectedProfileId == LinuxConnectionProfile.ID) LauncherSource.UBUNTU else LauncherSource.TERMUX,
                pendingDisconnect != null || transport.optString("state") == "Disconnecting")
        }
        if (termuxShelf.handle != 0L) active(LauncherSource.TERMUX, termuxShelf.stopping)
        additionalTermux.filter { it.handle != 0L }.forEach { active(LauncherSource.TERMUX, it.stopping) }
        val idle = settingsCanSave() && !settingsSave.active && localRemovalIdle(runtime)
        if (idle && pending == 0 && runCatching {
                ConnectionRemoval.requireRecovered(files, target.id, null, null)
            }.isFailure) return@withContext RemovalStatus(false, error = "以前の接続の回収が必要です。「保存状態を確認」から回収してください。")
        RemovalStatus(idle, connections, pending)
    }

    internal fun reconcileRemoval(target: LauncherConnection, expectedBinding: String?, unregistered: Boolean, done: () -> Unit) {
        // The product worker serializes runtime creation, profile replacement and credential use.
        // A successful native destroy retires the local owner before reconciling its locked journals.
        worker.execute {
            var stopped = false
            val result = runCatching {
                check(launcherConnectionsReadable && settingsCanSave() && !settingsSave.active)
                val current = launcherConnections.singleOrNull { it.id == target.id }
                val profile = if (target is LauncherConnection.Linux) {
                    check(current === target && !unregistered)
                    target.profile
                } else {
                    check(target.source == LauncherSource.UBUNTU && (if (unregistered) current == null else current === target))
                    checkNotNull(reloadLinuxSettings().profile).also { check(it.binding() == expectedBinding) }
                }
                val storage = checkNotNull(removalStorage(target))
                val app = checkNotNull(application)
                val files = app.filesDir.canonicalFile
                val records = ConnectionRemoval.pendingSystemd(files, storage.hostUserBinding, storage.profileStorageId.value)
                if (records.isEmpty()) return@runCatching
                check(handle != 0L && localRemovalIdle(snapshot().getJSONObject("runtime")))
                val keyId = if (target is LauncherConnection.Linux) target.clientKeyId else primaryKeys().getString(storage.hostUserBinding, null)
                val key = if (keyId == null) checkNotNull(linuxCredentials) else LinuxEnrollment.store(app, keyId)
                val enrollment = LinuxEnrollment(LinuxConnectionDraft(profile.displayName, profile.host, profile.port.toString(),
                    profile.username, profile.hostKey))
                stopRuntime()
                stopped = true
                // A bounded batch allows a large or interrupted cleanup to be resumed.
                enrollment.reconcile(files, storage.profileStorageId.value, records.take(32), key)
            }
            if (stopped) safely { startRuntime() }
            val failure = result.exceptionOrNull()
            ui.post {
                launcherConnectionMessage.value = when (failure) {
                    null -> "終了記録を照合しました。残りがあればもう一度照合してください。"
                    is LinuxEnrollment.Failure -> LinuxEnrollment.message(failure)
                    else -> "照合できません。接続を閉じて削除画面を開き直してください。"
                }
                done()
            }
        }
    }

    internal fun removeLauncherConnection(target: LauncherConnection, expectedBinding: String?, unregistered: Boolean,
                                         completed: (Boolean) -> Unit) {
        productWorker.execute {
            var stopped = false
            var pending = false
            val success = runCatching {
                val app = checkNotNull(application)
                check(launcherConnectionsReadable)
                val current = launcherConnections.singleOrNull { it.id == target.id }
                if (unregistered) check(target is LauncherConnection.LocalProfile && current == null && !expectedBinding.isNullOrEmpty())
                else check(current === target)
                if (target is LauncherConnection.Windows) {
                    saveLauncherConnections(launcherConnections.filterNot { it.id == target.id })
                    return@runCatching
                }
                val profile = when (target) {
                    is LauncherConnection.Linux -> { requireEditableConnection(target); target.profile }
                    else -> if (target.source == LauncherSource.UBUNTU) reloadLinuxSettings().profile else null
                }
                if (target is LauncherConnection.LocalProfile) {
                    val binding = if (target.source == LauncherSource.UBUNTU) profile?.binding()
                        else checkNotNull(credentials).profile(checkNotNull(identity))?.let {
                            ConnectionProfile.parse(it.getString("username"), it.getString("host_key")).token
                        }
                    check(binding.orEmpty() == expectedBinding && settingsCanSave() && !settingsSave.active)
                    // Both local profiles are captured when the primary runtime is created.
                    check(handle != 0L && localRemovalIdle(snapshot().getJSONObject("runtime")))
                }
                val owner = profile?.let(LinuxStorageIdentity::hostUserBinding)
                val storage = if (target is LauncherConnection.Linux) target.id else linuxSettings?.storageRecord?.profileStorageId?.value
                ConnectionRemoval.requireRecovered(app.filesDir.canonicalFile, target.id, owner, storage)
                val enrollment = profile?.let { LinuxEnrollment(LinuxConnectionDraft(it.displayName, it.host,
                    it.port.toString(), it.username, it.hostKey)) }
                val keys = mutableSetOf<String>()
                if (enrollment != null) {
                    val currentKey = (target as? LauncherConnection.Linux)?.clientKeyId ?:
                        if (target.source == LauncherSource.UBUNTU) primaryKeys().getString(owner, null) else null
                    if (currentKey != null) keys.add(currentKey)
                    var key = enrollment.candidateId(null)
                    while (java.io.File(app.noBackupFilesDir, "linux-keys/$key").isDirectory) {
                        keys.add(key)
                        key = enrollment.candidateId(key)
                    }
                    val otherKeys = launcherConnections.filterIsInstance<LauncherConnection.Linux>()
                        .filter { it.id != target.id }.mapNotNull { it.clientKeyId }.toSet()
                    keys.removeAll(otherKeys)
                    if (target.source != LauncherSource.UBUNTU) keys.removeAll(primaryKeys().all.values.filterIsInstance<String>().toSet())
                }
                val draft = app.getSharedPreferences("linux_enrollment_draft", Context.MODE_PRIVATE)
                val discardDraft = profile != null && draft.getString("user", null) == profile.username &&
                    draft.getString("pin", null) == profile.hostKey
                val plan = ConnectionRemoval(target.id, owner, keys, discardDraft)
                plan.checkFiles(app.noBackupFilesDir)
                if (target is LauncherConnection.LocalProfile) {
                    stopRuntime()
                    stopped = true
                }
                val store = checkNotNull(launcherConnectionStore)
                store.beginRemoval(plan)
                pending = true
                store.finishRemoval { it.purge(app) }
                if (target.source == LauncherSource.TERMUX) {
                    imeReconnect.stop()
                    profiles = JSONArray()
                    refreshConnection("接続設定を削除しました。新しくペアリングできます。")
                }
                if (target.source == LauncherSource.UBUNTU) {
                    ubuntuRetry.stop()
                    reloadLinuxSettings()
                    refreshLinuxConnection("接続設定を削除しました。新しく登録できます。")
                }
                launcherConnections = launcherConnections.filterNot { it.id == target.id }
                publishLauncherConnections()
                pending = false
            }.isSuccess
            if (pending) {
                launcherConnectionsReadable = false
                publishLauncherConnections()
            } else if (stopped) safely { startRuntime() }
            ui.post {
                launcherConnectionMessage.value = when {
                    success -> "接続先の保存データを削除しました"
                    pending -> "削除が途中で停止しました。保存状態から一覧を再読み込みしてください。"
                    else -> "削除できません。接続中のアプリと接続を閉じ、回収の終了を確認してください。"
                }
                completed(success)
            }
        }
    }

    private fun requireEditableConnection(target: LauncherConnection.Linux) {
        check(launcherConnections.any { it === target } && runtimeAdmission.open())
        check(linuxSessions[target.slot - 2].handle == 0L)
        val files = checkNotNull(application).filesDir.canonicalFile
        val journal = java.io.File(files, "ubuntu_systemd_v1/${target.storage.hostUserBinding}/${target.id}")
        if (journal.exists()) {
            check(journal.canonicalFile == journal.absoluteFile)
            check(checkNotNull(journal.listFiles()).all { app ->
                app.isDirectory && app.canonicalFile == app.absoluteFile &&
                    checkNotNull(app.listFiles()).none { it.name == "pending.json" || it.name.startsWith(".pending-") }
            })
        }
    }

    private fun saveLauncherConnections(rows: List<LauncherConnection>) {
        check(launcherConnectionsReadable)
        checkNotNull(launcherConnectionStore).save(rows)
        launcherConnections = rows
        publishLauncherConnections()
    }

    internal fun setStartupConnection(source: LauncherSource, enabled: Boolean) {
        productWorker.execute {
            runCatching {
                val current = launcherConnections.single { it.id == source.profile }
                saveLauncherConnections(launcherConnections.map { if (it.id == current.id) current.updated(startup = enabled) else it })
            }.onFailure { ui.post { launcherConnectionMessage.value = "自動接続の設定を保存できませんでした。" } }
        }
    }

    private var checkedStartupConnections = false
    private fun connectStartupHosts() {
        if (checkedStartupConnections || !activityVisible.get() || xrState.get() != "FOCUSED" ||
            !runtimeAdmission.open() || settingsSave.active || debugSdkLease.blocksProduct()) return
        if (!launcherConnectionsReadable) return
        checkedStartupConnections = true
        val sources = launcherConnections.filter { it.startup }.map { it.source }
        ui.post {
            sources.forEach { source ->
                if (!shelfState(source).connected)
                    refreshShelfHost(source)
            }
        }
    }

    private fun refreshAdditionalLinux(source: LauncherSource) {
        val target = launcherConnections.filterIsInstance<LauncherConnection.Linux>().firstOrNull { it.id == source.profile } ?: return
        val session = linuxSessions[target.slot - 2]
        if (session.recovering && session.connection?.id == target.id) session.retryRecovery()
        if (session.occupiesApp || !linuxConfiguredForAdditional(target) || (session.handle != 0L && session.connection?.id != target.id)) return
        session.browse(handle, target.profile, target.profile.binding(), currentSceneEpoch(), xrState.get(),
            activityVisible.get(), systemd = guiSessionPolicy, connection = target)
        updateAdditionalLinux()
    }

    private fun linuxConfiguredForAdditional(target: LauncherConnection.Linux) =
        handle != 0L && runtimeAdmission.open() && (target.clientKeyId != null || linuxIdentity != null)

    private fun updateAdditionalLinux() {
        val values = launcherConnections.filterIsInstance<LauncherConnection.Linux>().mapNotNull { target ->
            val session = linuxSessions[target.slot - 2]
            val shelf = session.shelf
            if (session.handle != 0L && session.connection?.id != target.id) return@mapNotNull null
            if (session.handle == 0L && !additionalShelf.value.containsKey(target.id) && shelf.firstFailure == null) return@mapNotNull null
            val value = when {
                session.occupiesApp -> shelf.copy(busy = true, canStop = true,
                    message = if (session.recovering) "終了処理中" else "アプリを実行中")
                session.handle == 0L -> LauncherUi(linux = true, firstFailure = shelf.firstFailure,
                    menuRefreshFailed = shelf.menuRefreshFailed, message = session.message ?: "${target.name} は未接続です")
                else -> shelf.copy(canStop = true)
            }
            target.id to value
        }.toMap()
        if (values != additionalShelf.value) ui.post {
            additionalShelf.value = values
            values.forEach { (id, shelf) -> rememberShelfCatalog(id, shelf) }
        }
    }

    private var companionRecoveryChecked = 0L
    private val secondaryUbuntu = mutableStateOf(LauncherUi(linux = true, message = "Ubuntu は未接続です"))
    private val termuxShelfView = mutableStateOf(LauncherUi(message = "Termux は未接続です"))
    private fun termuxSession(slot: Int) = TermuxShelfSession(slot, { requests.incrementAndGet().toString() },
        { value -> if (slot == 0) ui.post {
                termuxShelfView.value = value
                rememberShelfCatalog(LauncherSource.TERMUX.profile, value)
            }
            else if (value.firstFailure != null) ui.post { termuxShelfView.value = termuxShelfView.value.copy(message = value.message) } },
        { action -> worker.execute(action) })
    private val termuxShelf = termuxSession(0)
    private val additionalTermux = LauncherCapacity.workspaces.map(::termuxSession)
    private var inspectAfterShelfConnect = false
    @Volatile internal var spatialShelfOpen = false
    private var refreshShelfAfterAppExit = false
    private var reopenCompanionShelf = false
    private fun hasLinuxCompanion() = linuxSessions.any { it.handle > 0 }
    private fun capacityFor(primary: JSONObject, skippedWorkspaces: Set<Int> = emptySet()): LauncherCapacity {
        val ubuntuPrimary = selectedProfileId == LinuxConnectionProfile.ID
        val state = primary.optJSONObject("app")?.optString("state")
        val main = if (ubuntuPrimary) {
            LauncherCapacity.linuxApps(primary, linuxAction?.kind == "launch")
        } else {
            val windows = primary.optJSONObject("app")?.optJSONArray("windows")
            LauncherCapacity.terminalApps(windows, terminalOpen != null || termuxShelf.borrowed && termuxShelf.occupiesApp ||
                LauncherCapacity.appOccupiesRuntime(primary), terminalAdding?.windows ?: termuxShelf.comparisonWindows.takeIf { termuxShelf.borrowed })
        }
        val ubuntuNeedsWorkspace = if (ubuntuPrimary) {
            (linuxV3Active() || linuxSystemdActive()) && state == "running"
        } else companionLinux.occupiesApp
        val companionRoots = if (!termuxShelf.borrowed && termuxShelf.occupiesApp)
            LauncherCapacity.terminalApps(termuxShelf.snapshot?.optJSONObject("app")?.optJSONArray("windows"),
                true, termuxShelf.comparisonWindows) else 0
        return LauncherCapacity.observe(main + companionRoots, false,
            ubuntuPrimary, ubuntuNeedsWorkspace, termuxShelf.occupiesApp, skippedWorkspaces) { number ->
            val linux = linuxSessions[number - 2]
            when {
                linux.occupiesApp || additionalTermux[number - 2].handle != 0L -> LauncherCapacity.Workspace.APP
                linux.handle != 0L || launcherConnections.any { it is LauncherConnection.Linux && it.slot == number } ->
                    LauncherCapacity.Workspace.BROWSING
                else -> LauncherCapacity.Workspace.FREE
            }
        }
    }

    private fun admitLaunch(
        primary: JSONObject, source: LauncherSource? = null, skippedWorkspaces: Set<Int> = emptySet(),
    ): LauncherCapacity? {
        val capacity = capacityFor(primary, skippedWorkspaces)
        val reason = capacity.refusal(source) ?: return capacity
        val message = if (skippedWorkspaces.isNotEmpty() && capacity.used < LauncherCapacity.MAX_APPS)
            "前回の Termux アプリの終了を確認中です。利用できる起動枠がありません。" else reason
        ui.post { launcherPlacementMessage.value = message }
        return null
    }
    internal fun openPty(source: LauncherSource, grid: TerminalGrid, ready: (Long) -> Unit) {
        productWorker.execute {
            val sourceHandles = when {
                !registered(source.profile) -> emptyList()
                source == LauncherSource.TERMUX -> listOfNotNull(handle.takeIf { selectedProfileId == source.profile }, termuxRuntime()) + additionalTermux.map { it.handle }
                source == LauncherSource.UBUNTU -> listOfNotNull(handle.takeIf { selectedProfileId == source.profile }) + linuxSessions.filter { it.connection == null }.map { it.handle }
                source.linux -> linuxSessions.filter { it.connection?.id == source.profile }.map { it.handle }
                else -> emptyList()
            }
            val id = if (runtimeAdmission.open()) sourceHandles.distinct().filter { it > 0 }.firstNotNullOfOrNull {
                NativeBridge.nativePtyOpen(it, source.linux, grid.cols, grid.rows, grid.width, grid.height).takeIf { shell -> shell > 0 }
            } else null
            ui.post { ready(id ?: 0L) }
        }
    }
    internal fun openTerminalImeSocket(): Int {
        if (!runtimeAdmission.open() || !registered(LauncherSource.TERMUX.profile)) return -1
        val sources = listOfNotNull(handle.takeIf { selectedProfileId == LauncherSource.TERMUX.profile }, termuxRuntime()) +
            additionalTermux.map { it.handle }
        return sources.distinct().filter { it > 0 }.firstNotNullOfOrNull {
            NativeBridge.nativeTerminalImeSocket(it).takeIf { fd -> fd >= 0 }
        } ?: -1
    }
    private var terminalKeyEpoch: Long? = null // guarded by inputIntents
    internal fun claimTerminalKeys(): Long = inputIntents.serial {
        resetInputLocked()
        inputIntents.get().also { terminalKeyEpoch = it }
    }
    internal fun ownsTerminalKeys(epoch: Long): Boolean = inputIntents.serial {
        epoch == inputIntents.get() && activityVisible.get() && xrState.get() == "FOCUSED" &&
            runtimeAdmission.open() && !editing.get() && panelTextInputs.isEmpty() && !debugSdkLease.blocksProduct()
    }
    internal fun termuxRuntime(): Long = termuxShelf.handle.takeUnless { it == handle } ?: 0L
    internal fun otherWorkspaceRuntimes() = (linuxSessions.map { it.handle } +
        additionalTermux.map { it.handle } + termuxRuntime()).filter { it > 0 }
    private fun secondarySnapshot(runtime: Long): JSONObject? = linuxSessions.firstOrNull { it.handle == runtime }?.snapshot ?:
        additionalTermux.firstOrNull { it.handle == runtime }?.snapshot ?: termuxShelf.snapshot?.takeIf { runtime == termuxShelf.handle }
    private val builtInShelf by lazy {
        LauncherUi(connected = true, catalogComplete = true, entries = TerminalLauncher.available(BuildConfig.DEBUG).map(TerminalLauncher::entry) + SettingsRoute.entries.map(SettingsRoute::entry))
    }

    internal fun shelfState(source: LauncherSource): LauncherUi = when {
        source == LauncherSource.TERMUX -> termuxShelfView.value
        source == LauncherSource.EIDOLON -> if (registeredConnections().contains(LauncherSource.TERMUX)) builtInShelf
            else builtInShelf.copy(entries = builtInShelf.entries.filterNot { it.id == SettingsRoute.TERMUX.id })
        source == LauncherSource.UBUNTU -> if (launcherUi.value.linux) launcherUi.value else secondaryUbuntu.value
        source.linux -> additionalShelf.value[source.profile] ?: LauncherUi(linux = true, message = "${source.title} は未接続です")
        else -> {
            val windows = launcherConnectionsUi.value.filterIsInstance<LauncherConnection.Windows>().firstOrNull { it.id == source.profile }
            LauncherUi(catalogComplete = true, message = "RDP クライアントの実装待ち",
                entries = windows?.apps.orEmpty().map {
                    LauncherEntry(it.alias, it.name, "builtin:web", false, "REMOTEAPP_CLIENT_UNAVAILABLE")
                })
        }
    }
    internal val ubuntuReconnectNotice = mutableStateOf<String?>(null)
    private var postedReconnectNotice: String? = null
    private var reconnectProfile: ConnectionProfileV2.Value? = null
    private val ubuntuRetry = UbuntuShelfReconnect(
        { binding -> launcherPreferences?.getString("connection-failure:$binding", null) },
        { binding, reason -> launcherPreferences?.edit()?.putString("connection-failure:$binding", reason)?.apply() },
    )

    internal fun refreshShelfHost(source: LauncherSource) { productWorker.execute { safely {
        if (!registered(source.profile)) return@safely
        if (source != LauncherSource.UBUNTU && source != LauncherSource.TERMUX) {
            if (source.linux) refreshAdditionalLinux(source)
            return@safely
        }
        if (source == LauncherSource.TERMUX) imeReconnect.resume()
        if (source.linux) {
            bindUbuntuRetryHost()
            ubuntuRetry.request(SystemClock.elapsedRealtime())
        }
        refreshShelfHostOnWorker(source)
    } } }

    private fun refreshShelfHostOnWorker(source: LauncherSource) {
        if (handle == 0L || !runtimeAdmission.open() || !registered(source.profile)) return
        if (source == LauncherSource.TERMUX) {
            if (connectionUi.value.savedToken.isEmpty()) termuxShelf.unavailable("初回のペアリングが必要です")
            else termuxShelf.open(handle, selectedProfileId == "termux-local", launcherState.path,
                currentSceneEpoch(), xrState.get(), activityVisible.get())
        } else if (!linuxConfigured()) {
            val issue = LauncherUi(linux = true, firstFailure = "UNCONFIGURED", message = "Ubuntu の接続設定が必要です")
            if (selectedProfileId == LinuxConnectionProfile.ID) linuxMessage = issue.message
            ui.post { secondaryUbuntu.value = issue }
        } else if (linuxSystemdActive()) {
            if (selectedProfileId != LinuxConnectionProfile.ID) {
                val saved = linuxProfile ?: return
                if (companionLinux.recovering) reopenCompanionShelf = true
                companionLinux.browse(handle, saved, runtimeSettingsCapture.orEmpty(), currentSceneEpoch(),
                    xrState.get(), activityVisible.get(), systemd = guiSessionPolicy)
                return
            }
            pumpSystemdCatalog(snapshot().getJSONObject("runtime"), refresh = true)
            if (launcherState.canConnect && !connectPending) enqueueConnect()
        } else if (selectedProfileId != LinuxConnectionProfile.ID) {
            val saved = linuxProfile ?: return
            if (companionLinux.recovering) reopenCompanionShelf = true
            companionLinux.browse(handle, saved, runtimeSettingsCapture.orEmpty(), currentSceneEpoch(), xrState.get(), activityVisible.get())
        } else {
            // Refresh admission from this runtime after a shelf-open profile change.
            val runtime = snapshot().getJSONObject("runtime")
            if (runtime.getJSONObject("transport").optString("state") == "CleanupPending")
                refreshShelfAfterAppExit = true
            pumpLinuxCatalog(runtime)
            val state = launcherState
            when {
                state.canInspect || state.canRefresh -> inspectLinuxDesktop()
                state.canConnect && !connectPending -> inspectAfterShelfConnect = enqueueConnect() != null
                state.canDiscover -> inspectLinuxDesktop()
                connectPending -> inspectAfterShelfConnect = true
            }
        }
    }
    internal fun stopShelfHost(source: LauncherSource) {
        if (pendingOpen?.target?.source?.profile == source.profile) {
            pendingOpen = null
            launcherPlacementMessage.value = ""
        }
        productWorker.execute { safely {
            when (source) {
                LauncherSource.TERMUX -> {
                    imeReconnect.stop()
                    termuxShelf.stop()
                    if (selectedProfileId == source.profile) disconnectPrimaryOnWorker()
                    else additionalTermux.forEach { it.stop() }
                }
                LauncherSource.UBUNTU -> {
                    reopenCompanionShelf = false
                    if (selectedProfileId == source.profile) disconnectPrimaryOnWorker()
                    else {
                        ubuntuRetry.stop()
                        linuxSessions.filter { it.connection == null }.forEach { it.stop() }
                    }
                }
                else -> if (source.linux) linuxSessions.firstOrNull { it.connection?.id == source.profile }?.stop()
            }
        } }
    }
    internal val faultNotices = androidx.compose.runtime.mutableStateListOf<AppFaultNotice>()
    private val poolFaults = PoolFaultObserver()

    private fun notifyAppFault(title: String, reason: String, details: String) {
        val now = System.currentTimeMillis()
        val metrics = faultDeviceMetrics(deviceMetrics.value, SystemClock.elapsedRealtime())
        val notice = AppFaultNotice(title, reason, listOf(details, metrics).filter { it.isNotBlank() }.joinToString("\n"), now)
        ui.post {
            if (faultNotices.size >= 6) faultNotices.removeAt(0)
            faultNotices.add(notice)
        }
    }

    internal fun observePoolFault(runtime: Long, state: JSONObject) {
        val (reason, details) = poolFaults.read(runtime, state.optJSONObject("app")) ?: return
        notifyAppFault("描画用共有メモリの上限", reason, details)
    }

    internal val appFailures = LauncherFailures { label, failure ->
        notifyAppFault(label?.let { "アプリの異常 · $it" } ?: "アプリの異常", failure.displayReason(), failure.log)
    }
    internal val appDialog = mutableStateOf<ShelfAppDialog?>(null)

    internal fun guardAppLaunch(source: LauncherSource, state: LauncherUi, entry: LauncherEntry, onShelf: Boolean = false, launch: () -> Unit) {
        if (appDialog.value != null) return
        val key = launcherAppKey(source, state, entry)
        val failure = appFailures.reason(key)
        if (failure == null) { launch(); return }
        if (!onShelf) showLauncher()
        appDialog.value = ShelfAppDialog(source, entry, key, hostName(source), failure) {
            if (launcherAppKey(source, state, entry) == key) launch()
        }
    }

    internal fun resolveLauncherApp(target: LauncherTarget): ResolvedLauncherApp {
        val source = launcherSources().firstOrNull { it.profile == target.source.profile }
        val state = source?.let(::shelfState) ?: LauncherUi()
        val connection = source?.let(::launcherSourceKey)
        val current = source?.takeUnless {
            it == LauncherSource.UBUNTU && state.capture.isNotEmpty() && state.capture != linuxConnectionUi.value.settingsCapture
        }
        return target.resolve(current, connection, current?.let(::hostName), state,
            connection?.let { shelfCatalogs[it]?.entries }.orEmpty(), connectionUi.value.savedToken, launcherCapacity.value)
    }

    // UI-thread owned. Keep only the stable target while connecting; runtime and launch tokens
    // must come from the new catalogue. Dropping the request before dispatch makes retries one-shot.
    private var pendingOpen: PendingLauncherOpen? = null

    private fun connectionDialog(app: ResolvedLauncherApp, reason: String, retry: Boolean) {
        launcherPlacementMessage.value = ""
        launcherExpanded.value = true
        appDialog.value = ShelfAppDialog(app.source, app.entry, app.key, app.host,
            AppFailure(reason, app.state.firstFailure.orEmpty()), connectionFailure = true,
            retry = if (retry) ({ openLauncherApp(app.target, true); Unit }) else null)
    }

    private fun checkPendingOpen(request: PendingLauncherOpen) {
        if (pendingOpen !== request) return
        if (request.runtime != handle || request.scene != currentSceneEpoch() || !runtimeAdmission.open() ||
            !activityVisible.get() || appDialog.value != null) {
            pendingOpen = null
            launcherPlacementMessage.value = ""
            return
        }
        val app = resolveLauncherApp(request.target)
        val state = app.state
        val outcome = request.evaluate(app, SystemClock.elapsedRealtime())
        if (outcome == PendingLauncherOpen.Outcome.WAIT) {
            ui.postDelayed({ checkPendingOpen(request) }, 150)
            return
        }
        pendingOpen = null
        launcherPlacementMessage.value = ""
        if (outcome == PendingLauncherOpen.Outcome.OPEN) {
            openLauncherApp(request.target, request.onShelf)
        } else {
            val reason = when (outcome) {
                PendingLauncherOpen.Outcome.REFUSED -> checkNotNull(app.refusal)
                PendingLauncherOpen.Outcome.FAILED -> state.message
                else -> "${app.host} の接続・アプリ一覧の取得が時間内に完了しませんでした。"
            }
            val correctSettings = state.firstFailure in setOf("HOST_KEY_MISMATCH", "HOST_KEY_UNKNOWN", "AUTH_FAILED", "UNCONFIGURED")
            connectionDialog(app, reason, app.needsConnection && !correctSettings)
        }
    }

    internal fun openLauncherApp(target: LauncherTarget, onShelf: Boolean = false): String? {
        fun refused(app: ResolvedLauncherApp, reason: String) {
            if (onShelf) appDialog.value = ShelfAppDialog(app.source, app.entry, app.key, app.host, AppFailure(reason, ""), retry = null)
            else launcherPlacementMessage.value = reason
        }
        val selected = resolveLauncherApp(target)
        if (appDialog.value != null) return "起動の確認画面が開いています"
        if (selected.needsConnection) {
            val current = pendingOpen
            if (current != null) return if (current.target.ref == target.ref) launcherPlacementMessage.value
                else "別のアプリの接続を待っています"
            val request = PendingLauncherOpen(target, onShelf, handle, currentSceneEpoch(),
                SystemClock.elapsedRealtime() + 35_000, selected.state)
            pendingOpen = request
            val message = "${selected.host} に接続中… ${selected.entry.label} を開きます"
            launcherPlacementMessage.value = message
            refreshShelfHost(selected.source)
            ui.postDelayed({ checkPendingOpen(request) }, 150)
            return message
        }
        if (pendingOpen?.target?.ref == target.ref) return launcherPlacementMessage.value
        selected.refusal?.let { reason -> refused(selected, reason); return reason }
        guardAppLaunch(selected.source, selected.state, selected.entry, onShelf) {
            openResolvedLauncherApp(target, ::resolveLauncherApp, selected.key) { current ->
                dispatchShelfApp(current.source, current.state, current.entry, target.footBackground)
            }?.let { refused(selected, it) }
        }
        return null
    }

    private fun dispatchShelfApp(source: LauncherSource, state: LauncherUi, entry: LauncherEntry, background: FootBackground?) {
        if (source == LauncherSource.EIDOLON) {
            val terminal = TerminalLauncher.available(BuildConfig.DEBUG).firstOrNull { it.id == entry.id }
            if (terminal != null) pendingTerminal.value = terminal
            else SettingsRoute.entries.firstOrNull { it.id == entry.id }?.let(::openSettings)
            return
        }
        if (source.linux && source != LauncherSource.UBUNTU) {
            productWorker.execute { safely {
                val owner = linuxSessions.firstOrNull { it.connection?.id == source.profile && it.handle == state.runtime }
                    ?: return@safely
                val connection = owner.connection ?: return@safely
                if (!linuxConfiguredForAdditional(connection) || admitLaunch(snapshot().getJSONObject("runtime"), source) == null) return@safely
                owner.selectApp(state, entry.id, guiSessionPolicy)
                updateAdditionalLinux()
            } }
            return
        }
        if (source == LauncherSource.TERMUX) productWorker.execute { safely {
            launchTermuxShelfApp(handle, state, entry.id, background)
        } }
        else if (state.systemd) launchSystemdApp(state, entry)
        else if (state.runtime != 0L && state.runtime == companionLinux.handle)
            productWorker.execute { safely {
                if (handle == 0L || !runtimeAdmission.open()) return@safely
                val capacity = admitLaunch(snapshot().getJSONObject("runtime"), source) ?: return@safely
                if (!companionLinux.occupiesApp) {
                    companionLinux.selectApp(state, entry.id, guiSessionPolicy)
                    if (companionLinux.occupiesApp) reopenCompanionShelf = true
                }
                else if (state.session == companionLinux.shelf.session && state.revision == companionLinux.shelf.revision &&
                    state.capture == runtimeSettingsCapture && companionLinux.shelf.entries.any { it.id == entry.id && it.available }) {
                    val number = capacity.nextWorkspace ?: return@safely
                    linuxSessions[number - 2].begin(handle, linuxProfile ?: return@safely, state.capture, entry.id,
                        currentSceneEpoch(), xrState.get(), activityVisible.get(), appKey = launcherAppKey(source, state, entry))
                }
            } }
        else if (state.v3) launchRegistered(state.runtime, state.capture, state.session, state.revision, entry.id)
        else launchRegistered(state.session, state.revision, entry.id)
    }

    private fun launchTermuxShelfApp(
        primary: Long, state: LauncherUi, id: String, background: FootBackground? = null, skippedWorkspaces: Set<Int> = emptySet(),
    ) {
        if (primary == 0L || primary != handle || !runtimeAdmission.open() || !termuxShelf.accepts(state, id)) return
        val capacity = admitLaunch(snapshot().getJSONObject("runtime"), LauncherSource.TERMUX, skippedWorkspaces) ?: return
        if (termuxShelf.openComparison(state, id, background)) return
        if (!termuxShelf.occupiesApp) {
            termuxShelf.launch(state, id, background)
            return
        }
        val number = capacity.nextWorkspace ?: return
        additionalTermux[number - 2].openApp(
            primary, state, id, currentSceneEpoch(), xrState.get(), activityVisible.get(), background,
        ) {
            launchTermuxShelfApp(primary, state, id, background, skippedWorkspaces + number)
        }
    }
    internal fun ownsWorkspaceRuntime(runtime: Long): Boolean =
        runtime > 0 && (runtime == handle || runtime == termuxRuntime() || linuxSessions.any { it.handle == runtime } || additionalTermux.any { it.handle == runtime })
    fun recoverCompanion() { productWorker.execute { linuxSessions.forEach { it.retryRecovery() } } }
    @Volatile private var companionInputTargets = emptyMap<String, InputTarget>()
    private var keyboardOwnerRuntime = 0L // guarded by inputIntents
    private val droppedPointerMoves = AtomicLong()
    private fun provideLinuxCredential(runtime: Long, capture: LinuxCredentialCapture, event: JSONObject): Int {
        val fields = nativeCredentialEnvelope(runtime)
        val supply = capture.claim(runtime, event.opt("session"), event.opt("request_id"), event.opt("profile_id"), fields)
        val additional = linuxSessions.firstOrNull { it.handle == runtime }?.connection
        val id = if (additional != null) {
            check(additional.profile.binding() == capture.profile.binding())
            additional.clientKeyId
        } else {
            primaryKeys().getString(LinuxStorageIdentity.hostUserBinding(capture.profile), null)
        }
        val store = if (id == null) checkNotNull(linuxCredentials) else LinuxEnrollment.store(checkNotNull(application), id)
        return store.withPrivateKey { key ->
            NativeBridge.nativeProvideCredentialFor(runtime, supply.session, supply.request, supply.binding, key)
        }
    }

    private fun nativeCredentialEnvelope(runtime: Long): Map<String, Any> {
        val envelope = JSONObject(NativeBridge.nativeCredentialScope(runtime))
        return envelope.keys().asSequence().associateWith { key ->
            val value = envelope.get(key)
            if (value is JSONObject) value.keys().asSequence().associateWith(value::get) else value
        }
    }
    private var linuxMessage: String? = null
    val selectedConnection = mutableStateOf("termux-local")
    val connectionTarget = mutableStateOf("このQuestのTermux")
    val canSelectLinuxRecovery = mutableStateOf(false)
    private var lastConnectRequest: String? = null // connectとcancelをworker上の順序で束縛する。
    private var connectPending = false
    private val settingsOriginStop = RuntimeOriginStop()
    private var cancelledThrough = 0L
    private data class PendingDisconnect(val connectRequest: String?, val session: String?, var request: String? = null)
    private var pendingDisconnect: PendingDisconnect? = null
    private data class TermuxImeRoute(val source: Long, val sourceSession: Long, val focus: KeyboardFocus)
    private val imeReconnect = TermuxImeReconnect<KeyboardFocus>()
    private var termuxImeRoute: TermuxImeRoute? = null // guarded by inputIntents
    private fun clearTermuxImeRoute() {
        TermuxImeWindows.rawInput(false)
        termuxImeRoute?.let { NativeBridge.nativeRouteTermuxIme(it.focus.runtime, 0, 0, 0, 0, 0) }
        termuxImeRoute = null
    }
    private fun syncTermuxImeRoute(primary: JSONObject, eligible: Boolean) {
        val disconnectedFocus = inputIntents.serial {
            val focus = keyboardFocus?.takeIf { eligible && !imeRawBlocked.get() }
            val targetState = focus?.let { if (it.runtime == handle) primary else secondarySnapshot(it.runtime) }
            val route = focus?.let {
                val targetSsh = targetState?.optJSONObject("transport")
                val primarySsh = primary.optJSONObject("transport")
                val (source, transport) = when {
                    targetSsh?.optBoolean("termux_shelf_readable") == true -> it.runtime to targetSsh
                    primarySsh?.optBoolean("termux_shelf_readable") == true -> handle to primarySsh
                    else -> termuxShelf.handle to termuxShelf.snapshot?.optJSONObject("transport")
                }
                if (source > 0 && transport?.optBoolean("termux_shelf_readable") == true)
                    TermuxImeRoute(source, transport.getLong("session"), it) else null
            }
            TermuxImeWindows.rawInput(route != null && targetState?.optJSONObject("app")?.optString("termux_ime") == "ready")
            if (route != termuxImeRoute) {
                if (termuxImeRoute?.focus?.runtime != route?.focus?.runtime || route == null) clearTermuxImeRoute()
                if (route != null) {
                    val target = JSONObject(route.focus.target)
                    val result = NativeBridge.nativeRouteTermuxIme(route.focus.runtime, route.source, target.getLong("session"),
                        target.getLong("window"), route.focus.token.toLong(), route.focus.epoch)
                    if (result == NativeBridge.ACCEPTED) termuxImeRoute = route
                }
            }
            focus?.takeIf { route == null && targetState?.optJSONObject("app")?.optString("mode") == "linux_desktop" }
        }
        val canReconnect = disconnectedFocus != null && registered(LauncherSource.TERMUX.profile) && connectionUi.value.savedToken.isNotEmpty() && termuxShelf.canOpenForIme
        if (imeReconnect.request(disconnectedFocus, canReconnect)) {
            refreshShelfHostOnWorker(LauncherSource.TERMUX)
        }
    }
    private data class KeyboardFocus(val runtime: Long, val epoch: Long, val target: String, val token: String)
    @Volatile private var keyboardFocus: KeyboardFocus? = null
    @Volatile private var imeConnection: ImeSessionConnection? = null // Methods belong to UI; worker only captures this identity.
    class ImeEditorOwner internal constructor(internal val connection:ImeSessionConnection,internal val ticket:Long,internal val token:String) {
        val runtime:Long get()=connection.runtime
        val target:ImeSdkTarget get()=connection.target
        internal var attached=false
        internal var view=java.lang.ref.WeakReference<ImeEditorView>(null)
    }
    private var imeOwner:ImeEditorOwner?=null
    val imeAvailable=mutableStateOf(false)
    private val imeRawBlocked = AtomicBoolean(false)
    private var imeCaptureTicket = 0L // UI owner, invalidated by any external input intention.
    private var imeCaptureEpoch = 0L
    private var imeRawReturn: ImeRawFocusReturn? = null
    @Volatile private var imeInputMessage: InputStatus? = null
    private var imeFrameOrder = 0L // Worker-to-UI ordered packet sequence.
    // Only the product worker polls JNI events. Keep completions with the owner observed
    // at poll time, including a session started on UI while this worker tick is running.
    private var imeCompletionOwner: ImeSessionConnection? = null
    private val imeCompletions = mutableListOf<ImeSessionCompletion>()
    private var imeAndroidReleased: (() -> Boolean)? = null // UI only; captures a WeakReference, never an Activity.
    data class InputTarget(val runtime: Long, val epoch: Long, val identity: String, val target: String)
    @Volatile private var inputTargets: Map<String, InputTarget> = emptyMap()
    private val groupInputGate=AtomicReference(WindowGroupInputGate.unavailable())
    private val groupGeometryCompletions=ConcurrentHashMap<String,String>()
    private fun targetIdentity(target: JSONObject): String = listOf("session","window","scene","generation").joinToString(":") { target.getString(it) }
    val keyboardSummary = mutableStateOf("操作パネルへ入力")
    val inputStatus = mutableStateOf(InputStatus("PREPARING","画面を準備中"))
    private val keyboardCount = AtomicReference<Int?>(null)
    val deviceMetrics = mutableStateOf(DeviceMetricsSnapshot())
    private val latestMetrics = AtomicReference(DeviceMetricsSnapshot())
    fun setKeyboardCount(value: Int?) { if (keyboardCount.getAndSet(value) != value) requestTick() }
    internal val hudDraw = mutableStateOf<HudDrawSample?>(null)
    private val hudTimingConfig = java.util.concurrent.atomic.AtomicLong()
    private val hudTiming = QuestHudTiming()
    private val hudContent = HudContentRate()
    private var hudTimingGeneration = -1L

    internal fun setHudTimingActive(owner: Long, scene: Long, active: Boolean) {
        inputIntents.serial {
            if (!activityScenes.owns(owner, scene)) return@serial
            hudTimingConfig.updateAndGet { old ->
                if ((old and 1L != 0L) == active) old else old + 1
            }
            if (!active) hudDraw.value = null
        }
    }

    private fun sampleHudTiming(runtime: JSONObject) {
        val config = hudTimingConfig.get()
        if (config != hudTimingGeneration) {
            hudTimingGeneration = config
            hudTiming.reset()
            hudContent.reset()
        }
        if (config and 1L == 0L) return
        val now = SystemClock.elapsedRealtime()
        val reading = hudTiming.sample(handle, runtime, now)
        val focus = keyboardFocus
        val focusedRuntime = focus?.runtime ?: 0L
        val state = if (focusedRuntime == handle) runtime else focus?.let { secondarySnapshot(it.runtime) }
        val rate = hudContent.sample(focusedRuntime, state, focus?.let { JSONObject(it.target) }, now)
        ui.post { if (hudTimingConfig.get() == config) hudDraw.value = HudDrawSample(reading, now, rate) }
    }

    fun publishDeviceMetrics(value: DeviceMetricsSnapshot) { latestMetrics.set(value);deviceMetrics.value=value }
    private val inputIntents=InputIntentSerial(SystemClock::elapsedRealtime)
    private val adapterSnapshot=AtomicReference<String?>(null)
    private data class PendingInputFocus(val target: String, val runtime: Long, val ticket: Long, val deadline: Long,
        var resetRequest: String? = null, var resetCompleted: Boolean = false, var focusRequest: String? = null,
        val waitForIme: Boolean = false, val controlsRevision: Long? = null)
    private var pendingInputFocus: PendingInputFocus? = null
    val layoutSummary = mutableStateOf("ターミナルを開くとサイズを変更できます")
    val layoutAvailable = mutableStateOf(false)
    data class WindowChoice(val session: String, val scene: String, val window: String, val slot: Int?, val ambiguous: Boolean=false,
        val desktopRuntime: Long = 0, val target: String? = null, val controlsRevision: Long = -1)
    internal data class FootBackdropChoice(val runtime: Long, val target: String, val slot: Int, val transparent: Boolean)
    internal val footBackdropChoices = mutableStateOf<List<FootBackdropChoice>>(emptyList())
    private var lastFootBackdrops = emptyList<FootBackdropChoice>()

    private fun updateFootBackdrops() {
        val choices = buildList {
            for (shelf in listOf(termuxShelf) + additionalTermux) {
                val runtime = shelf.snapshot ?: continue
                val targets = runtime.optJSONObject("render")?.optJSONArray("targets") ?: continue
                for (i in 0 until targets.length()) {
                    val row = targets.getJSONObject(i)
                    if (!row.isNull("foot_background"))
                        add(FootBackdropChoice(shelf.handle, row.getJSONObject("key").toString(),
                            shelf.slot, row.optBoolean("preserve_client_alpha")))
                }
            }
        }
        if (choices != lastFootBackdrops) {
            lastFootBackdrops = choices
            ui.post { footBackdropChoices.value = choices }
        }
    }

    internal fun toggleFootBackdrop(choice: FootBackdropChoice) { productWorker.execute { safely {
        if (!ownsWorkspaceRuntime(choice.runtime) || choice !in lastFootBackdrops) return@safely
        NativeBridge.nativeCommand(choice.runtime, JSONObject().put("schema", 1).put("type", "set_foot_backdrop")
            .put("request_id", requests.incrementAndGet().toString()).put("target", JSONObject(choice.target))
            .put("opaque", choice.transparent).toString())
    } } }

    val windowChoices = mutableStateOf<List<WindowChoice>>(emptyList())
    private data class TerminalAdding(val session: String, val windows: Set<String>, val request: String,
        val deadline: Long = SystemClock.elapsedRealtime()+8000)
    private var terminalAdding: TerminalAdding? = null
    private var lastWrite = 0L
    private var state = "Starting"
    private var sshState = "未接続"
    private data class TerminalOpen(val nonce: String, var previousSession: String,
        var connectRequest: String? = null, var connectAccepted: Boolean = false,
        var startRequest: String? = null, val deadline: Long = SystemClock.elapsedRealtime()+45000,
        var startupAttempted: Boolean = false, var startupWaiting: Boolean = false,
        var startupDeadline: Long = 0, var retryReady: Boolean = false)
    private var terminalOpen: TerminalOpen? = null // workerだけで操作し、二重clickをcoalesceする。
    private fun clearTerminalOpen() { terminalOpen?.let {TermuxStarter.cancel(it.nonce)};terminalOpen=null }
    val termuxHelp = mutableStateOf(false)
    val terminalBusy = mutableStateOf(false)
    val launcherExpanded = mutableStateOf(false)
    val launcherFavorites = androidx.compose.runtime.mutableStateListOf<String>()
    private var launcherPreferences: android.content.SharedPreferences? = null
    @Volatile private var guiSessionPolicyStore: GuiSessionPolicyStore? = null
    internal val guiSessionPolicy: GuiSessionPolicy
        get() = guiSessionPolicyStore?.current ?: GuiSessionPolicy.Default

    internal fun saveGuiSessionPolicy(input: String): GuiSessionPolicyStore.SaveResult =
        guiSessionPolicyStore?.save(input) ?: GuiSessionPolicyStore.SaveResult.WriteFailed

    fun toggleLauncherFavorite(key: String) {
        if (!launcherFavorites.remove(key)) launcherFavorites.add(key)
        launcherPreferences?.edit()?.putStringSet("favorites", launcherFavorites.toSet())?.apply()
    }

    val launcherUi = mutableStateOf(LauncherUi())
    val launcherFocusReset = mutableStateOf(0L)
    private var launcherState = LauncherUi()
    private var linuxPreviewRequest: String? = null
    private var linuxPreviewEntries: List<LauncherEntry>? = null
    private var linuxPreviewError = false
    private data class CatalogPending(val session: String, val request: String, val path: String?, val kind: String,
        val deadline: Long = SystemClock.elapsedRealtime()+8000)
    private var catalogPending: CatalogPending? = null
    private val termuxCatalogPages = TermuxCatalogPages()
    private val termuxReloadRequested = java.util.concurrent.atomic.AtomicBoolean()
    internal val shelfCatalogs = androidx.compose.runtime.mutableStateMapOf<String, ShelfCatalog>()
    private fun rememberShelfCatalog(host: String, shelf: LauncherUi) {
        pendingOpen?.let { request ->
            if (host == (request.target.ref as? AppRef.Hosted)?.connection)
                request.observe(shelf)
        }
        if (shelf.connected && shelf.catalogComplete && !shelf.menuRefreshFailed && shelfCatalogs[host]?.entries != shelf.entries)
            shelfCatalogs[host] = ShelfCatalog(shelf.entries, System.currentTimeMillis(), null)
    }
    private val panelTextInputs = ConcurrentHashMap.newKeySet<String>()
    fun panelTextInput(key: String, active: Boolean) {
        if (active) {
            TermuxImeWindows.rawInput(false)
            if (panelTextInputs.add(key)) resetInput()
        } else panelTextInputs.remove(key)
    }
    private fun releasePanelTextFocus() {
        if(panelTextInputs.isNotEmpty()) ui.post {launcherFocusReset.value=launcherFocusReset.value+1}
    }
    private fun launcherUpdate(value: LauncherUi) {
        launcherState = value
        val binding = if (value.linux) linuxProfile?.binding() else null
        ui.post {
            launcherUi.value = value
            val source = if (value.linux) binding?.let { "ubuntu:$it" } else "termux-local"
            if (source != null) {
                if (value.linux) shelfCatalogs.keys.filter { it.startsWith("ubuntu:") && it != source }
                    .forEach { shelfCatalogs.remove(it) }
                val previous = shelfCatalogs[source]
                val reason = if (value.linux) LinuxDesktopV3Messages.reason(value.firstFailure) else
                    connectionSummary.value.takeIf { it.contains("SSH") && !value.connected }
                if (value.catalogComplete && !value.menuRefreshFailed) {
                    if (previous?.entries != value.entries || previous?.failure != reason) {
                        shelfCatalogs[source] = ShelfCatalog(value.entries, System.currentTimeMillis(), reason)
                    }
                } else if (reason != null && reason != previous?.failure) {
                    shelfCatalogs[source] = previous?.copy(failure = reason) ?: ShelfCatalog(emptyList(), 0, reason)
                }
            }
        }
    }
    internal fun refreshVisibleShelf() {
        val filter = shelfHostFilter.value
        if (filter == null) refreshLauncherMenu()
        else registeredConnections().firstOrNull { it.profile == filter }?.let(::refreshShelfHost)
    }

    fun showLauncher() {
        if (!launcherExpanded.value) {
            launcherExpanded.value = true
            refreshVisibleShelf()
        }
    }
    fun refreshLauncherMenu() {
        // Keep the configured Ubuntu on the primary slot when the old selector is idle.
        productWorker.execute { safely {
            if (handle != 0L && registered(LauncherSource.UBUNTU.profile) && selectedProfileId != LinuxConnectionProfile.ID && linuxConfigured() &&
                termuxShelf.handle == 0L && !hasLinuxCompanion() && canChangeConnection(snapshot().getJSONObject("runtime"))) {
                selectedProfileId = LinuxConnectionProfile.ID
                refreshLinuxConnection("Ubuntu を使用できます")
            }
            launcherConnections.filterNot { it is LauncherConnection.Windows }.forEach { refreshShelfHost(it.source) }
        } }
    }
    fun reloadLauncher(path: String) { productWorker.execute { safely {
        requestCatalog(JSONObject().put("kind","reload").put("path",path),path)
    } } }
    fun saveLauncher(form: LauncherForm, path: String) { productWorker.execute { safely {
        if(!form.valid()) return@safely
        requestCatalog(JSONObject().put("kind","save").put("path",path).put("definition",form.definition())
            .put("expected_revision",if(path==launcherState.path && !launcherState.builtin) launcherState.revision else JSONObject.NULL),path)
    } } }
    private fun requestCatalog(operation: JSONObject, path: String? = null) {
        if(!runtimeAdmission.open() || handle==0L || catalogPending!=null || selectedProfileId!="termux-local") return
        val runtime=snapshot().getJSONObject("runtime")
        val app=runtime.optJSONObject("app")
        val session=runtime.getJSONObject("transport").optString("session")
        if(app?.optString("state")!="running" || app.optString("mode")!="foot" || app.optString("session")!=session) {
            launcherUpdate(launcherState.copy(message="まずターミナルを開いて接続してください"));return
        }
        val request = requests.incrementAndGet().toString()
        val command = JSONObject()
            .put("schema", 1)
            .put("type", "catalog")
            .put("request_id", request)
            .put("session", session)
            .put("operation", operation)
        val code = NativeBridge.nativeCommand(handle, command.toString())
        if(code==NativeBridge.ACCEPTED) {
            catalogPending=CatalogPending(session,request,path,operation.getString("kind"))
            launcherUpdate(launcherState.copy(busy=true,message=if(operation.getString("kind")=="save") "登録を保存中" else "一覧を読み込み中"))
        } else launcherUpdate(launcherState.copy(message="操作を開始できません（$code）"))
    }
    private fun pumpCatalog(runtime: JSONObject) {
        val recovering = (if (LauncherCapacity.recoveryPending(runtime)) 1 else 0) +
            linuxSessions.count { it.recovering } + additionalTermux.count { it.recovering } +
            if (termuxShelf.recovering) 1 else 0
        val capacity = capacityFor(runtime).copy(recovering = recovering)
        if (publishedCapacity != capacity) {
            publishedCapacity = capacity
            ui.post { launcherCapacity.value = capacity }
        }
        if(!runtimeAdmission.open()) return // Preserve the saving/recovery UI and do not queue automatic catalog work.
        if(selectedProfileId==LinuxConnectionProfile.ID) { pumpLinuxCatalog(runtime); return }
        val transport=runtime.getJSONObject("transport")
        val app=runtime.optJSONObject("app")
        val canStop = pendingDisconnect == null &&
            (connectPending || terminalOpen != null || transport.optInt("owned_connections") > 0)
        val session=transport.optString("session").takeIf { transport.optString("state")=="Ready" &&
            app?.optString("state")=="running" && app.optString("mode")=="foot" && app.optString("session")==it } ?: ""
        if(session!=launcherState.session) {
            catalogPending=null
            termuxCatalogPages.reset()
            termuxReloadRequested.set(false)
            launcherUpdate(LauncherUi(session=session,connected=session.isNotEmpty(),path=launcherState.path,canStop=canStop))
            if(session.isNotEmpty()) requestCatalog(JSONObject().put("kind","reload").put("path",launcherState.path),launcherState.path)
        } else if (launcherState.canStop != canStop) {
            launcherUpdate(launcherState.copy(canStop = canStop))
        }
        val pending = catalogPending
        if (pending == null) {
            if (session.isNotEmpty() && termuxReloadRequested.getAndSet(false)) {
                requestCatalog(JSONObject().put("kind", "reload").put("path", launcherState.path), launcherState.path)
            }
            return
        }
        if(pending.session!=session || SystemClock.elapsedRealtime()>pending.deadline) {
            catalogPending=null;launcherUpdate(launcherState.copy(busy=false, menuRefreshFailed=true, message="読込を確認できませんでした。再読込してください"));return
        }
        val envelope=JSONObject(NativeBridge.nativeCatalogUi(handle)) // UI専用。DiagnosticsStoreへ渡さない。
        if(envelope.optInt("code")!=NativeBridge.ACCEPTED) return
        val value=envelope.getJSONObject("catalog")
        if(value.optString("session")!=pending.session || value.optString("request_id")!=pending.request || value.optBoolean("pending")) return
        catalogPending=null
        val reply=value.optJSONObject("reply")
        if(reply==null) {launcherUpdate(launcherState.copy(busy=false,message=LauncherMessages.error(value.optString("error"))));return}
        val entries=reply.getJSONArray("entries")
        val error=reply.optString("error").takeIf { !reply.isNull("error") }
        val successfulPath=if(error==null) pending.path else null
        if(successfulPath!=null) application?.getSharedPreferences("launcher",Context.MODE_PRIVATE)?.edit()?.putString("path",successfulPath)?.apply()
        val revision = reply.getString("revision")
        val total = reply.getInt("total")
        val offset = reply.getInt("offset")
        val items = (0 until entries.length()).map { i ->
            entries.getJSONObject(i).let { entry ->
                LauncherEntry(entry.getString("id"), entry.getString("label"), entry.getString("icon"),
                    entry.getBoolean("available"), entry.optString("error").takeIf { !entry.isNull("error") })
            }
        }
        val builtin = reply.getBoolean("builtin")
        val builtinFallback = error == "PATH_MISSING" && builtin
        val failed = error != null && !builtinFallback
        val merged = if (failed) null else termuxCatalogPages.append(revision, offset, total, items)
        val complete = merged != null && merged.size == total
        launcherUpdate(launcherState.copy(busy = false, revision = revision, builtin = builtin,
            total = total, offset = 0, path = successfulPath ?: launcherState.path,
            entries = merged ?: if (launcherState.revision == revision) launcherState.entries else emptyList(),
            menuRefreshFailed = failed || merged == null, catalogComplete = complete,
            message = when {
                builtinFallback -> "設定ファイルは未作成です。標準のアプリ一覧を表示します"
                failed -> LauncherMessages.error(error)
                merged == null -> "一覧が変わりました。再読込してください"
                !complete -> "一覧を読み込み中"
                pending.kind == "save" -> "登録しました"
                else -> "アプリを選んで起動できます"
            },
        ))
        if (merged != null && !complete) {
            requestCatalog(JSONObject().put("kind", "page").put("revision", revision).put("offset", merged.size))
        }

    }
    fun launchRegistered(session: String, revision: String, id: String, requested: ((String, Int) -> Unit)? = null) {
        if(linuxV3Active() && launcherUi.value.linux) requested?.invoke("",NativeBridge.STALE)
        else if(launcherUi.value.linux) launchLinuxDesktop(session,revision,id,requested)
        else launchCatalogTerminal(session,JSONObject().put("kind","registered").put("revision",revision).put("id",id),requested)
    }
    /** Normal v3 click carries the exact rendered selection context; no caller-supplied nonce or storage. */
    fun launchRegistered(runtime:Long,capture:String,session:String,revision:String,id:String) {
        launchLinuxDesktopV3(runtime,capture,session,revision,id)
    }
    internal fun launchInPlace(state: LauncherUi, id: String, pose: JSONObject, scene: Long) {
        if (!state.v3 || scene <= 0 || scene != currentSceneEpoch() || !PanelPoseCodec.valid(pose)) return
        launchLinuxDesktopV3(state.runtime, state.capture, state.session, state.revision, id, pose.toString(), scene)
    }
    internal fun cancelLauncherPlacement() {
        placementEpoch.incrementAndGet()
        launcherPlacements.clear()
    }

    private fun queueLauncherPlacement(runtime: Long, intent: LauncherPlacement) {
        val now = SystemClock.elapsedRealtime()
        launcherPlacements.entries.removeIf { (owner, pending) ->
            pending.deadline <= now || pending.epoch != placementEpoch.get() || !ownsWorkspaceRuntime(owner)
        }
        if (intent.epoch == placementEpoch.get()) launcherPlacements[runtime] = intent
    }

    internal fun applyLauncherPlacement(runtime: Long, report: JSONObject) {
        val intent = launcherPlacements[runtime] ?: return
        if (intent.epoch != placementEpoch.get() || intent.scene != currentSceneEpoch() ||
            intent.deadline <= SystemClock.elapsedRealtime() || xrState.get() != "FOCUSED") {
            launcherPlacements.remove(runtime, intent)
            return
        }
        val transport = report.optJSONObject("transport")?.optJSONObject("desktop_v3_transport") ?: return
        if (transport.optString("launch_request") != intent.request ||
            transport.optString("session") != intent.session || transport.optBoolean("terminal_observed")) return
        if (!LinuxDesktopV3Status.observe(runtime, intent.session, report, null).ready) return
        val ready = report.optJSONObject("desktop_v3_presentation") ?: return
        val target = report.optJSONObject("desktop_v3_sdk_target")?.optJSONObject("target") ?: return
        if (ready.optString("state") != "ready" || target.optString("window") != ready.optString("main") ||
            target.optString("session") != intent.session || target.optString("scene") != intent.scene.toString()) return
        if (launcherPlacements.remove(runtime, intent) && intent.epoch == placementEpoch.get()) {
            val request = submitPose(target, JSONObject(intent.pose), runtime)
            if (request != null) forgetPose(request)
            else ui.post { launcherPlacementMessage.value = "起動しました。窓は既定の位置にあります。" }
        }
    }
    val launcherPlacementMessage = mutableStateOf("")
    fun launchFile(form: LauncherForm, requested: ((String, Int) -> Unit)? = null) {
        if(form.valid()) launchCatalogTerminal(launcherUi.value.session,JSONObject().put("kind","temporary").put("definition",form.definition()), requested)
    }
    private fun launchCatalogTerminal(expectedSession: String, target: JSONObject, requested: ((String, Int) -> Unit)? = null) {
        val payload=target.toString()
        productWorker.execute { safely {
            if(handle==0L || selectedProfileId!="termux-local" || terminalAdding!=null || terminalOpen!=null || pendingDisconnect!=null) return@safely
            val runtime=snapshot().getJSONObject("runtime");val app=runtime.optJSONObject("app")
            admitLaunch(runtime) ?: return@safely
            if(app?.optString("session")!=expectedSession || runtime.getJSONObject("transport").optString("session")!=expectedSession ||
                app.optString("state")!="running" || app.optString("mode")!="foot") {
                launcherUpdate(launcherState.copy(message="接続後に一覧を再読込してください"));return@safely
            }
            val windows=app.getJSONArray("windows")
            if(windows.length()>=WindowBudget.MAX_WINDOWS) {launcherUpdate(launcherState.copy(message="ウィンドウ上限です。不要な窓を閉じてください"));return@safely}
            releasePanelTextFocus()
            val request=requests.incrementAndGet().toString()
            val code=NativeBridge.nativeCommand(handle,JSONObject().put("schema",1).put("type","launch_terminal").put("request_id",request)
                .put("session",expectedSession).put("target",JSONObject(payload)).toString())
            if(code==NativeBridge.ACCEPTED) {
                terminalError=null
                terminalAdding=TerminalAdding(expectedSession,(0 until windows.length()).map {windows.getJSONObject(it).getString("window")}.toSet(),request)
                launcherUpdate(launcherState.copy(message="起動中"))
            } else launcherUpdate(launcherState.copy(message="起動できません（$code）"))
            requested?.invoke(request, code) // enqueue受理。起動完了/登録/描画のACKではない。
        } }
    }
    private var termuxRequests=0L
    private var termuxSuccesses=0L
    private var termuxFailures=0L
    private var terminalError: String? = null
    val summary = mutableStateOf("Starting")
    val credentialSummary = mutableStateOf("鍵を確認中")
    val connectionSummary = mutableStateOf("未接続")
    data class ConnectionUi(val publicKey:String="",val username:String="",val hostKey:String="",val savedToken:String="",
        val canSave:Boolean=false,val message:String="設定を読み込み中")
    val connectionUi=mutableStateOf(ConnectionUi())
    data class LinuxConnectionUi(val publicKey:String="",val displayName:String="Linux desktop",val host:String="",val port:String="22",
        val username:String="",val hostKey:String="",val savedBinding:String="",val pinsJson:String="",val pinsToken:String="",
        val pinsReady:Boolean=false,val canSave:Boolean=false,val message:String="設定を読み込み中",
        val backend:LinuxDesktopBackend=LinuxDesktopBackend.V2,val v3Json:String="",val settingsCapture:String="",
        val canResume:Boolean=false,val savePhase:String="idle",val firstFailure:String?=null,val cleanupFailure:String?=null,
        val settingsStatus:String="UNCONFIGURED", val clientKeyId: String? = null) {
        override fun toString() = "LinuxConnectionUi(<private>)"
    }
    val linuxConnectionUi=mutableStateOf(LinuxConnectionUi())
    private var connectionEditable=false

    private val settingsSave: RuntimeSaveCoordinator by lazy { RuntimeSaveCoordinator(runtimeAdmission, sdkRetirement,
        object : RuntimeSaveCoordinator.Port {
            override fun now() = SystemClock.elapsedRealtime()
            override fun currentRuntime() = handle
            override fun observe(runtime:Long):NativeReclamation {
                val value=JSONObject(NativeBridge.nativeSnapshot(runtime))
                val result=NativeReclamation.decode(runtime,value)
                lastSaveSnapshot=value
                return result
            }
            override fun stopOrigin(runtime:Long):Boolean {
                if(handle!=runtime) return false
                val state=JSONObject(NativeBridge.nativeSnapshot(runtime)).getJSONObject("runtime")
                val session=state.getJSONObject("transport").optString("session").takeIf {it.toLongOrNull()?.let {n->n>0}==true}
                linuxAction=null;linuxCatalog=null;linuxV3Catalog=null
                linuxCredentialCapture?.close();linuxCredentialCapture=null
                // Connect's command_complete may precede SessionId allocation. Keep cancelling the
                // original request, and distinguish queue acceptance from the actual completion.
                lastConnectRequest?.let {cancelledThrough=maxOf(cancelledThrough,it.toLong())}
                return settingsOriginStop.step(runtime,lastConnectRequest,session,{requests.incrementAndGet().toString()}) {target,request ->
                    NativeBridge.nativeCommand(runtime,JSONObject().put("schema",1).put("request_id",request)
                        .put("type",target.type).put(target.field,target.value).toString())
                }
            }
            override fun connectForRecovery(runtime:Long):Boolean {
                if(handle!=runtime || settingsSave.operation?.runtime!=runtime) return false
                return enqueueConnect(recoveryOwner=true)!=null
            }
            override fun recoverOrigin(runtime:Long):Boolean {
                if(handle!=runtime || settingsSave.operation?.runtime!=runtime) return false
                val transport=JSONObject(NativeBridge.nativeSnapshot(runtime)).getJSONObject("runtime").getJSONObject("transport")
                val session=transport.getString("session")
                val request=requests.incrementAndGet().toString()
                val type=if(linuxV3Active()) "linux_desktop_v3_recover" else "linux_desktop_recover"
                val code=NativeBridge.nativeCommand(runtime,JSONObject().put("schema",1).put("type",type)
                    .put("request_id",request).put("session",session).toString())
                if(code==NativeBridge.ACCEPTED) linuxAction=LinuxAction("recover",session,request)
                return code==NativeBridge.ACCEPTED
            }
            override fun requestRuntimeStop(runtime:Long):Int {
                if(handle!=runtime) return NativeBridge.STALE
                invalidateRuntimeInput()
                return NativeBridge.nativeRequestStop(runtime)
            }
            override fun destroyRuntime(runtime:Long):Int {
                val code=NativeBridge.nativeDestroy(runtime)
                if(code==NativeBridge.ACCEPTED) lastStop.set(JSONObject().put("handle",runtime.toString())
                    .put("native_destroy_accepted",true).put("snapshot",checkNotNull(lastSaveSnapshot)).toString())
                return code
            }
            override fun runtimeDestroyed(runtime:Long) {
                check(handle==runtime)
                handle=0L
                clearRetiredRuntime(runtime)
            }
        }) }

    internal val ubuntuSystemdSettings = mutableStateOf(UbuntuSystemdSettingsUi())
    private fun systemdPreference() = checkNotNull(application).getSharedPreferences("ubuntu_systemd", Context.MODE_PRIVATE)
    private fun systemdPin(settings: LinuxDesktopSettingsRepository.Snapshot?): UbuntuSystemdPin? =
        settings?.storageRecord?.let { systemdPreference().getString(UbuntuSystemdPin.key(it), null) }
            ?.let(UbuntuSystemdPin::decode)
    private fun linuxSystemdActive() = systemdPin(linuxSettings) != null
    private fun linuxV3Active() = !linuxSystemdActive() && linuxSettings?.backend==LinuxDesktopBackend.V3 && linuxSettings?.ready==true

    internal fun saveUbuntuSystemd(expectedStorage: String?, pin: UbuntuSystemdPin?) {
        productWorker.execute {
            var message = "Ubuntu の起動方式を保存しました"
            try {
                val saved = checkNotNull(linuxSettingsStore).load()
                val storage = checkNotNull(saved.storageRecord)
                val key = UbuntuSystemdPin.key(storage)
                check(saved.ready && saved.captureToken == runtimeSettingsCapture && key == expectedStorage)
                check(handle != 0L && canChangeConnection(snapshot().getJSONObject("runtime")))
                stopRuntime()
                val editor = systemdPreference().edit()
                if (pin == null) editor.remove(key) else editor.putString(key, pin.encode().toString())
                check(editor.commit())
            } catch (_: Exception) {
                message = "保存できませんでした。対象の Ubuntu アプリと回収の終了を確認してください"
            } finally {
                safely {
                    if (handle == 0L && runtimeAdmission.open()) startRuntime()
                    refreshLinuxConnection(message)
                }
            }
        }
    }
    private fun primaryKeyAvailable() = linuxIdentity != null || linuxProfile?.let {
        primaryKeys().contains(LinuxStorageIdentity.hostUserBinding(it))
    } == true
    private fun linuxConfigured() = primaryKeyAvailable() && linuxSettings?.let { it.ready && it.ipv4Endpoint } == true
    private fun reloadLinuxSettings(): LinuxDesktopSettingsRepository.Snapshot =
        checkNotNull(linuxSettingsStore).load().also { linuxSettings = it }
    private fun invalidateRuntimeInput() {
        resetInput();invalidateImeConnection();pendingInputFocus=null
        keyboardFocus=null;inputTargets=emptyMap();groupInputGate.set(WindowGroupInputGate.unavailable())
        windowOperation.set(null);windowOperationCompletions.clear()
        clearTerminalOpen();terminalAdding=null
    }
    private fun settingsCanSave() = runtimeAdmission.open() && !debugSdkLease.blocksProduct() &&
        probeRecovery.canStartNormal() && linuxSettings?.status !in setOf(LinuxDesktopSettingsRepository.Status.BLOCKED,
            LinuxDesktopSettingsRepository.Status.SAVE_PENDING)

    fun saveLinuxV3Configuration(draft:LinuxConnectionDraft,raw:String,expectedCaptureToken:String,confirmed:Boolean) {
        productWorker.execute {
            try {
                check(settingsCanSave()) {"SAVE_ADMISSION_CLOSED"}
                val request=checkNotNull(linuxSettingsStore).prepare(expectedCaptureToken,draft,LinuxDesktopBackend.V3,raw,confirmed)
                beginLinuxSettingsSave(request)
            } catch(_:Exception) { refreshLinuxConnection("保存要求を受け付けられません。設定の版・上限・確認欄と現在の保存状態を確認してください。") }
        }
    }
    fun switchLinuxBackendV2(expectedCaptureToken:String,confirmed:Boolean) { productWorker.execute {
        try {
            check(settingsCanSave()) {"SAVE_ADMISSION_CLOSED"}
            val saved=checkNotNull(linuxSettingsStore).load()
            require(saved.captureToken==expectedCaptureToken) {"SETTINGS_STALE"}
            val pins=checkNotNull(saved.v2Pins?.forProfile(saved.profile)) {"DESKTOP_PINS_REQUIRED"}
            beginLinuxSettingsSave(checkNotNull(linuxSettingsStore).prepare(expectedCaptureToken,null,LinuxDesktopBackend.V2,pins.json(),confirmed))
        } catch(_:Exception) {refreshLinuxConnection("v2へ切り替えられません。現在の接続先に対応するv2転送情報を確認してください。")}
    } }
    private fun beginLinuxSettingsSave(request:LinuxDesktopSettingsRepository.SaveRequest) {
        check(settingsCanSave()) {"SAVE_ADMISSION_CLOSED"}
        // Byte accounting only. These fixed-width values are never published or passed to native;
        // E1 remains the only storage ID generator. Actual saved IDs have these exact ASCII widths.
        val preflight=if(request.backend==LinuxDesktopBackend.V3) {
            val sizeOnly=LinuxStorageRecord.from(StorageCapture.from(checkNotNull(identity).installation,request.nextProfile),
                StorageInstallationId("0".repeat(32)),ProfileStorageId("0".repeat(32)))
            LinuxRuntimeConfiguration.build(baseRuntimeConfig(),request.nextProfile,
                configuration=checkNotNull(request.intent.configuration),storage=sizeOnly)
        } else LinuxRuntimeConfiguration.build(baseRuntimeConfig(),request.nextProfile,v2Pins=checkNotNull(request.intent.pins))
        LinuxRuntimeConfiguration.bounded(BuildHooks.runtimeConfiguration(preflight))
        if(handle==0L) {
            check(!everAllocatedRuntime) {"SAVE_OWNER_UNKNOWN"}
            // First allocation only. No Linux profile/connection is admitted into this owner.
            handle=NativeBridge.nativeCreate(LinuxRuntimeConfiguration.bounded(baseRuntimeConfig().toString()))
            everAllocatedRuntime=handle>0L
            finishRuntimeStart()
        }
        check(handle>0L) {"SAVE_OWNER_UNKNOWN"}
        settingsRequest = request
        settingsProgressStamp = null
        settingsOriginStop.reset()
        settingsSave.begin(handle,request.captureToken) {barrier ->
            val saved=checkNotNull(linuxSettingsStore).save(request,barrier)
            acceptSavedSettings(saved)
        }
        clearTerminalOpen();terminalAdding=null;catalogPending=null
        themeImportToken=null;themeRequests.clear();themeImportMessage=null
        invalidateRuntimeInput()
        refreshLinuxConnection("設定を保存するため、現在のアプリとウィンドウの回収を開始しました。")
    }
    private fun acceptSavedSettings(saved:LinuxDesktopSettingsRepository.Snapshot) {
        require(saved.ready) {"SETTINGS_READBACK_INVALID"}
        val reread=checkNotNull(linuxSettingsStore).load()
        require(reread.ready && reread.captureToken==saved.captureToken && reread.intentToken==saved.intentToken) {"SETTINGS_READBACK_INVALID"}
        // Includes profile, paths, storage, escaping and debug additions. Still inside the closed epoch.
        runtimeConfigFor(reread)
        linuxSettings=reread
    }
    fun resumeLinuxSettings(expectedCaptureToken:String) {
        val requestedOwner=runtimeAdmission.activeOwner()
        worker.execute {
        try {
            val operation=settingsSave.operation ?: error("SAVE_OWNER_UNKNOWN")
            check(settingsSave.active && operation.owner===requestedOwner && runtimeAdmission.owns(operation.owner)) {"SAVE_OWNER_UNKNOWN"}
            require(checkNotNull(linuxSettingsStore).load().captureToken==expectedCaptureToken) {"SETTINGS_STALE"}
            if(operation.canResumePublication) {
                val request=checkNotNull(settingsRequest)
                val current=checkNotNull(linuxSettingsStore).load()
                require(current.captureToken==expectedCaptureToken) {"SETTINGS_STALE"}
                if(current.intentToken==request.intentToken) {
                    check(settingsSave.resumePublication(request.captureToken,expectedCaptureToken) {barrier ->
                        acceptSavedSettings(checkNotNull(linuxSettingsStore).resume(expectedCaptureToken,barrier))
                    })
                } else {
                    // Only an unchanged pre-intent capture may retry the original request.
                    require(current.captureToken==request.expectedSnapshotToken && current.intentToken==request.expectedIntentToken) {"SETTINGS_STALE"}
                    check(settingsSave.resumePublication(request.captureToken,request.captureToken) {barrier ->
                        acceptSavedSettings(checkNotNull(linuxSettingsStore).save(request,barrier))
                    })
                }
            } else check(settingsSave.continueReclamation()) {"SAVE_RECOVERY_UNAVAILABLE"}
            pumpSettingsSave()
        } catch(_:Exception) {refreshLinuxConnection("元の保存要求と回収証拠を確認できません。設定とjournalを保持しています。利用可能な回収操作を確認してください。")}
    } }
    private fun pumpSettingsSave() {
        settingsSave.poll()
        val op=settingsSave.operation ?: return
        if(op.phase==RuntimeSaveCoordinator.Phase.COMMITTED && settingsCompletedEpoch!=op.owner.epoch) {
            settingsCompletedEpoch=op.owner.epoch
            reloadLinuxSettings()
            refreshLinuxConnection("設定全体の保存と再読を確認しました。明示的に接続し、アプリを確認してください。")
            if(handle==0L) startRuntime()
            return
        }
        val stamp="${op.owner.epoch}:${op.phase}:${op.firstFailure}:${op.cleanupFailure}:${op.canRecover}"
        if(stamp!=settingsProgressStamp) {
            settingsProgressStamp=stamp
            if(op.phase==RuntimeSaveCoordinator.Phase.SAVE_PENDING) reloadLinuxSettings()
            refreshLinuxConnection(when(op.phase) {
                RuntimeSaveCoordinator.Phase.ORIGIN_STOPPING -> "アプリ・転送・全世代ウィンドウを回収しています。"
                RuntimeSaveCoordinator.Phase.RECOVERING -> "元の接続先と保存要求を保持して、前回の処理を回収しています。"
                RuntimeSaveCoordinator.Phase.RECOVERY_REQUIRED -> if(op.canRecover) "回収が未完了です。「前回の回収」で元の処理を回復してから保存を続けます。"
                    else "旧所有者の回収を確認できません。設定とjournalを保持しています。現在利用できるRecoverはありません。"
                RuntimeSaveCoordinator.Phase.RUNTIME_STOPPING -> "接続・診断パネルを含むRuntime全体の停止を確認しています。"
                RuntimeSaveCoordinator.Phase.SAVE_PENDING -> "保存は未完了です。元の設定と保存要求を確認し、利用可能な再開操作を選んでください。"
                else -> "設定の状態を確認してください。"
            })
        }
    }

    private fun refreshConnection(message:String) {
        val profile=profiles.optJSONObject(0)?.let {ConnectionProfile.parse(it.getString("username"),it.getString("host_key"))}
        val publicKey=identity?.publicKey ?: ""
        val editable=connectionEditable
        ui.post {connectionUi.value=ConnectionUi(publicKey,profile?.username ?: "",profile?.hostKey ?: "",profile?.token ?: "",editable,message)}
    }
    private fun canChangeConnection(runtime:JSONObject):Boolean = ConnectionAdmission.canChange(runtime,
        !runtimeAdmission.open() || debugSdkLease.blocksProduct() || connectPending || pendingDisconnect!=null ||
            terminalOpen!=null || linuxAction!=null || hasLinuxCompanion())
    fun saveConnection(username:String,hostKey:String,expected:String,confirmed:Boolean) {
        productWorker.execute {
            try {
                check(handle!=0L && canChangeConnection(snapshot().getJSONObject("runtime"))) {"CONNECTION_BUSY"}
                val previous=profiles.optJSONObject(0)?.let {ConnectionProfile.parse(it.getString("username"),it.getString("host_key"))}
                ConnectionProfile.replacement(previous,expected,username,hostKey,confirmed)
                stopRuntime() // SDKの回収を完了してからpinを変更。停止失敗なら保存しない。
                val saved=checkNotNull(credentials).saveProfile(checkNotNull(identity),username,hostKey,expected,confirmed)
                profiles=JSONArray().put(saved)
                registerLocalProfile(LauncherSource.TERMUX)
                refreshConnection("保存しました。Termuxでsshdを起動し「ターミナルを開く」を押してください。")
            } catch(_:Exception) {
                refreshConnection("保存できませんでした。切断状態と公開鍵を確認し、設定を開き直してください。")
            } finally {safely {if(handle==0L) startRuntime()}}
        }
    }

    private fun linuxPins(): LinuxDesktopPins? = linuxSavedPins?.forProfile(linuxProfile)
    private fun canSelectRecovery(runtime:JSONObject):Boolean {
        return runtimeAdmission.open() && selectedProfileId!=LinuxConnectionProfile.ID && linuxConfigured() &&
            ConnectionAdmission.canSelectRecovery(runtime,
                debugSdkLease.blocksProduct() || connectPending || pendingDisconnect!=null || terminalOpen!=null)
    }
    private fun refreshLinuxConnection(message:String) {
        val profile=linuxProfile
        val settings=linuxSettings
        val saving=settingsSave.operation?.takeIf {settingsSave.active}
        val request=settingsRequest
        val resumableFiles=settings?.captureToken!=null && request!=null &&
            ((settings.intentToken==request.intentToken && (settings.canResume || settings.ready)) ||
                (settings.captureToken==request.expectedSnapshotToken && settings.intentToken==request.expectedIntentToken &&
                    settings.status !in setOf(LinuxDesktopSettingsRepository.Status.BLOCKED,LinuxDesktopSettingsRepository.Status.SAVE_PENDING)))
        val canResume=saving?.let {it.canResumePublication && resumableFiles ||
            it.canRetryReclamation && handle==it.runtime ||
            it.phase==RuntimeSaveCoordinator.Phase.RECOVERY_REQUIRED && (it.canRecover || it.observation?.originRetired==true)}==true
        val owner = profile?.let(LinuxStorageIdentity::hostUserBinding)
        val publicKey = owner?.let { primaryKeys().getString("public.$it", null) } ?: linuxIdentity?.publicKey.orEmpty()
        val value=LinuxConnectionUi(publicKey,profile?.displayName ?: "Linux desktop",profile?.host ?: "",
            profile?.port?.toString() ?: "22",profile?.username ?: "",profile?.hostKey ?: "",profile?.binding() ?: "",
            linuxSavedPins?.pins?.json() ?: "",linuxSavedPins?.token ?: "",linuxPins()!=null,settingsCanSave(),message,
            backend=settings?.backend ?: LinuxDesktopBackend.V2,v3Json=settings?.v3Configuration?.configuration?.json() ?: "",
            settingsCapture=settings?.captureToken ?: "",canResume=canResume,savePhase=saving?.phase?.name?.lowercase() ?: "idle",
            firstFailure=saving?.firstFailure,cleanupFailure=saving?.cleanupFailure,settingsStatus=settings?.status?.name ?: "UNCONFIGURED", clientKeyId=owner?.let { primaryKeys().getString(it, null) })
        val target=if(selectedProfileId==LinuxConnectionProfile.ID) profile?.let {"${it.displayName} · ${it.host}:${it.port}"} ?: "別のLinux（未設定）" else "このQuestのTermux"
        val selected=selectedProfileId
        val systemd = UbuntuSystemdSettingsUi(
            supported = settings?.ready == true && settings.storageRecord != null,
            pin = runCatching { systemdPin(settings) }.getOrNull(),
            storage = settings?.storageRecord?.let(UbuntuSystemdPin::key),
            message = message,
        )
        ui.post {
            linuxConnectionUi.value=value;selectedConnection.value=selected;connectionTarget.value=target
            ubuntuSystemdSettings.value = systemd
        }
        if(!runtimeAdmission.open()) {
            val displayPhase=if(saving?.phase in setOf(RuntimeSaveCoordinator.Phase.ORIGIN_STOPPING,RuntimeSaveCoordinator.Phase.RUNTIME_STOPPING)) "stopping"
                else if(saving!=null || settings?.status==LinuxDesktopSettingsRepository.Status.SAVE_PENDING) "save_pending" else "configuration_mismatch"
            launcherUpdate(launcherState.copy(linux=selected==LinuxConnectionProfile.ID,connected=false,busy=true,entries=emptyList(),
                canConnect=false,canInspect=false,canDiscover=false,canStop=false,canRecover=saving?.canRecover==true,message=message,
                v3=settings?.backend==LinuxDesktopBackend.V3 || settingsRequest?.backend==LinuxDesktopBackend.V3,
                phase=displayPhase,firstFailure=saving?.firstFailure,cleanupFailure=saving?.cleanupFailure))
            ui.post {terminalBusy.value=true;connectionSummary.value=message}
        }
    }
    fun selectConnection(profileId:String) { productWorker.execute { safely {
        if(profileId !in setOf("termux-local",LinuxConnectionProfile.ID) || profileId==selectedProfileId) return@safely
        val runtime=if(handle!=0L) snapshot().getJSONObject("runtime") else null
        if(runtime==null || !(canChangeConnection(runtime) || profileId==LinuxConnectionProfile.ID && canSelectRecovery(runtime))) {
            refreshLinuxConnection("前の接続とウィンドウの終了を確認してから切り替えてください。");return@safely
        }
        // 保存・起動・再接続は行わず、次の明示操作で使う接続先だけを変更する。
        check(checkNotNull(application).getSharedPreferences("connections",Context.MODE_PRIVATE).edit().putString("selected",profileId).commit())
        selectedProfileId=profileId;linuxCatalog=null;linuxMessage=null;catalogPending=null
        linuxPreviewEntries=null;linuxPreviewError=false
        launcherUpdate(LauncherUi(path=launcherState.path,linux=profileId==LinuxConnectionProfile.ID))
        refreshLinuxConnection("接続先を選択しました。設定を確認して接続してください。")
    } } }
    fun saveLinuxConnection(draft:LinuxConnectionDraft,expectedBinding:String,confirmed:Boolean) { productWorker.execute {
        try {
            val settings=checkNotNull(linuxSettingsStore).load()
            require(settings.profile?.binding()==expectedBinding.ifEmpty {null}) {"PROFILE_CHANGED"}
            if(!settings.legacyAllowed) {
                beginLinuxSettingsSave(checkNotNull(linuxSettingsStore).prepareProfile(checkNotNull(settings.captureToken),draft,confirmed))
                return@execute
            }
            check(handle!=0L && canChangeConnection(snapshot().getJSONObject("runtime"))) {"CONNECTION_BUSY"}
            require(linuxProfile?.binding()==expectedBinding.ifEmpty {null}) {"PROFILE_CHANGED"}
            LinuxConnectionProfile.propose(draft,checkNotNull(identity).installation,linuxProfile)
            require(confirmed) {"PIN_CONFIRMATION_REQUIRED"}
            stopRuntime()
            checkNotNull(linuxProfileStore).save(draft,expectedBinding.ifEmpty {null},confirmed)
            reloadLinuxSettings()
            linuxCatalog=null
            refreshLinuxConnection("接続先を保存しました。転送用ファイルの確認情報も、この接続先に対して確認・保存してください。")
        } catch(_:Exception) {
            // publish後のreadback失敗も古いbindingに戻さず、保存済み状態を読み直す。
            runCatching {reloadLinuxSettings()}
            refreshLinuxConnection("保存できませんでした。終了状態と接続先・ホスト鍵を確認し、設定を開き直してください。")
        } finally {safely {if(handle==0L && runtimeAdmission.open()) startRuntime()}}
    } }
    fun saveLinuxPins(raw:String,expectedBinding:String,expectedToken:String,confirmed:Boolean) { productWorker.execute {
        try {
            val settings=checkNotNull(linuxSettingsStore).load()
            require(settings.profile?.binding()==expectedBinding && (settings.v2Pins?.token ?: "")==expectedToken) {"PROFILE_CHANGED"}
            if(!settings.legacyAllowed) {
                beginLinuxSettingsSave(checkNotNull(linuxSettingsStore).prepare(checkNotNull(settings.captureToken),null,LinuxDesktopBackend.V2,raw,confirmed))
                return@execute
            }
            check(handle!=0L && canChangeConnection(snapshot().getJSONObject("runtime"))) {"CONNECTION_BUSY"}
            val profile=checkNotNull(linuxProfile)
            require(profile.binding()==expectedBinding) {"PROFILE_CHANGED"}
            LinuxDesktopPins.parse(raw);require(confirmed) {"PIN_CONFIRMATION_REQUIRED"}
            stopRuntime()
            checkNotNull(linuxPinsStore).save(profile,raw,expectedToken.ifEmpty {null},confirmed)
            reloadLinuxSettings()
            linuxCatalog=null
            refreshLinuxConnection("転送用ファイルの確認情報を保存しました。明示的に接続して、利用できるアプリを確認できます。")
        } catch(_:Exception) {
            runCatching {reloadLinuxSettings()}
            refreshLinuxConnection("保存できませんでした。接続先と、固定builderから取得した確認情報を確認してください。")
        } finally {safely {if(handle==0L && runtimeAdmission.open()) startRuntime()}}
    } }
    fun inspectLinuxDesktop(requested:((String,Int)->Unit)?=null) { linuxDesktopAction("inspect",requested) }
    fun recoverLinuxDesktop() {
        val requestedOwner=runtimeAdmission.activeOwner()
        if(!runtimeAdmission.open()) worker.execute {
            if(requestedOwner!=null && runtimeAdmission.owns(requestedOwner) && settingsSave.operation?.owner===requestedOwner && settingsSave.active) {
                if(!settingsSave.continueReclamation()) refreshLinuxConnection("元の回収証拠が不足しているためRecoverを開始できません。設定とjournalを保持しています。")
                else pumpSettingsSave()
            }
        } else linuxDesktopAction("recover")
    }
    private fun linuxDesktopAction(kind:String,requested:((String,Int)->Unit)?=null) { productWorker.execute { safely {
        if (kind == "inspect" && launcherState.canDiscover) {
            discoverLinuxDesktop(requested)
            return@safely
        }
        if(linuxV3Active()) { linuxDesktopV3Action(kind,requested);return@safely }
        if(handle==0L || selectedProfileId!=LinuxConnectionProfile.ID || linuxAction!=null || pendingDisconnect!=null) {
            requested?.invoke("",NativeBridge.NOT_READY);return@safely
        }
        val transport=snapshot().getJSONObject("runtime").getJSONObject("transport")
        if(transport.optString("profile_id")!=LinuxConnectionProfile.ID || transport.optInt("owned_connections")!=1) {
            requested?.invoke("",NativeBridge.NOT_READY);return@safely
        }
        val permitted=when(kind) {
            "inspect" -> transport.optString("state") == "ProbeReady" && !transport.optBoolean("desktop_pending")
            "recover" -> transport.optString("state")=="CleanupPending" && transport.optBoolean("desktop_pending") && transport.isNull("desktop")
            else -> false
        }
        if(!permitted) {requested?.invoke("",NativeBridge.NOT_READY);return@safely}
        val session=transport.getString("session");val request=requests.incrementAndGet().toString()
        val code=NativeBridge.nativeCommand(handle,JSONObject().put("schema",1).put("type","linux_desktop_$kind")
            .put("request_id",request).put("session",session).toString())
        if(code==NativeBridge.ACCEPTED) {
            linuxAction=LinuxAction(kind,session,request);linuxCatalog=null;linuxMessage=null
        } else linuxMessage="操作を開始できません。接続状態を確認してください。"
        requested?.invoke(request,code)
    } } }
    private fun launchLinuxDesktop(session:String,revision:String,id:String,requested:((String,Int)->Unit)?) { productWorker.execute { safely {
        if(handle==0L || linuxV3Active() || selectedProfileId!=LinuxConnectionProfile.ID || linuxAction!=null || pendingDisconnect!=null || connectPending) {
            requested?.invoke("",NativeBridge.NOT_READY);return@safely
        }
        val catalog=linuxCatalog
        val runtime=snapshot().getJSONObject("runtime");val transport=runtime.getJSONObject("transport")
        if (admitLaunch(runtime, LauncherSource.UBUNTU) == null) {
            requested?.invoke("", NativeBridge.NOT_READY); return@safely
        }
        if(catalog?.accepts(session,revision,id)!=true || transport.optString("session")!=session ||
            transport.optString("profile_id")!=LinuxConnectionProfile.ID || transport.optString("state")!="DesktopReady" ||
            (runtime.optJSONObject("app")?.optString("state") ?: "stopped")!="stopped") {
            linuxMessage="接続先とアプリ一覧を確認してから起動してください。";requested?.invoke("",NativeBridge.STALE);return@safely
        }
        releasePanelTextFocus()
        val request=requests.incrementAndGet().toString()
        val code=NativeBridge.nativeCommand(handle,JSONObject().put("schema",1).put("type","linux_desktop_launch")
            .put("request_id",request).put("session",session).put("selection",catalog.selection()).toString())
        if(code==NativeBridge.ACCEPTED) {linuxAction=LinuxAction("launch",session,request);linuxMessage=null}
        else linuxMessage="起動を開始できません。接続と前回の終了状態を確認してください。"
        requested?.invoke(request,code)
    } } }
    private data class SystemdWindowRequest(val runtime: Long, val id: String, val deadline: Long)
    private var systemdWindowRequest: SystemdWindowRequest? = null
    private var systemdCatalogSession: String? = null
    private var systemdCatalog = emptyList<LauncherEntry>()

    private fun updateSystemdCatalog(session: String, chromeAvailable: Boolean, refresh: Boolean) {
        if (!refresh && systemdCatalogSession == session) return
        val entries = UbuntuSystemdLauncher.readCatalog(handle, session, chromeAvailable)
        systemdCatalogSession = session.takeIf { entries != null }
        systemdCatalog = entries.orEmpty()
    }

    private fun systemdAppOwners(primary: JSONObject): Map<String, Pair<Long, JSONObject>> {
        val runtimes = listOf(handle to primary) + linuxSessions.filter { it.connection == null }
            .mapNotNull { item -> item.snapshot?.let { item.handle to it } }
        return buildMap {
            for (owner in runtimes) {
                val report = UbuntuSystemdLauncher.report(owner.second) ?: continue
                val app = report.opt("app_id") as? String ?: continue
                if (report.optString("phase") in setOf("starting", "forwarded", "running", "stopping"))
                    putIfAbsent(app, owner)
            }
        }
    }

    private fun launchSystemdApp(expected: LauncherUi, entry: LauncherEntry) {
        productWorker.execute { safely {
            if (handle == 0L || !linuxSystemdActive() || !runtimeAdmission.open() ||
                expected.capture != runtimeSettingsCapture.orEmpty() ||
                systemdWindowRequest != null) return@safely
            val primary = snapshot().getJSONObject("runtime")
            val primarySelected = selectedProfileId == LinuxConnectionProfile.ID
            val owner = if (primarySelected) launcherState else companionLinux.shelf
            if (!owner.systemd || owner.runtime != expected.runtime || owner.session != expected.session ||
                owner.revision != expected.revision || owner.busy || !owner.connected || owner.menuRefreshFailed ||
                owner.entries.none { it.id == entry.id && it.available }) return@safely

            val existing = systemdAppOwners(primary)[entry.desktopId]
            if (existing != null) {
                if (entry.desktopId != UbuntuSystemdLauncher.ChromeId) return@safely
                val args = UbuntuSystemdLauncher.chromeWindowArgs(existing.second) ?: return@safely
                releasePanelTextFocus()
                val request = requests.incrementAndGet().toString()
                args.put("schema", 1).put("type", UbuntuSystemdLauncher.NewChromeWindow).put("request_id", request)
                val code = NativeBridge.nativeCommand(existing.first, args.toString())
                if (code == NativeBridge.ACCEPTED) {
                    systemdWindowRequest = SystemdWindowRequest(existing.first, request, SystemClock.elapsedRealtime() + 6000)
                    linuxMessage = null
                } else linuxMessage = "Chrome の新しい窓を開けませんでした"
                return@safely
            }

            val capacity = admitLaunch(primary, LauncherSource.UBUNTU) ?: return@safely
            releasePanelTextFocus()
            if (!primarySelected && !companionLinux.occupiesApp) {
                companionLinux.selectApp(expected, entry.id, guiSessionPolicy)
                if (companionLinux.occupiesApp) reopenCompanionShelf = true
                return@safely
            }

            val primaryPhase = UbuntuSystemdLauncher.report(primary)?.optString("phase")
            if (!primarySelected || primaryPhase == "running") {
                val number = capacity.nextWorkspace ?: return@safely
                val profile = linuxProfile ?: return@safely
                linuxSessions[number - 2].begin(handle, profile, expected.capture, entry.id, currentSceneEpoch(),
                    xrState.get(), activityVisible.get(), appKey = launcherAppKey(LauncherSource.UBUNTU, owner, entry),
                    systemd = guiSessionPolicy)
                return@safely
            }
            if (primaryPhase != "available" || linuxAction != null) return@safely
            val request = requests.incrementAndGet().toString()
            val command = UbuntuSystemdLauncher.launchArgs(expected.session, entry.id, guiSessionPolicy)
                .put("schema", 1).put("type", UbuntuSystemdLauncher.Launch).put("request_id", request)
            val desktopId = entry.desktopId ?: return@safely
            val attempt = appFailures.begin(launcherAppKey(LauncherSource.UBUNTU, owner, entry), entry.label)
            finishSystemdAppLaunch()
            systemdAppLaunch = SystemdAppLaunch(expected.session, request, desktopId, attempt)
            val code = NativeBridge.nativeCommand(handle, command.toString())
            if (code == NativeBridge.ACCEPTED) {
                linuxAction = LinuxAction("launch", expected.session, request)
                linuxMessage = null
            } else {
                linuxMessage = "Ubuntu のアプリを起動できませんでした"
                finishSystemdAppLaunch(linuxMessage)
            }
        } }
    }

    private fun finishSystemdWindowRequest(primary: JSONObject) {
        val pending = systemdWindowRequest ?: return
        val owner = if (pending.runtime == handle) primary else secondarySnapshot(pending.runtime)
        val session = owner?.optJSONObject("transport")?.optString("session")
        val phase = owner?.optJSONObject("window_launch")?.takeIf {
            it.optString("request_id") == pending.id && it.optString("session") == session
        }?.optString("phase")
        if (UbuntuSystemdLauncher.report(owner)?.optString("phase") == "running" &&
            phase !in setOf("desktop_window", "unconfirmed", "cancelled") &&
            SystemClock.elapsedRealtime() < pending.deadline) return
        systemdWindowRequest = null
        if (phase != "desktop_window") linuxMessage = "Chrome の新しい窓を確認できませんでした"
    }

    private fun systemdEntries(entries: List<LauncherEntry>, primary: JSONObject, busy: Boolean): List<LauncherEntry> {
        val owners = systemdAppOwners(primary)
        val admitsApp = capacityFor(primary).refusal(LauncherSource.UBUNTU) == null
        return entries.map { entry ->
            val owner = owners[entry.desktopId]
            val available = if (owner == null) admitsApp else entry.desktopId == UbuntuSystemdLauncher.ChromeId &&
                UbuntuSystemdLauncher.canOpenChromeWindow(owner.second)
            entry.copy(available = entry.available && !busy && available)
        }
    }

    private fun pumpSystemdCatalog(runtime: JSONObject, refresh: Boolean = false) {
        val transport = runtime.getJSONObject("transport")
        val report = transport.optJSONObject("systemd_chrome")
        val phase = report?.optString("phase").orEmpty()
        val connected = transport.optString("profile_id") == LinuxConnectionProfile.ID
        val session = transport.optString("session").takeIf { connected }.orEmpty()
        val available = connected && phase == "available"
        val running = connected && phase == "running"
        if (available && session.isNotEmpty()) updateSystemdCatalog(session, report?.optBoolean("chrome_available") == true, refresh)
        val appId = report?.opt("app_id") as? String
        val label = systemdCatalog.firstOrNull { it.desktopId == appId }?.label ?: "Ubuntu アプリ"
        val awaitingCleanup = connected && (phase == "cleanup_pending" || transport.optBoolean("desktop_pending"))
        val active = phase in setOf("starting", "forwarded", "running")
        val disconnected = transport.optString("state") in setOf("Failed", "Disconnected")
        val launch = systemdAppLaunch
        val requestMatches = launch != null && session == launch.session && appId == launch.desktopId &&
            report?.optString("launch_request") == launch.request
        val pendingLaunch = linuxAction?.takeIf { it.kind == "launch" }
        val timedOut = pendingLaunch != null && SystemClock.elapsedRealtime() > pendingLaunch.deadline
        if (launch != null) when {
            disconnected || launch.session != session -> finishSystemdAppLaunch(disconnected = true)
            running && requestMatches -> {
                appFailures.running(launch.attempt)
                appFailures.record(launch.attempt, null)
            }
            pendingLaunch == null && !active -> finishSystemdAppLaunch()
            awaitingCleanup || timedOut -> finishSystemdAppLaunch("Ubuntu のアプリの起動を確認できませんでした")
        }
        if (pendingLaunch != null && (pendingLaunch.session != session || running || awaitingCleanup ||
            disconnected || timedOut)) linuxAction = null
        val busy = connectPending || pendingDisconnect != null || linuxAction != null ||
            phase == "stopping" || systemdWindowRequest != null
        val connectError = (transport.opt("error") as? String).takeIf { transport.optString("state") == "Failed" }
        val message = LinuxDesktopMessages.error(connectError) ?: linuxMessage ?: when {
            systemdWindowRequest != null -> "Chrome の新しい窓を開いています"
            awaitingCleanup -> "前回の Ubuntu アプリの回収を確認してください"
            running -> "$label を実行中"
            phase == "starting" || phase == "forwarded" -> "$label を起動中"
            available -> "Ubuntu に接続済み"
            transport.optString("state") == "Failed" -> "Ubuntu の systemd、Waypipe、Chrome を確認してください"
            else -> "Ubuntu に接続してください"
        }
        val hasCatalog = (available || active) && session.isNotEmpty() && systemdCatalogSession == session
        val entries = if (hasCatalog) systemdEntries(systemdCatalog, runtime, busy || !(available || running)) else emptyList()
        launcherUpdate(LauncherUi(
            session = session, connected = available || active, busy = busy,
            revision = UbuntuSystemdLauncher.Revision, runtime = handle, capture = runtimeSettingsCapture.orEmpty(),
            entries = entries, total = entries.size, message = message, linux = true, systemd = true, firstFailure = connectError,
            canConnect = linuxConfigured() && ConnectionAdmission.canConnectLinux(runtime, busy),
            canStop = pendingDisconnect == null && (transport.optInt("owned_connections") > 0 || connectPending),
            running = running, catalogComplete = hasCatalog, menuRefreshFailed = available && !hasCatalog,
            phase = phase.ifEmpty { "catalog_waiting" },
        ))
    }

    private fun pumpLinuxCatalog(runtime:JSONObject) {
        if (linuxSystemdActive()) { pumpSystemdCatalog(runtime); return }
        if(linuxSettings?.backend != LinuxDesktopBackend.V2) {pumpLinuxV3Catalog(runtime);return}
        val transport=runtime.getJSONObject("transport");val phase=transport.optString("state")
        val session=transport.optString("session").takeIf {transport.optString("profile_id")==LinuxConnectionProfile.ID} ?: ""
        val owned=transport.optInt("owned_connections");val pending=transport.optBoolean("desktop_pending")
        val app=runtime.optJSONObject("app")?.takeIf {it.optString("mode")=="linux_desktop" && it.optString("session")==session}
        val running=app?.optString("state")=="running"
        val appActive=app!=null && app.optString("state")!="stopped"
        if(linuxCatalog?.session!=session || phase!="DesktopReady") linuxCatalog=null
        val envelope=JSONObject(NativeBridge.nativeCatalogUi(handle)) // 設定/UIのみ。通常snapshotへ本文を入れない。
        val catalog=envelope.optJSONObject("catalog")?.takeIf {envelope.optInt("code")==NativeBridge.ACCEPTED && it.optString("session")==session}
        linuxCatalog=if(phase=="DesktopReady" && catalog!=null && !catalog.optBoolean("pending") && catalog.isNull("error"))
            catalog.optJSONObject("desktop")?.let {runCatching {LinuxDesktopCatalog.decode(session,it)}.getOrNull()} else null
        linuxAction?.let { action ->
            val completed=when(action.kind) {
                "inspect" -> linuxCatalog!=null
                "launch" -> running
                "recover" -> !pending && phase in setOf("ProbeReady", "Disconnected", "Idle")
                else -> false
            }
            val catalogFailed=action.kind=="inspect" && catalog?.optString("request_id")==action.request &&
                !catalog.optBoolean("pending") && !catalog.isNull("error")
            if(completed) {linuxAction=null;linuxMessage=null}
            else if(action.session!=session || phase in setOf("Disconnected","Failed") || catalogFailed || SystemClock.elapsedRealtime()>action.deadline) {
                linuxAction=null
                linuxMessage=if(pending) "終了を確認できていません。同じ接続先へ接続し、前回の回収を実行してください。"
                    else "操作の完了を確認できません。接続状態を確認して明示的にやり直してください。"
            }
        }
        val busy=connectPending || pendingDisconnect!=null || linuxAction!=null
        val configured=linuxConfigured()
        val canConnect=configured && ConnectionAdmission.canConnectLinux(runtime,busy)
        val canInspect=!busy && owned==1 && phase=="ProbeReady" && !pending
        val canRecover=!busy && owned==1 && phase=="CleanupPending" && pending && !appActive && transport.isNull("desktop")
        val canStop=pendingDisconnect==null && (owned>0 || connectPending || appActive)
        val shown=running && app?.optBoolean("remote_gui_verified")==true && runtime.getJSONArray("panels").let {plans -> (0 until plans.length()).any {i ->
            val plan=plans.getJSONObject(i)
            plan.optString("action")=="create" && plan.optBoolean("applied") && plan.isNull("error") &&
                plan.getJSONObject("target").optString("session")==session && runtime.getJSONObject("render").getJSONArray("targets").let {targets ->
                    (0 until targets.length()).any {j -> val target=targets.getJSONObject(j)
                        targetIdentity(target.getJSONObject("key"))==targetIdentity(plan.getJSONObject("target")) && target.optLong("frames")>0 }
                }
        } }
        val message=linuxMessage ?: when {
            linuxAction?.kind=="recover" -> "前回のLinuxアプリと転送処理の終了を確認中"
            linuxAction?.kind=="inspect" -> "転送用ファイルと固定GTKデモを接続先で確認中"
            linuxAction?.kind=="launch" || appActive && !shown -> "GTKデモの画面を準備中"
            shown -> "GTKデモを表示中 · 英数入力・Dialog・Closeを使えます"
            pending && phase=="CleanupPending" -> "前回の終了が未確認です。同じ接続先へ接続して回収してください。"
            linuxCatalog!=null -> "確認済み: 固定GTKデモ（Wayland・1アプリ）· 選択すると起動します"
            phase=="ProbeReady" -> "SSH認証済み · 「アプリを確認」で利用できる機能を照合してください"
            !configured -> "接続設定でIPv4接続先・ホスト鍵・転送用ファイルを確認してください"
            pending && owned==0 -> "前回の終了が未確認です。同じ接続先へ接続して回収してください。"
            phase in setOf("Connecting","AwaitingCredential","Authenticating") -> "Linuxへ接続中"
            else -> "接続してアプリ一覧を確認できます。"
        }
        val selection=linuxCatalog
        val connectError = (transport.opt("error") as? String).takeIf { phase == "Failed" }
        val value=LauncherUi(session=session,connected=phase=="DesktopReady" && selection!=null,busy=busy,
            revision=selection?.revision ?: "",builtin=true,total=if(selection!=null) 1 else 0,path=launcherState.path,
            entries=if(selection!=null) listOf(LauncherEntry(LinuxDesktopCatalog.APP_ID,"GTKデモ","builtin:script",!busy && !appActive,null)) else emptyList(),
            message=LinuxDesktopMessages.error(connectError) ?: message,firstFailure=connectError,
            linux=true,canConnect=canConnect,canInspect=canInspect,canRecover=canRecover,canStop=canStop,running=running)
        if(value!=launcherState) launcherUpdate(value)
        if (inspectAfterShelfConnect && canInspect) {
            inspectAfterShelfConnect = false
            inspectLinuxDesktop()
        } else if (!connectPending && phase == "Failed") inspectAfterShelfConnect = false
    }

    private fun linuxDesktopV3Action(kind:String,requested:((String,Int)->Unit)?) {
        if(handle==0L || !runtimeAdmission.open() || selectedProfileId!=LinuxConnectionProfile.ID ||
            linuxAction!=null || pendingDisconnect!=null || connectPending ||
            checkNotNull(linuxSettingsStore).load().captureToken!=runtimeSettingsCapture) {
            requested?.invoke("",NativeBridge.NOT_READY);return
        }
        val snapshot=snapshot();val runtime=snapshot.getJSONObject("runtime");val transport=runtime.getJSONObject("transport")
        if(transport.optString("profile_id")!=LinuxConnectionProfile.ID || transport.optInt("owned_connections")!=1) {
            requested?.invoke("",NativeBridge.NOT_READY);return
        }
        val permitted=when(kind) {
            "inspect" -> when (transport.optString("state")) {
                "ProbeReady" -> !transport.optBoolean("desktop_pending")
                "DesktopReady" -> linuxV3Catalog?.let(linuxV3LaunchAdmission::canClaim) == true
                else -> false
            }
            "recover" -> NativeReclamation.decode(handle,snapshot).recoveryCommandAllowed
            else -> false
        }
        if(!permitted) {requested?.invoke("",NativeBridge.NOT_READY);return}
        val session=transport.getString("session");val request=requests.incrementAndGet().toString()
        val code=NativeBridge.nativeCommand(handle,JSONObject().put("schema",1).put("type","linux_desktop_v3_$kind")
            .put("request_id",request).put("session",session).toString())
        if(code==NativeBridge.ACCEPTED) {
            linuxAction=LinuxAction(kind,session,request);linuxV3Catalog=null;linuxMessage=null
            if(kind=="inspect") linuxV3FirstFailure=null
        } else linuxMessage="操作を開始できません。接続と前回の回収状態を確認してください。"
        requested?.invoke(request,code)
    }
    private fun launchLinuxDesktopV3(
        expectedRuntime: Long, capture: String, session: String, revision: String, id: String,
        placement: String? = null, placementScene: Long = 0, placementEpochAtClick: Long = placementEpoch.get(),
    ) { productWorker.execute { safely {
        if (placement != null && (placementScene != currentSceneEpoch() || xrState.get() != "FOCUSED" ||
                placementEpochAtClick != placementEpoch.get())) return@safely
        val catalog=linuxV3Catalog
        val primarySnapshot = snapshot().optJSONObject("runtime") ?: return@safely
        val capacity = admitLaunch(primarySnapshot, LauncherSource.UBUNTU) ?: return@safely
        val liveApp = primarySnapshot.optJSONObject("app")?.optString("state") == "running"
        if (liveApp && handle == expectedRuntime && selectedProfileId == LinuxConnectionProfile.ID &&
            linuxV3Active() && pendingDisconnect == null && linuxAction == null &&
            capture == runtimeSettingsCapture && linuxSettingsStore?.load()?.captureToken == capture &&
            launcherState.capture == capture && launcherState.session == session &&
            launcherState.revision == revision && launcherState.entries.any { it.id == id && it.available }) {
            val profile = linuxProfile ?: return@safely
            val launched = if (placement == null) null else { runtime: Long, session: String, request: String ->
                if (placementEpochAtClick == placementEpoch.get()) {
                    queueLauncherPlacement(runtime, LauncherPlacement(placementScene, session, request, placement,
                        SystemClock.elapsedRealtime() + 30_000, placementEpochAtClick))
                }
            }
            val number = capacity.nextWorkspace ?: return@safely
            if (linuxSessions[number - 2].begin(handle, profile, capture, id, currentSceneEpoch(), xrState.get(),
                    activityVisible.get(), launched, appKey = launcherAppKey(LauncherSource.UBUNTU, launcherState,
                        launcherState.entries.first { it.id == id }))) releasePanelTextFocus()
            else linuxMessage = "追加アプリの起動枠を準備できません。"
            return@safely
        }
        if(handle!=expectedRuntime || !linuxV3Active() || selectedProfileId!=LinuxConnectionProfile.ID ||
            linuxAction!=null || pendingDisconnect!=null || connectPending || catalog==null ||
            runtimeSettingsCapture!=capture || checkNotNull(linuxSettingsStore).load().captureToken!=capture) {
            linuxMessage="接続先とアプリ一覧が変わっています。確認し直してください。";return@safely
        }
        val runtime=snapshot().getJSONObject("runtime");val transport=runtime.getJSONObject("transport")
        if(transport.optString("session")!=session || transport.optString("profile_id")!=LinuxConnectionProfile.ID ||
            transport.optString("state")!="DesktopReady" || (runtime.optJSONObject("app")?.optString("state") ?: "stopped")!="stopped" ||
            !linuxV3LaunchAdmission.tryClaim(catalog,handle,session,capture,revision,id)) {
            linuxMessage=LinuxDesktopV3Messages.reason(linuxV3LaunchAdmission.failure) ?: "前のアプリの回収と現在の一覧を確認してください。"
            return@safely
        }
        releasePanelTextFocus()
        val request=requests.incrementAndGet().toString()
        val code=NativeBridge.nativeCommand(handle,JSONObject().put("schema",1).put("type","linux_desktop_v3_launch")
            .put("request_id",request).put("session",session).put("selection",catalog.selection(id)).toString())
        // This inspected catalog is consumed even on enqueue uncertainty or timeout.
        if(code==NativeBridge.ACCEPTED) {
            mainAppObservation?.finish(appFailures)
            val entry = catalog.entries.first { it.id == id }
            mainAppObservation = LinuxAppObservation(session, request, appFailures.begin(launcherAppKey(LauncherSource.UBUNTU, launcherState, entry), entry.label))
            linuxAction=LinuxAction("launch",session,request);linuxMessage=null
            refreshShelfAfterAppExit = true
            if (placement != null && placementEpochAtClick == placementEpoch.get()) {
                queueLauncherPlacement(handle, LauncherPlacement(placementScene, session, request, placement,
                    SystemClock.elapsedRealtime() + 30000, placementEpochAtClick))
            }
        }
        else linuxMessage="起動の受付を確認できません。前回の回収後にアプリ一覧を確認し直してください。"
    } } }
    private fun discoverLinuxDesktop(requested: ((String, Int) -> Unit)?) {
        val profile = linuxProfile
        if (handle == 0L || !runtimeAdmission.open() || selectedProfileId != LinuxConnectionProfile.ID ||
            profile == null || linuxPreviewRequest != null || connectPending || pendingDisconnect != null ||
            linuxAction != null || checkNotNull(linuxSettingsStore).load().captureToken != runtimeSettingsCapture) {
            requested?.invoke("", NativeBridge.NOT_READY)
            return
        }
        val existingConnection = snapshot().getJSONObject("runtime")
            .getJSONObject("transport").optInt("owned_connections") > 0
        val request = requests.incrementAndGet().toString()
        val code = NativeBridge.nativeCommand(handle, JSONObject().put("schema", 1)
            .put("type", "linux_desktop_discover").put("request_id", request).toString())
        if (code == NativeBridge.ACCEPTED) {
            linuxPreviewRequest = request
            linuxPreviewError = false
            linuxCredentialCapture?.close()
            linuxCredentialCapture = LinuxCredentialCapture(handle, request, profile)
            if (!existingConnection) {
                lastConnectRequest = request
                connectPending = true
            }
        }
        requested?.invoke(request, code)
    }
    private fun pumpLinuxPreview() {
        val request = linuxPreviewRequest ?: return
        try {
            val raw = NativeBridge.nativeCatalogUi(handle).toByteArray(Charsets.UTF_8)
            val envelope = LinuxStorageJson.parse(raw, maxBytes = 528 * 1024) as Map<*, *>
            val catalog = envelope["catalog"] as? Map<*, *> ?: return
            val preview = catalog["desktop_preview"] as? Map<*, *> ?: return
            if (preview["request_id"] != request || preview["pending"] != false) return
            val entries = preview["entries"] as? List<*> ?: error("DESKTOP_DISCOVERY_INVALID")
            linuxPreviewEntries = LinuxDesktopV3Catalog.decodeInstalled(entries)
            linuxPreviewError = false
        } catch (_: Exception) {
            linuxPreviewError = true
        }
        linuxPreviewRequest = null
        linuxCredentialCapture?.close()
        linuxCredentialCapture = null
        if (lastConnectRequest == request) lastConnectRequest = null
    }
    private fun pumpLinuxV3Catalog(runtime:JSONObject) {
        pumpLinuxPreview()
        val transport=runtime.getJSONObject("transport");val phase=transport.optString("state")
        val session=transport.optString("session").takeIf {transport.optString("profile_id")==LinuxConnectionProfile.ID} ?: ""
        val capture=runtimeSettingsCapture ?: ""
        val pending=transport.optBoolean("desktop_pending")
        val app=runtime.optJSONObject("app")?.takeIf {it.optString("mode")=="linux_desktop" && it.optString("session")==session}
        val appActive=app!=null && app.optString("state")!="stopped"
        val previous=linuxV3Catalog
        linuxV3Catalog=null
        var catalogError:String?=null
        var catalogRequest:String?=null
        if (phase == "DesktopReady" && previous?.current(handle, session, capture) == true) {
            linuxV3Catalog = previous
        } else if(phase=="DesktopReady") {
            try {
                val raw = NativeBridge.nativeCatalogUi(handle).toByteArray(Charsets.UTF_8)
                val envelope = LinuxStorageJson.parse(raw, maxBytes = 528 * 1024) as Map<*, *>
                require(envelope["code"]==0L)
                val content=envelope["catalog"] as Map<*, *>
                require(content["session"]==session)
                catalogRequest=content["request_id"] as? String
                catalogError=content["error"] as? String
                val expectedRequest = linuxAction?.takeIf { it.kind == "inspect" }?.request
                if (content["pending"] == false && catalogError == null && content["desktop_v3"] != null &&
                    (expectedRequest == null || expectedRequest == catalogRequest)) {
                    linuxV3Catalog = LinuxDesktopV3Catalog.decode(handle, session, capture,
                        LinuxStorageJson.canonical(content["desktop_v3"]), content["desktop_v3_installed"] as List<*>?,
                        editorAvailable = content["desktop_v3_editor_available"] == true)
                }
            } catch(_:Exception) {catalogError="DESKTOP_CATALOG_INVALID"}
        }
        val view=LinuxDesktopV3Status.observe(handle,session,runtime,linuxV3FirstFailure)
        mainAppObservation?.let {
            val finished = it.read(handle, runtime, appFailures)
            val disconnected = phase in setOf("Failed", "Disconnected")
            if (finished || disconnected || view.phase == "retired") {
                it.finish(appFailures, disconnected = disconnected && !finished)
                mainAppObservation = null
            }
        }
        linuxV3FirstFailure=view.firstFailure
        if (view.phase == "retired" && refreshShelfAfterAppExit) {
            refreshShelfAfterAppExit = false
            linuxMessage = null
            if ((launcherExpanded.value || spatialShelfOpen) && runtimeAdmission.open() && !settingsSave.active)
                refreshShelfHost(LauncherSource.UBUNTU)
        }
        val remoteRecoveredWaitingForQuest = pending && phase == "CleanupPending" &&
            transport.optInt("owned_connections") == 0 && transport.optBoolean("desktop_reboot_needed") &&
            transport.optJSONObject("desktop_v3_recovery")?.optBoolean("remote_complete") == true
        linuxAction?.let {action ->
            val completed=when(action.kind) {
                "inspect" -> linuxV3Catalog!=null
                "launch" -> view.ready
                "recover" -> remoteRecoveredWaitingForQuest ||
                    !pending && phase in setOf("ProbeReady", "Disconnected", "Idle")
                else -> false
            }
            if(completed) {
                if (action.kind == "inspect" && linuxV3Catalog?.installedAvailable == true) {
                    linuxPreviewEntries = linuxV3Catalog?.entries?.filter { it.desktopId != null }
                    linuxPreviewError = false
                }
                linuxAction=null;linuxMessage=null
            }
            else if(action.session!=session || phase in setOf("Disconnected","Failed") ||
                action.kind=="inspect" && catalogRequest==action.request && catalogError!=null || SystemClock.elapsedRealtime()>action.deadline) {
                linuxAction=null
                linuxMessage="操作は未完了です。現在の状態と前回の回収を確認してください。"
                if (action.kind == "launch") {
                    mainAppObservation?.refuse(appFailures, checkNotNull(linuxMessage))
                    mainAppObservation = null
                }
            }
        }
        val native=runtime.optJSONObject("reclamation")
        val busy=!runtimeAdmission.open() || connectPending || pendingDisconnect!=null || linuxAction!=null || linuxPreviewRequest!=null
        val configured=linuxConfigured()
        val canConnect=!busy && configured && (if(pending) native?.opt("recovery_connect_allowed")==true
            else ConnectionAdmission.canConnectLinux(runtime,false))
        val canInspect=!busy && transport.optInt("owned_connections")==1 && phase=="ProbeReady" && !pending
        val canRefresh = !busy && !appActive && phase == "DesktopReady" &&
            linuxV3Catalog?.let(linuxV3LaunchAdmission::canClaim) == true
        val canDiscover = !busy && !canInspect && !canRefresh && primaryKeyAvailable() &&
            linuxSettings?.ipv4Endpoint == true &&
            (transport.optInt("owned_connections") == 0 && phase in setOf("Idle", "Disconnected", "Failed", "CleanupPending") ||
                configured && transport.optInt("owned_connections") == 1 && phase in setOf("DesktopReady", "CleanupPending"))
        val canRecover=if(settingsSave.active) settingsSave.operation?.canRecover==true
            else !busy && native?.opt("recovery_command_allowed")==true
        val scope = handle to capture
        if (!pending || scope != automaticRecoveryScope) {
            automaticRecoveryScope = scope
            automaticRecovery.reset()
        }
        // Recovery closes existing work. It does not present a panel or launch a new app.
        if (pending && configured && !busy && !settingsSave.active) {
            when {
                canRecover && automaticRecovery.admit(false, SystemClock.elapsedRealtime()) -> {
                    linuxDesktopV3Action("recover", null)
                    return
                }
                canConnect && automaticRecovery.admit(true, SystemClock.elapsedRealtime()) -> {
                    enqueueConnect()
                    return
                }
            }
        }
        val selection=linuxV3Catalog
        val available=!busy && !appActive && selection?.let(linuxV3LaunchAdmission::canClaim)==true
        val shownPhase=if(settingsSave.active) when(settingsSave.operation?.phase) {
            RuntimeSaveCoordinator.Phase.ORIGIN_STOPPING,RuntimeSaveCoordinator.Phase.RUNTIME_STOPPING -> "stopping"
            else -> "pending"
        } else view.phase
        val message=linuxMessage ?: when {
            settingsSave.active -> linuxConnectionUi.value.message
            linuxPreviewRequest != null -> "Ubuntu にインストール済みのアプリを確認しています"
            linuxAction?.kind=="inspect" -> "Ubuntu にインストール済みのアプリを確認しています"
            linuxAction?.kind=="recover" -> "元の処理と全世代ウィンドウの回収を確認しています"
            remoteRecoveredWaitingForQuest ->
                "Linux 側の終了は確認できました。Quest 側の回収は再起動後に続けます。"
            pending && transport.optBoolean("desktop_reboot_needed") ->
                "Quest の再起動後に、前回の Linux セッションを自動で回収します。"
            view.phase!="catalog_waiting" -> view.message
            selection?.installedAvailable == true -> "Ubuntu のアプリ一覧を取得しました"
            selection != null -> "Ubuntu のアプリ一覧を取得できませんでした。固定アプリを選べます。"
            linuxPreviewError -> "Ubuntu のアプリ一覧を読めませんでした。接続先を確認してください。"
            linuxPreviewEntries != null && configured -> "Ubuntu のアプリ一覧を取得しました。起動するには Linux へ接続してください。"
            linuxPreviewEntries != null -> "Ubuntu のアプリ一覧を取得しました。起動には v3 の設定が必要です。"
            !configured -> "v3接続設定の版・保存状態を確認してください"
            else -> view.message
        }
        val eligible = if (available) selection?.entries?.filter { it.available }?.mapTo(mutableSetOf()) { it.id }
            else null
        val installed = linuxPreviewEntries ?: selection?.entries.orEmpty().filter { it.desktopId != null }
        val canLaunchCompanion = appActive && view.ready && configured && !busy && capacityFor(runtime).nextWorkspace != null
        val rows = (selection?.entries.orEmpty().filter { it.desktopId == null } + installed)
            .map { it.copy(available = eligible?.contains(it.id) == true || canLaunchCompanion && it.error == null) }
        val sshFailure = (transport.opt("error") as? String).takeIf { transport.optString("state") == "Failed" }
        val value=LauncherUi(session=session,connected=selection!=null || canLaunchCompanion,busy=busy,revision=selection?.revision ?: "",
            builtin=true,total=rows.size,path=launcherState.path,entries=rows,message=LinuxDesktopMessages.error(sshFailure) ?: linuxSessions.firstOrNull { it.handle > 0 && it.message != null }?.message ?: message,linux=true,
            canConnect=canConnect,canInspect=canInspect,canRefresh=canRefresh,canDiscover=canDiscover,canRecover=canRecover,
            canStop=runtimeAdmission.open() && pendingDisconnect==null &&
                (transport.optInt("owned_connections")>0 || connectPending || appActive || hasLinuxCompanion()),
            running=view.ready,runtime=handle,capture=capture,v3=true,phase=shownPhase,
            firstFailure=sshFailure ?: view.firstFailure ?: settingsSave.operation?.takeIf {settingsSave.active}?.firstFailure,
            cleanupFailure=view.cleanupFailure ?: settingsSave.operation?.takeIf {settingsSave.active}?.cleanupFailure,
            menuRefreshing=linuxPreviewRequest != null || linuxAction?.kind == "inspect",
            menuRefreshFailed=linuxPreviewError || catalogError != null,
            catalogComplete=linuxPreviewEntries != null,
            recoveryWait=when {
                LauncherCapacity.browsingLinuxCatalog(runtime) -> null
                remoteRecoveredWaitingForQuest || pending && transport.optBoolean("desktop_reboot_needed") ->
                    "Quest を再起動すると前回の終了処理を続けられます。"
                view.phase in setOf("pending", "stopping") || pending && !appActive ->
                    "Ubuntu の前回の終了処理を確認しています。回収後に再接続してアプリ一覧を更新します。"
                else -> null
            },
            companionRunning=hasLinuxCompanion(),
            companionCleanup=linuxSessions.any { it.snapshot?.optJSONObject("transport")?.optString("state") == "CleanupPending" })
        if(value!=launcherState) launcherUpdate(value)
        if (inspectAfterShelfConnect && (canInspect || canRefresh)) {
            inspectAfterShelfConnect = false
            linuxDesktopV3Action("inspect", null)
        } else if (inspectAfterShelfConnect && !connectPending && phase in setOf("Failed", "Disconnected")) {
            inspectAfterShelfConnect = false
        }
    }

    private val tickQueued = AtomicBoolean(false)
    private fun requestTick(delayMs: Long = 0) {
        if (!tickQueued.compareAndSet(false, true)) return
        worker.schedule({
            tickQueued.set(false)
            safely { tick() }
            // Input hand-offs have sub-second deadlines. Connection and save recovery
            // receive native progress and the watchdog even when waiting for user action.
            if (pendingInputFocus != null || imeRawBlocked.get())
                requestTick(32)
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    init {
        RuntimeUiChanges.subscribe { requestTick() }
        // Reconcile durable state, Android-only deadlines and diagnostics even after a missed wake.
        worker.scheduleWithFixedDelay({ requestTick() }, 0, 1, TimeUnit.SECONDS)
    }

    fun initialize(context: Context) {
        val application = context.applicationContext
        if (summonStorage == null) {
            val storage = application.getSharedPreferences("summon_preferences", Context.MODE_PRIVATE)
            val values = storage.all
            summonPreferences.value = SummonPreferences(values["distance_cm"] as? Int ?: 100,
                values["below_eye_cm"] as? Int ?: 12).takeIf { it.valid } ?: SummonPreferences()
            summonStorage = storage
        }
        if (guiSessionPolicyStore == null) {
            val preferences = application.getSharedPreferences("gui_session_policy", Context.MODE_PRIVATE)
            guiSessionPolicyStore = GuiSessionPolicyStore.fromPreferences(preferences)
        }
        if (launcherPreferences == null) {
            appFailures.restore(application.getSharedPreferences("launcher_failures", Context.MODE_PRIVATE))
            launcherPreferences = application.getSharedPreferences("launcher", Context.MODE_PRIVATE)
            launcherFavorites.addAll(launcherPreferences?.getStringSet("favorites", emptySet()).orEmpty())
        }
        worker.execute { safely {
            this.application=application
            if(handle==0L) launcherUpdate(launcherState.copy(path=application.getSharedPreferences("launcher",Context.MODE_PRIVATE)
                .getString("path",launcherState.path) ?: launcherState.path))
            if (store == null) store = DiagnosticsStore(application)
            if (preferencesDir == null) preferencesDir = application.noBackupFilesDir.absolutePath
            if (paths == null) {
                val boot = runCatching {
                    android.provider.Settings.Global.getInt(
                        application.contentResolver, android.provider.Settings.Global.BOOT_COUNT)
                }.getOrNull()?.takeIf { it >= 0 }
                paths = JSONObject().put("native_library_dir", application.applicationInfo.nativeLibraryDir)
                    .put("files_dir", application.filesDir.absolutePath).put("android_boot_count", boot)
            }
            if(settingsSave.active) {refreshLinuxConnection("元の保存要求と回収処理を継続しています。");return@safely}
            if (handle == 0L && NativeBridge.status.ready) {
                RuntimeUiChanges.start()
                if (credentials == null) credentials = CredentialStore(application)
                identity = checkNotNull(credentials).ensureIdentity()
                val directory = LauncherConnectionStore(application.noBackupFilesDir, checkNotNull(identity).installation)
                if (runCatching { directory.finishRemoval { it.purge(application) } }.isFailure) {
                    launcherConnectionsReadable = false
                    publishLauncherConnections()
                    ui.post { launcherConnectionMessage.value = "接続先の削除を完了できません。保存状態から再試行してください。" }
                    return@safely
                }
                profiles = JSONArray()
                checkNotNull(credentials).profile(checkNotNull(identity))?.let { profiles.put(it) }
                val linuxLoaded=runCatching {
                    if (linuxCredentials == null) {
                        linuxCredentials = CredentialStore(application, "eidolon.identity.remote-linux.aes.v1",
                            java.io.File(application.noBackupFilesDir, "credentials-remote-linux"))
                    }
                    linuxIdentity = null
                    linuxSettings = null
                    linuxIdentity=runCatching { checkNotNull(linuxCredentials).ensureIdentity() }.getOrNull()
                    if(linuxProfileStore==null) linuxProfileStore=LinuxProfileStore(application,checkNotNull(identity).installation)
                    if(linuxPinsStore==null) linuxPinsStore=LinuxDesktopPinsStore(application)
                    if(linuxSettingsStore==null) linuxSettingsStore=LinuxDesktopSettingsStore(application,checkNotNull(identity).installation)
                    reloadLinuxSettings()
                }.isSuccess
                loadLauncherConnections(application, linuxLoaded)
                selectedProfileId=application.getSharedPreferences("connections",Context.MODE_PRIVATE).getString("selected","termux-local") ?: "termux-local"
                require(selectedProfileId in setOf("termux-local",LinuxConnectionProfile.ID)) {"PROFILE_SELECTION_INVALID"}
                refreshConnection(if(profiles.length()==0) "初回は公開鍵のペアリングを行ってください。" else "保存済みの接続設定を読み込みました。")
                refreshLinuxConnection(if(linuxLoaded) "保存済みの設定を読み込みました。接続先を選択して接続してください。"
                    else "Linux用の鍵または設定を読み込めません。保存データを確認してください。")
                val credentialMessage=if(linuxIdentity!=null) "Termuxと別Linux用の公開鍵認証を個別に保存済み" else "Termux用の公開鍵認証を保存済み · Linux用の鍵を確認できません"
                ui.post { credentialSummary.value = credentialMessage }
                startRuntime()
            }
        } }
    }
    fun registerActivityOwner(): Long = inputIntents.serial {
        val old = activityScenes.activeEpoch()
        if (old > 0) clearClipboardShelf(old)
        val owner = activityScenes.register()
        inputIntents.invalidate();keyboardFocus=null;inputTargets=emptyMap()
        hudTimingConfig.updateAndGet { old -> if (old and 1L == 0L) old + 2 else old + 1 }
        mousepadGate = MousepadAnchorGate()
        mousepadAnchorCandidate = null
        xrState.set("IDLE");activityVisible.set(false)
        if (old > 0 && handle > 0) NativeBridge.nativeCommand(handle, JSONObject().put("schema",1)
            .put("request_id",requests.incrementAndGet().toString()).put("type","scene_closing")
            .put("scene",old.toString()).toString())
        owner
    }
    fun ownsActivityScene(owner: Long, scene: Long): Boolean = activityScenes.owns(owner, scene)
    fun sceneReady(owner: Long): Long = inputIntents.serial {
        if (!activityScenes.currentOwner(owner)) return@serial 0L
        inputIntents.invalidate();keyboardFocus=null;inputTargets=emptyMap()
        val scene = scenes.incrementAndGet()
        check(activityScenes.activate(owner, scene))
        xrState.set("IDLE");activityVisible.set(false)
        send("scene_ready", "scene", scene.toString())
        scene
    }
    fun sceneClosing(owner: Long, scene: Long): Boolean = inputIntents.serial {
        if (!activityScenes.close(owner, scene)) return@serial false
        clearClipboardShelf(scene)
        mousepadGate = MousepadAnchorGate()
        mousepadAnchorCandidate = null
        inputIntents.invalidate();keyboardFocus=null;inputTargets=emptyMap()
        xrState.set("IDLE");activityVisible.set(false)
        val runtime = handle
        termuxShelf.sceneCommand("scene_closing", "scene", scene.toString())
        linuxSessions.forEach { it.sceneCommand("scene_closing", "scene", scene.toString()) }
        additionalTermux.forEach { it.sceneCommand("scene_closing", "scene", scene.toString()) }
        inspectAfterShelfConnect = false
        if (runtime > 0) NativeBridge.nativeCommand(runtime, JSONObject().put("schema",1)
            .put("request_id",requests.incrementAndGet().toString()).put("type","scene_closing")
            .put("scene",scene.toString()).toString())
        true
    }
    fun currentSceneEpoch(): Long = activityScenes.activeEpoch()
    internal fun guiLiveness(scene: Long, owner: Long) = inputIntents.serial {
        if (!activityVisible.get() || !activityScenes.owns(owner, scene) || scene <= 0) return@serial
        if (handle > 0 && xrState.get() == "FOCUSED") {
            val tick = JSONObject().put("type", "tick").put("scene", scene.toString())
            NativeBridge.nativeClipboardUi(handle, tick.toString())
        }
        val runtimes = (listOf(handle, termuxRuntime()) + additionalTermux.map { it.handle } + linuxSessions.map { it.handle })
            .distinct().filter { it > 0 }
        for (runtime in runtimes) {
            val command = JSONObject().put("schema", 1).put("type", "gui_liveness")
                .put("request_id", requests.incrementAndGet().toString()).put("scene", scene.toString())
            NativeBridge.nativeCommand(runtime, command.toString())
        }
    }
    fun setXrState(value: String, expectedScene: Long? = null, owner: Long? = null): Boolean = inputIntents.serial {
        if (owner != null && (expectedScene == null || !activityScenes.owns(owner, expectedScene))) return@serial false
        if(expectedScene!=null && expectedScene!=activityScenes.activeEpoch()) return@serial false
        if(value!="FOCUSED") {
            clearClipboardShelf(currentSceneEpoch())
            inputIntents.invalidate();keyboardFocus=null;inputTargets=emptyMap()
        }
        xrState.set(value);send("set_xr_state","state",value,expectedScene);true
    }
    fun setActivityVisible(value: Boolean, expectedScene: Long? = null, owner: Long? = null): Boolean = inputIntents.serial {
        if (owner != null && (expectedScene == null || !activityScenes.owns(owner, expectedScene))) return@serial false
        if(expectedScene!=null && expectedScene!=activityScenes.activeEpoch()) return@serial false
        if(!value) {
            clearClipboardShelf(currentSceneEpoch())
            inputIntents.invalidate();keyboardFocus=null;inputTargets=emptyMap()
        }
        activityVisible.set(value);send("set_activity_state","visible",value,expectedScene);true
    }

    internal data class ClipboardWindow(
        val runtime: Long,
        val epoch: Long,
        val token: String,
        val target: String,
        val label: String,
    )

    private val clipboardOriginLabels = mutableMapOf<String, String>()

    private fun clipboardOriginKey(runtime: Long, target: JSONObject) =
        listOf(runtime.toString(), target.getString("session"), target.getString("window"),
            target.getString("scene"), target.getString("generation")).joinToString(":")

    internal fun clipboardCardOrigin(runtime: Long, target: JSONObject): String = inputIntents.serial {
        clipboardOriginLabels[clipboardOriginKey(runtime, target)] ?: "取得元の表示名は利用できません"
    }

    private fun clipboardOrigin(runtime: Long, window: String): String {
        if (!ownsWorkspaceRuntime(runtime) || runtime <= 0) return "接続を終了した窓"
        val termux = runtime == termuxRuntime() || additionalTermux.any { it.handle == runtime } ||
            runtime == handle && selectedProfileId == "termux-local"
        val host = hostName(if (termux) LauncherSource.TERMUX else LauncherSource.UBUNTU)
        return "$host · 窓 $window"
    }

    internal fun clipboardWindow(): ClipboardWindow? {
        val focus = keyboardFocus ?: return null
        val target = inputTarget(focus.target, focus.runtime)?.takeIf { it.epoch == focus.epoch } ?: return null
        val window = JSONObject(target.target).optString("window").takeIf { it.toLongOrNull() != null } ?: return null
        return ClipboardWindow(target.runtime, target.epoch, focus.token, target.target, clipboardOrigin(target.runtime, window))
    }

    internal fun clipboardShelfRequest(type: String, card: String? = null, window: ClipboardWindow? = null): JSONObject =
        inputIntents.serial {
            val scene = currentSceneEpoch()
            val runtime = handle
            if (runtime <= 0 || scene <= 0 || !runtimeAdmission.open() || !activityVisible.get() ||
                xrState.get() != "FOCUSED" || editing.get() || debugSdkLease.blocksProduct() ||
                (window != null && clipboardWindow() != window)
            ) return@serial JSONObject().put("status", "error").put("reason", "STALE")
            val command = JSONObject().put("type", type).put("scene", scene.toString())
            card?.let { command.put("card", it) }
            window?.let {
                command.put("runtime", it.runtime.toString())
                command.put("focus", JSONObject().put("target", JSONObject(it.target))
                    .put("token", it.token).put("input_epoch", it.epoch))
            }
            val response = runCatching { JSONObject(NativeBridge.nativeClipboardUi(runtime, command.toString())) }
                .getOrElse { JSONObject().put("status", "error").put("reason", "NOT_READY") }
            if (type == "capture" && window != null && response.optString("status") == "pending") {
                clipboardOriginLabels[clipboardOriginKey(window.runtime, JSONObject(window.target))] = window.label
            } else if (type == "list" && !response.optBoolean("pending")) {
                val rows = response.optJSONArray("cards")
                val retained = if (rows == null) emptySet() else (0 until rows.length()).mapNotNull { index ->
                    val row = rows.optJSONObject(index) ?: return@mapNotNull null
                    val origin = row.optString("runtime").toLongOrNull() ?: return@mapNotNull null
                    val target = row.optJSONObject("target") ?: return@mapNotNull null
                    clipboardOriginKey(origin, target)
                }.toSet()
                clipboardOriginLabels.keys.retainAll(retained)
            } else if (type == "clear" && response.optString("status") == "ok") {
                clipboardOriginLabels.clear()
            }
            response
        }

    private fun clearClipboardShelf(scene: Long) {
        clipboardOriginLabels.clear()
        val runtime = handle
        if (runtime <= 0 || scene <= 0) return
        val command = JSONObject().put("type", "clear").put("scene", scene.toString())
        NativeBridge.nativeClipboardUi(runtime, command.toString())
    }
    private fun enqueueConnect(requested:((String,Int)->Unit)?=null,recoveryOwner:Boolean=false): String? {
        if(!runtimeAdmission.open() && !(recoveryOwner && settingsSave.active && settingsSave.operation?.runtime==handle)) {
            requested?.invoke("",NativeBridge.NOT_READY);return null
        }
        val profileId=if(recoveryOwner) LinuxConnectionProfile.ID else selectedProfileId
        if (!recoveryOwner && !registered(profileId) && !(profileId == LinuxConnectionProfile.ID &&
            handle != 0L && snapshot().getJSONObject("runtime").getJSONObject("transport").optString("state") == "CleanupPending")) {
            requested?.invoke("", NativeBridge.NOT_READY)
            return null
        }
        if(profileId==LinuxConnectionProfile.ID && (!linuxConfigured() ||
                checkNotNull(linuxSettingsStore).load().captureToken!=runtimeSettingsCapture)) {
            linuxMessage="IPv4接続先・ホスト鍵・転送用ファイルを設定で確認してください。";requested?.invoke("",NativeBridge.NOT_READY);return null
        }
        val request = requests.incrementAndGet().toString()
        val command = JSONObject().put("schema", 1).put("type", "connect").put("request_id", request).put("profile_id", profileId)
        val code=NativeBridge.nativeCommand(handle,command.toString())
        requested?.invoke(request,code)
        if (code != NativeBridge.ACCEPTED) return null
        linuxCredentialCapture?.close()
        linuxCredentialCapture=if(profileId==LinuxConnectionProfile.ID) LinuxCredentialCapture(handle,request,checkNotNull(linuxProfile)) else null
        linuxCatalog=null;linuxV3Catalog=null;linuxMessage=null
        lastConnectRequest = request
        connectPending = true
        return request
    }
    fun connect(requested:((String,Int)->Unit)?=null) { productWorker.execute { safely {
        if (handle == 0L || pendingDisconnect != null || connectPending || linuxAction!=null) {requested?.invoke("",NativeBridge.NOT_READY);return@safely}
        val transport = snapshot().getJSONObject("runtime").getJSONObject("transport")
        if (transport.getString("state") in setOf("Idle", "Disconnected", "Failed") ||
            selectedProfileId==LinuxConnectionProfile.ID && transport.getString("state")=="CleanupPending" && transport.optInt("owned_connections")==0) enqueueConnect(requested)
        else requested?.invoke("",NativeBridge.NOT_READY)
    } } }
    fun openTerminal() { productWorker.execute { safely {
        releasePanelTextFocus()
        if (handle == 0L || selectedProfileId!="termux-local" || terminalOpen != null || pendingDisconnect != null || connectPending) return@safely
        val runtime = snapshot().getJSONObject("runtime")
        admitLaunch(runtime) ?: return@safely
        val transport = runtime.getJSONObject("transport")
        val app = runtime.optJSONObject("app")
        if (app != null && app.optString("session") == transport.optString("session") && app.isNull("error") && app.optString("state") != "stopped") {
            val windows=app.getJSONArray("windows")
            if(app.optString("mode")!="foot" || app.optString("state")!="running" || windows.length()>=WindowBudget.MAX_WINDOWS || terminalAdding!=null) return@safely
            val request=requests.incrementAndGet().toString()
            val code=NativeBridge.nativeCommand(handle,JSONObject().put("schema",1).put("type","open_terminal").put("request_id",request).put("session",app.getString("session")).toString())
            if(code==NativeBridge.ACCEPTED) {
                terminalError=null
                terminalAdding=TerminalAdding(app.getString("session"),(0 until windows.length()).map { windows.getJSONObject(it).getString("window") }.toSet(),request)
            } else terminalError="追加できません（$code）"
            return@safely
        }
        // Idle等で残るjournalは、新しいSSH接続のauditで照合する。
        // 未確認entryの存在だけで接続を拒むと、正常終了済みのreceiptも確認できなくなる。
        if (transport.getJSONArray("pending_cleanup").length()!=0 && transport.getString("state")=="Ready") {
            terminalError="前回の終了を確認してください";return@safely
        }
        val bytes = ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }
        val operation = TerminalOpen(bytes.joinToString("") { "%02x".format(it.toInt() and 255) }, transport.optString("session"))
        terminalError = null
        ui.post {termuxHelp.value=false}
        if (transport.getString("state") != "Ready") {
            if (transport.getString("state") !in setOf("Idle", "Disconnected", "Failed")) return@safely
            operation.connectRequest = enqueueConnect()
            if (operation.connectRequest == null) { terminalError = "接続を開始できません"; return@safely }
        }
        terminalOpen = operation
    } } }
    fun disconnect() = disconnectExpected(null,null)
    fun debugDisconnectSession(runtime:Long,session:String) {
        if(BuildConfig.DEBUG && runtime>0 && session.matches(Regex("[1-9][0-9]{0,18}"))) disconnectExpected(runtime,session)
    }
    fun debugCancelConnect(runtime:Long,request:String) {
        if(BuildConfig.DEBUG && runtime>0 && request.matches(Regex("[1-9][0-9]{0,18}"))) disconnectExpected(runtime,null,request)
    }
    private fun disconnectExpected(expectedRuntime:Long?,expectedSession:String?,expectedConnectRequest:String?=null) { productWorker.execute { safely {
        if(expectedRuntime!=null && (handle!=expectedRuntime || expectedSession!=null && snapshot().getJSONObject("runtime").getJSONObject("transport").optString("session")!=expectedSession)) return@safely
        if(expectedConnectRequest!=null && lastConnectRequest!=expectedConnectRequest) return@safely
        disconnectPrimaryOnWorker()
    } } }

    private fun disconnectPrimaryOnWorker() {
        if (selectedProfileId == LinuxConnectionProfile.ID) {
            ubuntuRetry.stop()
            linuxSessions.filter { it.connection == null }.forEach { it.stop() }
        }
        else additionalTermux.forEach { it.stop() }
        inspectAfterShelfConnect = false
        refreshShelfAfterAppExit = false
        pendingInputFocus=null
        clearTerminalOpen(); terminalAdding=null; terminalError = null
        linuxCredentialCapture?.close();linuxCredentialCapture=null;linuxAction=null;linuxCatalog=null;linuxMessage=null
        resetInput()
        if (handle == 0L || pendingDisconnect != null) return
        val session = snapshot().getJSONObject("runtime").getJSONObject("transport").optString("session").takeIf { it.toLongOrNull() != null }
        val request = lastConnectRequest
        if (request != null) cancelledThrough = maxOf(cancelledThrough, request.toLong())
        if (request != null || session != null) {
            pendingDisconnect = PendingDisconnect(request, session)
            pumpDisconnect()
        }
    }
    private fun pumpDisconnect() {
        val operation = pendingDisconnect ?: return
        if (operation.request != null) return
        val request = requests.incrementAndGet().toString()
        val command = JSONObject().put("schema", 1).put("request_id", request)
        if (operation.connectRequest != null) command.put("type", "cancel_connect").put("connect_request", operation.connectRequest)
        else command.put("type", "disconnect").put("session", operation.session)
        when (val code = NativeBridge.nativeCommand(handle, command.toString())) {
            NativeBridge.ACCEPTED -> operation.request = request
            NativeBridge.BUSY -> Unit // queueが空いた次tickで同じ接続の取消だけを再送する。
            else -> { pendingDisconnect = null; terminalError = "切断を開始できません（$code）" }
        }
    }
    fun showWindow(choice: WindowChoice, slot: Int) {
        if (choice.desktopRuntime == 0L) windowCommand(choice, "show_window", slot)
    }
    fun closeWindow(choice: WindowChoice) {
        if (choice.desktopRuntime == 0L) { windowCommand(choice, "close_window", null); return }
        val target = choice.target ?: return
        beginWindowControl(JSONObject(target), choice.desktopRuntime, choice.controlsRevision)?.let { windowControl(it, "close") }
    }
    private fun windowCommand(choice: WindowChoice, type: String, slot: Int?) { productWorker.execute { inputIntents.serial { safely {
        if(handle==0L) return@safely
        resetInput()
        val command=JSONObject().put("schema",1).put("request_id",requests.incrementAndGet().toString()).put("type",type)
            .put("session",choice.session).put("scene",choice.scene).put("window",choice.window)
        if(slot!=null) command.put("slot",slot)
        NativeBridge.nativeCommand(handle,command.toString())
    } } } }
    data class WindowControlTicket(val runtime: Long, val target: String, val intent: Long, val revision: Long) {
        internal var groupMenuPermit:WindowGroupMenuPermit?=null;private set
        internal constructor(runtime:Long,target:String,intent:Long,revision:Long,permit:WindowGroupMenuPermit?):this(runtime,target,intent,revision) {groupMenuPermit=permit}
    }
    /** SDK button down owns one immutable target; reset also releases any Linux-held key. */
    fun beginWindowControl(target: JSONObject, runtime: Long, revision: Long,forMenu:Boolean=false): WindowControlTicket? = inputIntents.serial {
        check(Looper.myLooper()==Looper.getMainLooper())
        if(!runtimeAdmission.open() || !ownsWorkspaceRuntime(runtime) || revision<0 || editing.get() || !activityVisible.get() || xrState.get()!="FOCUSED" || debugSdkLease.blocksProduct()) return@serial null
        val permit=if(forMenu) runCatching {
            val state=JSONObject(NativeBridge.nativeSnapshot(runtime)).getJSONObject("runtime")
            WindowGroupMenuWire.capture(runtime,target,state)?.takeIf {it.controlsRevision==revision}
        }.getOrNull() else null
        // The explicit menu permit never unlocks Focus/Key/Pointer/IME or another control action.
        val current=inputTarget(target.toString(), runtime)
        if(current?.runtime!=runtime && permit?.group==null) return@serial null
        resetInput()
        WindowControlTicket(runtime,target.toString(),inputIntents.get(),revision,permit)
    }
    internal fun resizeControlCurrent(ticket: WindowControlTicket): Boolean = inputIntents.serial {
        runtimeAdmission.open() && ownsWorkspaceRuntime(ticket.runtime) && ticket.intent == inputIntents.get() &&
            activityVisible.get() && xrState.get() == "FOCUSED" && !editing.get() && !debugSdkLease.blocksProduct()
    }
    internal fun mousepadAnchorControlCurrent(ticket: WindowControlTicket): Boolean = inputIntents.serial {
        if (!runtimeAdmission.open() || ticket.runtime != handle || ticket.intent != inputIntents.get() ||
            editing.get() || !activityVisible.get() || xrState.get() != "FOCUSED" || debugSdkLease.blocksProduct()
        ) return@serial false
        val target = JSONObject(ticket.target)
        if (!windowGroupInputAllowed(ticket.runtime, target)) return@serial false
        val state = JSONObject(NativeBridge.nativeSnapshot(ticket.runtime)).getJSONObject("runtime")
        val candidate = state.optJSONObject("anchor_placement_target")?.optJSONObject("target")
        candidate != null && targetIdentity(candidate) == targetIdentity(target) &&
            state.getJSONObject("render").optLong("theme_revision", 0) == ticket.revision
    }

    fun windowControl(ticket: WindowControlTicket, action: String) { productWorker.execute { inputIntents.serial { safely {
        if(action !in setOf("focus","close") || !ownsWorkspaceRuntime(ticket.runtime) || inputIntents.get()!=ticket.intent || editing.get() ||
            !activityVisible.get() || xrState.get()!="FOCUSED") return@safely
        val target=JSONObject(ticket.target)
        val runtime=JSONObject(NativeBridge.nativeSnapshot(ticket.runtime)).getJSONObject("runtime")
        val plans=runtime.getJSONArray("panels")
        val valid=(0 until plans.length()).any { i -> plans.getJSONObject(i).let {p ->
            p.optString("action")=="create" && p.optBoolean("applied") && p.isNull("error") && targetIdentity(p.getJSONObject("target"))==targetIdentity(target)
        }}
        if(!valid || runtime.optString("scene")!=target.optString("scene") || runtime.getJSONObject("render").optLong("theme_revision",0)!=ticket.revision) return@safely
        if(action=="focus") {
            if (ticket.runtime != handle) return@safely
            selectedWindow=target.getString("session") to target.getString("window")
            pendingInputFocus=PendingInputFocus(ticket.target,ticket.runtime,ticket.intent,SystemClock.elapsedRealtime()+10000,waitForIme=true,controlsRevision=ticket.revision)
        } else {
            val request=requests.incrementAndGet().toString()
            val code=NativeBridge.nativeCommand(ticket.runtime,JSONObject().put("schema",1).put("type","close_window_target")
                .put("request_id",request).put("target",target).put("controls_revision",ticket.revision).toString())
            BuildHooks.windowControlRequested(action,ticket.runtime,ticket.target,ticket.revision,request,code)
        }
    } } } }
    class WindowOperationTicket internal constructor(val control:WindowControlTicket,val source:Long,val kind:String) {
        @Volatile var phase:String=kind;internal set
        internal var resizeInput: InputIntentSerial.Trial? = null
        internal var preserveFocus = false
    }
    data class WindowMoveTicket(val operation:WindowOperationTicket) {
        val control get()=operation.control
        val source get()=operation.source
    }
    private val windowOperation=AtomicReference<WindowOperationTicket?>(null)
    internal fun windowOperationActive(): Boolean = windowOperation.get() != null
    private val windowOperationCompletions=ConcurrentHashMap<String,String>()
    fun beginWindowMove(target:JSONObject,runtime:Long,revision:Long,source:Long,
                        preserveFocus:Boolean=false):WindowMoveTicket? = inputIntents.serial {
        check(Looper.myLooper()==Looper.getMainLooper())
        if(windowOperation.get()!=null || source==0L || panelTextInputs.isNotEmpty()) return@serial null
        val control = if (preserveFocus) placementWithoutFocus(target, runtime, revision)
            else beginWindowControl(target,runtime,revision)
        if (control == null) return@serial null
        val owner=WindowOperationTicket(control,source,"move").also { it.preserveFocus = preserveFocus }
        if(windowOperation.compareAndSet(null,owner)) WindowMoveTicket(owner).also { RuntimeUiChanges.invalidate() } else null
    }
    fun windowOperationCurrent(ticket:WindowOperationTicket):Boolean = inputIntents.serial {
        windowOperation.get()===ticket && ownsWorkspaceRuntime(ticket.control.runtime) &&
            (ticket.resizeInput?.let(inputIntents::current) ?: (ticket.control.intent==inputIntents.get())) &&
            activityVisible.get() && xrState.get()=="FOCUSED" && !editing.get() && panelTextInputs.isEmpty() && !debugSdkLease.blocksProduct()
    }
    fun windowMoveCurrent(ticket:WindowMoveTicket):Boolean=windowOperationCurrent(ticket.operation)
    fun windowMoveSourceOwned(source:Long):Boolean=windowOperation.get()?.let {it.kind=="move" && it.source==source}==true
    private fun movingTarget(target: String, runtime: Long = handle): Boolean {
        val operation = windowOperation.get() ?: return false
        if (operation.phase == "returning" || operation.control.runtime != runtime) return false
        val owner = JSONObject(operation.control.target)
        val candidate = JSONObject(target)
        return if (operation.kind == "resize") listOf("session", "window", "scene").all {
            owner.optString(it) == candidate.optString(it)
        } else targetIdentity(owner) == targetIdentity(candidate)
    }
    private fun movementBlocksKeyboard(target: String, runtime: Long = handle): Boolean =
        windowOperation.get()?.preserveFocus != true && movingTarget(target, runtime)
    fun finishWindowMove(ticket:WindowMoveTicket,restore:Boolean) {
        if(!windowOperation.compareAndSet(ticket.operation,null)) return
        if(restore && !ticket.operation.preserveFocus && ticket.control.intent==inputIntents.get()) windowControl(ticket.control,"focus")
    }
    fun submitWindowMovePose(ticket:WindowMoveTicket,pose:JSONObject):String? = inputIntents.serial {
        if(!windowMoveCurrent(ticket) || !PanelPoseCodec.valid(pose) || poseCompletions.size>=16) return@serial null
        val request=requests.incrementAndGet().toString();poseCompletions.start(request, ticket.control.runtime)
        val code=NativeBridge.nativeCommand(ticket.control.runtime,JSONObject().put("schema",1).put("type","set_pose_control")
            .put("request_id",request).put("target",JSONObject(ticket.control.target)).put("pose",pose)
            .put("controls_revision",ticket.control.revision).put("preserve_input",ticket.operation.preserveFocus).toString())
        BuildHooks.windowControlRequested("move",ticket.control.runtime,ticket.control.target,ticket.control.revision,request,code)
        if(code!=NativeBridge.ACCEPTED) {poseCompletions.remove(request);return@serial null}
        request
    }
    fun beginWindowMenu(control:WindowControlTicket):WindowOperationTicket? = inputIntents.serial {
        check(Looper.myLooper()==Looper.getMainLooper())
        if(windowOperation.get()!=null || control.runtime!=handle || control.intent!=inputIntents.get() || panelTextInputs.isNotEmpty() ||
            editing.get() || !activityVisible.get() || xrState.get()!="FOCUSED" || debugSdkLease.blocksProduct()) return@serial null
        WindowOperationTicket(control,0,"menu").takeIf {windowOperation.compareAndSet(null,it)}?.also { RuntimeUiChanges.invalidate() }
    }
    fun windowOperationAndroidReleased(ticket:WindowOperationTicket)=windowOperationCurrent(ticket) && !imeRawBlocked.get()
    fun windowOperationPhase(ticket:WindowOperationTicket,phase:String):Boolean = inputIntents.serial {
        if(!windowOperationCurrent(ticket) || phase !in setOf("menu","resizing","recentering","returning","cleanup")) return@serial false
        ticket.phase=phase;true
    }
    fun finishWindowOperation(ticket:WindowOperationTicket) = inputIntents.serial {
        windowOperation.compareAndSet(ticket,null)
        ticket.resizeInput?.let(inputIntents::release)
    }
    internal fun beginTwoHandResize(target: JSONObject, runtime: Long, revision: Long): WindowOperationTicket? =
        inputIntents.serial {
            check(Looper.myLooper() == Looper.getMainLooper())
            if (windowOperation.get() != null || !ownsWorkspaceRuntime(runtime) || revision < 0 ||
                panelTextInputs.isNotEmpty() || imeRawBlocked.get() || inputTarget(target.toString(), runtime) == null) {
                return@serial null
            }
            val state = runCatching { JSONObject(NativeBridge.nativeUiSnapshot(runtime, false)).getJSONObject("runtime") }
                .getOrNull() ?: return@serial null
            val pointer = state.optJSONObject("app")?.optJSONObject("input")?.optJSONObject("pointer")
            if (pointer?.optInt("pressed", -1) != 0 || state.getJSONObject("render").optLong("theme_revision", -1) != revision) {
                return@serial null
            }
            val trial = inputIntents.capture()
            val control = WindowControlTicket(runtime, target.toString(), inputIntents.get(), revision)
            WindowOperationTicket(control, 0L, "resize").also {
                it.phase = "resizing"
                it.resizeInput = trial
                windowOperation.set(it)
                RuntimeUiChanges.invalidate()
            }
        }

    internal fun submitLogicalTwoHandResize(ticket: WindowOperationTicket, size: TwoHandWindowResize.Size): String? =
        inputIntents.serial {
            val trial = ticket.resizeInput ?: return@serial null
            val original = JSONObject(ticket.control.target)
            if (!inputIntents.seal(trial) ||
                !inputIntents.expectRetirement(trial, InputRetirement(ticket.control.runtime, targetIdentity(original)))) return@serial null
            submitTwoHandResize(ticket, "resize_logical", original,
                JSONObject().put("width", size.width).put("height", size.height).put("restore_on_timeout", true))
        }

    internal fun submitPhysicalTwoHandResize(ticket: WindowOperationTicket, target: JSONObject, size: WindowPhysicalSize): String? =
        submitTwoHandResize(ticket, "set_physical_size", target, JSONObject().put("size",
            JSONObject().put("width_m", size.width.toDouble()).put("height_m", size.height.toDouble())))

    private fun submitTwoHandResize(ticket: WindowOperationTicket, type: String, target: JSONObject, command: JSONObject): String? =
        inputIntents.serial {
            if (ticket.kind != "resize" || !windowOperationCurrent(ticket) || imeRawBlocked.get()) return@serial null
            val original = JSONObject(ticket.control.target)
            if (listOf("session", "window", "scene").any { original.optString(it) != target.optString(it) }) return@serial null
            val request = requests.incrementAndGet().toString()
            command.put("schema", 1).put("type", type).put("request_id", request)
                .put("target", target)
            request.takeIf { NativeBridge.nativeCommand(ticket.control.runtime, command.toString()) == NativeBridge.ACCEPTED }
        }
    fun windowOperationCompletion(request:String):String? {
        val code=windowOperationCompletions[request] ?: return null
        if(code!="pending") windowOperationCompletions.remove(request)
        return code
    }
    fun forgetWindowOperation(request:String) {windowOperationCompletions.remove(request)}
    fun resetWindowOperation(ticket:WindowOperationTicket):String? = inputIntents.serial {
        if(!windowOperationCurrent(ticket) || windowOperationCompletions.size>=8) return@serial null
        val request=requests.incrementAndGet().toString();windowOperationCompletions[request]="pending"
        if(enqueueInputReset(request)!=NativeBridge.ACCEPTED) {windowOperationCompletions.remove(request);return@serial null}
        request
    }
    fun submitWindowSize(ticket:WindowOperationTicket,expectedCommand:String?,expected:WindowPhysicalSize,larger:Boolean):String? = inputIntents.serial {
        if(!windowOperationCurrent(ticket) || !windowOperationAndroidReleased(ticket) || expected.step(larger)==null || windowOperationCompletions.size>=8) return@serial null
        val request=requests.incrementAndGet().toString();windowOperationCompletions[request]="pending"
        val code=NativeBridge.nativeCommand(ticket.control.runtime,JSONObject().put("schema",1).put("type","set_physical_size_control")
            .put("request_id",request).put("target",JSONObject(ticket.control.target)).put("controls_revision",ticket.control.revision)
            .put("expected_size_command",expectedCommand ?: JSONObject.NULL).put("expected_size",JSONObject().put("width_m",expected.width.toDouble()).put("height_m",expected.height.toDouble()))
            .put("step",if(larger) "larger" else "smaller").toString())
        BuildHooks.windowControlRequested("physical-size",ticket.control.runtime,ticket.control.target,ticket.control.revision,request,code)
        if(code!=NativeBridge.ACCEPTED) {windowOperationCompletions.remove(request);return@serial null}
        request
    }
    /** Same menu owner, one captured placement. Product selection is never consulted after capture. */
    fun submitWindowRecenter(ticket:WindowOperationTicket,capture:WindowRecenterCapture):String? = inputIntents.serial {
        if(!WindowRecenterPolicy.ENABLED || !windowOperationCurrent(ticket) || !windowOperationAndroidReleased(ticket) ||
            ticket.kind!="menu" || capture.identity!=WindowSizeIdentity(ticket.control.runtime,ticket.control.target,ticket.control.revision,ticket.control.intent) ||
            windowOperationCompletions.size>=8) return@serial null
        val target=JSONObject(ticket.control.target)
        val state=runCatching {JSONObject(NativeBridge.nativeSnapshot(ticket.control.runtime)).getJSONObject("runtime")}.getOrNull() ?: return@serial null
        if(state.optString("state")!="Ready" || !state.optBoolean("activity_visible") || state.optString("xr_state")!="FOCUSED" ||
            state.optString("scene")!=target.optString("scene") || state.optJSONObject("render")?.optLong("theme_revision",-1)!=ticket.control.revision ||
            !windowGroupInputAllowed(ticket.control.runtime,target)) return@serial null
        val geometry=WindowRecenterWire.read(state,target) ?: return@serial null
        if(capture.scene?.matches(state,target)!=true) return@serial null
        if(!capture.readyToSubmit(capture.identity,SystemClock.elapsedRealtime(),geometry,state.getLong("input_resets"))) return@serial null
        val request=requests.incrementAndGet().toString();windowOperationCompletions[request]="pending"
        val code=NativeBridge.nativeCommand(ticket.control.runtime,JSONObject().put("schema",1).put("type","set_pose_control")
            .put("request_id",request).put("target",target).put("controls_revision",ticket.control.revision)
            .put("pose",WindowMoveController.json(capture.desired)).toString())
        BuildHooks.windowControlRequested("recenter",ticket.control.runtime,ticket.control.target,ticket.control.revision,request,code)
        if(code!=NativeBridge.ACCEPTED) {windowOperationCompletions.remove(request);return@serial null}
        request
    }
    fun returnWindowOperation(ticket:WindowOperationTicket):Boolean = inputIntents.serial {
        if(!windowOperationAndroidReleased(ticket) || !windowOperationPhase(ticket,"returning")) return@serial false
        windowControl(ticket.control,"focus");true
    }
    internal fun windowGroupMenuPermit(ticket:WindowOperationTicket,state:JSONObject):WindowGroupMenuPermit?=inputIntents.serial {
        if(ticket.kind!="menu" || !windowOperationCurrent(ticket)) return@serial null
        val captured=ticket.control.groupMenuPermit ?: return@serial null
        WindowGroupMenuWire.capture(ticket.control.runtime,JSONObject(ticket.control.target),state)?.takeIf {captured.same(it)}
    }
    /** Register the one request before native enqueue while ordinary input intent changes share this monitor. */
    internal fun submitWindowGroupMenu(ticket:WindowOperationTicket,capture:WindowGroupMenuCapture):String?=inputIntents.serial {
        if(!windowOperationCurrent(ticket) || !windowOperationAndroidReleased(ticket) || ticket.kind!="menu" ||
            capture.phase!=WindowGroupMenuCapture.Phase.SUBMITTING || windowOperationCompletions.size>=8) return@serial null
        val control=ticket.control;val target=JSONObject(control.target)
        val identity=WindowGroupMenuIdentity(WindowGroupWire.key(control.runtime,target),control.revision,control.intent)
        val state=runCatching {JSONObject(NativeBridge.nativeSnapshot(control.runtime)).getJSONObject("runtime")}.getOrNull() ?: return@serial null
        val permit=windowGroupMenuPermit(ticket,state) ?: return@serial null
        val now=SystemClock.elapsedRealtime()
        if(capture.identity!=identity || !capture.current(identity,now,permit) || capture.action !in permit.actions) return@serial null
        val request=requests.incrementAndGet().toString()
        if(!capture.submitted(identity,now,permit,request)) return@serial null
        windowOperationCompletions[request]="pending"
        val code = enqueueWindowGroup(control.runtime, target, permit, checkNotNull(capture.action), request)
        BuildHooks.windowControlRequested("group-${capture.action}",control.runtime,control.target,control.revision,request,code)
        if(code!=NativeBridge.ACCEPTED) {windowOperationCompletions.remove(request);capture.cancel("enqueue_rejected");return@serial null}
        request
    }
    private fun enqueueWindowGroup(runtime: Long, target: JSONObject, permit: WindowGroupMenuPermit,
                                   action: String, request: String): Int =
        NativeBridge.nativeCommand(runtime, JSONObject().put("schema", 1).put("type", "window_group")
            .put("request_id", request).put("target", target).put("controls_revision", permit.controlsRevision)
            .put("action", action).put("expected_group", permit.group ?: JSONObject.NULL)
            .put("expected_revision", permit.revision ?: JSONObject.NULL).toString())

    internal fun showCollapsedWindow(target: InputWindowKey, beforeEnqueue: (String) -> Unit): String = inputIntents.serial {
        if (!BuildConfig.DEBUG || target.runtime != handle || !runtimeAdmission.open() ||
            !activityVisible.get() || xrState.get() != "FOCUSED" || editing.get() || windowOperation.get() != null ||
            panelTextInputs.isNotEmpty() || imeRawBlocked.get() || debugSdkLease.blocksProduct()) return@serial "busy"
        val state = JSONObject(NativeBridge.nativeUiSnapshot(handle, false)).optJSONObject("runtime")
            ?: return@serial "runtime_unavailable"
        val groups = state.getJSONObject("window_groups").getJSONArray("groups")
        if (groups.length() != 1) return@serial "not_ready"
        val group = groups.getJSONObject(0)
        if (group.optString("layout") != "collapsed") return@serial "not_ready"
        if (group.optString("phase") != "stable") return@serial "busy"
        val members = group.getJSONArray("windows")
        val rows = (0 until members.length()).map { members.getJSONObject(it) }
        if (rows.none { WindowGroupWire.key(handle, it.getJSONObject("target")) == target }) return@serial "stale"
        val front = rows.singleOrNull { it.optBoolean("front") }?.getJSONObject("target") ?: return@serial "not_ready"
        val permit = WindowGroupMenuWire.capture(handle, front, state) ?: return@serial "not_ready"
        if ("expand" !in permit.actions || resetInput() != NativeBridge.ACCEPTED) return@serial "busy"
        val request = requests.incrementAndGet().toString()
        beforeEnqueue(request)
        if (enqueueWindowGroup(handle, front, permit, "expand", request) == NativeBridge.ACCEPTED) "requested" else "rejected"
    }
    fun requestSnapshot() { worker.execute { safely { publish() } } }
    fun currentHandle(): Long = handle
    fun keyboardFocused(): Boolean = keyboardFocus != null
    fun keyboardFocusMatches(target: JSONObject, token: String, runtime: Long = handle): Boolean {
        val focus=keyboardFocus ?: return false
        return focus.runtime==runtime && focus.token==token && targetIdentity(JSONObject(focus.target))==targetIdentity(target)
    }
    private fun inputConditions(state: JSONObject, targetReady: Boolean, window: String?, startingTermux: Boolean = false) =
        InputConditions(editing = editing.get(), keyboards = keyboardCount.get(), panelEditing = panelTextInputs.isNotEmpty(),
            imeProbe = BuildHooks.imeProbeActive()).forRuntime(state, targetReady, window, startingTermux)

    internal fun windowInputReason(runtime: Long, state: JSONObject, target: JSONObject, ready: Boolean, focused: Boolean): String {
        val ime = imeConnection
        if (ime != null && ime.runtime == runtime && ime.target == strictImeSdkTarget(target))
            imeInputMessage?.let { return it.reason }
        return InputStatus.from(inputConditions(state, ready, target.getString("window").takeIf { focused })).reason
    }
    fun publishCheck(value: JSONObject) { val copy = value.toString(); worker.execute { safely { store?.publishCheck(JSONObject(copy)) } } }
    fun publishAdapter(value: JSONObject) { val copy = value.toString(); adapterSnapshot.set(copy); worker.execute { safely { store?.publishAdapter(JSONObject(copy)) } } }
    fun debugAdapterSnapshot():JSONObject? = if(BuildConfig.DEBUG) adapterSnapshot.get()?.let {JSONObject(it)} else null
    fun detachSurface(target: JSONObject, runtime: Long = handle): Int {
        return NativeBridge.nativeCommand(runtime, JSONObject().put("schema", 1).put("request_id", requests.incrementAndGet().toString())
            .put("type", "surface_lost").put("target", target).toString())
    }
    internal fun observeSurfaceDetach(target: JSONObject, runtime: Long): Int =
        NativeBridge.nativeCommand(runtime, JSONObject().put("schema", 1).put("request_id", requests.incrementAndGet().toString())
            .put("type", "surface_detach_observed").put("target", target).toString())
    fun ackPanel(plan: JSONObject, runtime: Long, success: Boolean = true): Int = NativeBridge.nativeCommand(runtime,
        JSONObject().put("schema", 1).put("request_id", requests.incrementAndGet().toString())
            .put("type", if (success) "adapter_applied" else "adapter_failed")
            .put("command_seq", plan.getString("command_seq")).put("target", plan.getJSONObject("target"))
            .put("action", plan.getString("action")).toString())
    fun resetInput(): Int = inputIntents.serial { resetInputLocked() }
    fun resetInput(reason: String): Int = inputIntents.serial { resetInputLocked(reason = reason) }
    fun cancelRawPhysicalKey() = inputIntents.serial {
        // The IME claim has already released the former raw keyboard owner's keys.
        if (!imeRawBlocked.get()) resetInputLocked(reason = "cancelled_raw_key")
    }
    fun resetInputForRetiringTarget(target:JSONObject,runtime:Long):Int = inputIntents.serial {
        if(!ownsWorkspaceRuntime(runtime)) NativeBridge.STALE
        else if (runtime == keyboardOwnerRuntime || runtime == handle && keyboardOwnerRuntime == 0L)
            resetInputLocked(InputRetirement(runtime,targetIdentity(target)))
        else sendWorkspaceReset(runtime)
    }
    private fun resetInputLocked(retiring:InputRetirement?=null, reason:String?=null): Int {
        clearTermuxImeRoute()
        if (BuildConfig.DEBUG && imeRawBlocked.get()) {
            val callers = Throwable().stackTrace.take(8)
                .joinToString(" <- ") { "${it.className.substringAfterLast('.') }.${it.methodName}" }
            Log.i(TAG, "ime_input_reset_caller reason=${reason ?: "unspecified"} $callers")
        }
        invalidateImeConnection()
        if(retiring==null) inputIntents.incrementAndGet() else inputIntents.retiring(retiring)
        if (BuildConfig.DEBUG) Log.i(TAG,"input_reset intent=${inputIntents.get()}")
        keyboardFocus = null
        inputTargets = emptyMap()
        companionInputTargets = emptyMap()
        otherWorkspaceRuntimes().forEach(::sendWorkspaceReset)
        if (handle == 0L) return NativeBridge.NOT_READY
        return enqueueInputReset(requests.incrementAndGet().toString())
    }
    private fun enqueueInputReset(request: String): Int = NativeBridge.nativeCommand(handle,
        JSONObject().put("schema",1).put("request_id",request).put("type","reset_input").toString())
    private fun sendWorkspaceReset(runtime: Long): Int = NativeBridge.nativeCommand(runtime,
        JSONObject().put("schema", 1).put("request_id", requests.incrementAndGet().toString())
            .put("type", "reset_input").toString())
    private fun companionKeyboardFocus(): KeyboardFocus? {
        val runtime = keyboardOwnerRuntime
        val state = secondarySnapshot(runtime) ?: return null
        val input = state.optJSONObject("app")?.optJSONObject("input") ?: return null
        val window = input.optString("focus_window")
        val token = input.optString("focus_token")
        val target = companionInputTargets.values.firstOrNull {
            it.runtime == runtime && JSONObject(it.target).optString("window") == window
        } ?: return null
        return token.takeIf { it.isNotBlank() && it != "null" }?.let {
            KeyboardFocus(runtime, target.epoch, target.target, it)
        }
    }

    private fun refreshCompanionInput() {
        companionInputTargets = otherWorkspaceRuntimes().flatMap { runtime ->
            val state = secondarySnapshot(runtime)
            if (state != null && runtime > 0 && state.optString("state") == "Ready" &&
            state.optBoolean("activity_visible") && state.optString("xr_state") == "FOCUSED" &&
            (runtime == termuxRuntime() || additionalTermux.any { it.handle == runtime } ||
                UbuntuSystemdLauncher.report(state)?.optString("phase") == "running" ||
                state.optJSONObject("transport")?.optJSONObject("desktop_v3_transport")?.optBoolean("terminal_observed") == false)) {
            val plans = state.getJSONArray("panels")
            val frames = state.getJSONObject("render").getJSONArray("targets")
            val rendered = List(frames.length()) { frames.getJSONObject(it) }.filter { it.optLong("frames") > 0 }
                .mapTo(mutableSetOf()) { targetIdentity(it.getJSONObject("key")) }
            List(plans.length()) { plans.getJSONObject(it) }.filter {
                it.optString("action") == "create" && it.optBoolean("applied") && it.isNull("error")
            }.mapNotNull {
                val target = it.getJSONObject("target")
                val key = targetIdentity(target)
                if (key !in rendered || target.optString("scene") != currentSceneEpoch().toString()) null
                else "$runtime:$key" to InputTarget(runtime, state.getLong("input_resets"), key, target.toString())
            }
        } else emptyList()
        }.toMap()
    }

    @Volatile private var activeWorkingSets = WorkingSets()
    internal val workingSets = mutableStateOf(activeWorkingSets)
    internal val workingSetWindows = mutableStateOf<List<WorkingWindowRow>>(emptyList())
    internal val workingSetMessage = mutableStateOf<String?>(null)

    internal fun workingWindowVisible(runtime: Long, target: JSONObject): Boolean =
        activeWorkingSets.visible(WorkingWindow.from(runtime, target))

    internal fun publishWorkingSetWindows(rows: List<WorkingWindowRow>) = inputIntents.serial {
        if (workingSetWindows.value != rows) workingSetWindows.value = rows
    }

    internal fun changeWorkingSet(set: WorkingSet, window: WorkingWindow? = null) = inputIntents.serial {
        if (window != null && workingSetWindows.value.none { it.key == window }) return@serial
        if (!runtimeAdmission.open() || !activityVisible.get() || xrState.get() != "FOCUSED" ||
            debugSdkLease.blocksProduct() || editing.get() || windowOperation.get() != null ||
            imeRawBlocked.get() || resetInputLocked() != NativeBridge.ACCEPTED) {
            workingSetMessage.value = "窓の操作や IME 入力を終了してから切り替えてください。"
            return@serial
        }
        val retained = activeWorkingSets.assignments.filterKeys { ownsWorkspaceRuntime(it.runtime) }
        val snapshot = activeWorkingSets.copy(assignments = retained)
        activeWorkingSets = if (window == null) snapshot.copy(active = set) else snapshot.assign(window, set)
        workingSets.value = activeWorkingSets
        workingSetMessage.value = null
    }

    @Volatile private var mousepadGate = MousepadAnchorGate()
    @Volatile private var mousepadAnchorCandidate: AnchorWindow? = null

    internal fun setMousepadAnchorGate(owner: Long, epoch: Long, required: Boolean, resolved: AnchorWindow?) {
        inputIntents.serial {
            if (activityScenes.owns(owner, epoch)) mousepadGate = MousepadAnchorGate(required, resolved)
        }
    }

    private fun mousepadAnchorInputAllowed(runtime: Long, target: JSONObject): Boolean =
        mousepadGate.allows(AnchorWindow.from(runtime, target), mousepadAnchorCandidate)

    /** workerで捕捉した群metadataだけを見る。最終native gateはenqueue後にも照合する。 */
    fun windowGroupInputAllowed(runtime:Long,target:JSONObject):Boolean = runCatching {
        if (!workingWindowVisible(runtime, target)) false
        else if (runtime == handle) mousepadAnchorInputAllowed(runtime,target) && groupInputGate.get().allows(WindowGroupWire.key(runtime,target))
        else ownsWorkspaceRuntime(runtime) && companionInputTargets.containsKey("$runtime:${targetIdentity(target)}")
    }.getOrDefault(false)
    internal fun ackWindowGroupGeometry(owner:WindowGroupPresentation.Owned,actual:JSONObject,frame:String):String?=inputIntents.serial {
        if(owner.runtime!=handle || owner.key.scene!=scenes.get().toString() || !owner.settling ||
            !activityVisible.get() || xrState.get()!="FOCUSED" || debugSdkLease.blocksProduct() || groupGeometryCompletions.size>=9 ||
            !PanelPoseCodec.valid(actual) || frame.toLongOrNull()?.let {it>0}!=true) return@serial null
        val target=JSONObject().put("session",owner.key.session).put("window",owner.key.window).put("scene",owner.key.scene).put("generation",owner.key.generation)
        val request=requests.incrementAndGet().toString();groupGeometryCompletions[request]="pending"
        val code=NativeBridge.nativeCommand(owner.runtime,JSONObject().put("schema",1).put("type","window_group_applied")
            .put("request_id",request).put("target",target).put("group",owner.group).put("revision",owner.revision)
            .put("pose",actual).put("physical_size",owner.size).put("content_frame",frame).toString())
        if(code!=NativeBridge.ACCEPTED) {groupGeometryCompletions.remove(request);null} else request
    }
    internal fun windowGroupGeometryCompletion(request:String):String? {
        val result=groupGeometryCompletions[request] ?: return null
        if(result!="pending") groupGeometryCompletions.remove(request)
        return result
    }
    internal fun forgetWindowGroupGeometry(request:String) {groupGeometryCompletions.remove(request)}
    internal fun windowGroupGeometryPending()=groupGeometryCompletions.size

    private fun placementWithoutFocus(target: JSONObject, runtime: Long, revision: Long): WindowControlTicket? {
        if (revision < 0 || summonInputIntent(preserveFocus = true) == null ||
            inputTarget(target.toString(), runtime) == null) return null
        val focused = keyboardFocus
        val state = shortcutRuntime(runtime) ?: return null
        val input = state.optJSONObject("app")?.optJSONObject("input") ?: return null
        val pointer = input.optJSONObject("pointer") ?: return null
        if (pointer.optInt("pressed", -1) != 0 || pointer.optBoolean("popup_grab", true)) return null
        val sameWindow = focused?.runtime == runtime && targetIdentity(JSONObject(focused.target)) == targetIdentity(target)
        if (imeRawBlocked.get() && (focused == null || sameWindow)) return null
        return WindowControlTicket(runtime, target.toString(), inputIntents.get(), revision)
    }

    internal fun beginSummonPose(target: JSONObject, runtime: Long, revision: Long, preserveFocus: Boolean = false): WindowOperationTicket? =
        inputIntents.serial {
            if (summonInputIntent(preserveFocus) == null) return@serial null
            val body = runCatching { JSONObject(NativeBridge.nativeUiSnapshot(runtime, false)).getJSONObject("runtime") }.getOrNull()
                ?: return@serial null
            val pointer = body.optJSONObject("app")?.optJSONObject("input")?.optJSONObject("pointer")
            if (pointer == null || pointer.optInt("pressed", -1) != 0 || pointer.optBoolean("popup_grab", true) ||
                body.getJSONObject("render").optLong("theme_revision", -1) != revision) {
                return@serial null
            }
            val control = (if (preserveFocus) placementWithoutFocus(target, runtime, revision)
                else beginWindowControl(target, runtime, revision)) ?: return@serial null
            val operation = WindowOperationTicket(control, 0L, "summon").also { it.preserveFocus = preserveFocus }
            if (!windowOperation.compareAndSet(null, operation)) return@serial null
            RuntimeUiChanges.invalidate()
            operation
        }

    internal fun summonInputIntent(preserveFocus: Boolean = false): Long? = inputIntents.serial {
        inputIntents.get().takeIf {
            runtimeAdmission.open() && activityVisible.get() && xrState.get() == "FOCUSED" && !editing.get() &&
                !debugSdkLease.blocksProduct() && !spatialShelfOpen && !launcherExpanded.value &&
                windowOperation.get() == null && panelTextInputs.isEmpty() && (preserveFocus || !imeRawBlocked.get())
        }
    }

    internal data class ShortcutFocus(
        val target: InputTarget,
        val token: String,
        val intent: Long,
        val app: String?,
    )

    internal fun shortcutAppIds(): List<String> = (listOf(handle) + otherWorkspaceRuntimes()).distinct().flatMap { runtime ->
        val windows = shortcutRuntime(runtime)?.optJSONObject("app")?.optJSONArray("windows")
        (0 until (windows?.length() ?: 0)).mapNotNull { i ->
            (windows?.optJSONObject(i)?.opt("app_id") as? String)?.let(SpatialInputBindings::appKey)
        }
    }.distinct().sorted()

    private fun shortcutRuntime(runtime: Long): JSONObject? = runCatching {
        JSONObject(NativeBridge.nativeUiSnapshot(runtime, false)).optJSONObject("runtime")
    }.getOrNull()

    internal fun shortcutFocus(): ShortcutFocus? = inputIntents.serial {
        val focus = keyboardFocus ?: return@serial null
        val target = inputTarget(focus.target, focus.runtime) ?: return@serial null
        val id = JSONObject(focus.target).optString("window")
        val windows = shortcutRuntime(focus.runtime)?.optJSONObject("app")?.optJSONArray("windows")
        val app = (0 until (windows?.length() ?: 0)).firstNotNullOfOrNull { i ->
            (windows?.optJSONObject(i)?.takeIf { it.optString("window") == id }
                ?.opt("app_id") as? String)?.let(SpatialInputBindings::appKey)
        }
        ShortcutFocus(target, focus.token, inputIntents.get(), app)
    }

    internal fun focusShortcutWindow(target: InputTarget, original: ShortcutFocus?): Boolean = inputIntents.serial {
        if (summonInputIntent() == null || shortcutFocus() != original || inputTarget(target.target, target.runtime) != target) {
            return@serial false
        }
        val key = JSONObject(target.target)
        val revision = shortcutRuntime(target.runtime)?.optJSONObject("render")?.optLong("theme_revision", -1) ?: -1
        if (revision < 0) return@serial false
        val ticket = beginWindowControl(key, target.runtime, revision) ?: return@serial false
        // Use the existing reset/ACK path for the primary runtime and the existing
        // native focus control for companion runtimes.
        if (target.runtime == handle) windowControl(ticket, "focus")
        else focusAfterSummon(ticket)
        true
    }

    internal fun footScrollShortcut(original: ShortcutFocus?, backward: Boolean): Boolean = inputIntents.serial {
        if (original?.app != SpatialInputBindings.FOOT || summonInputIntent() != original.intent ||
            shortcutFocus() != original) return@serial false
        val focus = keyboardFocus ?: return@serial false
        NativeBridge.nativeCommand(focus.runtime, JSONObject().put("schema", 1).put("type", "foot_scroll")
            .put("request_id", requests.incrementAndGet().toString()).put("target", JSONObject(focus.target))
            .put("input_epoch", focus.epoch).put("focus_token", focus.token).put("backward", backward).toString()
        ) == NativeBridge.ACCEPTED
    }

    internal fun submitSummonPose(ticket: WindowOperationTicket, action: JSONObject, group: JSONObject? = null): String? = inputIntents.serial {
        if (ticket.kind !in setOf("summon", "menu") || !windowOperationCurrent(ticket) || poseCompletions.size>=16 ||
            ticket.kind == "menu" && (action.optString("op") != "keep" || group != null)) return@serial null
        val request = requests.incrementAndGet().toString()
        poseCompletions.start(request, ticket.control.runtime)
        val command = JSONObject().put("schema", 1).put("type", "summon_pose_control").put("request_id", request)
            .put("target", JSONObject(ticket.control.target)).put("controls_revision", ticket.control.revision).put("action", action)
            .put("group", group ?: JSONObject.NULL).put("preserve_input", ticket.preserveFocus)
        if (NativeBridge.nativeCommand(ticket.control.runtime, command.toString()) == NativeBridge.ACCEPTED) request
        else {
            poseCompletions.remove(request)
            null
        }
    }

    internal fun focusAfterSummon(control: WindowControlTicket) = inputIntents.serial {
        if (summonInputIntent() != control.intent || !ownsWorkspaceRuntime(control.runtime)) return@serial
        val target = JSONObject(control.target)
        if (!workingWindowVisible(control.runtime, target)) return@serial
        val state = runCatching { JSONObject(NativeBridge.nativeUiSnapshot(control.runtime, false)).getJSONObject("runtime") }
            .getOrNull() ?: return@serial
        if (state.getJSONObject("render").optLong("theme_revision", -1) != control.revision ||
            !WindowGroupWire.decode(control.runtime, state.optJSONObject("window_groups"))
                .allows(WindowGroupWire.key(control.runtime, target))
        ) return@serial
        val code = NativeBridge.nativeCommand(control.runtime, JSONObject().put("schema", 1)
            .put("type", "focus_window_control").put("request_id", requests.incrementAndGet().toString())
            .put("target", target).put("input_epoch", state.getLong("input_resets"))
            .put("controls_revision", control.revision).toString())
        if (code == NativeBridge.ACCEPTED) {
            keyboardFocus = null
            keyboardOwnerRuntime = control.runtime
            if (control.runtime == handle) selectedWindow = target.getString("session") to target.getString("window")
        }
    }

    fun inputTarget(target: String, runtime: Long = handle): InputTarget? {
        if (!runtimeAdmission.open() || debugSdkLease.blocksProduct() || editing.get() || !activityVisible.get() || xrState.get()!="FOCUSED" || movingTarget(target, runtime)) return null
        val key=JSONObject(target)
        if(!windowGroupInputAllowed(runtime,key)) return null
        val candidates = if (runtime == handle) inputTargets else companionInputTargets
        return candidates[if (runtime == handle) targetIdentity(key) else "$runtime:${targetIdentity(key)}"]?.takeIf { it.runtime == runtime }
    }
    private fun selectedTarget(runtime: JSONObject): JSONObject? {
        val plans=runtime.getJSONArray("panels")
        val focused=runtime.optJSONObject("app")?.optJSONObject("input")?.optString("focus_window")
        val live=(0 until plans.length()).map { plans.getJSONObject(it) }.filter { it.optString("action")=="create" && it.optBoolean("applied") && it.isNull("error") }
        return (live.firstOrNull { selectedWindow == (it.getJSONObject("target").optString("session") to it.getJSONObject("target").optString("window")) } ?: live.firstOrNull { it.getJSONObject("target").optString("window")==focused } ?: live.firstOrNull())?.getJSONObject("target")
    }
    fun isLayoutEditing(): Boolean = editing.get()
    fun setLayoutEditing(value: Boolean) {
        if (debugSdkLease.blocksProduct()) return
        editing.set(value); resetInput(); ui.post { layoutEditing.value=value }
    }
    fun finishLayoutEditing() { productWorker.execute { inputIntents.serial { safely {
        if(handle==0L) return@safely
        val runtime=snapshot().getJSONObject("runtime")
        val target=focusTarget(runtime,requireApplied=false)
        editing.set(false);ui.post {layoutEditing.value=false}
        keyboardFocus=null;inputTargets=emptyMap()
        val ticket=inputIntents.incrementAndGet()
        pendingInputFocus=target?.let { PendingInputFocus(it.toString(),handle,ticket,SystemClock.elapsedRealtime()+2000) }
        if (BuildConfig.DEBUG) Log.i(TAG,"focus_begin editing target=${target?.let {targetIdentity(it)}} ticket=$ticket")
        if(target==null) resetInput()
    } } } }
    fun selectWindow(choice: WindowChoice) { productWorker.execute { safely {
        if (choice.desktopRuntime != 0L && (handle != choice.desktopRuntime ||
            focusTarget(snapshot().getJSONObject("runtime"), choice) == null)) return@safely
        selectedWindow=choice.session to choice.window; resetInput()
    } } }
    fun setBackground(mode: String) { if(mode in setOf("passthrough","virtual")) productWorker.execute { send("set_background","background",mode) } }
    fun setKeyboardLayout(layout: String) { if(layout in setOf("us","jis")) productWorker.execute { resetInput();send("set_keyboard_layout","layout",layout) } }
    private fun themeCommand(command: JSONObject, done: (String) -> Unit = {}) {
        if (!runtimeAdmission.open() || handle == 0L || themeRequests.size >= 8) { done("NOT_READY"); return }
        if(command.optString("type") in setOf("set_theme","begin_theme_import","apply_theme_import")) resetInput()
        val request = requests.incrementAndGet().toString()
        command.put("schema", 1).put("request_id", request)
        val code = NativeBridge.nativeCommand(handle, command.toString())
        if (code == NativeBridge.ACCEPTED) themeRequests[request] = done else done("REJECTED")
    }
    fun setWorkloadObservation(enabled: Boolean) {
        productWorker.execute { safely { themeCommand(JSONObject().put("type","set_workload_observation").put("enabled",enabled)) } }
    }
    fun setTheme(selection: String, reduced: Boolean = themeUi.value.reduced) {
        if (selection !in setOf("off", "builtin", "imported")) return
        productWorker.execute { safely {
            themeImportToken = null; themeImportMessage = null
            themeCommand(JSONObject().put("type", "set_theme").put("selection", selection).put("reduced_motion", reduced)) {
                if (it != "ACCEPTED") themeImportMessage = "テーマの変更を開始できませんでした"
            }
        } }
    }
    fun beginThemeImport(ready: (String) -> Unit) { productWorker.execute { safely {
        val token = java.util.UUID.randomUUID().toString().replace("-", "")
        themeImportToken = token; themeImportMessage = null
        themeCommand(JSONObject().put("type", "begin_theme_import").put("token", token)) { code ->
            if (themeImportToken == token) {
                if (code == "ACCEPTED") ui.post { ready(token) }
                else { themeImportToken = null; themeImportMessage = "テーマの読み込みを開始できませんでした" }
            }
        }
    } } }
    fun cancelThemeImport(token: String) { productWorker.execute { safely {
        if (themeImportToken == token) {
            themeImportToken = null; themeImportMessage = null
            themeCommand(JSONObject().put("type", "cancel_theme_import").put("token", token))
        }
    } } }
    fun readTheme(context: Context, uri: android.net.Uri, token: String) {
        val ticket = debugSdkLease.metadata().generation
        val admissionTicket=runtimeAdmission.ticket() ?: return
        val runtime=handle
        if (runtime==0L || !debugSdkLease.permitsProduct(ticket)) return
        ThemeImporter.read(context, uri, token, { themeImportToken == token && handle==runtime && runtimeAdmission.permits(admissionTicket) }) { file, error ->
            worker.execute { safely {
                if (!runtimeAdmission.permits(admissionTicket) || handle!=runtime || !debugSdkLease.permitsProduct(ticket)) { file?.delete(); return@safely }
                if (themeImportToken != token || handle == 0L) { file?.delete(); return@safely }
                if (file == null) {
                    themeImportToken = null; themeImportMessage = error
                    themeCommand(JSONObject().put("type", "cancel_theme_import").put("token", token))
                } else {
                    themeCommand(JSONObject().put("type", "apply_theme_import").put("token", token)) { code ->
                        if (code != "ACCEPTED") {
                            file.delete()
                            if (themeImportToken == token) { themeImportToken = null; themeImportMessage = "読み込みを適用できませんでした" }
                        }
                    }
                }
            } }
        }
    }
    internal fun setInitialDialogPose(
        plan: JSONObject, parent: String?, pose: JSONObject, runtime: Long,
    ): Boolean {
        if (!runtimeAdmission.open() || !ownsWorkspaceRuntime(runtime) || !PanelPoseCodec.valid(pose)) return false
        return NativeBridge.nativeCommand(runtime, JSONObject().put("schema", 1)
            .put("type", "set_initial_dialog_pose").put("request_id", requests.incrementAndGet().toString())
            .put("target", plan.getJSONObject("target")).put("create_command", plan.getString("command_seq"))
            .put("parent", parent).put("pose", pose).toString()) == NativeBridge.ACCEPTED
    }

    fun submitPose(target: JSONObject, pose: JSONObject, runtime: Long): String? {
        if(!runtimeAdmission.open() || !ownsWorkspaceRuntime(runtime) || poseCompletions.size>=16 || !PanelPoseCodec.valid(pose)) return null
        val request=requests.incrementAndGet().toString();poseCompletions.start(request, runtime)
        val code=NativeBridge.nativeCommand(runtime,JSONObject().put("schema",1).put("type","set_pose").put("request_id",request).put("target",target).put("pose",pose).toString())
        if(code!=NativeBridge.ACCEPTED) {poseCompletions.remove(request);return null}
        return request
    }
    internal fun completeWindowPose(runtime: Long, request: String, code: String) =
        poseCompletions.complete(runtime, request, code)
    fun poseCompletion(request: String): String? = poseCompletions.result(request)
    fun forgetPose(request: String) { poseCompletions.remove(request) }
    fun ackPose(target: JSONObject, command: String?, pose: JSONObject, runtime: Long): Int = NativeBridge.nativeCommand(runtime,
        JSONObject().put("schema",1).put("type","pose_applied").put("request_id",requests.incrementAndGet().toString()).put("target",target)
            .put("pose_command",command ?: JSONObject.NULL).put("pose",pose).toString())
    fun ackBackground(scene: Long, command: String?, background: String, runtime: Long): Int = NativeBridge.nativeCommand(runtime,
        JSONObject().put("schema",1).put("type","background_applied").put("request_id",requests.incrementAndGet().toString()).put("scene",scene.toString())
            .put("background_command",command ?: JSONObject.NULL).put("background",background).toString())
    fun nudgePose(x: Double=0.0,y: Double=0.0,z: Double=0.0,yaw: Double=0.0) { productWorker.execute { inputIntents.serial { safely {
        if(handle==0L) return@safely
        resetInputLocked()
        val runtime=snapshot().getJSONObject("runtime");val target=selectedTarget(runtime) ?: return@safely
        val windows=runtime.getJSONObject("workspace").getJSONArray("windows")
        val window=(0 until windows.length()).map {windows.getJSONObject(it)}.firstOrNull {it.getString("window")==target.getString("window") && it.getString("session")==target.getString("session")} ?: return@safely
        val pose=PanelPoseCodec.nudge(window.getJSONObject("placement").getJSONObject("pose"),x,y,z,yaw)
        if(PanelPoseCodec.valid(pose)) NativeBridge.nativeCommand(handle,JSONObject().put("schema",1).put("type","set_pose").put("request_id",requests.incrementAndGet().toString()).put("target",target).put("pose",pose).toString())
    } } } }
    fun resizeTerminal(width: Int, height: Int) { productWorker.execute { inputIntents.serial { safely {
        if(handle==0L) return@safely
        resetInputLocked()
        val target=selectedTarget(snapshot().getJSONObject("runtime")) ?: return@safely
        NativeBridge.nativeCommand(handle,JSONObject().put("schema",1).put("type","resize_logical")
            .put("request_id",requests.incrementAndGet().toString()).put("target",target).put("width",width).put("height",height).toString())
    } } } }
    fun setPhysicalSize(width: Double, height: Double) { productWorker.execute { inputIntents.serial { safely {
        if(handle==0L) return@safely
        resetInputLocked()
        val target=selectedTarget(snapshot().getJSONObject("runtime")) ?: return@safely
        NativeBridge.nativeCommand(handle,JSONObject().put("schema",1).put("type","set_physical_size")
            .put("request_id",requests.incrementAndGet().toString()).put("target",target)
            .put("size",JSONObject().put("width_m",width).put("height_m",height)).toString())
    } } } }
    fun ackPhysicalSize(target: JSONObject, command: String?, size: JSONObject, runtime: Long): Int =
        NativeBridge.nativeCommand(runtime,JSONObject().put("schema",1).put("type","physical_size_applied")
            .put("request_id",requests.incrementAndGet().toString()).put("target",target)
            .put("size_command",command ?: JSONObject.NULL).put("size",size).toString())
    /** SDK callbackではimmutableなtargetと小DTOだけをenqueueする。座標をログへ出さない。 */
    internal fun nextPointerRequest(): Long = requests.incrementAndGet()
    fun sendPointer(target: InputTarget, source: Long, uv: List<Double>?, event: JSONObject,
                    request: Long = nextPointerRequest()): Boolean = inputIntents.serial {
        sendPointerLocked(target, source, uv, event, request)
    }
    private fun sendPointerLocked(target: InputTarget, source: Long, uv: List<Double>?, event: JSONObject, request: Long): Boolean {
        if (source<=0 || windowMoveSourceOwned(source) || inputTarget(target.target, target.runtime)!=target) return false
        val eventType = event.optString("type")
        if(eventType=="buttons" && event.optInt("changed") and event.optInt("state") and 1 != 0) {
            inputIntents.incrementAndGet();releasePanelTextFocus()
            if (keyboardOwnerRuntime != target.runtime) {
                if (keyboardFocus?.runtime?.let(::ownsWorkspaceRuntime) == true) sendWorkspaceReset(checkNotNull(keyboardFocus).runtime)
                keyboardFocus = null
                keyboardOwnerRuntime = target.runtime
            }
        }
        val pointer=JSONObject().put("source",source.toString()).put("uv",uv?.let { JSONArray(it) } ?: JSONObject.NULL)
            .put("event",event).put("time_ms",SystemClock.uptimeMillis() and 0xffffffffL)
        val code=NativeBridge.nativeCommand(target.runtime,JSONObject().put("schema",1).put("type","pointer")
            .put("request_id",request.toString()).put("target",JSONObject(target.target))
            .put("input_epoch",target.epoch).put("pointer",pointer).toString())
        if (code == NativeBridge.BUSY && eventType == "move") {
            droppedPointerMoves.incrementAndGet()
            return true
        }
        if (code !in setOf(NativeBridge.ACCEPTED,NativeBridge.INVALID_ARGUMENT)) resetInput()
        return code!=NativeBridge.INVALID_ARGUMENT
    }
    class DebugInputTrial internal constructor(internal val ticket:InputIntentSerial.Trial,val runtime:Long,epoch:Long,internal val sdkScope:DebugSdkInputScope?=null) {
        var epoch:Long=epoch;internal set
        internal val targets=mutableSetOf<String>()
        internal var resize:DebugPendingResize?=null
        internal val sdkContinuity=sdkScope?.let {DebugSdkInputContinuity(runtime,epoch,it.session,it.scene.toString())}
    }
    internal data class DebugPendingResize(val token:InputResizeReplacement,val theme:Long,val frame:Long,val delivered:Long,
        val buttons:Long,val lease:String,val appId:String,val physical:String,val placement:String,val focus:String,var readiness:JSONObject?=null)
    private var debugInputActive:DebugInputTrial?=null
    class DebugSdkInputPreparation internal constructor(internal val scope:DebugSdkInputScope,internal val key:String,
        internal val ticket:InputIntentSerial.Trial,internal val readiness:DebugSdkInputReadiness,
        internal val geometry:DebugSdkInputContinuity.Geometry)
    class DebugSdkInputPoll(val trial:DebugInputTrial?,val metadata:JSONObject)
    private var debugSdkInputPreparation:DebugSdkInputPreparation?=null
    data class DebugInputResizeReceipt(val request:String,val oldTarget:String,val target:InputTarget,val configuredSerial:Long,
        val acknowledgedSerial:Long,val committedSerial:Long,val width:Int,val height:Int,val replaced:Boolean,val delivered:Long)
    fun debugCaptureInput(target:InputTarget):DebugInputTrial? = inputIntents.serial {
        if(!BuildConfig.DEBUG || !debugImeCanRequestFocus() || inputTarget(target.target)!=target ||
            JSONObject(target.target).optString("scene")!=scenes.get().toString()) null
        else DebugInputTrial(inputIntents.capture(),target.runtime,target.epoch).also {it.targets.add(target.identity);debugInputActive=it}
    }
    /** 通常targetを公開せず、固定GTK leaseにだけInputIntentSerial上の能力を渡す。 */
    fun debugPrepareSdkInput(owner:Any,target:JSONObject,expectedEpoch:Long,expectedKeys:Long,expectedButtons:Long):DebugSdkInputPreparation? = inputIntents.serial {
        if(debugSdkInputPreparation!=null || debugInputActive!=null) return@serial null
        val scope=debugSdkInputScope?.takeIf {it.owner===owner} ?: return@serial null
        val observed=debugSdkInputObservation(scope,target.toString()) ?: return@serial null
        if(!observed.unpressed || observed.stamp.epoch!=expectedEpoch || observed.stamp.keys!=expectedKeys || observed.stamp.buttons!=expectedButtons) return@serial null
        // provisional Trialはinvalidate()だけの物理入力も検知する。scopeの一回claimはREADYまで保留。
        val ticket=inputIntents.capture()
        DebugSdkInputPreparation(scope,target.toString(),ticket,DebugSdkInputReadiness(observed.stamp.copy(intent=ticket.expected),SystemClock.elapsedRealtime()),observed.proof.geometry)
            .also {debugSdkInputPreparation=it}
    }
    fun debugPollSdkInput(prepared:DebugSdkInputPreparation):DebugSdkInputPoll = inputIntents.serial {
        val gate=prepared.readiness
        if(gate.state==DebugSdkInputReadiness.State.CAPTURED || gate.state==DebugSdkInputReadiness.State.CANCELLED)
            return@serial DebugSdkInputPoll(null,JSONObject(gate.metadata()))
        val owned=debugSdkInputPreparation===prepared && debugSdkInputScope===prepared.scope
        val observed=if(owned) debugSdkInputObservation(prepared.scope,prepared.key) else null
        if(observed!=null && observed.proof.geometry!=prepared.geometry) gate.cancel("PROBE_INPUT_TARGET_CHANGED")
        val state=gate.observe(SystemClock.elapsedRealtime(),observed?.stamp,owned && observed!=null,
            inputIntents.current(prepared.ticket),observed?.unpressed==true,
            observed?.adapterReady==true && observed.proof.geometryApplied && observed.proof.interactive,observed?.frameReady==true)
        var trial:DebugInputTrial?=null
        if(state==DebugSdkInputReadiness.State.READY) {
            if(prepared.scope.claimTrial() && gate.capture()) {
                val target=checkNotNull(observed).target
                trial=DebugInputTrial(prepared.ticket,target.runtime,target.epoch,prepared.scope)
                    .also {check(checkNotNull(it.sdkContinuity).accept(observed.proof));it.targets.add(target.identity);debugInputActive=it}
            } else gate.cancel("PROBE_INPUT_ALREADY_CLAIMED")
        }
        if(gate.state==DebugSdkInputReadiness.State.CANCELLED) inputIntents.release(prepared.ticket)
        DebugSdkInputPoll(trial,JSONObject(gate.metadata()))
    }
    private fun debugSdkInputState(scope:DebugSdkInputScope):JSONObject? = try {
        check(BuildConfig.DEBUG && debugSdkInputScope===scope && debugSdkLease.owns(scope.owner) &&
            scope.current(scope.owner,debugSdkLease.metadata(),handle,scenes.get()) &&
            !editing.get() && !imeRawBlocked.get() && activityVisible.get() && xrState.get()=="FOCUSED")
        val envelope=JSONObject(NativeBridge.nativeSnapshot(scope.runtime));check(envelope.getInt("code")==NativeBridge.ACCEPTED)
        val value=envelope.getJSONObject("runtime");val app=value.getJSONObject("app");val transport=value.getJSONObject("transport")
        check(value.getString("state")=="Ready" && value.getBoolean("activity_visible") && value.getString("xr_state")=="FOCUSED" &&
            value.getString("scene")==scope.scene.toString() && app.getString("session")==scope.session && app.getString("nonce")==scope.nonce &&
            app.getString("mode")==scope.mode && app.getString("state") in setOf("running","pass") && app.isNull("error") &&
            transport.getString("session")==scope.session && transport.getString("state")=="ProbeReady")
        val forward=transport.getJSONObject("linux_forward");val gtk=forward.getJSONObject("gtk")
        check(forward.getString("session")==scope.session && forward.getString("nonce")==scope.nonce && forward.getInt("uid")>0 &&
            forward.getString("state") in setOf("running","pass") && forward.isNull("error") && forward.getBoolean("tools_verified") &&
            gtk.getString("case")==scope.case && gtk.getBoolean("process_bound") && gtk.isNull("report_error"))
        value
    } catch(_:Exception) {null}
    private class DebugSdkInputObservation(val target:InputTarget,val stamp:DebugSdkInputReadiness.Stamp,
        val unpressed:Boolean,val adapterReady:Boolean,val frameReady:Boolean,val proof:DebugSdkInputContinuity.Proof)
    private fun debugSdkInputObservation(scope:DebugSdkInputScope,target:String):DebugSdkInputObservation? { return try {
        val key=JSONObject(target);val value=debugSdkInputState(scope) ?: return null
        val identity=targetIdentity(key)
        check(key.keys().asSequence().toSet()==setOf("session","window","scene","generation") && key.getString("session")==scope.session && key.getString("scene")==scope.scene.toString())
        fun rows(a:JSONArray)=(0 until a.length()).map {a.getJSONObject(it)}
        val row=rows(value.getJSONObject("app").getJSONArray("windows")).single {it.getString("window")==key.getString("window") && it.getString("life")=="Mapped"}
        check(scope.permitsApp(row.getString("app_id")))
        check(rows(value.getJSONArray("panels")).any {it.optString("action")=="create" && it.optBoolean("applied") && it.isNull("error") && targetIdentity(it.getJSONObject("target"))==identity})
        val drawn=rows(value.getJSONObject("render").getJSONArray("targets")).single {targetIdentity(it.getJSONObject("key"))==identity}
        val frameReady=drawn.getLong("frames")>0 && drawn.optString("content_frame").toLongOrNull()?.let {frame->frame>=row.getString("frame").toLong()}==true
        val logical=row.getJSONObject("logical_size");val sizing=row.getJSONObject("sizing");val physical=sizing.getJSONObject("physical_size_m")
        val placement=rows(value.getJSONObject("workspace").getJSONArray("windows")).single {
            it.getString("session")==scope.session && it.getString("window")==key.getString("window")}.getJSONObject("placement")
        val pose=placement.getJSONObject("pose");check(PanelPoseCodec.valid(pose))
        // TargetReportのGpuInfoはserde(flatten)。buffer寸法もgeometryへ含める。
        val geometry=DebugSdkInputContinuity.Geometry(logical.getInt("width"),logical.getInt("height"),drawn.getInt("width"),drawn.getInt("height"),
            physical.getDouble("width_m"),physical.getDouble("height_m"),
            (0..2).map {pose.getJSONArray("position_m").getDouble(it)}+(0..3).map {pose.getJSONArray("rotation_xyzw").getDouble(it)},value.getJSONObject("render").getLong("theme_revision"))
        val appliedPose=placement.optJSONObject("applied_pose");val appliedSize=sizing.optJSONObject("applied_physical_size_m")
        val geometryApplied=appliedPose?.optJSONObject("target")?.let {targetIdentity(it)==identity}==true &&
            appliedPose.optJSONObject("pose")?.let {PanelPoseCodec.near(it,pose)}==true &&
            appliedSize?.optDouble("width_m")==geometry.physicalWidth && appliedSize.optDouble("height_m")==geometry.physicalHeight
        val adapter=debugAdapterSnapshot()
        val sdk=adapter?.takeIf {it.optString("scene")==scope.scene.toString()}?.getJSONArray("targets")?.let(::rows)?.singleOrNull {
            targetIdentity(it.getJSONObject("target"))==identity && it.optString("runtime")==scope.runtime.toString()}
        // 同targetの退役は単なるcache未公開として待たない。
        check(sdk==null || (!sdk.optBoolean("retiring") && !sdk.optBoolean("sdk_disposed") && !sdk.optBoolean("disposal_failed")))
        val input=value.getJSONObject("app").getJSONObject("input");val pointer=input.getJSONObject("pointer")
        val captured=InputTarget(scope.runtime,value.getLong("input_resets"),identity,key.toString())
        val stamp=DebugSdkInputReadiness.Stamp(scope.runtime,identity,captured.epoch,inputIntents.get(),input.getLong("delivered"),pointer.getLong("buttons"),
            if(input.isNull("focus_window")) null else input.getString("focus_window"),if(input.isNull("focus_token")) null else input.getString("focus_token"))
        val sdkOwned=sdk!=null && sdk.optBoolean("listener_owned") && sdk.optBoolean("input_owned")
        DebugSdkInputObservation(captured,stamp,input.getInt("pressed")==0 && pointer.getInt("pressed")==0,sdkOwned,frameReady,
            DebugSdkInputContinuity.Proof(debugResizeKey(scope.runtime,key),captured.epoch,geometry,drawn.getLong("frames")>0 && !drawn.optBoolean("presentation_paused"),geometryApplied,sdkOwned,frameReady))
    } catch(_:Exception) {null} }
    private fun debugSdkInputTarget(trial:DebugInputTrial,target:String):InputTarget? {
        val observed=debugSdkInputObservation(checkNotNull(trial.sdkScope),target) ?: return null
        return observed.target.takeIf {checkNotNull(trial.sdkContinuity).accept(observed.proof)}
    }
    fun debugInputContinuityStatus(trial:DebugInputTrial):JSONObject?=inputIntents.serial {
        trial.sdkContinuity?.let {JSONObject(it.metadata())}
    }
    fun debugInputTarget(trial:DebugInputTrial,target:JSONObject):InputTarget? = inputIntents.serial {
        if(!debugInputCurrent(trial) || target.optString("scene")!=scenes.get().toString()) null
        else if(trial.sdkScope!=null) debugSdkInputTarget(trial,target.toString())
        else inputTarget(target.toString())?.takeIf {it.runtime==trial.runtime}
    }
    fun debugInputFocusMatches(trial:DebugInputTrial,target:JSONObject,token:String):Boolean = inputIntents.serial {
        if(!debugInputCurrent(trial)) false else if(trial.sdkScope==null) keyboardFocus?.let {it.runtime==trial.runtime && it.epoch==trial.epoch && targetIdentity(JSONObject(it.target))==targetIdentity(target) && it.token==token}==true
        else debugSdkInputState(checkNotNull(trial.sdkScope))?.let {value->
            val input=value.getJSONObject("app").getJSONObject("input")
            value.getLong("input_resets")==trial.epoch && target.getString("session")==trial.sdkScope.session && input.optString("focus_window")==target.getString("window") && input.optString("focus_token")==token
        }==true
    }
    fun debugInputCurrent(trial:DebugInputTrial):Boolean = inputIntents.serial {
        val valid=BuildConfig.DEBUG && debugInputActive===trial && handle==trial.runtime && (trial.sdkScope?.let {debugSdkInputState(it)!=null} ?: debugImeCanRequestFocus())
        if(!valid && debugInputActive===trial) inputIntents.invalidate()
        valid && inputIntents.current(trial.ticket)
    }
    fun debugInputDispatch(trial:DebugInputTrial,target:InputTarget,focusToken:String?=null,pointerDown:Boolean=false,enqueue:()->Int):Boolean = inputIntents.serial {
        val result=inputIntents.dispatch(trial.ticket,{
            debugInputCurrent(trial) && target.runtime==trial.runtime && target.epoch==trial.epoch && debugInputTarget(trial,JSONObject(target.target))==target &&
                (focusToken==null || debugInputFocusMatches(trial,JSONObject(target.target),focusToken))
        }) {
            trial.targets.add(target.identity)
            if(pointerDown) {inputIntents.ownedIncrement(trial.ticket);releasePanelTextFocus()}
            enqueue()
        }
        if(result!=NativeBridge.ACCEPTED && debugInputActive===trial) inputIntents.invalidate()
        result==NativeBridge.ACCEPTED
    }
    fun debugSealInput(trial:DebugInputTrial):Boolean=inputIntents.serial {debugInputCurrent(trial) && inputIntents.seal(trial.ticket)}
    fun debugExpectRetirement(trial:DebugInputTrial,target:JSONObject):Boolean=inputIntents.serial {
        debugInputCurrent(trial) && targetIdentity(target) in trial.targets && inputIntents.expectRetirement(trial.ticket,InputRetirement(trial.runtime,targetIdentity(target)))
    }
    fun debugCloseInputTarget(trial:DebugInputTrial,target:JSONObject,enqueue:()->Int):Boolean=inputIntents.serial {
        if(!debugInputCurrent(trial) || !inputIntents.isSealed(trial.ticket) || targetIdentity(target) !in trial.targets) false
        else {
            inputIntents.expectRetirement(trial.ticket,InputRetirement(trial.runtime,targetIdentity(target)))
            (enqueue()==NativeBridge.ACCEPTED).also {if(!it) inputIntents.invalidate()}
        }
    }
    fun debugFinishInput(trial:DebugInputTrial):Boolean=inputIntents.serial {
        val valid=debugInputCurrent(trial) && inputIntents.isSealed(trial.ticket)
        debugReleaseInput(trial);valid
    }
    fun debugReleaseInput(trial:DebugInputTrial)=inputIntents.serial {
        inputIntents.release(trial.ticket)
        if(debugInputActive===trial) {trial.resize=null;debugInputActive=null}
    }
    private fun debugResizeKey(runtime:Long,target:JSONObject):InputWindowKey {
        val values=listOf("session","window","scene","generation").map {key->target.getString(key).also {
            check(it.matches(Regex("[1-9][0-9]{0,18}")) && it.toLongOrNull()!=null)
        }}
        check(target.keys().asSequence().toSet()==setOf("session","window","scene","generation"))
        return InputWindowKey(runtime,values[0],values[1],values[2],values[3])
    }
    private fun debugResizeRows(value:JSONArray):List<JSONObject> = (0 until value.length()).map {value.getJSONObject(it)}
    private fun debugResizeWindow(runtime:JSONObject,key:InputWindowKey):JSONObject? =
        debugResizeRows(runtime.getJSONObject("app").getJSONArray("windows")).singleOrNull {it.optString("window")==key.window && it.optString("life")=="Mapped"}
    private fun debugResizePlacement(runtime:JSONObject,key:InputWindowKey):JSONObject? =
        debugResizeRows(runtime.getJSONObject("workspace").getJSONArray("windows")).singleOrNull {
            it.optString("session")==key.session && it.optString("window")==key.window
        }?.optJSONObject("placement")
    private fun debugResizeLease(runtime:JSONObject):String {
        val app=runtime.getJSONObject("app");val transport=runtime.getJSONObject("transport")
        val forward=transport.getJSONObject("app_forward");val remote=forward.getJSONObject("remote");val child=remote.getJSONObject("child")
        check(app.getString("state")=="running" && app.isNull("error") && transport.getString("state")=="Ready" &&
            forward.getString("state")=="running" && remote.getString("phase")=="running" && remote.isNull("error"))
        return listOf(app.getString("session"),app.getString("nonce"),transport.getString("session"),forward.getString("nonce"),
            child.getInt("pid").toString(),child.getString("start"),child.getInt("group").toString()).joinToString(":")
    }
    private fun debugResizeFocus(input:JSONObject):String=JSONObject().put("window",input.opt("focus_window") ?: JSONObject.NULL)
        .put("token",input.opt("focus_token") ?: JSONObject.NULL).toString()
    /** 一つの要求だけを登録してからenqueueする。BUSYを同条件で再送しない。 */
    fun debugBeginInputResize(trial:DebugInputTrial,target:InputTarget,request:String,width:Int,height:Int):Boolean=inputIntents.serial {
        if(!debugInputCurrent(trial) || trial.resize!=null || target.epoch!=trial.epoch ||
            debugInputTarget(trial,JSONObject(target.target))!=target || width !in 320..TwoHandWindowResize.MAX_PIXELS ||
                height !in 200..TwoHandWindowResize.MAX_PIXELS) return@serial false
        try {
            val key=debugResizeKey(trial.runtime,JSONObject(target.target));val runtime=snapshot().getJSONObject("runtime")
            check(runtime.getString("scene")==key.scene && runtime.getJSONObject("app").getString("session")==key.session &&
                runtime.getLong("input_resets")==trial.epoch && key.scene==scenes.get().toString())
            val window=checkNotNull(debugResizeWindow(runtime,key));val placement=checkNotNull(debugResizePlacement(runtime,key))
            val input=runtime.getJSONObject("app").getJSONObject("input");val pointer=input.getJSONObject("pointer")
            check(input.getInt("pressed")==0 && pointer.getInt("pressed")==0)
            val replacement=InputResizeReplacement(request.toLong(),key,trial.epoch,width,height,SystemClock.elapsedRealtime()+10000)
            val pending=DebugPendingResize(replacement,runtime.getJSONObject("render").getLong("theme_revision"),window.getString("frame").toLong(),
                input.getLong("delivered"),pointer.getLong("buttons"),debugResizeLease(runtime),window.getString("app_id"),
                window.getJSONObject("sizing").getJSONObject("physical_size_m").toString(),placement.getJSONObject("pose").toString(),debugResizeFocus(input))
            if(!inputIntents.beginReplacement(trial.ticket,replacement)) return@serial false
            trial.resize=pending
            val code=NativeBridge.nativeCommand(trial.runtime,JSONObject().put("schema",1).put("type","resize_logical")
                .put("request_id",request).put("target",JSONObject(target.target)).put("width",width).put("height",height).toString())
            if(code!=NativeBridge.ACCEPTED) {inputIntents.invalidate();false} else true
        } catch(_:Exception) {inputIntents.invalidate();false}
    }
    /** 各gateは最新native snapshotと既存SDK/input gateから確認する。raw入力を有効化し直さない。 */
    fun debugAdoptInputResize(trial:DebugInputTrial):DebugInputResizeReceipt?=inputIntents.serial {
        if(!debugInputCurrent(trial)) return@serial null
        val pending=trial.resize ?: return@serial null;val token=pending.token;val old=token.old
        try {
            val runtime=snapshot().getJSONObject("runtime")
            check(runtime.getString("state")=="Ready" && runtime.getBoolean("activity_visible") && runtime.getString("xr_state")=="FOCUSED" &&
                runtime.getString("scene")==old.scene && old.scene==scenes.get().toString() && runtime.getJSONObject("app").getString("session")==old.session &&
                runtime.getJSONObject("render").getLong("theme_revision")==pending.theme && debugResizeLease(runtime)==pending.lease)
            val window=checkNotNull(debugResizeWindow(runtime,old));val resize=window.getJSONObject("resize")
            check(window.getString("app_id")==pending.appId && window.getJSONObject("sizing").getJSONObject("physical_size_m").toString()==pending.physical)
            val placement=checkNotNull(debugResizePlacement(runtime,old));check(placement.getJSONObject("pose").toString()==pending.placement)
            val request=resize.optJSONObject("request")
            val matches=request?.optString("request_id")==token.request.toString() && request.optJSONObject("target")?.let {debugResizeKey(trial.runtime,it)==old}==true
            val plans=debugResizeRows(runtime.getJSONArray("panels"))
            val plan=plans.filter {it.optString("action")=="create" && it.isNull("error")}.singleOrNull {
                val key=debugResizeKey(trial.runtime,it.getJSONObject("target"));old.sameWindow(key)
            }
            val target=plan?.getJSONObject("target");val next=target?.let {debugResizeKey(trial.runtime,it)} ?: old
            val input=runtime.getJSONObject("app").getJSONObject("input");val pointer=input.getJSONObject("pointer")
            val frame=window.getString("frame").toLong();val epoch=runtime.getLong("input_resets")
            fun size(value:JSONObject?):Boolean=value?.optInt("width")==token.width && value.optInt("height")==token.height
            fun serial(name:String):Long?=(resize.opt(name) as? Number)?.toLong()?.takeIf {it in 0..0xffffffffL}
            val serials=listOf("configured_serial","acknowledged_serial","committed_serial").map(::serial)
            val applied=resize.optString("phase")=="applied" && resize.isNull("error") && size(window.optJSONObject("logical_size")) &&
                size(resize.optJSONObject("requested_logical_size")) && size(resize.optJSONObject("configured_logical_size")) && size(resize.optJSONObject("committed_size"))
            val frames=debugResizeRows(runtime.getJSONObject("render").getJSONArray("targets"))
            val rendered=frames.singleOrNull {debugResizeKey(trial.runtime,it.getJSONObject("key"))==next}
            val adapter=debugAdapterSnapshot();val sdk=adapter?.optJSONArray("targets")?.let(::debugResizeRows) ?: emptyList()
            val bound=sdk.singleOrNull {debugResizeKey(trial.runtime,it.getJSONObject("target"))==next}
            val receipts=adapter?.optJSONArray("retired")?.let(::debugResizeRows) ?: emptyList()
            val oldReleased=next==old || (plans.none {debugResizeKey(trial.runtime,it.getJSONObject("target"))==old} &&
                frames.none {debugResizeKey(trial.runtime,it.getJSONObject("key"))==old} && sdk.none {debugResizeKey(trial.runtime,it.getJSONObject("target"))==old} &&
                receipts.any {it.optString("runtime")==trial.runtime.toString() && debugResizeKey(trial.runtime,it.getJSONObject("target"))==old &&
                    it.optBoolean("sdk_disposed") && it.optBoolean("sdk_binding_released") && !it.optBoolean("disposal_failed")})
            val sizing=window.getJSONObject("sizing");val physical=sizing.optJSONObject("applied_physical_size_m")?.toString()==pending.physical
            val pose=placement.optJSONObject("applied_pose")
            val poseReady=pose?.optJSONObject("target")?.let {debugResizeKey(trial.runtime,it)==next}==true &&
                pose.optJSONObject("pose")?.let {PanelPoseCodec.near(it,placement.getJSONObject("pose"))}==true
            val ticket=target?.let {debugInputTarget(trial,it)}
            val controls=bound?.optJSONObject("controls");val controlButtons=controls?.optJSONArray("buttons")?.let(::debugResizeRows) ?: emptyList()
            val buttonsReady=controlButtons.map {it.optString("action")}.containsAll(listOf("menu","move","close")) &&
                controlButtons.all {it.optBoolean("ready") && debugResizeKey(trial.runtime,it.getJSONObject("target"))==next}
            val focusOriginal=debugResizeFocus(input)==pending.focus
            val focusCleared=input.isNull("focus_window") && input.isNull("focus_token")
            val focusAllowed=focusOriginal || (focusCleared && epoch-token.epoch in 1L..2L)
            val focusReady=if(next==old) focusOriginal else focusCleared
            val ready=focusReady && plan?.optBoolean("applied")==true && rendered?.getLong("frames")?.let {it>0}==true && size(rendered.optJSONObject("content_size")) &&
                rendered.optString("content_frame").toLongOrNull()?.let {it>=frame}==true && adapter?.optString("scene")==old.scene &&
                bound!=null && bound.optString("runtime")==trial.runtime.toString() && !bound.optBoolean("retiring") && !bound.optBoolean("sdk_disposed") && !bound.optBoolean("disposal_failed") && bound.optBoolean("listener_owned") &&
                controls?.optLong("revision")==pending.theme && controls.optBoolean("enabled") && buttonsReady && oldReleased && physical && poseReady &&
                ticket?.runtime==trial.runtime && ticket.epoch==epoch && runtime.getJSONObject("shutdown").getInt("sdk_bindings")==sdk.size
            val unchanged=input.getLong("delivered")==pending.delivered && pointer.getLong("buttons")==pending.buttons && input.getInt("pressed")==0 && pointer.getInt("pressed")==0 && focusAllowed
            pending.readiness=JSONObject().put("receipt_matches",matches).put("command_ack",token.acknowledged).put("sizes_applied",applied)
                .put("serials_present",serials.all {it!=null}).put("producer_advanced",frame>pending.frame).put("input_unchanged",unchanged)
                .put("old_owner_released",oldReleased).put("focus_unchanged_or_owned_reset",focusAllowed).put("focus_ready",focusReady).put("physical_applied",physical).put("pose_applied",poseReady).put("sdk_and_input_ready",ready)
                .put("epoch",epoch).put("candidate_generation",next.generation)
            val proof=InputResizeReplacement.Proof(next,epoch,matches,applied,serials.all {it!=null},frame>pending.frame,unchanged,ready)
            if(!inputIntents.completeReplacement(trial.ticket,token,proof)) return@serial null
            val adopted=checkNotNull(ticket);trial.epoch=epoch;trial.targets.add(adopted.identity);trial.resize=null
            DebugInputResizeReceipt(token.request.toString(),old.identity,adopted,checkNotNull(serials[0]),checkNotNull(serials[1]),checkNotNull(serials[2]),token.width,token.height,next!=old,pending.delivered)
        } catch(_:Exception) {inputIntents.invalidate();null}
    }
    fun debugInputResizeStatus(trial:DebugInputTrial):JSONObject=inputIntents.serial {
        val token=trial.resize?.token
        JSONObject().put("request_id",token?.request?.toString() ?: JSONObject.NULL).put("pending",token!=null)
            .put("readiness",trial.resize?.readiness?.let {JSONObject(it.toString())} ?: JSONObject.NULL)
            .put("acknowledged",token?.acknowledged ?: false).put("old_retirement_seen",token?.retirementSeen ?: false)
            .put("reason",token?.failure ?: if(token==null) "RESIZE_IDLE" else if(!debugInputCurrent(trial)) "RESIZE_INTENT_LOST" else "RESIZE_WAITING")
    }
    private fun focusTarget(runtime: JSONObject, choice: WindowChoice? = null, requireApplied: Boolean = true): JSONObject? {
        val plans=runtime.getJSONArray("panels")
        val live=(0 until plans.length()).map {plans.getJSONObject(it)}
            .filter {it.optString("action")=="create" && (!requireApplied || it.optBoolean("applied")) && it.isNull("error")}
            .map {it.getJSONObject("target")}
        if (choice != null && choice.desktopRuntime != 0L) {
            if (handle != choice.desktopRuntime) return null
            val captured = choice.target?.let(::JSONObject) ?: return null
            return live.singleOrNull { targetIdentity(it) == targetIdentity(captured) }
        }
        val wanted=choice?.let {it.session to it.window} ?: selectedWindow
        if(wanted!=null) {
            val match=live.firstOrNull {(it.getString("session") to it.getString("window"))==wanted && (choice==null || it.getString("scene")==choice.scene)}
            if(match!=null || choice!=null) return match
        }
        return live.singleOrNull()
    }
    data class DebugImeFocusReceipt(val runtime: Long, val target: ImeSdkTarget, val ticket: Long, val beforeEpoch: Long, val beforeToken: String?)
    fun focusTerminal(choice: WindowChoice? = null, requested: ((DebugImeFocusReceipt) -> Unit)? = null) {
        productWorker.execute {
            inputIntents.serial {
                safely { focusPrimaryWindow(choice, requested) }
            }
        }
    }

    private fun focusPrimaryWindow(choice: WindowChoice?, requested: ((DebugImeFocusReceipt) -> Unit)?) {
        pendingInputFocus=null
        if (handle == 0L || editing.get()) return
        val runtime = snapshot().getJSONObject("runtime")
        val target = focusTarget(runtime, choice, requireApplied = false) ?: return
        if (keyboardOwnerRuntime in otherWorkspaceRuntimes()) {
            sendWorkspaceReset(keyboardOwnerRuntime)
        }
        keyboardOwnerRuntime = handle
        releasePanelTextFocus()
        selectedWindow=target.getString("session") to target.getString("window")
        keyboardFocus=null;inputTargets=emptyMap()
        val ticket=inputIntents.incrementAndGet()
        pendingInputFocus=PendingInputFocus(target.toString(),handle,ticket,SystemClock.elapsedRealtime()+2000,waitForIme=true)
        if (BuildConfig.DEBUG && requested!=null) strictImeSdkTarget(target)?.let {
            requested(DebugImeFocusReceipt(handle,it,ticket,runtime.getLong("input_resets"),runtime.optJSONObject("app")?.optJSONObject("input")?.optString("focus_token")))
        }
        if (BuildConfig.DEBUG) Log.i(TAG,"focus_begin explicit target=${targetIdentity(target)} ticket=${inputIntents.get()}")
    }
    /** 明示切替で先にraw排他/urgent resetを取得。Panelの生成待ち中も先行Ctrlを残さない。 */
    fun beginImeOwner():ImeEditorOwner? = inputIntents.serial {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!imeReady()) return@serial null
        val focus = keyboardFocus ?: return@serial null
        val target = strictImeSdkTarget(JSONObject(focus.target)) ?: return@serial null
        val fresh = runCatching { JSONObject(NativeBridge.nativeUiSnapshot(focus.runtime, false)).getJSONObject("runtime") }.getOrNull() ?: return@serial null
        if(fresh.optLong("input_resets",-1)!=focus.epoch || !ImeTargetEligibility.allows(fresh,target) ||
            !WindowGroupWire.decode(focus.runtime,fresh.optJSONObject("window_groups")).allows(WindowGroupWire.key(focus.runtime,imeSdkJson(target)))) return@serial null
        val actual=fresh.getJSONObject("app").getJSONObject("input")
        if(actual.optString("focus_window")!=target.window || actual.optString("focus_token")!=focus.token) return@serial null
        lateinit var owner:ImeEditorOwner
        lateinit var connection: ImeSessionConnection
        connection = ImeSessionConnection(focus.runtime, target, focus.epoch,
            requestId = { requests.incrementAndGet().toString() },
            enqueue = { request, command -> enqueueImeCommand(connection, request, command) },
            clock = SystemClock::elapsedRealtime,
            onClosed = { runCatching { owner.view.get()?.closeEditor() } })
        val ticket=inputIntents.incrementAndGet()
        owner=ImeEditorOwner(connection,ticket,focus.token)
        imeOwner=owner
        imeAndroidReleased = {
            val editor = owner.view.get()
            runCatching { editor == null || (!editor.hasFocus() && editor.context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.isAcceptingText != true) }.getOrDefault(false)
        }
        imeConnection = connection
        clearTermuxImeRoute()
        imeRawBlocked.set(true)
        imeCaptureTicket = ticket // Cancel pending automatic focus work, preserving the captured target.
        imeCaptureEpoch = focus.epoch
        imeRawReturn = null
        connection.start()
        updateImeGate(connection)
        watchImeDeadline(connection)
        owner
    }
    private fun ownsIme(owner:ImeEditorOwner)=imeOwner === owner && imeConnection === owner.connection && ownsWorkspaceRuntime(owner.runtime)
    /** 同ownerに正しいPresentation Contextを一度だけ付ける。古いViewの到着で新接続を作らない。 */
    fun attachImeEditor(owner:ImeEditorOwner,context:Context,preImeKey:(KeyEvent)->Boolean={false},
        windowFocusChanged:(Boolean)->Unit={}):ImeEditorView? = inputIntents.serial {
        check(Looper.myLooper()==Looper.getMainLooper())
        val connection=owner.connection
        if(!ownsIme(owner) || owner.attached || !imeCaptureCurrent() || connection.metadata().phase in setOf(ImeSessionPhase.CLOSING,ImeSessionPhase.CLOSED)) return@serial null
        owner.attached=true
        fun editorAccepts():Boolean=ownsIme(owner) && inputIntents.get()==owner.ticket && owner.view.get()?.let {it.hasFocus() && it.hasWindowFocus()}==true
        val view=try { ImeEditorView(context,
            onTransaction = { editorAccepts() && connection.submit(it) },
            onKeyEvent = { event ->
                val generation = owner.view.get()?.metadata()?.generation
                val captured = generation?.let(connection::keyFocus)
                editorAccepts() && captured != null && sendImeNonTextKey(connection, captured, event)
            },
            onEditorAction = { false },
            onInvalidated = { generation, reason ->
                if (reason == "focus_lost") connection.close("android_editor_focus_lost") else connection.editorInvalidated(generation)
            },
            onConnectionOpened = {if(ownsIme(owner) && inputIntents.get()==owner.ticket) connection.openEditor(it)},
            canEditGeneration = { editorAccepts() && connection.acceptsEditor(it) }, preImeKey = preImeKey, windowFocusChanged = windowFocusChanged,
            showKeyboardOnClick = {
                // The physical IME needs a focused editor and InputConnection even with its overlay hidden.
                (keyboardCount.get() ?: 0) == 0 || Settings.Secure.getInt(
                    context.contentResolver, "show_ime_with_hard_keyboard", 0) != 0
            })
        } catch(_:Exception) {connection.close("android_editor_creation_failed");return@serial null}
        owner.view=java.lang.ref.WeakReference(view)
        view
    }
    fun debugCreateImeEditor(context:Context,preImeKey:(KeyEvent)->Boolean={false},windowFocusChanged:(Boolean)->Unit={}):ImeEditorView? {
        if(!BuildConfig.DEBUG) return null
        val owner=beginImeOwner() ?: return null
        return attachImeEditor(owner,context,preImeKey,windowFocusChanged).also {if(it==null) closeImeOwner(owner,false)}
    }

    fun closeImeOwner(owner:ImeEditorOwner,restoreRaw:Boolean=false) = inputIntents.serial {
        check(Looper.myLooper() == Looper.getMainLooper())
        if(!ownsIme(owner)) return@serial
        val connection = owner.connection
        if (restoreRaw && imeRawReturn == null) {
            lateinit var returning: ImeRawFocusReturn
            returning = ImeRawFocusReturn(connection.runtime, connection.target, imeCaptureTicket, imeCaptureEpoch,
                owner.token, SystemClock::elapsedRealtime, { requests.incrementAndGet().toString() },
                { request, epoch -> enqueueImeRawFocus(connection, returning, request, epoch) })
            imeRawReturn = returning
        }
        connection.close()
        updateImeGate(connection)
    }
    fun debugCloseImeEditor(restoreRaw:Boolean=false) {if(BuildConfig.DEBUG) imeOwner?.let {closeImeOwner(it,restoreRaw)}}
    fun imeRawReturnStatus():ImeRawReturnMetadata?=imeRawReturn?.metadata()
    fun debugImeRawReturnStatus(): ImeRawReturnMetadata? = if (BuildConfig.DEBUG) imeRawReturn?.metadata() else null
    fun imeReady(): Boolean = runtimeAdmission.open() && !debugSdkLease.blocksProduct() && !imeRawBlocked.get() && !BuildHooks.imeProbeActive() && keyboardFocus?.let {
        inputTarget(it.target, it.runtime)?.epoch == it.epoch && panelTextInputs.isEmpty()
    } == true
    fun debugImeReady():Boolean=BuildConfig.DEBUG && imeReady()
    fun debugImeCanRequestFocus(): Boolean = BuildConfig.DEBUG && !debugSdkLease.blocksProduct() && handle!=0L && !imeRawBlocked.get() &&
        !editing.get() && panelTextInputs.isEmpty() && activityVisible.get() && xrState.get()=="FOCUSED"
    fun debugImeFocusObserved(request: DebugImeFocusReceipt): Boolean {
        if(!debugImeReady() || inputIntents.get()!=request.ticket) return false
        val focus=imeFocus(keyboardFocus) ?: return false
        return focus.runtime==request.runtime && focus.target==request.target && focus.epoch>request.beforeEpoch && focus.token!=request.beforeToken
    }
    fun debugImeFocusedTarget(runtime: Long? = null): ImeSdkTarget? = if (debugImeReady())
        keyboardFocus?.takeIf { runtime == null || it.runtime == runtime }?.let { strictImeSdkTarget(JSONObject(it.target)) }
        else null
    /** Only an already captured, still live target may own an internal window handoff. */
    fun imeCaptureCurrent(): Boolean {
        val connection = imeConnection ?: return false
        return inputIntents.get() == imeCaptureTicket && panelTextInputs.isEmpty() &&
            imeInputTarget(connection) != null
    }
    private fun imeInputTarget(connection: ImeSessionConnection): InputTarget? {
        val target = imeSdkJson(connection.target)
        val runtime = connection.runtime
        val input = inputTarget(target.toString(), runtime) ?: return null
        if (runtime == handle) return input
        val state = secondarySnapshot(runtime) ?: return null
        return input.takeIf { WindowGroupWire.decode(runtime, state.optJSONObject("window_groups"))
            .allows(WindowGroupWire.key(runtime, target)) }
    }
    fun debugImeCaptureCurrent():Boolean=BuildConfig.DEBUG && imeCaptureCurrent()
    private fun enqueueImeRawFocus(connection: ImeSessionConnection, returning: ImeRawFocusReturn, request: String, epoch: Long): ImeEnqueueResult = inputIntents.serial {
        if (imeConnection !== connection || imeRawReturn !== returning || !imeCaptureCurrent()) return@serial ImeEnqueueResult.UNAVAILABLE
        val target = imeInputTarget(connection)?.takeIf { it.epoch == epoch }
            ?: return@serial ImeEnqueueResult.UNAVAILABLE
        imeEnqueueCode(NativeBridge.nativeCommand(returning.runtime, JSONObject().put("schema",1)
            .put("type","focus_window").put("request_id",request).put("target",JSONObject(target.target)).put("input_epoch",epoch).toString()))
    }
    private fun updateImeGate(connection: ImeSessionConnection) {
        if (imeConnection !== connection) return
        val metadata = connection.metadata()
        val returning = imeRawReturn
        val blocked = metadata.rawBlocked || !debugImeAndroidReleased() || returning?.blocksRaw() == true
        imeRawBlocked.set(blocked)
        imeInputMessage = when {
            metadata.phase == ImeSessionPhase.BOUND -> InputStatus("IME_CONNECTED", "IME入力 · ${ImeShortcut.LABEL}で直接入力へ")
            metadata.phase == ImeSessionPhase.CLOSED && blocked -> InputStatus("IME_RECOVERY", "入力停止 · IME終了または直接入力への復帰を確認中")
            metadata.phase == ImeSessionPhase.CLOSING -> InputStatus("IME_CLOSING", "IME終了処理中 · 直接入力は停止中")
            metadata.phase != ImeSessionPhase.CLOSED -> InputStatus("IME_CONNECTING", "IME入力を接続中 · 直接入力は停止中")
            else -> null
        }
    }

    /** Metadata only: no surrounding/preedit/commit, key events, or private payload strings. */
    fun debugImeStatus(): ImeSessionMetadata? {
        check(Looper.myLooper() == Looper.getMainLooper())
        return if (BuildConfig.DEBUG) imeConnection?.metadata() else null
    }
    fun imeStatus(owner:ImeEditorOwner):ImeSessionMetadata? {
        check(Looper.myLooper()==Looper.getMainLooper())
        return if(imeOwner===owner) owner.connection.metadata() else null
    }

    /** Android focus/IMM exit is a separate observation from native delivery/cleanup ACKs. */
    fun debugImeAndroidReleased(): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        return imeAndroidReleased?.invoke() ?: true
    }

    private fun watchImeDeadline(connection: ImeSessionConnection) {
        ui.postDelayed({
            if (imeConnection === connection) {
                connection.expire()
                val metadata = connection.metadata()
                imeRawReturn?.expire()
                updateImeGate(connection)
                if (metadata.phase != ImeSessionPhase.CLOSED || imeRawBlocked.get()) {
                    watchImeDeadline(connection)
                }
            }
        }, 250)
    }

    private fun invalidateImeConnection() {
        val connection = imeConnection ?: return
        ui.post {
            if (imeConnection === connection) {
                // stop cleanup may already have retired this owner before this UI task runs.
                imeRawBlocked.set(true)
                connection.close("input_reset")
            }
        }
    }

    private fun strictImeSdkTarget(value: JSONObject): ImeSdkTarget? {
        fun id(key: String) = value.opt(key) as? String
        return ImeSdkTarget(id("session") ?: return null, id("window") ?: return null,
            id("scene") ?: return null, id("generation") ?: return null).takeIf { it.valid() }
    }
    private fun imeSdkJson(target: ImeSdkTarget) = JSONObject().put("session", target.session).put("window", target.window)
        .put("scene", target.scene).put("generation", target.generation)
    private fun imeFocus(value: KeyboardFocus?): ImeSessionFocus? = value?.let {
        val target = strictImeSdkTarget(JSONObject(it.target)) ?: return null
        ImeSessionFocus(it.runtime, it.epoch, target, it.token)
    }
    private fun imeEnqueueCode(code: Int) = when (code) {
        NativeBridge.ACCEPTED -> ImeEnqueueResult.ACCEPTED
        NativeBridge.BUSY -> ImeEnqueueResult.BUSY
        NativeBridge.INVALID_ARGUMENT -> ImeEnqueueResult.INVALID_ARGUMENT
        else -> ImeEnqueueResult.UNAVAILABLE
    }
    private fun imeDeliveryCode(code: String) = when (code) {
        "ACCEPTED" -> ImeDeliveryResult.APPLIED
        "STALE" -> ImeDeliveryResult.STALE
        "NOT_READY" -> ImeDeliveryResult.NOT_READY
        "INVALID_ARGUMENT" -> ImeDeliveryResult.INVALID_ARGUMENT
        else -> ImeDeliveryResult.FAILED
    }
    private fun enqueueImeCommand(connection: ImeSessionConnection, request: String, command: ImeSessionCommand): ImeEnqueueResult = inputIntents.serial {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (imeConnection !== connection || !ownsWorkspaceRuntime(connection.runtime)) return@serial ImeEnqueueResult.UNAVAILABLE
        if(command is ImeSessionCommand.Focus || command is ImeSessionCommand.Transaction || command is ImeSessionCommand.Backend && command.enabled) {
            if (!imeCaptureCurrent()) return@serial ImeEnqueueResult.UNAVAILABLE
        }
        val envelope = JSONObject().put("schema", 1).put("request_id", request)
        when (command) {
            is ImeSessionCommand.Backend -> envelope.put("type", "set_ime_backend").put("session", connection.target.session).put("enabled", command.enabled)
            ImeSessionCommand.Reset -> envelope.put("type", "reset_input")
            is ImeSessionCommand.Focus -> {
                val target = imeInputTarget(connection)?.takeIf { it.epoch == command.epoch }
                    ?: return@serial ImeEnqueueResult.UNAVAILABLE
                envelope.put("type", "focus_window").put("target", JSONObject(target.target)).put("input_epoch", command.epoch)
            }
            is ImeSessionCommand.Transaction -> {
                if (!imeFocusCurrent(connection, command.focus)) return@serial ImeEnqueueResult.UNAVAILABLE
                envelope.put("type", "ime").put("target", imeSdkJson(connection.target)).put("transaction", JSONObject(command.payload.toPayloadJson()))
            }
        }
        // This private envelope is consumed synchronously and never retained in diagnostics/ACK maps.
        imeEnqueueCode(NativeBridge.nativeCommand(connection.runtime, envelope.toString()))
    }
    private fun imeFocusCurrent(connection: ImeSessionConnection, focus: ImeSessionFocus) =
        imeConnection === connection && imeCaptureCurrent() && focus.runtime == connection.runtime &&
            focus.target == connection.target && imeFocus(keyboardFocus) == focus

    private fun sendImeNonTextKey(connection: ImeSessionConnection, focus: ImeSessionFocus, event: KeyEvent): Boolean = inputIntents.serial {
        check(Looper.myLooper() == Looper.getMainLooper())
        // ImeEditorView routes an UP only if it owns the corresponding DOWN. A cancelled
        // UP still releases that Wayland key; a cancelled DOWN must never press one.
        if (!imeFocusCurrent(connection, focus) || event.deviceId < 0 || event.isSystem ||
            (event.isCanceled && event.action != KeyEvent.ACTION_UP) ||
            event.action !in setOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) return@serial false
        // Text always comes from InputConnection. Only terminal controls/navigation cross this route.
        val controlLetter = event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed && event.keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z
        val nonText = event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END,
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_INSERT, KeyEvent.KEYCODE_DEL,
            KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT, KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT,
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT)
        // View permits an up only for its previously accepted down; Ctrl may already have lifted.
        val ownedControlUp = event.action == KeyEvent.ACTION_UP && event.keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z
        if (!nonText && !controlLetter && !ownedControlUp) return@serial false
        val key = JSONObject().put("device", event.deviceId).put("scan_code", event.scanCode).put("key_code", event.keyCode)
            .put("action", if (event.action == KeyEvent.ACTION_DOWN) "pressed" else "released").put("repeat", event.repeatCount)
            .put("meta", event.metaState).put("time_ms", event.eventTime and 0xffffffffL)
        val code = NativeBridge.nativeCommand(focus.runtime, JSONObject().put("schema", 1).put("type", "key")
            .put("request_id", requests.incrementAndGet().toString()).put("target", imeSdkJson(focus.target))
            .put("input_epoch", focus.epoch).put("focus_token", focus.token).put("key", key).toString())
        if (code != NativeBridge.ACCEPTED) connection.close("key_rejected")
        code == NativeBridge.ACCEPTED
    }

    private fun privateImeSnapshot(runtimeHandle: Long): ImeDecodedSnapshot = try {
        val text = NativeBridge.nativeImeUi(runtimeHandle)
        if (text.length > 65536) ImeDecodedSnapshot(false, null) else {
            val root = JSONObject(text)
            val selected = mutableMapOf<String, Any?>("schema" to root.opt("schema"), "code" to root.opt("code"))
            if (root.has("ime")) {
                val value = root.opt("ime")
                selected["ime"] = when (value) {
                    JSONObject.NULL -> null
                    is JSONObject -> {
                        val target = value.opt("target")
                        mapOf("edit_revision" to value.opt("edit_revision"), "last_sequence" to value.opt("last_sequence"),
                            "composition_revision" to value.opt("composition_revision"),
                            "target" to if (target is JSONObject) listOf("session", "window", "surface", "focus_token", "input_epoch", "activation", "serial")
                                .associateWith { target.opt(it) } else target)
                    }
                    else -> value
                }
            }
            ImePrivateSnapshot.decode(selected)
        }
    } catch (_: Exception) { ImeDecodedSnapshot(false, null) }

    internal fun completeImeCommand(runtime: Long, request: String, code: String) {
        val owner = imeConnection?.takeIf { it.runtime == runtime && imeRawBlocked.get() } ?: return
        if (imeCompletionOwner !== owner) {
            imeCompletions.clear()
            imeCompletionOwner = owner
        }
        imeCompletions.add(ImeSessionCompletion(request, imeDeliveryCode(code)))
    }

    private fun pumpIme(primary: JSONObject) {
        val connection = imeConnection
        val completions = if (imeCompletionOwner === connection) imeCompletions.toList() else emptyList()
        imeCompletions.clear()
        imeCompletionOwner = null
        if (connection == null || !imeRawBlocked.get()) return
        val runtime = connection.runtime
        val state = if (runtime == handle) primary else secondarySnapshot(runtime) ?: return
        val available = imeInputTarget(connection) != null
        val frame = ImeSessionFrame(runtime, state.getLong("input_resets"), available,
            imeFocus(keyboardFocus), privateImeSnapshot(runtime))
        val order = ++imeFrameOrder
        ui.post {
            if (imeConnection === connection) {
                if (inputIntents.get() != imeCaptureTicket) connection.close("input_reset")
                connection.observe(order, frame, completions)
                val metadata = connection.metadata()
                imeRawReturn?.observe(ImeRawReturnFrame(frame.runtime, inputIntents.get(), frame.epoch, frame.targetAvailable,
                    frame.focus, metadata.phase == ImeSessionPhase.CLOSED && !metadata.rawBlocked, debugImeAndroidReleased()), completions)
                updateImeGate(connection)
            }
        }
    }

    /** 入口の物理device判定はPhysicalKeyboard。ここは短いnative enqueueだけ。 */
    fun sendPhysicalKey(event: KeyEvent): Boolean = inputIntents.serial {
        inputIntents.invalidate() // 外部キーはcounterの従来仕様を変えずdebug trialを失効させる。
        sendPhysicalKeyLocked(event)
    }
    private fun sendPhysicalKeyLocked(event: KeyEvent): Boolean {
        if (!runtimeAdmission.open() || debugSdkLease.blocksProduct()) return false
        if (imeRawBlocked.get()) return false // Android IME owns physical ingress until reset/disable ACKs.
        if(BuildHooks.imeProbeActive()) {BuildHooks.imeProbePhysicalKey();return false}
        val focus = keyboardFocus ?: return false
        if (movementBlocksKeyboard(focus.target, focus.runtime) || !windowGroupInputAllowed(focus.runtime,JSONObject(focus.target))) return false
        if (editing.get() || panelTextInputs.isNotEmpty() || !ownsWorkspaceRuntime(focus.runtime) || !activityVisible.get() || xrState.get() != "FOCUSED") return false
        val code = enqueuePhysicalKey(focus, event)
        if (code !in setOf(NativeBridge.ACCEPTED, NativeBridge.INVALID_ARGUMENT)) resetInput()
        return code != NativeBridge.INVALID_ARGUMENT
    }

    private fun enqueuePhysicalKey(focus: KeyboardFocus, event: KeyEvent): Int {
        val key = JSONObject().put("device", event.deviceId).put("scan_code", event.scanCode).put("key_code", event.keyCode)
            .put("action", if (event.action == KeyEvent.ACTION_DOWN) "pressed" else "released").put("repeat", event.repeatCount)
            .put("meta", event.metaState).put("time_ms", event.eventTime and 0xffffffffL)
        return NativeBridge.nativeCommand(focus.runtime, JSONObject().put("schema", 1).put("type", "key")
            .put("request_id", requests.incrementAndGet().toString()).put("target", JSONObject(focus.target))
            .put("input_epoch", focus.epoch).put("focus_token", focus.token).put("key", key).toString())
    }

    private fun send(type: String, key: String, value: Any, expectedScene: Long? = null) {
        safely {
            if (type in setOf("scene_ready", "scene_closing", "set_xr_state", "set_activity_state")) {
                linuxSessions.forEach { it.sceneCommand(type, key, value, expectedScene ?: 0L) }
                additionalTermux.forEach { it.sceneCommand(type, key, value, expectedScene ?: 0L) }
                termuxShelf.sceneCommand(type, key, value, expectedScene ?: 0L)
            }
            val current = handle
            if (current != 0L) {
                val command = JSONObject().put("schema", 1).put("request_id", requests.incrementAndGet().toString())
                    .put("type", type).put(key, value)
                if(expectedScene!=null) command.put("expected_scene",expectedScene.toString())
                val code = NativeBridge.nativeCommand(current, command.toString())
                if (code != NativeBridge.ACCEPTED) Log.w(TAG, "command_rejected type=$type code=$code")
            }
        }
    }
    private fun startRuntime() {
        if(!runtimeAdmission.open()) return
        if (!probeRecovery.canStartNormal()) {
            ui.post { summary.value = "検証runtimeの停止を確認できません。検証を停止してください" }; return
        }
        val loaded=linuxSettingsStore?.load()
        if(loaded!=null) {
            if(loaded.status in setOf(LinuxDesktopSettingsRepository.Status.BLOCKED,LinuxDesktopSettingsRepository.Status.SAVE_PENDING)) {
                linuxSettings=loaded
                // A disk intent can resume bytes, but cannot recreate old SDK/Controller authority.
                runtimeAdmission.retainUnknownOwner()
                refreshLinuxConnection("保存した設定の組が不一致です。旧所有者の回収証拠がないため接続と保存再開を停止しています。")
                return
            }
            linuxSettings=loaded
        }
        handle = NativeBridge.nativeCreate(runtimeConfigJson())
        everAllocatedRuntime=everAllocatedRuntime || handle>0L
        runtimeSettingsCapture=loaded?.captureToken
        finishRuntimeStart()
    }
    private fun finishRuntimeStart() {
        check(handle > 0L) { "RUNTIME_CREATE_FAILED" }
        val deadline = SystemClock.elapsedRealtime() + 5000
        while (snapshot().getJSONObject("runtime").getString("state") == "Starting") {
            check(SystemClock.elapsedRealtime() < deadline) { "RUNTIME_START_TIMEOUT" }
            Thread.sleep(2)
        }
        if (currentSceneEpoch() > 0) send("scene_ready", "scene", currentSceneEpoch().toString())
        send("set_xr_state", "state", xrState.get(),currentSceneEpoch().takeIf {it>0})
        send("set_activity_state", "visible", activityVisible.get(),currentSceneEpoch().takeIf {it>0})
        tick()
    }
    private fun baseRuntimeConfig():JSONObject = JSONObject().put("schema",1).put("paths",checkNotNull(paths)).put("installation",checkNotNull(identity).installation)
            .put("profiles",profiles).put("preferences_dir",checkNotNull(preferencesDir))
            .put(GuiSessionPolicy.WireField, guiSessionPolicy.seconds)
    private fun runtimeConfigFor(settings:LinuxDesktopSettingsRepository.Snapshot?):String {
        val base=baseRuntimeConfig()
        val pin = systemdPin(settings)
        val json=if(settings?.ready==true) {
            val profile=checkNotNull(settings.profile)
            if (pin != null) LinuxRuntimeConfiguration.buildSystemd(base, profile, checkNotNull(settings.storageRecord), pin)
            else when(settings.backend) {
                LinuxDesktopBackend.V3 -> LinuxRuntimeConfiguration.build(base,profile,
                    configuration=checkNotNull(settings.v3Configuration).forProfile(profile,settings.storageRecord),storage=settings.storageRecord)
                LinuxDesktopBackend.V2 -> LinuxRuntimeConfiguration.build(base,profile,v2Pins=checkNotNull(settings.v2Pins).forProfile(profile))
                null -> error("SETTINGS_INCONSISTENT")
            }
        } else {
            require(settings==null || settings.status==LinuxDesktopSettingsRepository.Status.UNCONFIGURED) {"SETTINGS_INCONSISTENT"}
            LinuxRuntimeConfiguration.build(base, settings?.profile)
        }
        return LinuxRuntimeConfiguration.bounded(BuildHooks.runtimeConfiguration(json))
    }
    fun runtimeConfigJson(): String = runtimeConfigFor(linuxSettings)
    /** withStoppedRuntimeの同じworkerから同期呼出し。通常Host/設定への切替は行わない。 */
    fun provideDebugProbeCredential(runtime: Long, capture: ProbeCredentialCapture, event: JSONObject): Int {
        check(BuildConfig.DEBUG && handle == 0L && runtime == capture.runtime) { "PROBE_OWNER_INVALID" }
        return provideCapturedProbeCredential(runtime, capture, event)
    }
    private fun provideCapturedProbeCredential(runtime: Long, capture: ProbeCredentialCapture, event: JSONObject): Int {
        val fields = nativeCredentialEnvelope(runtime)
        val supply = capture.claim(runtime, event.opt("session"), event.opt("request_id"), event.opt("profile_id"), fields)
        return checkNotNull(credentials).withPrivateKey { key ->
            NativeBridge.nativeProvideCredentialFor(runtime, supply.session, supply.request, supply.binding, key)
        }
    }

    /** private configはdebug sourceSetの固定準備処理からだけ渡し、通常config/prefsへ保存しない。 */
    class DebugSdkProbeConfig(val configuration: String, val profile: ConnectionProfileV2.Value, val mode:String="pattern") {
        override fun toString() = "DebugSdkProbeConfig(<private>)"
    }
    data class DebugSdkProbeReceipt(val runtime: Long, val connectRequest: String?, val phase: DebugSdkRuntimeLease.Phase, val error: String?)
    data class DebugSdkCommandReceipt(val runtime: Long, val request: String?, val code: Int)
    fun debugSdkProbeCommand(owner: Any, type: String, session: String, nonce: String?, gtkCase:String?=null, completed: (DebugSdkCommandReceipt) -> Unit) {
        val captured = debugSdkLease.metadata()
        if (!BuildConfig.DEBUG || !debugSdkLease.owns(owner) || captured.phase != DebugSdkRuntimeLease.Phase.ACTIVE ||
            type !in setOf("linux_shm_sdk_probe", "linux_gtk_probe", "linux_gtk_recover", "disconnect") || !session.matches(Regex("[1-9][0-9]{0,18}")) ||
            session.toLongOrNull() == null || (type != "disconnect" && nonce?.matches(Regex("[0-9a-f]{16}")) != true) ||
            (type == "linux_shm_sdk_probe" && (debugSdkMode!="pattern" || gtkCase!=null)) ||
            (type in setOf("linux_gtk_probe","linux_gtk_recover") && (gtkCase !in setOf("input","dialog","resize") || debugSdkMode!="linux_gtk_$gtkCase" || debugSdkRemoteStarted)) ||
            (type == "disconnect" && (nonce != null || gtkCase!=null))) {
            completed(DebugSdkCommandReceipt(captured.runtime,null,NativeBridge.STALE)); return
        }
        worker.execute {
            if (!debugSdkLease.owns(owner) || debugSdkLease.metadata().let { it.phase != DebugSdkRuntimeLease.Phase.ACTIVE || it.runtime != captured.runtime } || handle != captured.runtime) {
                ui.post { completed(DebugSdkCommandReceipt(captured.runtime,null,NativeBridge.STALE)) }; return@execute
            }
            val request = requests.incrementAndGet().toString()
            val command = JSONObject().put("schema",1).put("type",type).put("request_id",request).put("session",session)
            nonce?.let { command.put("nonce",it) };gtkCase?.let {command.put("case",it)}
            val code = inputIntents.serial {
                if(type in setOf("linux_gtk_probe","linux_gtk_recover") && debugSdkRemoteStarted) NativeBridge.STALE
                else NativeBridge.nativeCommand(handle,command.toString()).also {code->
                    if(code==NativeBridge.ACCEPTED && type in setOf("linux_gtk_probe","linux_gtk_recover")) {
                        debugSdkRemoteStarted=true
                        if(type=="linux_gtk_probe") debugSdkInputScope=DebugSdkInputScope(owner,handle,session,checkNotNull(nonce),checkNotNull(gtkCase),scenes.get())
                    }
                }
            }
            ui.post { completed(DebugSdkCommandReceipt(captured.runtime,request,code)) }
        }
    }
    fun debugSdkProbeStatus(owner: Any): DebugSdkProbeReceipt? = if (BuildConfig.DEBUG && debugSdkLease.owns(owner))
        debugSdkLease.metadata().let { DebugSdkProbeReceipt(it.runtime, null, it.phase, debugSdkFailure) } else null
    private fun registryEmpty(): Boolean = try {
        JSONObject(NativeBridge.nativeSnapshot(0)).getJSONObject("registry").let { ProbeRuntimeRecovery.registryEmpty(it.opt("runtimes"), it.opt("workers")) }
    } catch (_: Exception) { false }
    fun debugBeginSdkProbe(owner: Any, prepare: (String) -> DebugSdkProbeConfig, completed: (DebugSdkProbeReceipt) -> Unit) {
        if (!BuildConfig.DEBUG) { completed(DebugSdkProbeReceipt(0,null,DebugSdkRuntimeLease.Phase.IDLE,"PROBE_DISABLED")); return }
        val admissionTicket=runtimeAdmission.ticket()
        worker.execute {
            var request: String? = null
            var error: String? = null
            if (admissionTicket==null || !runtimeAdmission.permits(admissionTicket) || !probeRecovery.permits(owner) || !debugSdkLease.claim(owner, handle)) {
                ui.post { completed(DebugSdkProbeReceipt(0,null,DebugSdkRuntimeLease.Phase.IDLE,"PROBE_BUSY")) }; return@execute
            }
            probeRecovery.retain(owner)
            debugSdkFailure = null
            try {
                val previous = handle
                inputIntents.incrementAndGet(); pendingInputFocus = null
                stopRuntime()
                check(debugSdkLease.normalRetired(owner, previous, registryEmpty())) { "PROBE_NORMAL_NOT_RETIRED" }
                val prepared = prepare(runtimeConfigJson())
                check(prepared.profile.backend == ConnectionProfileV2.Backend.LINUX_SSH && prepared.profile.profileId == "linux-probe" && prepared.mode in setOf("pattern","linux_gtk_input","linux_gtk_dialog","linux_gtk_resize")) { "PROBE_PROFILE_INVALID" }
                debugSdkMode=prepared.mode;debugSdkInputScope=null;debugSdkRemoteStarted=false
                handle = NativeBridge.nativeCreate(prepared.configuration)
                if (handle == 0L) {
                    debugSdkLease.createFailed(owner, registryEmpty())
                    throw IllegalStateException("PROBE_CREATE_FAILED")
                }
                check(debugSdkLease.created(owner, handle)) { "PROBE_OWNER_INVALID" }
                request = requests.incrementAndGet().toString()
                debugSdkCapture = ProbeCredentialCapture(handle, checkNotNull(request), prepared.profile)
                finishRuntimeStart()
                check(snapshot().getJSONObject("runtime").getString("state") == "Ready") { "PROBE_START_FAILED" }
                check(NativeBridge.nativeCommand(handle, JSONObject().put("schema",1).put("type","connect_saved_probe")
                    .put("request_id",request).toString()) == NativeBridge.ACCEPTED) { "PROBE_CONNECT_REJECTED" }
            } catch (failure: Exception) {
                error = failure.message?.takeIf { it.matches(Regex("PROBE_[A-Z_]+")) } ?: "PROBE_START_FAILED"
                debugSdkFailure = error
                if (debugSdkLease.metadata().phase == DebugSdkRuntimeLease.Phase.CREATING && handle == 0L)
                    debugSdkLease.createFailed(owner, registryEmpty())
                if (debugSdkLease.metadata().phase != DebugSdkRuntimeLease.Phase.RESTORING) debugSdkLease.cleanupRequired(owner)
            }
            val metadata = debugSdkLease.metadata()
            val receipt = DebugSdkProbeReceipt(metadata.runtime, request, metadata.phase, error)
            ui.post { completed(receipt) }
        }
    }
    fun debugEndSdkProbe(owner: Any, verifyRestoration: () -> Boolean = {true}, completed: (DebugSdkProbeReceipt) -> Unit) {
        if (!BuildConfig.DEBUG) { completed(DebugSdkProbeReceipt(0,null,DebugSdkRuntimeLease.Phase.IDLE,"PROBE_DISABLED")); return }
        worker.execute {
            if (!debugSdkLease.owns(owner)) {
                ui.post { completed(DebugSdkProbeReceipt(0,null,DebugSdkRuntimeLease.Phase.IDLE,"PROBE_STALE")) }; return@execute
            }
            var error: String? = null
            try {
                inputIntents.serial {
                    debugSdkInputPreparation?.let {it.readiness.cancel("PROBE_INPUT_OWNER_CHANGED");inputIntents.release(it.ticket)}
                    debugSdkInputPreparation=null;debugSdkInputScope=null;inputIntents.invalidate()
                }
                debugSdkCapture?.close(); debugSdkCapture = null
                val before = debugSdkLease.metadata()
                if (before.phase != DebugSdkRuntimeLease.Phase.RESTORING || before.runtime != 0L) {
                    val retiring = checkNotNull(debugSdkLease.beginClose(owner))
                    check(handle == retiring) { "PROBE_OWNER_INVALID" }
                    stopRuntime()
                    check(debugSdkLease.retired(owner, retiring, registryEmpty())) { "PROBE_CLEANUP_UNCONFIRMED" }
                } else check(handle == 0L && registryEmpty()) { "PROBE_CLEANUP_UNCONFIRMED" }
                handle = NativeBridge.nativeCreate(runtimeConfigJson())
                check(debugSdkLease.restoreCreated(owner, handle)) { "PROBE_RESTORE_CREATE_FAILED" }
                finishRuntimeStart()
                val normal = snapshot().getJSONObject("runtime")
                check(verifyRestoration()) { "PROBE_CONFIGURATION_CHANGED" }
                check(normal.getString("state") == "Ready" && normal.getJSONObject("transport").getString("state") == "Idle") { "PROBE_RESTORE_NOT_READY" }
                // SDKの可視draw証拠をUIが捕捉するまでRESTORING/ownerを保持する。
            } catch (failure: Exception) {
                error = failure.message?.takeIf { it.matches(Regex("PROBE_[A-Z_]+")) } ?: "PROBE_CLEANUP_UNCONFIRMED"
                debugSdkFailure = error; debugSdkLease.cleanupRequired(owner)
            }
            val receipt = DebugSdkProbeReceipt(handle, null, debugSdkLease.metadata().phase, error)
            ui.post { completed(receipt) }
        }
    }
    fun debugFinalizeSdkProbe(owner: Any, runtime: Long, scene: String, target: JSONObject, completed: (DebugSdkProbeReceipt) -> Unit) {
        val capturedTarget = target.toString()
        if (!BuildConfig.DEBUG) { completed(DebugSdkProbeReceipt(0,null,DebugSdkRuntimeLease.Phase.IDLE,"PROBE_DISABLED")); return }
        worker.execute {
            var error: String? = null
            try {
                check(debugSdkLease.owns(owner) && debugSdkLease.metadata().let {it.phase==DebugSdkRuntimeLease.Phase.RESTORING && it.runtime==runtime} && handle==runtime) {"PROBE_STALE"}
                check(activityVisible.get() && xrState.get()=="FOCUSED" && scenes.get().toString()==scene) {"PROBE_RESTORE_NOT_VISIBLE"}
                val normal=snapshot().getJSONObject("runtime")
                val wanted=JSONObject(capturedTarget)
                val frames=normal.getJSONObject("render").getJSONArray("targets")
                check(normal.getString("state")=="Ready" && normal.getJSONObject("transport").getString("state")=="Idle" &&
                    normal.getBoolean("activity_visible") && normal.getString("xr_state")=="FOCUSED" && normal.optString("scene")==scene &&
                    wanted.getString("scene")==scene && frames.length()==1 && frames.getJSONObject(0).getString("role")=="diagnostic" &&
                    targetIdentity(frames.getJSONObject(0).getJSONObject("key"))==targetIdentity(wanted) && frames.getJSONObject(0).getLong("frames")>=3 &&
                    normal.getJSONObject("shutdown").getInt("sdk_bindings")==1) {"PROBE_RESTORE_NOT_READY"}
                check(debugSdkLease.restored(owner,runtime,true)) {"PROBE_STALE"}
                probeRecovery.release(owner);debugSdkFailure=null
            } catch(failure:Exception) {
                error=failure.message?.takeIf {it.matches(Regex("PROBE_[A-Z_]+"))} ?: "PROBE_RESTORE_FAILED"
                if(debugSdkLease.owns(owner)) {debugSdkFailure=error;debugSdkLease.cleanupRequired(owner)}
            }
            val receipt=DebugSdkProbeReceipt(handle,null,debugSdkLease.metadata().phase,error)
            ui.post {completed(receipt)}
        }
    }
    internal fun sdkEvidence(lease: SdkEvidenceBridge.Lease, phase: String): Int {
        require(phase in setOf("current", "retiring", "retired") && lease.createCommand != null)
        val target = JSONObject().put("session",lease.session.toString()).put("window",lease.window.toString())
            .put("scene",lease.scene.toString()).put("generation",lease.generation.toString())
        // This command is an explicit synchronous ownership port in native;
        // unlike adapter_applied, ACCEPTED is a durable ledger update.
        return NativeBridge.nativeCommand(lease.runtime, JSONObject().put("schema",1)
            .put("type","sdk_binding_evidence").put("request_id",requests.incrementAndGet().toString())
            .put("target",target).put("create_command",lease.createCommand.toString())
            .put("adapter",lease.adapter).put("phase",phase).toString())
    }
    internal fun registerSdkLease(lease: SdkEvidenceBridge.Lease): Int {
        require(lease.createCommand != null)
        val target = JSONObject().put("session",lease.session.toString()).put("window",lease.window.toString())
            .put("scene",lease.scene.toString()).put("generation",lease.generation.toString())
        return NativeBridge.nativeCommand(lease.runtime, JSONObject().put("schema",1)
            .put("type","register_sdk_binding").put("request_id",requests.incrementAndGet().toString())
            .put("target",target).put("diagnostic",false).put("create_command",lease.createCommand.toString())
            .put("adapter",lease.adapter).toString())
    }
    fun sdkBinding(target: JSONObject, runtime: Long, owned: Boolean, diagnostic: Boolean = false): Int {
        val command=JSONObject().put("schema",1).put("type",if(owned) "register_sdk_binding" else "release_sdk_binding")
            .put("request_id",requests.incrementAndGet().toString()).put("target",target)
        if(owned) command.put("diagnostic",diagnostic)
        return NativeBridge.nativeCommand(runtime,command.toString())
    }
    private fun stopRuntime() {
        check(!settingsSave.active) { "SAVE_ADMISSION_CLOSED" }
        if (handle == 0L) return
        invalidateImeConnection()
        keyboardFocus = null
        inputTargets = emptyMap()
        groupInputGate.set(WindowGroupInputGate.unavailable())
        windowOperation.set(null);windowOperationCompletions.clear()
        val old = handle
        themeImportToken = null; themeRequests.clear(); themeImportMessage = null
        val started = SystemClock.elapsedRealtime()
        linuxSessions.forEach { it.stop() }
        additionalTermux.forEach { it.stop() }
        termuxShelf.stop()
        while ((otherWorkspaceRuntimes().isNotEmpty() || termuxShelf.handle > 0) && SystemClock.elapsedRealtime() - started < 10000) {
            linuxSessions.forEach { it.tick() }
            application?.let { app -> additionalTermux.filter { it.handle != 0L }.forEach { it.tick(app, credentials) } }
            application?.let { termuxShelf.tick(it, credentials) }
            Thread.sleep(5)
        }
        check(otherWorkspaceRuntimes().isEmpty() && termuxShelf.handle == 0L) { "COMPANION_RECOVERY_PENDING" }
        lastStop.set(null)
        sdkRetirement.evidence.sealRuntime(old)
        check(NativeBridge.nativeRequestStop(old) == NativeBridge.ACCEPTED)
        val accepted = SystemClock.elapsedRealtime() - started
        val deadline = SystemClock.elapsedRealtime() + 10000
        while (true) {
            val stopped = JSONObject(NativeBridge.nativeSnapshot(old))
            val done = stopped.getJSONObject("runtime").getJSONObject("shutdown").getBoolean("complete")
            val code = if(done) NativeBridge.nativeDestroy(old) else NativeBridge.BUSY
            if (code == NativeBridge.ACCEPTED) {
                lastStop.set(JSONObject().put("handle",old.toString()).put("accept_ms",accepted)
                    .put("stop_ms",SystemClock.elapsedRealtime()-started).put("snapshot",stopped).toString())
                break
            }
            if (code != NativeBridge.BUSY || SystemClock.elapsedRealtime() >= deadline) {
                // 回収できなかったownerを残したまま新runtimeへ置き換えない。
                store?.publishRuntime(JSONObject(NativeBridge.nativeSnapshot(old)))
                ui.post { summary.value = "停止を確認できません。アプリを再起動してください" }
                error("RUNTIME_STOP_TIMEOUT")
            }
            Thread.sleep(2)
        }
        handle = 0
        clearRetiredRuntime(old)
        Log.i(TAG, "runtime_stopped handle=$old duration_ms=${SystemClock.elapsedRealtime() - started}")
    }
    internal fun clearImeForRetiredRuntime(runtime: Long) {
        val endedIme = imeConnection?.takeIf { it.runtime == runtime } ?: return
        ui.post {
            inputIntents.serial {
                if (imeConnection === endedIme) {
                    endedIme.close()
                    imeConnection = null
                    imeOwner = null
                    imeAndroidReleased = null
                    imeRawReturn = null
                    imeInputMessage = null
                    imeRawBlocked.set(false)
                }
            }
        }
    }

    private fun clearRetiredRuntime(old:Long) {
        themeImportToken=null;themeRequests.clear();themeImportMessage=null
        linuxV3LaunchAdmission.forgetDestroyedRuntime(old)
        linuxV3Catalog=null;runtimeSettingsCapture=null
        systemdCatalogSession = null
        systemdCatalog = emptyList()
        systemdWindowRequest = null
        finishSystemdAppLaunch()
        mainAppObservation?.finish(appFailures)
        mainAppObservation = null
        clearImeForRetiredRuntime(old)
        catalogPending=null;launcherUpdate(LauncherUi(path=launcherState.path))
        linuxCredentialCapture?.close();linuxCredentialCapture=null;linuxAction=null;linuxCatalog=null;linuxMessage=null
        poseCompletions.clear();groupGeometryCompletions.clear();selectedWindow=null;lastFocusedWindow=null;editing.set(false);ui.post { layoutEditing.value=false }
        clearTerminalOpen(); terminalAdding = null; terminalError = null
        lastConnectRequest = null; pendingDisconnect = null; connectPending = false
        linuxPreviewRequest=null;linuxPreviewEntries=null;linuxPreviewError=false
    }
    /** 診断の排他的実行。固定caseの実装自体はdebug sourceSetだけに置く。 */
    fun withStoppedRuntime(action: (DiagnosticsStore) -> Unit, completed: () -> Unit) =
        exclusiveRuntime(null, action, completed) { true }
    /** Debug固定caseのowner回収が確認されるまで、他case/通常runtime再作成を抑止する。 */
    fun withStoppedRuntimeGuarded(owner: Any, action: (DiagnosticsStore) -> Unit, completed: () -> Unit, canRestart: () -> Boolean) {
        check(BuildConfig.DEBUG)
        exclusiveRuntime(owner, action, completed, canRestart)
    }
    private fun exclusiveRuntime(owner: Any?, action: (DiagnosticsStore) -> Unit, completed: () -> Unit, canRestart: () -> Boolean) {
        val admissionTicket=runtimeAdmission.ticket()
        worker.execute {
            if(admissionTicket==null || !runtimeAdmission.permits(admissionTicket)) {ui.post(completed);return@execute}
            if (!probeRecovery.permits(owner)) { ui.post(completed); return@execute }
            try {
                stopRuntime()
                action(checkNotNull(store))
            } catch (failure: Exception) {
                Log.e(TAG, "exclusive_failure class=${failure.javaClass.simpleName}")
            } finally {
                val recovered = runCatching(canRestart).getOrDefault(false)
                if (owner != null) { if (recovered) probeRecovery.release(owner) else probeRecovery.retain(owner) }
                safely { if (handle == 0L && recovered) startRuntime() }
                ui.post(completed)
            }
        }
    }
    private fun snapshot(): JSONObject = JSONObject(NativeBridge.nativeSnapshot(handle))
    private fun publish() { if (handle != 0L) store?.publishRuntime(snapshot()) }
    private fun tickCompanion() {
        if (!runtimeAdmission.open()) {
            linuxSessions.forEach { it.stop() }
            additionalTermux.forEach { it.stop() }
        }
        if (companionRecoveryChecked != handle && linuxConfigured() && linuxV3Active() && runtimeAdmission.open()) {
            companionRecoveryChecked = handle
            val root = paths?.optString("files_dir")?.takeIf { it.isNotBlank() }
            val saved = linuxProfile
            if (root != null && saved != null) for (session in linuxSessions) {
                if (java.io.File(root, "eidolon-workspace-${session.slot}/linux-desktop-v3-state/pending.json").exists())
                    session.begin(handle, saved, runtimeSettingsCapture.orEmpty(), null, currentSceneEpoch(), xrState.get(), activityVisible.get())
            }
        }
        linuxSessions.forEach { if (it.handle != 0L) it.tick() }
        updateAdditionalLinux()
        application?.let { app -> additionalTermux.forEach { if (it.handle != 0L) it.tick(app, credentials) } }
        if (selectedProfileId != LinuxConnectionProfile.ID && reopenCompanionShelf && companionLinux.handle == 0L) {
            reopenCompanionShelf = false
            if ((launcherExpanded.value || spatialShelfOpen) && runtimeAdmission.open() && !settingsSave.active)
                refreshShelfHost(LauncherSource.UBUNTU)
        }
        if (!runtimeAdmission.open()) termuxShelf.stop()
        application?.let { termuxShelf.tick(it, credentials) }
        if (runtimeAdmission.open()) {
            linuxSessions.forEach { if (it.handle != 0L) syncWorkspaceScene(it.handle, it.snapshot) }
            additionalTermux.forEach { if (it.handle != 0L) syncWorkspaceScene(it.handle, it.snapshot) }
            syncWorkspaceScene(termuxRuntime(), termuxShelf.snapshot)
        }
        updateFootBackdrops()
        refreshCompanionInput()
    }

    private fun updateSecondaryUbuntu(primary: JSONObject) {
        val shelf = companionLinux.shelf
        if (!companionLinux.browsing && (selectedProfileId == LinuxConnectionProfile.ID ||
            (!reopenCompanionShelf && shelf.firstFailure == null && secondaryUbuntu.value.recoveryWait == null))) return
        val value = when {
            reopenCompanionShelf && companionLinux.recovering ->
                shelf.copy(connected = false, recoveryWait = "Ubuntu の終了処理中です。完了後にアプリ一覧を更新します。")
            shelf.systemd -> shelf.copy(
                busy = shelf.busy || systemdWindowRequest != null,
                entries = systemdEntries(shelf.entries, primary, shelf.busy || systemdWindowRequest != null),
                message = linuxMessage ?: shelf.message,
            )
            else -> shelf
        }
        if (secondaryUbuntu.value != value) {
            val binding = linuxProfile?.binding()
            ui.post {
                secondaryUbuntu.value = value
                if (binding != null && binding == linuxConnectionUi.value.savedBinding) rememberShelfCatalog("ubuntu:$binding", value)
            }
        }
    }

    // Allocation returns before the secondary runtime is Ready. SceneReady can be
    // rejected in that interval even though SSH and the app start later.
    private fun syncWorkspaceScene(runtime: Long, report: JSONObject?) {
        if (runtime <= 0 || report?.optString("state") != "Ready") return
        inputIntents.serial {
            val scene = currentSceneEpoch()
            if (scene <= 0 || report.optLong("scene") >= scene) return@serial
            fun submit(type: String, args: JSONObject): Boolean = NativeBridge.nativeCommand(runtime,
                args.put("schema", 1).put("type", type)
                    .put("request_id", requests.incrementAndGet().toString()).toString()) == NativeBridge.ACCEPTED
            if (submit("scene_ready", JSONObject().put("scene", scene.toString()))) {
                submit("set_xr_state", JSONObject().put("expected_scene", scene.toString()).put("state", xrState.get()))
                submit("set_activity_state", JSONObject().put("expected_scene", scene.toString()).put("visible", activityVisible.get()))
            }
        }
    }

    private data class PanelValues(
        val ime: Boolean, val keyboard: String, val input: InputStatus, val observing: Boolean,
        val theme: ThemeUi?, val workspace: String, val windows: List<WindowChoice>,
        val layoutEnabled: Boolean, val layout: String,
    )
    private var lastPanelValues: PanelValues? = null
    private fun publishPanel(values: PanelValues) {
        if (lastPanelValues == values) return
        lastPanelValues = values
        ui.post {
            imeAvailable.value = values.ime
            keyboardSummary.value = values.keyboard
            inputStatus.value = values.input
            workloadObservation.value = values.observing
            values.theme?.let { themeUi.value = it }
            workspaceSummary.value = values.workspace
            windowChoices.value = values.windows
            layoutAvailable.value = values.layoutEnabled
            layoutSummary.value = values.layout
        }
    }

    private fun bindUbuntuRetryHost() {
        val profile = linuxProfile
        if (profile !== reconnectProfile) {
            reconnectProfile = profile
            ubuntuRetry.bind(profile?.binding().orEmpty())
        }
    }

    private fun reconcileUbuntuShelf(runtime: JSONObject, now: Long) {
        val primary = selectedProfileId == LinuxConnectionProfile.ID
        val catalog = if (primary) launcherState else companionLinux.shelf
        val owner = if (primary) runtime else companionLinux.snapshot
        val tx = owner?.optJSONObject("transport")
            ?.takeIf { it.optString("profile_id") == LinuxConnectionProfile.ID }
        val phase = tx?.optString("state")
        val disconnected = phase == "Idle" || phase == "Failed" || phase == "Disconnected" ||
            !primary && companionLinux.handle == 0L
        val recovering = tx?.optBoolean("desktop_pending") == true && phase == "CleanupPending"
        val error = tx?.let { UbuntuShelfReconnect.appExitReason(owner, it) ?: UbuntuShelfReconnect.transportFailure(it) } ?:
            (if (disconnected || recovering) tx?.optString("error") else null)
        val ready = catalog.connected && !catalog.busy && !catalog.menuRefreshFailed &&
            catalog.catalogComplete && phase == "DesktopReady"
        bindUbuntuRetryHost()
        ubuntuRetry.observe(error, ready, disconnected)
        val visible = (launcherExpanded.value || spatialShelfOpen) && activityVisible.get()
        val idle = if (primary) catalog.canConnect && !connectPending && !catalog.busy && !catalog.canRecover
            else companionLinux.handle == 0L
        if (visible && idle && !recovering && registered(LauncherSource.UBUNTU.profile) && runtimeAdmission.open() && !settingsSave.active &&
            linuxConfigured() && ubuntuRetry.retryDue(now)) {
            ubuntuRetry.request(now, automatic = true)
            refreshShelfHostOnWorker(LauncherSource.UBUNTU)
        }
        val notice = ubuntuRetry.notice(catalog.busy || connectPending, recovering)
        if (postedReconnectNotice != notice) {
            postedReconnectNotice = notice
            ui.post { ubuntuReconnectNotice.value = notice }
        }
    }

    private fun tick() {
        if (handle == 0L) {
            pumpSettingsSave()
            return
        }
        connectStartupHosts()
        tickCompanion()
        val events = JSONObject(NativeBridge.nativePoll(handle, 64))
        check(events.getInt("code") == NativeBridge.ACCEPTED)
        val values = events.getJSONArray("events")
        for (index in 0 until values.length()) {
            val event = values.getJSONObject(index)
            if (event.optString("type") == "command_complete") {
                if (termuxShelf.borrowed) termuxShelf.commandComplete(event.getString("request_id"), event.getString("code"))
                settingsOriginStop.complete(handle,event.getString("request_id"),event.getString("code"))
                completeImeCommand(handle, event.getString("request_id"), event.getString("code"))
                inputIntents.serial {
                    debugInputActive?.takeIf {it.runtime==handle}?.resize?.token?.takeIf {it.request.toString()==event.getString("request_id")}
                        ?.acknowledge(event.getString("code")=="ACCEPTED",SystemClock.elapsedRealtime())
                }
                catalogPending?.let { pending ->
                    if(event.getString("request_id")==pending.request && event.getString("code")!="ACCEPTED") {
                        catalogPending=null;launcherUpdate(launcherState.copy(busy=false,message="一覧を操作できません（${event.getString("code")}）"))
                    }
                }
                pendingInputFocus?.let { pending ->
                    if (BuildConfig.DEBUG && event.getString("request_id") in listOf(pending.resetRequest,pending.focusRequest)) Log.i(TAG,"focus_complete request=${event.getString("request_id")} code=${event.getString("code")}")
                    if(event.getString("request_id")==pending.focusRequest) {
                        when(event.getString("code")) {
                            "STALE", "NOT_READY", "BUSY" -> pending.focusRequest=null
                            else -> pendingInputFocus=null
                        }
                    }
                    if(event.getString("request_id")==pending.resetRequest) {
                        when(event.getString("code")) {
                            "ACCEPTED" -> pending.resetCompleted=true
                            "BUSY" -> pending.resetRequest=null
                            else -> pendingInputFocus=null
                        }
                    }
                }
                themeRequests.remove(event.getString("request_id"))?.invoke(event.getString("code"))
                BuildHooks.commandComplete(event.getString("request_id"), event.getString("code"))
                groupGeometryCompletions.computeIfPresent(event.getString("request_id")) { _, _ -> event.getString("code") }
                completeWindowPose(handle, event.getString("request_id"), event.getString("code"))
                windowOperationCompletions.computeIfPresent(event.getString("request_id")) { _, _ -> event.getString("code") }
                if (event.getString("request_id") == linuxPreviewRequest && event.getString("code") != "ACCEPTED") {
                    linuxPreviewRequest = null
                    linuxPreviewError = true
                    linuxCredentialCapture?.close()
                    linuxCredentialCapture = null
                }
                if (event.getString("request_id") == lastConnectRequest) {
                    connectPending = false
                    if (event.getString("code") != "ACCEPTED") {
                        lastConnectRequest = null;linuxCredentialCapture?.close();linuxCredentialCapture=null
                    }
                }
                linuxAction?.let {operation ->
                    if(event.getString("request_id")==operation.request && event.getString("code")!="ACCEPTED") {
                        linuxAction=null;linuxMessage="操作を受け付けられませんでした。接続と回収の状態を確認してください。"
                        if (systemdAppLaunch?.request == operation.request) finishSystemdAppLaunch(linuxMessage)
                        if (operation.kind == "launch") {
                            mainAppObservation?.refuse(appFailures, checkNotNull(linuxMessage))
                            mainAppObservation = null
                        }
                    }
                }
                pendingDisconnect?.let { operation ->
                    if (event.getString("request_id") == operation.request) {
                        if (event.getString("code") == "BUSY") operation.request = null
                        else {
                            pendingDisconnect = null
                            if (event.getString("code") !in setOf("ACCEPTED", "STALE")) terminalError = "切断できません（${event.getString("code")}）"
                        }
                    }
                }
                terminalAdding?.let { operation ->
                    if(event.getString("request_id")==operation.request && event.getString("code")!="ACCEPTED") {
                        terminalError="追加できません（${event.getString("code")}）"; terminalAdding=null
                        launcherUpdate(launcherState.copy(message=checkNotNull(terminalError)))
                    }
                }
                terminalOpen?.let { operation ->
                    val request = event.getString("request_id")
                    if (request == operation.connectRequest || request == operation.startRequest) {
                        if (event.getString("code") != "ACCEPTED") {
                            terminalError = "開始できません（${event.getString("code")}）"; clearTerminalOpen()
                        } else if (request == operation.connectRequest) operation.connectAccepted = true
                        else clearTerminalOpen()
                    }
                }
            }
            if (event.optString("type") == "credential_required" && debugSdkLease.blocksProduct()) {
                try {
                    val capture = checkNotNull(debugSdkCapture)
                    check(debugSdkLease.metadata().phase == DebugSdkRuntimeLease.Phase.ACTIVE && capture.runtime == handle)
                    check(provideCapturedProbeCredential(handle, capture, event) == NativeBridge.ACCEPTED)
                } catch (_: Exception) { debugSdkFailure = "PROBE_CREDENTIAL_REJECTED" }
            } else if(event.optString("type")=="credential_required" && event.optString("profile_id")==LinuxConnectionProfile.ID) {
                try {
                    require(event.getString("request_id").toLong()>cancelledThrough)
                    check(provideLinuxCredential(handle, checkNotNull(linuxCredentialCapture), event) == NativeBridge.ACCEPTED)
                } catch(_:Exception) {linuxMessage="接続要求と認証鍵の対応を確認できません。接続を閉じて再試行してください。"}
            } else if (event.optString("type") == "credential_required" && event.optString("profile_id") == "termux-local" &&
                event.getString("request_id").toLong() > cancelledThrough) {
                val code = checkNotNull(credentials).provide(handle, event.getString("session").toLong(), event.getString("request_id").toLong())
                if (code != NativeBridge.ACCEPTED) Log.w(TAG, "credential_rejected code=$code")
            }
        }
        pumpDisconnect()
        val now = SystemClock.elapsedRealtime()
        val publishDiagnostics = now - lastWrite >= 1000
        val snapshot = if (publishDiagnostics) snapshot() else JSONObject(NativeBridge.nativeUiSnapshot(handle, false))
        val runtime = snapshot.getJSONObject("runtime")
        observePoolFault(handle, runtime)
        finishSystemdWindowRequest(runtime)
        pumpCatalog(runtime)
        updateSecondaryUbuntu(runtime)
        reconcileUbuntuShelf(runtime, now)
        inputIntents.serial {
        mousepadAnchorCandidate = (runtime.optJSONObject("anchor_preparing_target") ?: runtime.optJSONObject("anchor_placement_target"))
            ?.optJSONObject("target")
            ?.takeIf { it.optString("scene") == activityScenes.activeEpoch().toString() }
            ?.let { AnchorWindow.from(handle, it) }
        groupInputGate.set(WindowGroupWire.decode(handle,runtime.optJSONObject("window_groups")))
        pendingInputFocus?.let { request ->
            val target=JSONObject(request.target)
            val plans=runtime.getJSONArray("panels")
            val current=(0 until plans.length()).map {plans.getJSONObject(it)}.firstOrNull {p ->
                p.optString("action")=="create" && p.isNull("error") && targetIdentity(p.getJSONObject("target"))==targetIdentity(target)
            }?.getJSONObject("target")
            if(SystemClock.elapsedRealtime()>request.deadline || editing.get() || !activityVisible.get() || xrState.get()!="FOCUSED" ||
                request.runtime!=handle || request.ticket!=inputIntents.get() ||
                current==null || targetIdentity(current)!=targetIdentity(target) || !windowGroupInputAllowed(request.runtime,target) ||
                request.controlsRevision?.let {runtime.getJSONObject("render").optLong("theme_revision",0)!=it}==true) {
                if (BuildConfig.DEBUG) Log.i(TAG,"focus_cancel expired=${SystemClock.elapsedRealtime()>request.deadline} editing=${editing.get()} visible=${activityVisible.get()} xr=${xrState.get()} runtime=${request.runtime==handle} ticket=${request.ticket==inputIntents.get()} target=${current!=null}")
                pendingInputFocus=null
            }
            else if(request.waitForIme && imeRawBlocked.get()) {
                // A window control may dismiss IME ownership, but never races its reset/disable cleanup.
            } else if(request.resetRequest==null) {
                val reset=requests.incrementAndGet().toString()
                when(enqueueInputReset(reset)) {
                    NativeBridge.ACCEPTED -> {request.resetRequest=reset;if (BuildConfig.DEBUG) Log.i(TAG,"focus_reset request=$reset")}
                    NativeBridge.BUSY -> Unit
                    else -> pendingInputFocus=null
                }
            } else if(request.resetCompleted && request.focusRequest==null) {
                val panels=runtime.getJSONArray("panels")
                val frames=runtime.getJSONObject("render").getJSONArray("targets")
                val ready=(0 until panels.length()).any {i -> panels.getJSONObject(i).let {p ->
                    targetIdentity(p.getJSONObject("target"))==targetIdentity(target) && p.optBoolean("applied") && p.isNull("error")
                }} && (0 until frames.length()).any {i -> frames.getJSONObject(i).let {f ->
                    targetIdentity(f.getJSONObject("key"))==targetIdentity(target) && f.getLong("frames")>0
                }}
                if(ready) {
                    val focusRequest=requests.incrementAndGet().toString()
                    val envelope=JSONObject().put("schema",1).put("type",if(request.controlsRevision==null) "focus_window" else "focus_window_control")
                        .put("request_id",focusRequest).put("target",target).put("input_epoch",runtime.getLong("input_resets"))
                    request.controlsRevision?.let {envelope.put("controls_revision",it)}
                    val code=NativeBridge.nativeCommand(handle,envelope.toString())
                    request.controlsRevision?.let {BuildHooks.windowControlRequested("focus",request.runtime,request.target,it,focusRequest,code)}
                    when(code) {
                        NativeBridge.ACCEPTED -> {request.focusRequest=focusRequest;if (BuildConfig.DEBUG) Log.i(TAG,"focus_enqueue request=$focusRequest epoch=${runtime.getLong("input_resets")}")}
                        NativeBridge.BUSY -> Unit
                        else -> pendingInputFocus=null
                    }
                }
            }
        }
        }
        val focusedWindow = runtime.optJSONObject("app")?.optJSONObject("input")?.optString("focus_window")?.takeIf { it.toLongOrNull()!=null }
        if(focusedWindow!=null && (focusedWindow!=lastFocusedWindow || selectedWindow?.first!=runtime.getJSONObject("app").getString("session"))) selectedWindow=runtime.getJSONObject("app").getString("session") to focusedWindow
        lastFocusedWindow=focusedWindow
        val plans = runtime.getJSONArray("panels")
        val renderTargets=runtime.getJSONObject("render").getJSONArray("targets")
        inputTargets=if (!debugSdkLease.blocksProduct() && !editing.get() && runtime.getString("state")=="Ready" && runtime.getBoolean("activity_visible") && runtime.getString("xr_state")=="FOCUSED")
            (0 until plans.length()).map { plans.getJSONObject(it) }.filter { plan ->
                plan.optString("action")=="create" && plan.optBoolean("applied") && plan.isNull("error") && !movingTarget(plan.getJSONObject("target").toString()) && windowGroupInputAllowed(handle,plan.getJSONObject("target")) &&
                    (0 until renderTargets.length()).any { index ->
                        val rendered=renderTargets.getJSONObject(index)
                        targetIdentity(rendered.getJSONObject("key"))==targetIdentity(plan.getJSONObject("target")) && rendered.getLong("frames")>0
                    }
            }.associate { plan ->
                val target=plan.getJSONObject("target"); val identity=targetIdentity(target)
                identity to InputTarget(handle,runtime.getLong("input_resets"),identity,target.toString())
            } else emptyMap()
        val focused = (0 until plans.length()).map { plans.getJSONObject(it) }.firstOrNull {
            it.optString("action") == "create" && it.optBoolean("applied") && it.isNull("error") &&
                it.getJSONObject("target").getString("window") == focusedWindow &&
                it.getJSONObject("target").optString("session") == runtime.optJSONObject("app")?.optString("session")
        }
        val activeFocus = inputIntents.serial {
            if (!ownsWorkspaceRuntime(keyboardOwnerRuntime)) keyboardOwnerRuntime = 0L
            keyboardFocus = when {
                terminalKeyEpoch == inputIntents.get() -> null
                keyboardOwnerRuntime != 0L && keyboardOwnerRuntime != handle -> companionKeyboardFocus()
                focused != null && !debugSdkLease.blocksProduct() && !editing.get() && runtime.getString("state") == "Ready" &&
                    runtime.getBoolean("activity_visible") && runtime.getString("xr_state") == "FOCUSED" &&
                    !movementBlocksKeyboard(focused.getJSONObject("target").toString()) && windowGroupInputAllowed(handle, focused.getJSONObject("target")) ->
                    KeyboardFocus(handle, runtime.getLong("input_resets"), focused.getJSONObject("target").toString(),
                        runtime.getJSONObject("app").getJSONObject("input").getString("focus_token"))
                else -> null
            }
            keyboardFocus
        }
        val eligibleIme = imeReady() && keyboardFocus?.let { focus ->
            val state = if (focus.runtime == handle) runtime else secondarySnapshot(focus.runtime)
            val target = strictImeSdkTarget(JSONObject(focus.target))
            state != null && target != null && ImeTargetEligibility.allows(state, target)
        } == true
        syncTermuxImeRoute(runtime, eligibleIme)
        if (publishDiagnostics) sampleHudTiming(runtime)
        pumpIme(runtime)
        val secondary = activeFocus?.takeIf { it.runtime != handle }?.let { secondarySnapshot(it.runtime) }
        val activeWindow = activeFocus?.let { JSONObject(it.target).getString("window") }
        val inputConditions = inputConditions(secondary ?: runtime,
            if (secondary != null) true else inputTargets.isNotEmpty(), activeWindow,
            startingTermux = secondary == null && terminalOpen?.startupWaiting == true)
        val keyboardLabel = when {
            activeFocus == null -> "操作パネルへ入力"
            inputConditions.linuxDesktop -> "Linuxアプリへ入力"
            else -> "ターミナルへ入力"
        }
        val status=if(debugSdkLease.blocksProduct()) InputStatus("FIXED_LINUX_PROBE","Linux描画の固定検査中 · 通常操作と文字入力を停止")
        else if(inputConditions.visible && inputConditions.xrFocused) {
            val move=windowOperation.get()
            if(move!=null) {
                val name=JSONObject(move.control.target).getString("window")
                when(move.phase) {
                    "menu" -> InputStatus("WINDOW_MENU","窓 $name の操作メニュー · その窓の文字入力を停止")
                    "resizing" -> InputStatus("WINDOW_RESIZING","窓 $name の表示サイズを確認中 · その窓の文字入力を停止")
                    "recentering" -> InputStatus("WINDOW_RECENTERING","窓 $name の正面配置を確認中 · その窓の文字入力を停止")
                    "cleanup" -> InputStatus("WINDOW_OPERATION_CLEANUP","窓 $name の操作終了を確認中")
                    "returning" -> InputStatus("WINDOW_RETURNING","窓 $name への入力復帰を確認中")
                    else -> InputStatus("WINDOW_MOVING","窓 $name を移動中 · その窓の文字入力を停止")
                }
            }
            else imeInputMessage ?: InputStatus.from(inputConditions)
        } else InputStatus.from(inputConditions)
        if (publishDiagnostics) store?.updateInterface(JSONObject().put("input_reason",status.reason).put("input_action",status.action.name)
            .put("editing",editing.get()).put("keyboard_count",keyboardCount.get() ?: JSONObject.NULL)
            .put("focus_window",activeWindow ?: JSONObject.NULL).put("focus_runtime",activeFocus?.runtime ?: JSONObject.NULL)
            .put("device",latestMetrics.get().json())
            .put("keyboard_ingress",KeyboardIngress.json())
            .put("dropped_pointer_moves",droppedPointerMoves.get())
            .put("companion_linux",companionLinux.diagnostics())
            .put("termux_shelf",termuxShelf.diagnostics())
            .put("termux_workspaces", JSONArray(additionalTermux.filter { it.handle > 0 }.map { it.diagnostics() }))
            .put("termux_start",JSONObject().put("requests",termuxRequests).put("successes",termuxSuccesses).put("failures",termuxFailures)))
        val workspace=runtime.getJSONObject("workspace");val storage=workspace.getJSONObject("storage")
        val observing=workspace.getBoolean("workload_observation")
        val displayedTheme = runtime.optJSONObject("theme")?.let { theme ->
            val label = when (theme.getString("selection")) { "builtin" -> "Cyan Orbit"; "imported" -> "読み込んだテーマ"; else -> "装飾なし" }
            val loading = theme.getBoolean("loading")
            val message = themeImportMessage ?: when {
                !theme.isNull("error") -> "テーマを適用できませんでした。現在の表示を維持しています。"
                !theme.isNull("fallback_reason") -> "装飾を表示できなかったため、装飾なしに戻しました"
                loading -> "テーマを読み込み中…"
                !theme.getJSONObject("storage").isNull("error") -> "$label · 設定を保存できませんでした"
                theme.getJSONObject("storage").getBoolean("pending") -> "$label · 保存中"
                else -> label
            }
            val hud = theme.optJSONObject("imported_hud")
            val hudJson = hud?.toString()
            if (hudJson != importedHudJson) {
                importedHudJson = hudJson
                importedHud = hud?.let(HudTheme::fromNative)
            }
            ThemeUi(if (loading) theme.getString("requested") else theme.getString("selection"),
                theme.getBoolean("reduced_motion"), theme.getBoolean("imported_available"), loading, message, importedHud,
                theme.optJSONObject("sakura")?.let {
                    SakuraParameters(it.getInt("count"), it.getDouble("size_scale").toFloat(), it.getInt("duration_ms"),
                        it.optDouble("field_width_scale", 1.0).toFloat(), it.optDouble("field_height_scale", 1.0).toFloat(),
                        MotionDirection.parse(it.optString("direction")) ?: MotionDirection.RIGHT)
                } ?: SakuraParameters(), MotionTheme.imported(theme.optJSONObject("imported_motion")))
        }
        val background=if(workspace.getString("background")=="passthrough") "現実" else "単色"
        val saveStatus=when { !storage.isNull("error") -> "保存できません（${storage.getString("error")}）";workspace.getBoolean("pending_save")->"保存中";else->"保存済み" }
        val workspaceLabel = "背景: $background · キー配列: ${workspace.getString("keyboard_layout").uppercase()} · $saveStatus"
        val selected=selectedTarget(runtime)
        val appWindows=runtime.optJSONObject("app")?.optJSONArray("windows")
        val selectedWindow=appWindows?.let { windows -> (0 until windows.length()).map { windows.getJSONObject(it) }.firstOrNull { it.optString("window")==selected?.optString("window") } }
        val currentApp=runtime.optJSONObject("app")
        val choices=appWindows?.let { windows -> (0 until windows.length()).map { windows.getJSONObject(it) }.filter { it.optString("life")=="Mapped" }.map { w ->
            val plan=(0 until plans.length()).map { plans.getJSONObject(it) }.firstOrNull { it.optString("action")=="create" && it.getJSONObject("target").optString("window")==w.getString("window") }
            val placements=workspace.getJSONArray("windows")
            val ambiguous=(0 until placements.length()).map {placements.getJSONObject(it)}.firstOrNull {it.getString("window")==w.getString("window")}?.optBoolean("ambiguous")==true
            WindowChoice(checkNotNull(currentApp).getString("session"),runtime.optString("scene"),w.getString("window"),plan?.optInt("slot"),ambiguous,
                if (linuxV3Active() && currentApp.optString("mode") == "linux_desktop") handle else 0L,
                plan?.optJSONObject("target")?.toString(), runtime.getJSONObject("render").optLong("theme_revision",0))
        } } ?: emptyList()
        terminalAdding?.let { operation ->
            val receipt=runtime.getJSONObject("transport").optJSONObject("app_forward")?.optJSONObject("remote")?.optJSONObject("last_terminal")
            val owned=runtime.optJSONObject("window_launch")?.takeIf {it.optString("session")==operation.session && it.optString("request_id")==operation.request}
            if(receipt?.optString("request_id")==operation.request && !receipt.optBoolean("success")) {
                terminalError=LauncherMessages.error(receipt.optString("error"));terminalAdding=null
                launcherUpdate(launcherState.copy(message=checkNotNull(terminalError)))
            } else if(currentApp?.optString("session")!=operation.session) terminalAdding=null
            else if(owned?.optString("phase")=="matched" && owned.optString("window") !in operation.windows && choices.any {it.window==owned.optString("window")}) {
                terminalAdding=null;launcherUpdate(launcherState.copy(message="ウィンドウを開きました"))
            }
            else if(SystemClock.elapsedRealtime()>operation.deadline) {
                terminalError="ウィンドウの追加を確認できません。接続を閉じて再試行してください";terminalAdding=null
                launcherUpdate(launcherState.copy(message=checkNotNull(terminalError)))
            }
        }
        val logical=selectedWindow?.optJSONObject("logical_size")
        val resize=selectedWindow?.optJSONObject("resize")
        val label=if(logical==null) "ターミナルを開くとサイズを変更できます" else {
            val status=when(resize?.optString("phase")) { "timed_out"->" · サイズ変更に応答がありません"; "adjusted"->" · アプリ側でサイズ調整"; "queued","awaiting_ack","awaiting_commit"->" · 変更中";else->"" }
            "ウィンドウ ${selected?.optString("window")}: ${logical.getInt("width")}×${logical.getInt("height")}$status"
        }
        publishPanel(PanelValues(eligibleIme, keyboardLabel, status, observing, displayedTheme, workspaceLabel, choices, logical != null, label))
        val transport = snapshot.getJSONObject("runtime").getJSONObject("transport")
        terminalOpen?.let { operation ->
            val now=SystemClock.elapsedRealtime()
            val failed=transport.getString("state")=="Failed" && operation.connectAccepted &&
                transport.optString("session")!=operation.previousSession
            if(now>=operation.deadline || operation.startupWaiting && now>=operation.startupDeadline) {
                terminalError="起動待ちが時間切れになりました。Termuxを開いて再試行してください"
                ui.post {termuxHelp.value=true};clearTerminalOpen()
            } else if(operation.retryReady && !connectPending && transport.getInt("owned_connections")==0) {
                operation.previousSession=transport.optString("session")
                operation.connectAccepted=false
                operation.connectRequest=enqueueConnect()
                if(operation.connectRequest!=null) operation.retryReady=false
            } else if(!operation.startupWaiting && !operation.retryReady && failed) {
                if(!operation.startupAttempted && transport.optString("error")=="SSH_CONNECTION_REFUSED" &&
                    transport.getInt("owned_connections")==0 && activityVisible.get()) {
                    operation.startupAttempted=true;operation.startupWaiting=true;operation.startupDeadline=now+15000
                    termuxRequests++
                    val error=TermuxStarter.start(checkNotNull(application),operation.nonce) {error ->
                        worker.execute {
                            if(terminalOpen===operation && operation.startupWaiting && SystemClock.elapsedRealtime()<operation.startupDeadline) {
                                operation.startupWaiting=false
                                if(error==null) {operation.retryReady=true;termuxSuccesses++}
                                else {termuxFailures++;terminalError=error;ui.post {termuxHelp.value=true};clearTerminalOpen()}
                            }
                        }
                    }
                    if(error!=null) {termuxFailures++;terminalError=error;ui.post {termuxHelp.value=true};clearTerminalOpen()}
                } else if(transport.getInt("owned_connections")==0) {
                    terminalError="接続を開始できません。接続状態と設定を確認してください";clearTerminalOpen()
                }
            } else {
                val ready=transport.getString("state")=="Ready" && !operation.startupWaiting && !operation.retryReady &&
                    (operation.connectRequest==null || operation.connectAccepted && transport.optString("session")!=operation.previousSession)
                if(ready && operation.startRequest==null) {
                    val request=requests.incrementAndGet().toString()
                    val command=JSONObject().put("schema",1).put("type","start_app").put("request_id",request)
                        .put("session",transport.getString("session")).put("nonce",operation.nonce).put("mode","foot")
                        .put(GuiSessionPolicy.WireField, guiSessionPolicy.seconds)
                    val code=NativeBridge.nativeCommand(handle,command.toString())
                    if(code==NativeBridge.ACCEPTED) operation.startRequest=request
                    else if(code!=NativeBridge.BUSY) {terminalError="ターミナルを開始できません（$code）";clearTerminalOpen()}
                }
            }
        }
        val phase = if(terminalOpen?.startupWaiting==true) "Termuxを起動中（最大15秒）" else when (val value = transport.getString("state")) {
            "Idle", "Disconnected" -> "未接続"
            "Connecting", "AwaitingCredential", "Authenticating" -> "接続中（切断ボタンで取消）"
            "Ready" -> "接続済み"
            "ProbeReady" -> "SSH認証済み · アプリ未確認"
            "DesktopReady" -> "Linuxアプリ接続済み"
            "Failed" -> "接続が終了しました"
            "Disconnecting" -> "終了を確認中"
            "Recovering" -> "前回の終了を確認中"
            "CleanupPending" -> "前回の終了を確認できません"
            else -> value
        }
        val pending = transport.optJSONArray("pending_cleanup")?.length() ?: 0
        val appError = snapshot.getJSONObject("runtime").optJSONObject("app")?.takeUnless {it.isNull("error")}?.optString("error")?.takeIf {it.isNotEmpty()}
        val panelError = snapshot.getJSONObject("runtime").optJSONArray("panels")?.let { plans ->
            (0 until plans.length()).map { plans.getJSONObject(it) }.firstOrNull { !it.isNull("error") }?.getString("error")
        }
        val error = terminalError ?: panelError ?: appError
        val connectionError=if(selectedProfileId==LinuxConnectionProfile.ID) LinuxDesktopMessages.error(transport.optString("error")) else when(transport.optString("error")) {
            "HOST_KEY_UNKNOWN" -> "初回の接続設定が必要です"
            "HOST_KEY_MISMATCH" -> "Termuxのホスト鍵が保存済みの鍵と違います。接続設定で指紋を照合してください"
            "AUTH_FAILED" -> "公開鍵認証に失敗しました。TermuxへAPK公開鍵を登録してください"
            "SSH_CONNECTION_REFUSED", "AUTH_TIMEOUT", "SSH_CONNECT_FAILED", "CONNECT_TIMEOUT" -> "Termuxでsshdを起動し、ターミナルを開き直してください"
            "REMOTE_EXIT", "SSH_IO_FAILED" -> "接続先が終了しました。Termuxを確認し、ターミナルを開き直してください"
            else -> transport.optString("error").takeUnless {it.isEmpty() || it=="null"}
        }
        val ssh = phase + (if (pending > 0 && transport.getString("state")!="Ready") " · 未確認の回収 ${pending}件" else "") +
            (if(transport.optBoolean("desktop_pending") && transport.getString("state") in setOf("Idle","Disconnected","Failed","CleanupPending")) " · 前回のLinuxアプリの終了が未確認" else "") +
            ((if(selectedProfileId==LinuxConnectionProfile.ID) {
                linuxMessage ?: connectionError ?: error?.let {"アプリまたは画面の処理を完了できませんでした"}
            } else {
                listOfNotNull(connectionError, error).distinct().joinToString(" · ").ifEmpty { null }
            })?.let {" · $it"} ?: "")
        if (runtimeAdmission.open() && ssh != sshState) { sshState = ssh; ui.post { connectionSummary.value = ssh } }
        val busy=!runtimeAdmission.open() || terminalOpen!=null || terminalAdding!=null || connectPending || pendingDisconnect!=null || linuxAction!=null
        ui.post {terminalBusy.value=busy}
        val next = snapshot.getJSONObject("runtime").getString("state")
        val editable=canChangeConnection(snapshot.getJSONObject("runtime"))
        val recoverySelection=canSelectRecovery(snapshot.getJSONObject("runtime"))
        if(canSelectLinuxRecovery.value!=recoverySelection) ui.post {canSelectLinuxRecovery.value=recoverySelection}
        if(editable!=connectionEditable) {connectionEditable=editable;ui.post {
            connectionUi.value=connectionUi.value.copy(canSave=editable);linuxConnectionUi.value=linuxConnectionUi.value.copy(canSave=settingsCanSave())
        }}
        if (next != state) {
            state = next
            Log.i(TAG, "runtime_state=$next")
            ui.post { summary.value = next }
        }
        if (publishDiagnostics) { store?.publishRuntime(snapshot); lastWrite = now }
        pumpSettingsSave()
    }
    private fun safely(action: () -> Unit) {
        try { action() }
        catch (failure: Exception) {
            Log.e(TAG, "host_failure class=${failure.javaClass.simpleName}")
            InputDebugLog.record { "host_error type=${failure.javaClass.simpleName}" }
            ui.post { summary.value = "Failed" }
            if (failure is CredentialStore.Failure) {
                Log.e(TAG, "credential_failure code=${failure.code}")
                ui.post { credentialSummary.value = "鍵の復旧・再pairingが必要（${failure.code}）" }
            }
        }
    }
    private const val TAG = "EidolonHost"
}

package io.github.tinmachine.eidolon

import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.net.Uri
import android.util.Log
import android.util.Size
import android.view.Choreographer
import android.view.Surface
import com.meta.spatial.core.Entity
import com.meta.spatial.core.EntityContext
import com.meta.spatial.core.Color4
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector2
import com.meta.spatial.core.Vector3
import com.meta.spatial.core.SpatialContext
import com.meta.spatial.core.SpatialSDKExperimentalAPI
import com.meta.spatial.isdk.IsdkPanelDimensions
import com.meta.spatial.runtime.ButtonBits
import com.meta.spatial.runtime.PanelSceneObject
import com.meta.spatial.runtime.SceneObject
import com.meta.spatial.runtime.HitInfo
import com.meta.spatial.runtime.PointerEventType
import com.meta.spatial.runtime.SemanticType
import com.meta.spatial.runtime.PanelConfigOptions
import com.meta.spatial.runtime.Scene
import com.meta.spatial.runtime.ControllerPose
import com.meta.spatial.toolkit.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/** Activity単位のSDK所有者。Scene終了時はSDK所有物を返し、native参照の回収を別に待つ。 */
class SpatialPanelAdapter internal constructor(
    private val mousepadAnchor: MousepadAnchor? = null,
    private val summonFeedback: (String, Boolean) -> Unit = { _, _ -> },
    private val windowMotion: (Boolean, WindowMotionFootprint, () -> SakuraWindowImage?) -> Unit = { _, _, _ -> },
    private val windowMetricsEnabled: () -> Boolean = { false },
) {
    private val ui = Handler(Looper.getMainLooper())
    private val adapterOwner = adapters.incrementAndGet()
    private val evidence = NativeSessionHost.sdkRetirement.evidence
    private val deletionSystem = SdkDeletionFenceSystem()
    private var deletionFence: SdkSceneDeletionFence? = null
    private class SceneEntity(val scene: Scene, val entity: Long) {
        override fun equals(other: Any?): Boolean = other is SceneEntity && scene === other.scene && entity == other.entity
        override fun hashCode(): Int = 31 * System.identityHashCode(scene) + entity.hashCode()
    }
    private data class CallbackOwner(val binding: Binding, val sdkScene: Scene)
    private val callbackOwners = java.util.concurrent.ConcurrentHashMap<SceneEntity, CallbackOwner>()
    // Do not let a delayed factory for a destroyed Panel acquire an ID reused
    // within this Scene. New Scenes have separate reference identities.
    private val issuedPanelEntities = mutableListOf<Pair<java.lang.ref.WeakReference<Scene>, MutableSet<Long>>>()
    private fun reservePanelEntity(sdkScene: Scene, entity: Long): Boolean {
        issuedPanelEntities.removeAll { it.first.get() == null }
        val issued = issuedPanelEntities.firstOrNull { it.first.get() === sdkScene }?.second
            ?: mutableSetOf<Long>().also { issuedPanelEntities.add(java.lang.ref.WeakReference(sdkScene) to it) }
        return issued.add(entity)
    }
    private var scene = 0L
    private var runtimeScene: Scene? = null
    private var closed = false
    private val bindings = linkedMapOf<Long, Binding>()
    private val candidatePanels = ImeCandidateOverflowPanels(::reservePanelEntity)
    internal val candidateRegistration = candidatePanels.registration
    private val twoHandResize = TwoHandWindowResize()
    private var resizeBinding: Binding? = null
    private var resizeTicket: NativeSessionHost.WindowOperationTicket? = null
    private var resizeFrame: Entity? = null
    private var resizeCommit: TwoHandResizeCommit? = null
    private var resizeStatus = "idle"
    private var resizeEndReason: String? = null
    private var resizeInput: TwoHandWindowResize.Input? = null
    private var resizeInitialKey: InputWindowKey? = null
    private var resizeCurrentKey: InputWindowKey? = null
    private data class ResizeGrip(val source: TwoHandWindowResize.Source, val entity: Entity, val button: Int)
    private val resizeGrips = mutableListOf<ResizeGrip>()
    private data class GrabHand(val source: TwoHandWindowResize.Source, var aim: Pose)
    private data class WindowGrab(val binding: Binding, val move: WindowMoveController, val first: GrabHand,
                                  var second: GrabHand? = null)
    private var windowGrab: WindowGrab? = null
    private val neutralResizeHands = mutableSetOf<TwoHandWindowResize.Side>()
    private data class ResizeSelection(val key: InputWindowKey, val revision: Long, val deadline: Long)
    private var resizeSelection: ResizeSelection? = null
    private data class ResizeHandState(val tracked: Boolean, val aim: Boolean, val grip: Boolean, val pinch: Boolean)
    private val resizeHandStates = mutableMapOf<TwoHandWindowResize.Side, ResizeHandState>()

    private data class SummonGroup(val id: String, val revision: String) {
        fun json() = JSONObject().put("id", id).put("revision", revision)
    }
    private data class SummonTarget(val input: NativeSessionHost.InputTarget, val intent: Long, val group: SummonGroup?)
    private data class Summoned(val input: NativeSessionHost.InputTarget, val group: SummonGroup?)
    private data class SummonOperation(
        val target: NativeSessionHost.InputTarget,
        val ticket: NativeSessionHost.WindowOperationTicket,
        val request: String,
        val returning: Boolean,
        val startPose: WindowMotionPose,
        val deadline: Long,
        val group: SummonGroup?,
        val next: SummonTarget? = null,
        val completed: ((String) -> Unit)? = null,
        var started: Long? = null,
        var commandAccepted: Boolean = false,
    )
    private val summonInput = RightTouchSummonInput<SummonTarget>()
    private var summonIntent: Long? = null
    private var summoned: Summoned? = null
    private var settlingReturn: Summoned? = null
    @Volatile private var summonGroups = emptyMap<Pair<Long, String>, SummonGroup>()
    private var summonOperation: SummonOperation? = null
    private var summonSnapshots: Map<Long, JSONObject> = emptyMap()
    private val summonFrame = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val sdk = runtimeScene ?: return
            if (closed) return
            runCatching {
                val intent = NativeSessionHost.summonInputIntent()
                if (intent != summonIntent) summonInput.invalidate()
                summonIntent = intent
                if (intent == null) return@runCatching
                summonInput.sample(sdk, intent) { entity ->
                    val binding = bindings.values.singleOrNull { it.entity.id == entity && liveSummonBinding(it) }
                    binding?.let { NativeSessionHost.inputTarget(it.key.toString(), it.handle) }
                        ?.let { captureSummon(it, intent) }
                }?.let { handleSummon(it, intent) }
            }.onFailure { summonInput.invalidate() }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }
    private val cancelledReservations = linkedMapOf<SdkEvidenceBridge.Lease, SdkResourceScope>()
    private fun primary(): Binding? = bindings.values.firstOrNull()
    private var objects: SceneObjectSystem? = null
    private data class VisualConfig(val width: Int, val height: Int, val epoch: Long)
    private val visuals = java.util.concurrent.ConcurrentHashMap<SceneEntity, VisualConfig>()
    private var created = 0
    private var destroyed = 0
    private var listeners = 0
    private var callbacks = 0
    private var lastPublish = 0L
    private var snapshotInFlight = false
    private var changedDuringRead = false
    private val wakePosted = java.util.concurrent.atomic.AtomicBoolean(false)
    private val wake: () -> Unit = {
        if (wakePosted.compareAndSet(false, true)) ui.post {
            wakePosted.set(false)
            if (snapshotInFlight) changedDuringRead = true
            else { ui.removeCallbacks(poll); ui.post(poll) }
        }
    }
    private var snapshotSamples = 0L
    private var snapshotReadMaxNs = 0L
    private var snapshotParseMaxNs = 0L
    private var pollApplyMaxNs = 0L
    private var snapshotQueueMaxNs = 0L
    private data class PanelPoll(
        val snapshots: Map<Long, JSONObject>,
        val candidates: Map<Long, ImeCandidateOverflowPanels.ImageFrame>,
        val readNs: Long,
        val parseNs: Long,
        val finishedNs: Long,
    )
    private var backgroundStamp: String? = null
    private var backgroundApi: JSONObject? = null
    private val trace = ArrayDeque<JSONObject>()
    private data class MotionKey(val runtime: Long, val session: String, val window: String)
    private val motionWindows = mutableMapOf<MotionKey, WindowMotionFootprint>()

    private fun Binding.motionKey() = MotionKey(handle, key.getString("session"), key.getString("window"))

    private fun observeWindowMotion(current: Binding, state: JSONObject, window: JSONObject) {
        if (!window.isNull("parent") || current.anchorDeferred || !current.groupVisible || current.hidden ||
            !canUseSdk(current) || resizeRenderTarget(state, current) == null) return
        val size = window.getJSONObject("sizing").getJSONObject("physical_size_m")
        val width = size.optDouble("width_m").toFloat()
        val height = size.optDouble("height_m").toFloat()
        if (!width.isFinite() || !height.isFinite() || width <= 0 || height <= 0) return
        val footprint = WindowMotionFootprint(getAbsoluteTransform(current.entity), width, height)
        if (motionWindows.put(current.motionKey(), footprint) == null && state.optString("xr_state") == "FOCUSED") {
            windowMotion(true, footprint) { motionImage(current, true) }
        }
    }

    private fun motionImage(binding: Binding, opening: Boolean): SakuraWindowImage? {
        val surface = binding.surface?.takeIf { it.isValid } ?: return null
        val content = android.graphics.Rect(0, 0, binding.surfaceSize.width, binding.surfaceSize.height)
        binding.decoration?.let {
            val origin = it.getJSONArray("content_origin")
            val size = it.getJSONObject("content")
            val x = origin.getInt(0)
            val y = origin.getInt(1)
            if (!content.intersect(x, y, x + size.getInt("width"), y + size.getInt("height"))) return null
        }
        val weak = java.lang.ref.WeakReference(binding)
        fun live(): Binding? = weak.get()?.takeIf { !closed && !it.retire && !it.destroy &&
            !it.hidden && !it.anchorDeferred && it.groupVisible && canUseSdk(it) }
        return SakuraWindowImage(surface, content, { visible ->
            if (opening) live()?.let { (it.visual ?: it.entity).setComponent(Visible(visible)) }
        }, { !opening || live() != null })
    }

    private val retired = ArrayDeque<JSONObject>()
    private data class Binding(val entity: Entity, val handle: Long, var key: JSONObject,
        val sdkScene: Scene, val scope: SdkResourceScope? = null,
        val allocation: Long = allocations.incrementAndGet(),
        var retirementSent: Boolean = false, var evidenceCurrent: Boolean = false, var everAttached: Boolean = false,
        var retirementStartedMs: Long? = null, var lastRetirementBlockers: List<String>? = null,
        var nativeReleaseCode: Int? = null,
        val ownerKey: JSONObject = JSONObject(key.toString()),
        val role: String = "diagnostic", val footSurface: Boolean = false, val commandSeq: String? = null, var destroyCommand: JSONObject? = null,
        var surface: Surface? = null, var sceneObject: SceneObject? = null, var listener: Long? = null,
        val decoration: JSONObject? = null, val surfaceSize: Size = Size(1024, 768),
        var visual: Entity? = null,
        var candidate: ImeCandidateOverflowPanels.Child? = null,
        var input: InputAdapter? = null,
        var controls: WindowControls? = null, var controlsStamp: String? = null,
        var metrics:WindowModeBadge?=null, var metricsText:String="", var nextMetricsMs:Long=0,
        var move:WindowMoveController?=null,var modeBadge:WindowModeBadge?=null,
        var menu:WindowMenuController?=null,var menuStamp:String?=null,
        val grabSources: MutableMap<Long,Pair<Entity,Int>> = linkedMapOf(),
        var editing: Boolean = false, var wasGrabbed: Boolean = false, var grip: PanelGrip? = null,
        var poseRequested: String? = null, var poseAcked: String? = null,
        var lastDragPose: JSONObject? = null, var queuedPose: JSONObject? = null,
        var poseRequest: String? = null, var poseAccepted: Boolean = false,
        var poseSentAt: Long = 0,
        var physicalRequested: String? = null, var physicalAcked: String? = null,
        var attached: Boolean = false, var retire: Boolean = false, var destroy: Boolean = false,
        var hidden: Boolean = false, var sdkDisposed: Boolean = false, var disposalFailed: Boolean = false,
        var detachSent: Boolean = false, var replacement: Surface? = null,
        var decorationLayer: Boolean? = null,
        var anchorDeferred: Boolean = false,
        var group:WindowGroupPresentation.Selection=WindowGroupPresentation.Unowned,
        var groupVisible:Boolean=true,var appliedCollision:MeshCollision?=null,var groupSize:String?=null,var normalCollision:MeshCollision?=null,
        var groupAckRequest:String?=null,var groupAckFor:String?=null,var groupAckStamp:String?=null,var groupAckFailed:String?=null,
        var groupBodyGeometry:Boolean=false,var groupControlGeometry:Boolean=false)

    /** The SDK factory captures the Scene and the already reserved Create.
     * Entity IDs are never resolved against a later Scene inside a callback.
     */
    val registration = object : PanelRegistration(R.id.native_panel) {
        override fun panelCreator(sdkScene: Scene, spatialContext: SpatialContext): (Entity) -> PanelSceneObject = { entity ->
            val owner = checkNotNull(callbackOwners[SceneEntity(sdkScene,entity.id)]) { "SDK_PANEL_OWNER_MISSING" }
            check(owner.sdkScene === sdkScene) { "SDK_PANEL_SCENE_STALE" }
            val create = {
                val delegate = VideoSurfacePanelRegistration(R.id.native_panel,
                    surfaceConsumer = { _, surface ->
                        val tid = Process.myTid()
                        postCallback(owner) {
                            event("surface_callback", it.entity.id, tid); callbacks++
                            surfaceReady(it, surface)
                        }
                    },
                    settingsCreator = {
                        val size = owner.binding.surfaceSize
                        MediaPanelSettings(shape = QuadShapeOptions(width = 1.2f, height = 0.9f),
                            display = PixelDisplayOptions(width = size.width, height = size.height),
                            style = if (owner.binding.footSurface) ClientAlphaPanelStyle else PanelStyleOptions())
                    },
                    panelSetup = { obj, _ ->
                        val tid = Process.myTid()
                        postCallback(owner) { event("panel_setup", it.entity.id, tid); objectReady(it, obj) }
                    })
                delegate.panelCreator(sdkScene, spatialContext)(entity)
            }
            owner.binding.scope?.produce(create) ?: create()
        }
    }

    private fun postCallback(owner: CallbackOwner, action: (Binding) -> Unit) {
        val work = {
            val current = owner.binding
            if (!closed && runtimeScene === owner.sdkScene && bindings[current.allocation] === current &&
                !current.retire && !current.destroy) { action(current); wake() }
        }
        owner.binding.scope?.post(work) ?: ui.post { work() }
    }

    val decorationRegistration = object : PanelRegistration(R.id.decoration_panel) {
        override fun panelCreator(sdkScene: Scene, spatialContext: SpatialContext): (Entity) -> PanelSceneObject = { entity ->
            val owner = checkNotNull(callbackOwners[SceneEntity(sdkScene,entity.id)]) { "SDK_DECORATION_OWNER_MISSING" }
            check(owner.sdkScene === sdkScene) { "SDK_PANEL_SCENE_STALE" }
            val config = checkNotNull(visuals[SceneEntity(sdkScene,entity.id)])
            val create = {
                val options = PanelConfigOptions().apply {
                    layoutWidthInPx = config.width; layoutHeightInPx = config.height
                    width = 1.2f; height = .9f
                    enableClientAlpha()
                }
                PanelSceneObject(sdkScene, entity, options).also { obj ->
                    postCallback(owner) { current ->
                        current.decorationLayer = obj.layer != null
                        event("decoration_surface", current.entity.id)
                        surfaceReady(current, obj.surface)
                    }
                }
            }
            owner.binding.scope?.produce(create) ?: create()
        }
    }
    fun initialize(activity: AppSystemActivity) {
        activity.registerMeshCreator(ThemeHitMesh.URI) { _: Entity -> ThemeHitMesh.create() }
        WindowControlMeshes.register(activity)
        BuildHooks.registerMeshes(activity)
        objects = activity.systemManager.findSystem<SceneObjectSystem>()
        activity.systemManager.registerSystem(deletionSystem)
    }

    fun sceneReady(epoch: Long, sdkScene: Scene) {
        check(Looper.myLooper() == Looper.getMainLooper())
        endTwoHandResize("scene_changed")
        bindings.values.forEach { beginRetirement(it); it.destroy = true }
        deletionFence?.close()
        scene = epoch
        runtimeScene = sdkScene
        closed = false
        resetSummon()
        Choreographer.getInstance().postFrameCallback(summonFrame)
        deletionFence = SdkSceneDeletionFence(adapterOwner, epoch, sdkScene,
            checkNotNull(EntityContext.getDataModel()), evidence)
        deletionSystem.active = deletionFence
        RuntimeUiChanges.subscribe(wake)
        event("scene_ready")
        ui.removeCallbacks(poll)
        ui.post(poll)
    }
    fun close() {
        if(closed) return
        endTwoHandResize("scene_closed")
        closed = true
        resetSummon()
        RuntimeUiChanges.unsubscribe(wake)
        wake()
        bindings.values.forEach { current ->
            beginRetirement(current)
            runCatching { if(current.role=="windows" && canUseSdk(current)) {
                if(current.wasGrabbed || current.editing && current.grip?.active == true) {
                    val finalPose=PanelPoseCodec.fromSdk(getAbsoluteTransform(current.entity))
                    current.poseRequest?.let {NativeSessionHost.forgetPose(it)}
                    current.poseRequest=finalPose?.let {NativeSessionHost.submitPose(current.key,it,current.handle)}
                }
                cancelGrab(current)
            } }.onFailure {event("shutdown_pose_failure_${it.javaClass.simpleName}",current.entity.id)}
            current.retire=true;current.destroy=true;current.hidden=true
            if(current.attached && !current.detachSent) {
                val code=NativeSessionHost.detachSurface(current.key,current.handle)
                current.detachSent=code==NativeBridge.ACCEPTED
                event("detach_$code",current.entity.id)
            }
            // SDKのDataModelはsuper.onSpatialShutdown後に失効する。Entity IDは新Sceneで再利用され得る。
            // ANativeWindow参照の回収を待つpollから、失効したSDK objectへアクセスしない。
            disposeSdk(current)
        }
        deletionFence?.close()
        deletionSystem.active = null
        runtimeScene = null
        event("shutdown")
    }
    fun recreate(): Boolean {
        return recreateBinding(primary())
    }
    fun recreateWindow(window: String): Boolean = recreateBinding(bindings.values.firstOrNull {it.role=="windows" && !it.retire && it.key.getString("window")==window})
    private fun recreateBinding(binding: Binding?): Boolean {
        val current = binding ?: return false
        if (current.retire) return false
        beginRetirement(current); current.destroy = true
        wake()
        event("recreate", current.entity.id)
        return true
    }
    fun windowEntity(window: String): Entity? = bindings.values.firstOrNull {it.role=="windows" && !it.retire && it.key.getString("window")==window}?.entity
    fun currentKey(): JSONObject? = primary()?.key?.let { JSONObject(it.toString()) }
    fun currentEntityId(): Long? = primary()?.entity?.id
    fun currentSceneObject(): SceneObject? {
        check(Looper.myLooper() == Looper.getMainLooper())
        return primary()?.sceneObject
    }
    fun beginInputCapture(source: Long, receive: (JSONObject) -> Unit): Boolean {
        val input = primary()?.input ?: return false
        input.beginCapture(source, receive); return true
    }
    fun endInputCapture() { primary()?.input?.endCapture() }
    fun currentRender(): JSONObject? {
        val current = primary() ?: return null
        val snapshot = JSONObject(NativeBridge.nativeSnapshot(current.handle))
        return snapshot.optJSONObject("runtime")?.optJSONObject("render")
    }
    fun duplicateCurrent(): Int {
        val current = primary() ?: return NativeBridge.NOT_READY
        return attach(current, current.surface ?: return NativeBridge.NOT_READY)
    }
    fun metrics(): JSONObject = JSONObject().put("scene", scene.toString()).put("created", created).put("destroyed", destroyed)
        .put("bindings", bindings.size).put("listeners", listeners).put("callbacks", callbacks)
        .put("pending", cancelledReservations.size)
        .put("poll_timing", JSONObject().put("samples", snapshotSamples)
            .put("snapshot_read_max_ns", snapshotReadMaxNs).put("json_parse_max_ns", snapshotParseMaxNs)
            .put("ui_queue_max_ns", snapshotQueueMaxNs).put("ui_apply_max_ns", pollApplyMaxNs))
        .put("background_api", backgroundApi?.let { JSONObject(it.toString()) })
        .put("decoration_entities", visuals.size).put("window_controls",WindowControls.resources()).put("window_mode_badges",WindowModeBadge.resources()).put("window_menus",WindowMenuView.resources())
        .put("targets", JSONArray(bindings.values.map { JSONObject().put("runtime",it.handle.toString()).put("entity",it.entity.id.toString()).put("target",JSONObject(it.key.toString())).put("role",it.role)
            .put("retiring",it.retire).put("sdk_disposed",it.sdkDisposed).put("disposal_failed",it.disposalFailed)
            .put("retirement_blockers", it.scope?.lease?.takeIf { _ -> it.retire }?.let { lease ->
                JSONArray(evidence.retirementBlockers(lease))
            }).put("native_release_code", it.nativeReleaseCode)
            .put("listener_owned",it.listener!=null).put("input_owned",it.input!=null)
            .put("group",groupMetadata(it)).put("decoration",it.decoration).put("visual_entity",it.visual?.id?.toString()).put("controls",it.controls?.metadata()).put("move",it.move?.metadata()).put("mode_badge",it.modeBadge?.metadata()).put("window_metrics",it.metrics?.metadata()).put("menu",it.menu?.metadata())
            .put("decoration_layer_allocated", it.decorationLayer)
            .put("visual_collision",if(!it.sdkDisposed && canUseSdk(it)) it.visual?.getComponent<Panel>()?.hittable?.name else null)
            .put("input_collision",if(!it.sdkDisposed && canUseSdk(it) && it.decoration!=null) it.entity.getComponent<Hittable>().hittable.name else null) }))
        .put("mousepad_anchor", mousepadAnchor?.diagnostics())
        .put("group_geometry_pending",NativeSessionHost.windowGroupGeometryPending())
        .put("two_hand_resize", JSONObject().put("status", resizeStatus).put("input", resizeInput?.name)
            .put("reason", resizeEndReason).put("selected_generation", resizeSelection?.key?.generation))
        .put("retired",JSONArray(retired.toList()))
        .put("trace", JSONArray(trace.toList()))

    private fun event(name: String, entity: Long = 0, tid: Int = Process.myTid(), resize: JSONObject? = null) {
        val record = JSONObject().put("event", name).put("thread", tid).put("elapsed_ms", SystemClock.elapsedRealtime())
            .put("scene", scene.toString()).put("entity", entity.toString())
            .put("resize", resize)
        bindings.values.firstOrNull { it.entity.id == entity && it.sdkScene === runtimeScene }?.let { record.put("target", JSONObject(it.key.toString())) }
        if (trace.size == 128) trace.removeFirst()
        trace.addLast(record)
        Log.i("EidolonSurface", record.toString())
    }
    private fun key(): JSONObject = JSONObject().put("session", "1").put("window", "1").put("scene", scene.toString())
        .put("generation", generations.incrementAndGet().toString())
    private fun create(handle: Long, plan: JSONObject? = null, initialPose: JSONObject? = null,
        group:WindowGroupPresentation.Selection=WindowGroupPresentation.Unowned,
        anchorDeferred: Boolean = false, footSurface: Boolean = false) {
        val initial=(group as? WindowGroupPresentation.Owned)?.pose ?: initialPose
        val pose = if (plan == null) {
            val center = Vector3(MainActivity.CONTROL_X, MainActivity.CONTROL_Y + .95f, MainActivity.CONTROL_Z)
            runCatching { runtimeScene?.getViewerPose()?.t }.getOrNull()?.let { ViewerPanelPlacement.facing(it, center) } ?: Pose(center)
        } else {
            initial?.takeIf { PanelPoseCodec.valid(it) }?.let { PanelPoseCodec.toSdk(it) } ?: return
        }
        val sdkScene = runtimeScene ?: return
        val ownerKey = if(plan==null) key() else JSONObject(plan.getJSONObject("target").toString())
        val strict = plan?.optBoolean("v3_evidence_required", false) == true
        // Runtime saving owns diagnostics/legacy panels as well as v3 app panels.
        // Reserve all producers before the first SDK effect. Only v3 has a native Create receipt.
        val lease = SdkEvidenceBridge.Lease(handle,ownerKey.getString("session").toLong(),
            ownerKey.getString("window").toLong(),ownerKey.getString("scene").toLong(),
            ownerKey.getString("generation").toLong(),if (strict) checkNotNull(plan).getString("command_seq").toLong() else null,adapterOwner)
        val fence = deletionFence?.takeIf { it.owns(sdkScene) } ?: return
        if (!evidence.reserve(lease)) return
        val scope = SdkResourceScope(lease,evidence,fence) {
            if (lease.createCommand != null) NativeSessionHost.sdkEvidence(lease,"retiring")
        }
        val registration = if (strict) NativeSessionHost.registerSdkLease(lease)
            else NativeSessionHost.sdkBinding(ownerKey,handle,true,diagnostic=plan==null)
        if (registration != NativeBridge.ACCEPTED) {
            evidence.registrationRejected(lease);evidence.sealLease(lease);evidence.collectCompleted(lease)
            return
        }
        evidence.registered(lease)
        var entity: Entity? = null
        var binding: Binding? = null
        try {
            val decoration = plan?.optJSONObject("decoration")
            // Install immutable callback ownership before adding Panel, which
            // can immediately invoke SDK producers on another thread.
            val startsHidden = anchorDeferred || group == WindowGroupPresentation.Pending ||
                plan != null && !NativeSessionHost.workingWindowVisible(handle, ownerKey)
            val components = buildList {
                add(Transform(pose))
                if (decoration != null) {
                    add(Mesh(android.net.Uri.parse(ThemeHitMesh.URI), ThemeHitMesh.COLLISION))
                    add(IsdkPanelDimensions(Vector2(1.2f, .9f)))
                }
                if (startsHidden) add(Visible(false))
            }
            val allocate = { Entity.create(components) }
            val createdEntity = scope.createEntity(allocate)
            entity = createdEntity
            check(reservePanelEntity(sdkScene,createdEntity.id)) { "SDK_PANEL_ENTITY_REUSED" }
            val current = if (plan == null) Binding(createdEntity, handle, ownerKey, sdkScene, scope) else
                plan.getJSONObject("surface_size").let { size ->
                    Binding(createdEntity, handle, ownerKey, sdkScene, scope, role="windows", footSurface=footSurface,
                        commandSeq=plan.getString("command_seq"), decoration=decoration,
                        surfaceSize=Size(size.getInt("width"), size.getInt("height")))
                }
            binding = current
            bindings[current.allocation] = current
            callbackOwners[SceneEntity(sdkScene,createdEntity.id)] = CallbackOwner(current,sdkScene)
            if (decoration == null) createdEntity.setComponent(Panel(R.id.native_panel))
            current.normalCollision=if(plan==null) null else createdEntity.getComponent<Hittable>().hittable
            current.group=group
            current.anchorDeferred = anchorDeferred
            if (startsHidden) setPresentationVisibility(current, false, false)
            created++; event("entity_created", createdEntity.id)
            if (anchorDeferred) event("anchor_visibility_deferred", createdEntity.id)
            if (decoration != null) {
                val content = decoration.getJSONObject("content"); val canvas = decoration.getJSONObject("canvas")
                val origin = decoration.getJSONArray("content_origin")
                val w=content.getDouble("width"); val h=content.getDouble("height")
                val cw=canvas.getInt("width"); val ch=canvas.getInt("height")
                val offset = Vector3(((cw-w-2*origin.getInt(0))*.6/w).toFloat(), (-(ch-h-2*origin.getInt(1))*.45/h).toFloat(), 0f)
                val allocateVisual = { Entity.create(listOf(Transform(Pose(offset)), TransformParent(createdEntity),
                    Scale(Vector3((cw/w).toFloat(),(ch/h).toFloat(),1f)), Hittable(MeshCollision.NoCollision),Visible(current.groupVisible))) }
                val visual = scope.createEntity(allocateVisual)
                current.visual = visual
                check(reservePanelEntity(sdkScene,visual.id)) { "SDK_PANEL_ENTITY_REUSED" }
                callbackOwners[SceneEntity(sdkScene,visual.id)] = CallbackOwner(current,sdkScene)
                visuals[SceneEntity(sdkScene,visual.id)] = VisualConfig(current.surfaceSize.width, current.surfaceSize.height, scene)
                visual.setComponent(Panel(R.id.decoration_panel, MeshCollision.NoCollision))
                val system = checkNotNull(objects)
                val live = { !closed && runtimeScene === sdkScene && bindings[current.allocation] === current && !current.destroy }
                val received: (SceneObject?, Throwable?) -> Unit = { obj, failure ->
                    if (failure == null && obj != null) objectReady(current,obj)
                    else { NativeSessionHost.ackPanel(checkNotNull(plan),handle,false); beginRetirement(current); current.destroy=true }
                }
                scope.sceneObject(createdEntity,
                    { system.getSceneObject(createdEntity) ?: system.replaceOrReuseSceneObjectFuture(createdEntity) }, live, received)
            }
        } catch (failure: Exception) {
            if (failure !is SdkLeaseRevoked) scope.failed()
            val current=binding
            if(current!=null) {beginRetirement(current);current.destroy=true}
            else {
                if (failure is SdkLeaseRevoked && entity == null) {
                    // Native registration won its race with Stop, but the
                    // SDK admission was revoked before any Entity allocation.
                    scope.seal();scope.rendererDetached()
                    cancelledReservations[scope.lease]=scope
                } else {
                    // A thrown SDK factory can have partial effects. Keep the
                    // reservation and native binding rather than invent no-effect.
                    scope.seal()
                }
                if (strict) NativeSessionHost.sdkEvidence(scope.lease,"retiring")
            }
            if (failure !is SdkLeaseRevoked) plan?.let { NativeSessionHost.ackPanel(it,handle,false) }
            throw failure
        }
    }
    private fun beginRetirement(current: Binding) {
        if (windowGrab?.binding === current) cancelWindowGrab()
        if (resizeBinding === current || current.role == "windows" && resizeSelection?.key == current.resizeKey()) {
            if (resizeCommit == null) endTwoHandResize("target_retired")
            else clearResizeFrame()
        }
        current.retire = true
        current.candidate?.frame?.value = null
        val scope = current.scope ?: return
        scope.seal()
        current.evidenceCurrent = false
        if (scope.lease.createCommand != null && !current.retirementSent) current.retirementSent =
            NativeSessionHost.sdkEvidence(scope.lease,"retiring") == NativeBridge.ACCEPTED
    }

    private fun Binding.resizeKey() = InputWindowKey(handle, key.getString("session"), key.getString("window"),
        key.getString("scene"), key.getString("generation"))

    private fun resizeRuntime(binding: Binding): JSONObject? =
        JSONObject(NativeBridge.nativeUiSnapshot(binding.handle, true)).takeIf { it.optInt("code", -1) == 0 }
            ?.optJSONObject("runtime")

    private fun resizeWindow(state: JSONObject, binding: Binding): JSONObject? {
        val app = state.optJSONObject("app") ?: return null
        if (app.optString("session") != binding.key.optString("session")) return null
        val windows = app.optJSONArray("windows") ?: return null
        return (0 until windows.length()).map { windows.getJSONObject(it) }.singleOrNull {
            it.optString("window") == binding.key.optString("window") && it.optString("life") == "Mapped"
        }
    }

    private fun resizeRenderTarget(state: JSONObject, binding: Binding): JSONObject? {
        val render = state.getJSONObject("render")
        if (render.optBoolean("paused")) return null
        val targets = render.getJSONArray("targets")
        return (0 until targets.length()).map { targets.getJSONObject(it) }.singleOrNull {
            sameKey(it.getJSONObject("key"), binding.key) && it.optString("role") == "windows" &&
                it.optLong("frames") > 0 && !it.optBoolean("presentation_paused")
        }
    }

    private fun toggleResizeSelection(binding: Binding, control: NativeSessionHost.WindowControlTicket): Boolean {
        val key = binding.resizeKey()
        if (control.runtime != binding.handle || !sameKey(JSONObject(control.target), binding.key) ||
            !NativeSessionHost.resizeControlCurrent(control) || resizeTicket != null ||
            binding.group != WindowGroupPresentation.Unowned || !binding.groupVisible ||
            resizeBinding?.let { it !== binding } == true) return false
        val state = resizeRuntime(binding) ?: return false
        if (resizeRenderTarget(state, binding) == null || resizeWindow(state, binding) == null ||
            state.getJSONObject("render").optLong("theme_revision", -1) != control.revision) return false
        if (resizeSelection?.key == key || resizeBinding === binding) {
            endTwoHandResize("cancelled", "resize_button")
            return true
        }
        resizeSelection = ResizeSelection(key, control.revision, SystemClock.elapsedRealtime() + 30_000)
        resizeStatus = "waiting"
        resizeEndReason = null
        resizeInput = null
        resizeInitialKey = key
        resizeCurrentKey = key
        resizeTrace("resize_waiting", binding)
        wake()
        return true
    }

    private fun resizeTrace(eventName: String, binding: Binding? = null, source: TwoHandWindowResize.Source? = null,
                            reason: String? = null, details: JSONObject? = null) {
        if (!BuildConfig.DEBUG) return
        val fields = (details ?: JSONObject()).put("side", source?.side?.name)
            .put("input", source?.input?.name ?: resizeInput?.name).put("reason", reason).put("status", resizeStatus)
        event(eventName, binding?.entity?.id ?: 0, resize = fields)
    }

    internal fun resizeGesture(key: InputWindowKey, source: TwoHandWindowResize.Source, action: String,
                               ray: TwoHandWindowResize.Ray?, localRay: Boolean, capturedByGrip: Boolean = false): String {
        val outcome = applyResizeGesture(key, source, action, ray, localRay, capturedByGrip)
        if (action != "status" && action != "move") {
            val binding = bindings.values.firstOrNull { it.role == "windows" && it.resizeKey() == key }
            resizeTrace("resize_$action", binding, source, details = JSONObject().put("outcome", outcome))
        }
        return outcome
    }

    private fun applyResizeGesture(key: InputWindowKey, source: TwoHandWindowResize.Source, action: String,
                               ray: TwoHandWindowResize.Ray?, localRay: Boolean, capturedByGrip: Boolean): String {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (action == "status") {
            return if (resizeInitialKey == null || key == resizeInitialKey || key == resizeCurrentKey) resizeStatus else "stale"
        }
        if (resizeCommit != null) return "busy"
        val binding = bindings.values.singleOrNull { it.role == "windows" && !it.retire && !it.destroy &&
            it.groupVisible && it.attached && !it.anchorDeferred && it.resizeKey() == key && canUseSdk(it) } ?: return "stale"
        if (resizeSelection?.let { it.key != key } == true) return "busy"
        if (resizeBinding != null && resizeBinding !== binding) return "busy"
        val event = when (action) {
            "press" -> {
                if (closed || binding.group != WindowGroupPresentation.Unowned || binding.input?.hasPressedButtons() != false ||
                    NativeSessionHost.inputTarget(binding.key.toString(), binding.handle) == null) return "busy"
                val state = resizeRuntime(binding) ?: return "stale"
                if (resizeRenderTarget(state, binding) == null) return "not_ready"
                val body = resizeWindow(state, binding) ?: return "stale"
                val logical = body.optJSONObject("logical_size") ?: return "not_ready"
                val limit = body.optJSONObject("resize_limit") ?: return "not_ready"
                val sizing = body.getJSONObject("sizing")
                val applied = sizing.optJSONObject("applied_physical_size_m") ?: return "not_ready"
                val size = WindowPhysicalSize(applied.getDouble("width_m").toFloat(), applied.getDouble("height_m").toFloat())
                val pose = getAbsoluteTransform(binding.entity)
                val window = TwoHandWindowResize.Window(key, pose,
                    TwoHandWindowResize.Size(logical.getInt("width"), logical.getInt("height"), size),
                    TwoHandWindowResize.Limit(limit.getInt("width"), limit.getInt("height")))
                val press = twoHandResize.press(source, resizeRay(ray ?: return "invalid", pose, localRay), window, capturedByGrip)
                if (!twoHandResize.holds(source)) {
                    resizeTrace("resize_press_rejected", binding, source, "grab_not_accepted")
                    return "invalid"
                }
                resizeBinding = binding
                resizeInput = source.input
                resizeEndReason = null
                resizeInitialKey = key
                resizeCurrentKey = key
                if (press != null && resizeTicket == null) {
                    resizeTicket = NativeSessionHost.beginTwoHandResize(binding.key, binding.handle,
                        state.getJSONObject("render").optLong("theme_revision", -1))
                    if (resizeTicket == null) return endTwoHandResize("busy", "operation_unavailable", source)
                    resizeSelection = null
                }
                press
            }
            "move" -> {
                if (!twoHandResize.holds(source)) return "not_held"
                twoHandResize.move(source, resizeRay(ray ?: return "invalid", getAbsoluteTransform(binding.entity), localRay))
            }
            "release" -> {
                if (!twoHandResize.holds(source)) return "not_held"
                twoHandResize.release(source)
            }
            "lost" -> {
                if (!twoHandResize.holds(source)) return "not_held"
                twoHandResize.trackingLost(source)
            }
            else -> return "invalid"
        }
        resizeStatus = when (event) {
            is TwoHandWindowResize.Change.Preview -> {
                val frame = resizeFrame ?: binding.scope?.createEntity { Entity.create(listOf(
                    Mesh(Uri.parse(WindowControlMeshes.RESIZE_FRAME), MeshCollision.NoCollision), Transform(Pose())
                )) }?.also { resizeFrame = it } ?: return endTwoHandResize("not_ready", "preview_unavailable", source)
                setAbsoluteTransform(frame, event.window.pose * Pose(Vector3(0f, 0f, -.006f)))
                setAbsoluteScale(frame, Vector3(event.size.physical.width, event.size.physical.height, 1f))
                "preview"
            }
            is TwoHandWindowResize.Change.Commit -> {
                val ticket = resizeTicket ?: return endTwoHandResize("cancelled", "operation_unavailable", source)
                val state = resizeRuntime(binding) ?: return endTwoHandResize("stale", "runtime_unavailable", source)
                val baseline = resizeRenderTarget(state, binding)?.optString("content_frame")?.toLongOrNull()
                    ?: return endTwoHandResize("not_ready", "frame_unavailable", source)
                val request = NativeSessionHost.submitLogicalTwoHandResize(ticket, event.size)
                    ?: return endTwoHandResize("rejected", "logical_resize_rejected", source)
                resizeCommit = TwoHandResizeCommit(event.window, request, baseline,
                    SystemClock.elapsedRealtime() + TwoHandResizeCommit.timeoutMs(event.size))
                "committing"
            }
            is TwoHandWindowResize.Change.Cancel -> return endTwoHandResize("cancelled", event.reason.name.lowercase(), source)
            null -> if (twoHandResize.target == null) return endTwoHandResize("cancelled") else "armed"
        }
        if (action != "move") wake()
        return resizeStatus
    }

    private fun beginResizeGrip(binding: Binding, entity: Entity, button: Int) {
        if (closed || NativeSessionHost.isLayoutEditing() || binding.role != "windows" ||
            binding.retire || binding.destroy || resizeGrips.any { it.entity.id == entity.id }) return
        val side = if (button == ButtonBits.ButtonSqueezeL) TwoHandWindowResize.Side.LEFT else TwoHandWindowResize.Side.RIGHT
        val grip = ResizeGrip(TwoHandWindowResize.Source(side, TwoHandWindowResize.Input.CONTROLLER, entity.id), entity, button)
        val sample = sampleResizeGrip(binding.sdkScene, grip)
        if (sample == null || !sample.first.isDown(button)) {
            resizeTrace("resize_press_rejected", binding, grip.source,
                if (sample == null) "tracking_unavailable" else "grip_released")
            return
        }
        if (!pressWindowGrip(binding, grip.source, sample.second)) return
        resizeGrips += grip
        if (resizeGrips.size == 1) ui.post(resizeGripFrame)
    }

    @OptIn(SpatialSDKExperimentalAPI::class)
    private fun sampleResizeGrip(sdkScene: Scene, grip: ResizeGrip): Pair<Controller, Pose>? {
        val controller = runCatching { grip.entity.getComponent<Controller>() }.getOrNull()
        if (controller?.isActive != true || controller.type != ControllerType.CONTROLLER) return null
        val tracked = runCatching {
            sdkScene.getControllerPoseAtTime(grip.source.side == TwoHandWindowResize.Side.LEFT, SystemClock.elapsedRealtimeNanos())
        }.getOrNull() ?: return null
        if (tracked.flags and ControllerPose.TrackedBits != ControllerPose.TrackedBits) return null
        val aim = runCatching { getAbsoluteTransform(grip.entity) }.getOrNull() ?: return null
        return controller to aim
    }

    private fun resizeAim(pose: Pose): TwoHandWindowResize.Ray =
        TwoHandWindowResize.Ray(pose.t, pose * Vector3(0f, 0f, 1f) - pose.t)

    private fun pressWindowGrip(binding: Binding, source: TwoHandWindowResize.Source, aim: Pose): Boolean {
        val grab = windowGrab
        if (grab != null) {
            if (grab.binding !== binding || grab.second != null || grab.first.source.side == source.side ||
                grab.first.source.input != source.input || grab.move.phase != WindowMoveCapture.Phase.DRAGGING) return false
            grab.second = GrabHand(source, aim)
            grab.move.releaseGrab(grab.first.aim)
            wake()
            return true
        }
        if (resizeSelection != null || resizeBinding != null) {
            return resizeGesture(binding.resizeKey(), source, "press", resizeAim(aim), localRay = false) in setOf("armed", "preview")
        }
        if (!liveSummonBinding(binding) || binding.group != WindowGroupPresentation.Unowned ||
            binding.input?.hasPressedButtons() != false) return false
        val move = binding.move ?: return false
        if (!move.beginGrab(-source.id, aim)) return false
        windowGrab = WindowGrab(binding, move, GrabHand(source, aim))
        event("window_grab_started", binding.entity.id)
        wake()
        return true
    }

    private fun cancelWindowGrab() {
        val grab = windowGrab ?: return
        windowGrab = null
        grab.move.sampleGrab(null)
        resizeGrips.clear()
        wake()
    }

    private fun sampleWindowGrip(source: TwoHandWindowResize.Source, aim: Pose?, down: Boolean) {
        val grab = windowGrab
        if (grab != null) {
            val side = when (source) {
                grab.first.source -> grab.first
                grab.second?.source -> grab.second
                else -> null
            } ?: return
            if (aim == null) {
                cancelWindowGrab()
                return
            }
            if (!down) {
                if (grab.second == null) grab.move.releaseGrab(aim)
                windowGrab = null
                resizeGrips.clear()
                wake()
                return
            }
            side.aim = aim
            if (grab.second == null) grab.move.sampleGrab(aim)
            return
        }
        val binding = resizeBinding ?: return
        if (!twoHandResize.holds(source)) return
        val action = when {
            aim == null -> "lost"
            !down -> "release"
            else -> "move"
        }
        resizeGesture(binding.resizeKey(), source, action, aim?.let(::resizeAim), localRay = false)
        if (action == "release") resizeGrips.clear()
    }

    private fun continueWindowGrab() {
        val grab = windowGrab ?: return
        if (grab.move.phase != null) return
        windowGrab = null
        val second = grab.second
        if (second == null || !grab.move.grabAccepted()) {
            resizeGrips.clear()
            return
        }
        val key = grab.binding.resizeKey()
        val first = resizeGesture(key, grab.first.source, "press", resizeAim(grab.first.aim),
            localRay = false, capturedByGrip = true)
        val paired = first == "armed" &&
            resizeGesture(key, second.source, "press", resizeAim(second.aim),
                localRay = false, capturedByGrip = true) == "preview"
        if (paired) event("window_grab_resizing", grab.binding.entity.id)
        else endTwoHandResize("cancelled", "grab_handoff")
    }

    internal fun wantsResizeHands(): Boolean = bindings.values.any {
        it.role == "windows" && it.attached && it.groupVisible && !it.retire && !it.destroy
    }

    internal fun sampleResizeHands(sdkScene: Scene, pair: WristHandTracking.Pair) {
        if (runtimeScene !== sdkScene || closed || NativeSessionHost.isLayoutEditing()) {
            cancelPhysicalResize()
            return
        }
        val hands = listOf(TwoHandWindowResize.Side.LEFT to pair.left, TwoHandWindowResize.Side.RIGHT to pair.right)
        val tracked = hands.associate { (side, hand) ->
            TwoHandWindowResize.Source(side, TwoHandWindowResize.Input.HAND, side.ordinal.toLong() + 1) to hand
        }
        if (BuildConfig.DEBUG) for ((source, hand) in tracked) {
            val sample = ResizeHandState(hand != null, hand?.aim != null, hand?.gripping == true, hand?.pinching == true)
            if (resizeHandStates.put(source.side, sample) != sample) {
                resizeTrace("resize_hand_state", source = source, details = JSONObject()
                    .put("tracked", sample.tracked).put("aim", sample.aim)
                    .put("gripping", sample.grip).put("primary_pinch", sample.pinch))
            }
        }
        for ((source, hand) in tracked.entries.sortedBy { it.value?.aim != null }) {
            sampleWindowGrip(source, hand?.aim, hand?.gripping == true)
        }
        continueWindowGrab()
        for ((source, hand) in tracked) {
            val aim = hand?.aim
            if (hand == null || aim == null) {
                neutralResizeHands.remove(source.side)
                continue
            }
            if (!hand.gripping) {
                neutralResizeHands.add(source.side)
                continue
            }
            if (!neutralResizeHands.remove(source.side) || twoHandResize.holds(source)) continue
            if (hand.pinching) {
                resizeTrace("resize_press_rejected", source = source, reason = "primary_pinch")
                continue
            }
            val hit = sdkScene.lineSegmentIntersect(aim.t, aim * Vector3(0f, 0f, 8f))?.entity?.id
            val binding = hit?.let { entity -> bindings.values.singleOrNull {
                it.hitsWindow(entity) && liveSummonBinding(it)
            } }
            resizeTrace("resize_hand_ray", binding, source, if (hit == null) "ray_miss" else if (binding == null) "hit_other_surface" else "window_hit")
            if (binding == null) continue
            pressWindowGrip(binding, source, aim)
        }
    }

    internal fun cancelPhysicalResize() {
        cancelWindowGrab()
        neutralResizeHands.clear()
        if (resizeHandStates.isNotEmpty()) {
            resizeTrace("resize_hand_sampling_stopped")
            resizeHandStates.clear()
        }
        if (resizeBinding == null) return
        if (resizeGrips.isNotEmpty() || TwoHandWindowResize.Side.entries.any { side ->
                twoHandResize.holds(TwoHandWindowResize.Source(side, TwoHandWindowResize.Input.HAND, side.ordinal.toLong() + 1))
            }) endTwoHandResize("cancelled", "physical_sampling_stopped")
    }

    private val resizeGripFrame = object : Runnable {
        override fun run() {
            val binding = windowGrab?.binding ?: resizeBinding ?: return
            if (!canUseSdk(binding) || NativeSessionHost.isLayoutEditing() || !binding.groupVisible) {
                cancelWindowGrab()
                endTwoHandResize("cancelled", "target_unavailable")
                return
            }
            val samples = resizeGrips.map { grip -> grip to sampleResizeGrip(binding.sdkScene, grip) }
            for ((grip, sample) in samples.sortedBy { it.second != null }) {
                sampleWindowGrip(grip.source, sample?.second, sample?.first?.isDown(grip.button) == true)
            }
            continueWindowGrab()
            if (resizeGrips.isNotEmpty()) ui.postDelayed(this, 16L)
        }
    }

    private fun resizeRay(ray: TwoHandWindowResize.Ray, pose: Pose, local: Boolean): TwoHandWindowResize.Ray {
        if (!local) return ray
        val origin = pose * ray.origin
        return TwoHandWindowResize.Ray(origin, pose * (ray.origin + ray.direction) - origin)
    }

    private fun tickResizeSelection(snapshots: Map<Long, JSONObject>, now: Long) {
        val selection = resizeSelection ?: return
        val binding = bindings.values.firstOrNull { it.role == "windows" && it.resizeKey() == selection.key }
        val state = snapshots[selection.key.runtime]?.optJSONObject("runtime")
        val reason = when {
            now >= selection.deadline -> "waiting_timeout"
            state == null || !state.optBoolean("activity_visible") || state.optString("xr_state") != "FOCUSED" -> "focus_lost"
            NativeSessionHost.isLayoutEditing() -> "layout_editing"
            binding == null || binding.retire || binding.destroy || !binding.attached || !binding.groupVisible ||
                binding.group != WindowGroupPresentation.Unowned || !canUseSdk(binding) -> "target_unavailable"
            state.getJSONObject("render").optLong("theme_revision", -1) != selection.revision -> "controls_changed"
            else -> null
        }
        if (reason != null) endTwoHandResize("cancelled", reason)
    }

    private fun tickTwoHandResize(snapshots: Map<Long, JSONObject>, now: Long) {
        var binding = resizeBinding ?: return
        val ticket = resizeTicket ?: return
        val state = snapshots[binding.handle]?.optJSONObject("runtime")
        if (!NativeSessionHost.windowOperationCurrent(ticket) || state == null || (!binding.retire && !binding.groupVisible)) {
            endTwoHandResize("cancelled", "operation_invalidated")
            return
        }
        val commit = resizeCommit ?: return
        val body = resizeWindow(state, binding)
        if (body == null || commit.expired(now)) {
            endTwoHandResize("cancelled", if (body == null) "window_gone" else "commit_timeout")
            return
        }
        if (binding.retire) {
            val old = binding
            val replacement = bindings.values.singleOrNull { candidate ->
                candidate !== old && candidate.role == "windows" && !candidate.retire && !candidate.destroy &&
                    candidate.attached && candidate.listener != null && candidate.groupVisible &&
                    old.resizeKey().sameWindow(candidate.resizeKey()) && canUseSdk(candidate)
            } ?: return
            val plans = state.getJSONArray("panels")
            if ((0 until plans.length()).none {
                    val plan = plans.getJSONObject(it)
                    sameKey(plan.getJSONObject("target"), replacement.key) &&
                        plan.optString("action") == "create" && plan.optBoolean("applied") && plan.isNull("error")
                }) return
            val oldReleased = retired.any {
                it.optString("runtime") == old.handle.toString() && sameKey(it.getJSONObject("target"), old.key) &&
                    it.optBoolean("sdk_binding_released") && it.optBoolean("sdk_disposed") && !it.optBoolean("disposal_failed")
            }
            if (!oldReleased) return
            if (!commit.followReplacement(replacement.resizeKey(), true)) {
                endTwoHandResize("cancelled", "replacement_rejected")
                return
            }
            binding = replacement
            resizeBinding = replacement
            resizeCurrentKey = replacement.resizeKey()
        }
        when (val step = commit.observe(now, binding.resizeKey(), body, resizeRenderTarget(state, binding))) {
            TwoHandResizeCommit.Step.Wait -> Unit
            TwoHandResizeCommit.Step.Cancel -> endTwoHandResize("cancelled",
                if (body.optJSONObject("resize")?.optString("phase") == "timed_out") "wayland_timeout" else "resize_receipt_rejected")
            is TwoHandResizeCommit.Step.SetGeometry -> {
                val request = NativeSessionHost.submitPhysicalTwoHandResize(ticket, binding.key, step.size)
                if (request == null) endTwoHandResize("rejected", "physical_resize_rejected") else commit.geometrySubmitted(request)
            }
            TwoHandResizeCommit.Step.Complete -> endTwoHandResize("completed")
        }
    }

    private fun clearResizeFrame() {
        resizeFrame?.let { frame -> runCatching { resizeBinding?.scope?.destroyEntity(frame) } }
        resizeFrame = null
    }

    private fun endTwoHandResize(status: String, reason: String = status, source: TwoHandWindowResize.Source? = null): String {
        val binding = resizeBinding ?: resizeSelection?.let { selection ->
            bindings.values.firstOrNull { it.role == "windows" && it.resizeKey() == selection.key }
        }
        val active = resizeBinding != null || resizeSelection != null
        clearResizeFrame()
        resizeGrips.clear()
        ui.removeCallbacks(resizeGripFrame)
        resizeTicket?.let(NativeSessionHost::finishWindowOperation)
        resizeTicket = null
        resizeCommit = null
        resizeBinding = null
        resizeSelection = null
        twoHandResize.cancel()
        resizeStatus = status
        resizeEndReason = reason
        if (active) {
            resizeTrace("resize_end", binding, source, reason)
            wake()
        }
        return status
    }

    private fun publishCurrent(current: Binding) {
        val scope = current.scope ?: return
        if (scope.lease.createCommand == null) return
        if (current.retire || current.destroy || closed || current.sdkDisposed || !scope.open()) {
            beginRetirement(current)
            return
        }
        if (!current.attached || current.surface?.isValid != true ||
            current.sceneObject?.handle?.let { it != 0L } != true || current.listener == null) {
            return
        }
        if (!current.evidenceCurrent) {
            current.evidenceCurrent = NativeSessionHost.sdkEvidence(scope.lease, "current") == NativeBridge.ACCEPTED
        }
    }
    private fun surfaceReady(current: Binding, surface: Surface) {
        val entity = current.entity.id
        if (bindings[current.allocation] !== current || runtimeScene !== current.sdkScene) return
        if (closed || current.destroy || !surface.isValid) return
        if (current.attached) {
            if (current.surface === surface) { event("surface_duplicate", entity); return }
            current.replacement = surface; beginRetirement(current)
            if (current.role == "windows") current.destroy = true
        } else {
            current.surface = surface
            val code = attach(current, surface)
            current.attached = code == NativeBridge.ACCEPTED
            current.everAttached = current.everAttached || current.attached
            event("attach_$code", entity)
        }
    }
    private fun attach(current: Binding, surface: Surface): Int = if (current.role == "windows")
        NativeBridge.nativeAttachWindowSurface(current.handle, current.key.getString("session").toLong(), current.key.getString("window").toLong(),
            current.key.getString("scene").toLong(), current.key.getString("generation").toLong(), surface,
            current.surfaceSize.width, current.surfaceSize.height)
        else NativeBridge.nativeAttachSurface(current.handle, 1, 1, current.key.getString("scene").toLong(),
            current.key.getString("generation").toLong(), surface, current.surfaceSize.width, current.surfaceSize.height)
    private fun objectReady(current: Binding, obj: SceneObject) {
        val entity = current.entity.id
        if (bindings[current.allocation] !== current || runtimeScene !== current.sdkScene) return
        if (current.scope != null && current.sceneObject != null && current.sceneObject !== obj) {
            current.scope.failed();beginRetirement(current);current.destroy=true
            return
        }
        if (current.listener == null && !closed && !current.destroy) {
            current.sceneObject = obj
            if (current.role == "windows") {
                current.grip = PanelGrip(current.entity, { runCatching { current.sdkScene.getViewerPose().t }.getOrNull() },
                    { current.editing && !current.retire && !closed && bindings[current.allocation] === current && canUseSdk(current) },
                    depthScale = ViewerPanelPlacement.DepthScale.WINDOW,
                    accepts = { PanelPoseCodec.fromSdk(it) != null },
                    finished = { pose ->
                        if (current.editing && !current.retire && !closed && canUseSdk(current)) {
                            current.queuedPose = PanelPoseCodec.fromSdk(pose ?: getAbsoluteTransform(current.entity))
                            wake()
                        }
                    })
            }
            current.input = InputAdapter(current.key, current.scope,
                resizeGrip = { source, button -> beginResizeGrip(current, source, button) },
                resizeTrackingLost = { source ->
                    val hold = resizeGrips.singleOrNull { it.entity.id == source.id }
                    if (hold != null && (resizeBinding === current || windowGrab?.binding === current))
                        sampleWindowGrip(hold.source, null, false)
                },
            ) { source,changed,state ->
                if(current.editing && !current.retire && bindings[current.allocation]===current) {
                    val pressed = changed and state and PanelGrip.SQUEEZE
                    if (Integer.bitCount(pressed) == 1) current.grip?.begin(source, pressed)
                    if(state==0) current.grabSources.remove(source.id)
                    else if(current.grabSources.size<8 || source.id in current.grabSources) current.grabSources[source.id]=source to state
                }
            }
            if (current.role == "windows") current.input?.summonInput = { source, changed, state, input, hit ->
                val intent = NativeSessionHost.summonInputIntent()
                if (intent == null) false else {
                    val decision = summonInput.applicationInput(source, changed, state, intent, captureSummon(input, intent).takeIf { hit })
                    decision.action?.let { action -> ui.post { handleSummon(action, intent) } }
                    decision.consumeSecondary
                }
            }
            if (current.anchorDeferred) current.input?.setSuppressed(true)
            current.listener = obj.addInputListener(current.scope?.listener(checkNotNull(current.input)) ?: checkNotNull(current.input))
            listeners++; event("listener_added", entity)
        }
    }
    private fun cancelGrab(current: Binding) {
        if (!canUseSdk(current)) { current.grip?.dispose(); current.grabSources.clear(); return }
        current.grip?.cancel()
        val sdk=current.sdkScene
        current.grabSources.values.toList().forEach { (source,state) -> sdk.onNoIntersectionInput(source,state,0) }
        sdk.resolveInput();current.grabSources.clear()
    }
    internal fun windowVisible(key: InputWindowKey): Boolean = bindings.values.any {
        it.role == "windows" && it.attached && !it.retire && !it.destroy && !it.anchorDeferred &&
            it.groupVisible && WindowGroupWire.key(it.handle, it.key) == key && canUseSdk(it) && when (val group = it.group) {
                WindowGroupPresentation.Unowned -> true
                WindowGroupPresentation.Pending -> false
                is WindowGroupPresentation.Owned -> group.phase == "stable" && group.geometryApplied
            }
    }

    private fun canUseSdk(current: Binding): Boolean = runtimeScene === current.sdkScene && current.scope?.sceneLive() != false
    private fun closeControls(current:Binding) {
        current.controls?.let {controls ->
            controls.close()
            // close自体が捕捉したSDK失敗も、成功receiptから取り除く。
            if(controls.metadata().optLong("failures")!=0L) {current.disposalFailed=true;current.scope?.failed()}
        };current.controls=null
    }
    private fun disposeSdk(current: Binding):Boolean {
        current.groupAckRequest?.let(NativeSessionHost::forgetWindowGroupGeometry);current.groupAckRequest=null;current.groupAckFor=null
        if(current.sdkDisposed) return !current.disposalFailed
        if (current.scope?.sceneLive() == false) {
            // This Scene's DataModel is already unavailable. Keep the identity
            // pending; accessing its SDK objects now could hit a reused ID.
            if (!current.disposalFailed) event("sdk_scene_closed_before_disposal",current.entity.id)
            current.disposalFailed=true;current.scope.failed()
            return false
        }
        // A menu owns a separate operation and may need another tick to finish native cleanup.
        // Keep its controller and the binding before marking the remaining SDK disposal complete.
        try {current.menu?.close();current.menu=null}
        catch(failure:Exception) {event("menu_cleanup_pending_${failure.javaClass.simpleName}",current.entity.id);return false}
        current.sdkDisposed=true
        fun dispose(action:()->Unit) {runCatching(action).onFailure {current.disposalFailed=true;current.scope?.failed();event("sdk_dispose_failure_${it.javaClass.simpleName}",current.entity.id)}}
        dispose {current.move?.close()};current.move=null
        dispose {current.candidate?.let(candidatePanels::close)};current.candidate=null
        dispose {current.metrics?.close()};current.metrics=null
        dispose {current.modeBadge?.close()};current.modeBadge=null
        dispose {closeControls(current)}
        dispose {cancelGrab(current)}
        current.poseRequest?.let {NativeSessionHost.forgetPose(it)}
        dispose {current.input?.close()}; current.input = null
        current.listener?.let { token ->
            dispose {current.sceneObject?.removeInputListener(token)}
            listeners--; event("listener_removed",current.entity.id)
        }
        current.listener = null; current.sceneObject = null; current.surface = null; current.replacement = null
        current.visual?.let { visual ->
            visuals.remove(SceneEntity(current.sdkScene,visual.id));callbackOwners.remove(SceneEntity(current.sdkScene,visual.id))
            dispose { current.scope?.destroyEntity(visual) ?: visual.destroy() }
        }; current.visual=null
        callbackOwners.remove(SceneEntity(current.sdkScene,current.entity.id))
        dispose {current.scope?.destroyEntity(current.entity) ?: current.entity.destroy()}
        destroyed++; event("entity_destroyed", current.entity.id)
        if (!current.disposalFailed) current.scope?.auxiliaryDisposed()
        return !current.disposalFailed
    }
    fun scrollMouse(hit: HitInfo, source: Entity, x: Double, y: Double) {
        val entity = hit.entity ?: return
        val binding = bindings.values.firstOrNull { it.entity.id == entity.id }
        if (binding == null) {
            val sceneObject = runCatching { objects?.getSceneObject(entity)?.getNow(null) }.getOrNull()
            sceneObject?.onPointerEvent(
                hit, PointerEventType.Move.id, source, Vector2((x / 48).toFloat(), (-y / 48).toFloat()),
                SemanticType.Scroll.id,
            )
            return
        }
        val target = NativeSessionHost.inputTarget(binding.key.toString(), binding.handle) ?: return
        val uv = listOf(hit.textureCoordinate.x.toDouble(), hit.textureCoordinate.y.toDouble())
        if (uv.any { !it.isFinite() || kotlin.math.abs(it) > 16 }) return
        if (NativeSessionHost.sendPointer(target, source.id, uv, JSONObject().put("type", "scroll")
            .put("delta", JSONArray(listOf(x, y))).put("stop", JSONArray(listOf(false, false))))
        ) {
            NativeSessionHost.sendPointer(target, source.id, uv, JSONObject().put("type", "scroll")
                .put("delta", JSONArray(listOf(0, 0))).put("stop", JSONArray(listOf(x != 0.0, y != 0.0))))
        }
    }

    private fun destroy(current: Binding) {
        val elapsed = SystemClock.elapsedRealtime()
        val started = current.retirementStartedMs ?: elapsed.also { current.retirementStartedMs = it }
        if (elapsed - started >= 1500) {
            val blockers = current.scope?.lease?.let(evidence::retirementBlockers).orEmpty()
            if (blockers != current.lastRetirementBlockers) {
                current.lastRetirementBlockers = blockers
                event("retirement_wait_${blockers.joinToString("_")}", current.entity.id)
            }
        }
        if(!disposeSdk(current)) return
        val scope = current.scope
        if (scope != null) {
            // No accepted attach means no SDK->native Surface transfer was
            // admitted; native still verifies its exact renderer fence.
            if (!current.everAttached) scope.rendererDetached()
            if (!scope.readyToRelease()) return
            val released = if (scope.lease.createCommand != null) NativeSessionHost.sdkEvidence(scope.lease,"retired")
                else NativeSessionHost.sdkBinding(current.ownerKey,current.handle,false)
            if (released != NativeBridge.ACCEPTED) {
                if (current.nativeReleaseCode != released) event("native_retirement_$released", current.entity.id)
                current.nativeReleaseCode = released
                return
            }
            scope.nativeReleased()
        } else {
            val code=NativeSessionHost.sdkBinding(current.ownerKey,current.handle,false)
            if(code!=NativeBridge.ACCEPTED) return
        }
        bindings.remove(current.allocation)
        if(retired.size==32) retired.removeFirst()
        retired.addLast(JSONObject().put("runtime",current.handle.toString()).put("target",JSONObject(current.ownerKey.toString()))
            .put("entity",current.entity.id.toString()).put("sdk_binding_released",true).put("sdk_disposed",true).put("disposal_failed",false))
        current.destroyCommand?.let { NativeSessionHost.ackPanel(it, current.handle) }
    }
    private fun sameKey(a: JSONObject, b: JSONObject): Boolean = listOf("session", "window", "scene", "generation").all { a.optString(it) == b.optString(it) }
    private val poll: Runnable = object : Runnable {
        override fun run() {
            if (snapshotInFlight || closed && bindings.isEmpty() && cancelledReservations.isEmpty()) return
            val handle = NativeSessionHost.currentHandle()
            val sampledScene = scene
            val handles = (bindings.values.map { it.handle } + handle + NativeSessionHost.otherWorkspaceRuntimes()).filter { it > 0 }.distinct()
            val displayedCandidates = bindings.values.mapNotNull { binding ->
                binding.candidate?.frame?.value?.let { binding.handle to it.revision }
            }.toMap()
            snapshotInFlight = true
            // The host worker can be waiting for SDK retirement. Snapshot reads must
            // run independently so that the UI can continue retiring SDK leases.
            snapshotWorker.execute {
                val result = runCatching {
                    var readNs = 0L
                    var parseNs = 0L
                    val snapshots = handles.associateWith {
                        val beforeRead = SystemClock.elapsedRealtimeNanos()
                        val bytes = NativeBridge.nativeUiSnapshot(it, true)
                        val beforeParse = SystemClock.elapsedRealtimeNanos()
                        val snapshot = JSONObject(bytes)
                        readNs += beforeParse - beforeRead
                        parseNs += SystemClock.elapsedRealtimeNanos() - beforeParse
                        snapshot
                    }
                    val candidates = snapshots.mapNotNull { (runtime, snapshot) ->
                        val placement = snapshot.optJSONObject("runtime")?.optJSONObject("candidate_overflow")
                            ?: return@mapNotNull null
                        val revision = placement.optString("revision").toLongOrNull() ?: return@mapNotNull null
                        if (displayedCandidates[runtime] == revision) return@mapNotNull null
                        ImeCandidateOverflowPanels.load(runtime, placement, revision)?.let { runtime to it }
                    }.toMap()
                    PanelPoll(snapshots, candidates, readNs, parseNs, SystemClock.elapsedRealtimeNanos())
                }
                ui.post {
                    snapshotInFlight = false
                    try {
                        if (sampledScene == scene && handle == NativeSessionHost.currentHandle()) {
                            val batch = result.getOrThrow()
                            val startApply = SystemClock.elapsedRealtimeNanos()
                            snapshotSamples++
                            snapshotReadMaxNs = maxOf(snapshotReadMaxNs, batch.readNs)
                            snapshotParseMaxNs = maxOf(snapshotParseMaxNs, batch.parseNs)
                            snapshotQueueMaxNs = maxOf(snapshotQueueMaxNs, startApply - batch.finishedNs)
                            tick(handle, batch)
                            pollApplyMaxNs = maxOf(pollApplyMaxNs, SystemClock.elapsedRealtimeNanos() - startApply)
                        }
                    } catch (failure: Exception) {
                        event("adapter_failure_${failure.javaClass.simpleName}")
                    } finally {
                        ui.removeCallbacks(this)
                        if (!closed || bindings.isNotEmpty() || cancelledReservations.isNotEmpty()) {
                            val active = resizeTicket != null || summonOperation != null || cancelledReservations.isNotEmpty() || mousepadAnchor?.needsPolling == true ||
                                bindings.values.any { it.retire || it.destroy || !it.attached || it.anchorDeferred ||
                                    it.editing || it.wasGrabbed || it.poseRequest != null || it.move?.phase != null ||
                                    it.menu?.phase != null || (it.group as? WindowGroupPresentation.Owned)?.phase in
                                        setOf("animating", "settling") }
                            ui.postDelayed(this, when { changedDuringRead -> 0L; active -> 32L; else -> 1000L })
                            changedDuringRead = false
                        }
                    }
                }
            }
        }
    }

    private fun tick(handle: Long, batch: PanelPoll) {
        val snapshots = batch.snapshots
        val now = SystemClock.elapsedRealtime()
        tickResizeSelection(snapshots, now)
        tickTwoHandResize(snapshots, now)
        if (!closed) summonSnapshots = snapshots.mapNotNull { (runtime, value) ->
            value.optJSONObject("runtime")?.let { runtime to it }
        }.toMap()
        for ((lease,scope) in cancelledReservations.toList()) {
            val target = JSONObject().put("session",lease.session.toString()).put("window",lease.window.toString())
                .put("scene",lease.scene.toString()).put("generation",lease.generation.toString())
            if (scope.readyToRelease() && (if (lease.createCommand != null) NativeSessionHost.sdkEvidence(lease,"retired")
                    else NativeSessionHost.sdkBinding(target,lease.runtime,false)) == NativeBridge.ACCEPTED) {
                scope.nativeReleased();cancelledReservations.remove(lease)
            }
        }
        val host = snapshots[handle]?.optJSONObject("runtime")
        if (host != null && !closed) {
            NativeSessionHost.applyLauncherPlacement(handle, host)
            NativeSessionHost.publishWorkingSetWindows(summonSnapshots.flatMap { (runtime, state) ->
                val source = if (state.optJSONObject("transport")?.optString("profile_id") == LinuxConnectionProfile.ID) "Ubuntu" else "Termux"
                val panels = state.optJSONArray("panels") ?: return@flatMap emptyList()
                (0 until panels.length()).mapNotNull { index ->
                    val plan = panels.getJSONObject(index)
                    if (plan.optString("action") != "create" || !plan.optBoolean("applied") || !plan.isNull("error")) return@mapNotNull null
                    val key = WorkingWindow.from(runtime, plan.getJSONObject("target"))
                    WorkingWindowRow(key, "$source · 窓 ${key.window}")
                }
            })
        }
        if(host!=null && !closed && scene>0 && host.optString("scene")==scene.toString()) applyBackground(handle,host)
        if (host != null && !closed && scene > 0 && host.optString("scene") == scene.toString()) {
            val target = host.optJSONObject("anchor_placement_target")?.optJSONObject("target")
            val actual = target?.let { key ->
                bindings.values.singleOrNull { binding ->
                    binding.handle == handle && binding.role == "windows" && !binding.retire &&
                        !binding.destroy && sameKey(binding.key, key) && canUseSdk(binding)
                }?.let { PanelPoseCodec.fromSdk(getAbsoluteTransform(it.entity)) }
            }
            mousepadAnchor?.tick(handle, host, actual)
        }
        val anchorTarget = host?.optJSONObject("anchor_preparing_target")?.optJSONObject("target")
        val plans = host?.optJSONArray("panels")?.let { values -> (0 until values.length()).map { values.getJSONObject(it) } } ?: emptyList()
        val windows = host?.optJSONObject("render")?.optString("mode") == "windows"
        val diagnosticRequested = BuildHooks.requiresDiagnosticSurface()
        for (current in bindings.values.toList()) {
            val state = snapshots[current.handle]?.optJSONObject("runtime")
            val ownPlans = if (current.handle == handle) plans else state?.optJSONArray("panels")?.let { a ->
                List(a.length()) { a.getJSONObject(it) }
            }.orEmpty()
            val plan = ownPlans.firstOrNull { sameKey(it.getJSONObject("target"), current.key) }
            val app = state?.optJSONObject("app")
            val logicalWindow = if (current.role == "windows" && app != null && app.optString("session") == current.key.optString("session")) {
                app.optJSONArray("windows")?.let { rows ->
                    (0 until rows.length()).asSequence().map(rows::getJSONObject)
                        .firstOrNull { it.optString("window") == current.key.optString("window") }
                }
            } else null
            if (current.role == "windows" && !closed && state?.optString("state") == "Ready" &&
                state.optString("scene") == scene.toString() && current.sdkScene === runtimeScene &&
                app?.optString("session") == current.key.optString("session") &&
                logicalWindow?.optString("life") != "Mapped") {
                val prior = motionWindows.remove(current.motionKey())
                if (prior != null && state.optString("xr_state") == "FOCUSED" && current.groupVisible && !current.hidden) {
                    windowMotion(false, prior) { motionImage(current, false) }
                }
            }
            if (state?.optString("state") in setOf("Stopping","Stopped","Failed") ||
                current.role == "diagnostic" && (windows || !diagnosticRequested) ||
                current.role == "windows" && (plan == null || plan.getString("action") == "destroy" || !plan.isNull("error"))) {
                beginRetirement(current); current.destroy = true
            }
            if (current.scope != null && (!current.scope.open() || current.surface?.isValid == false || current.sceneObject?.handle == 0L)) {
                beginRetirement(current); current.destroy = true
            }
            if (current.role == "windows" && plan?.optString("action") == "destroy") current.destroyCommand = plan
            val snapshot = snapshots[current.handle] ?: continue
            if (snapshot.getInt("code") == NativeBridge.STALE) {
                beginRetirement(current)
                if (current.scope != null) current.scope.failed()
                destroy(current)
            }
            else {
                val render = snapshot.getJSONObject("runtime").getJSONObject("render")
                if(current.role=="windows" && !current.retire) {
                    val state=snapshot.getJSONObject("runtime")
                    val reveal = current.anchorDeferred &&
                        mousepadAnchor?.awaitingPlacement(AnchorWindow.from(current.handle, current.key)) == false
                    if (reveal) current.anchorDeferred = false
                    val workingVisible = NativeSessionHost.workingWindowVisible(current.handle, current.key)
                    if (!workingVisible && current.groupVisible) {
                        current.move?.cancelForGroup()
                        current.menu?.cancelForGroup(state)
                        cancelGrab(current)
                    }
                    val grouped=applyGroup(current,state)
                    if (reveal && current.groupVisible) {
                        if (!grouped) current.input?.setSuppressed(false)
                        event("anchor_visibility_released", current.entity.id)
                    }
                    if(plan?.optBoolean("applied")==true) {
                        if(!grouped) {
                            if (!current.anchorDeferred && workingVisible) tickMove(current,state)
                            if(current.move?.blocksPose()!=true) {applyPose(current,state);applyPhysical(current,state)}
                        }
                        if (!current.anchorDeferred) applyControls(current,state)
                        if(grouped) acknowledgeGroup(current,state)
                        if (logicalWindow?.optString("life") == "Mapped") observeWindowMotion(current, state, logicalWindow)
                    }
                }
                publishCurrent(current)
                if (current.role == "windows" && !current.retire && plan != null && !plan.getBoolean("applied")) {
                    val targets = render.getJSONArray("targets")
                    if (current.listener != null && (0 until targets.length()).any {
                        val frame=targets.getJSONObject(it)
                        sameKey(frame.getJSONObject("key"), current.key) && frame.getLong("frames") > 0 &&
                            (current.scope?.lease?.createCommand == null || current.evidenceCurrent && frame.optString("role")=="windows" &&
                                !frame.isNull("content_frame") && !frame.optBoolean("presentation_paused") && !render.optBoolean("paused"))
                    })
                        NativeSessionHost.ackPanel(plan, current.handle)
                }
                val detached = render.getJSONArray("sdk_detached")
                val acknowledged = (0 until detached.length()).any { sameKey(detached.getJSONObject(it), current.key) }
                val shutdown=snapshot.getJSONObject("runtime").getJSONObject("shutdown")
                val pending=shutdown.getJSONArray("pending_owners")
                // owner全体の終了では個別detachのqueueを処理しない。thread終了のackと
                // 全native参照の回収を照合した場合も、SDK側を解放できる。単なる空targetでは不十分。
                val ownerReleased=shutdown.getBoolean("requested") &&
                    (0 until pending.length()).none {pending.getString(it)=="render"} &&
                    render.getInt("workers")==0 && render.getInt("contexts")==0 && render.getJSONArray("targets").length()==0
                if (current.attached && (ownerReleased || acknowledged &&
                        NativeSessionHost.observeSurfaceDetach(current.key, current.handle) == NativeBridge.ACCEPTED)) {
                    current.attached = false; current.scope?.rendererDetached(); event("surface_detached", current.entity.id)
                    if (!current.retire) { beginRetirement(current); current.destroy = true }
                }
                if (current.retire) {
                    beginRetirement(current)
                    if (current.role == "windows" && !current.hidden && !current.sdkDisposed && canUseSdk(current)) {
                        cancelGrab(current)
                        current.entity.setComponent(Visible(false)); current.hidden = true
                        // IgnoreVisibleの入力面も、native Surface解放待ちに入る前に無効化する。
                        current.entity.setComponent(Hittable(MeshCollision.NoCollision))
                        current.visual?.setComponent(Visible(false))
                        NativeSessionHost.resetInputForRetiringTarget(current.ownerKey,current.handle)
                        event("window_hidden", current.entity.id)
                    }
                    if (current.attached && !current.detachSent) {
                        val code = NativeSessionHost.detachSurface(current.key, current.handle)
                        current.detachSent = code == NativeBridge.ACCEPTED
                        event("detach_$code", current.entity.id)
                    }
                    if (!current.attached) {
                        if (current.destroy || closed) destroy(current)
                        else {
                            val replacement = current.replacement
                            current.replacement = null; current.surface = null
                            current.key = key(); current.retire = false; current.detachSent = false
                            current.input?.updateTarget(current.key)
                            if (replacement != null) surfaceReady(current, replacement)
                        }
                    }
                } else if (!current.attached && current.surface != null) surfaceReady(current, current.surface!!)
            }
        }
        // 一度もEntityを作らなかった旧sceneのdestroyも、native参照が無ければackする。
        if (host != null) {
            val targets = host.getJSONObject("render").getJSONArray("targets")
            plans.filter { it.getString("action") == "destroy" && it.isNull("error") }.forEach { plan ->
                if (!plan.optBoolean("v3_evidence_required",false) && bindings.values.none { sameKey(it.key,plan.getJSONObject("target")) } && (0 until targets.length()).none { sameKey(targets.getJSONObject(it).getJSONObject("key"), plan.getJSONObject("target")) })
                    NativeSessionHost.ackPanel(plan, handle)
            }
        }
        val runtimes = (listOf(handle) + NativeSessionHost.otherWorkspaceRuntimes()).filter { it > 0 }.distinct()
        motionWindows.keys.retainAll { it.runtime in runtimes }
        for (runtime in runtimes) {
            val owner = snapshots[runtime]?.optJSONObject("runtime") ?: continue
            if (runtime != handle && !closed) NativeSessionHost.applyLauncherPlacement(runtime, owner)
            if (closed || scene <= 0 || owner.optString("state") != "Ready" || owner.optString("scene") != scene.toString() ||
                evidence.runtimeProgress(runtime).sealed) continue
            val ownerWindows = owner.optJSONObject("render")?.optString("mode") == "windows"
            if (ownerWindows && bindings.values.none { it.role == "diagnostic" && it.handle == runtime }) {
                val ownerPlans = owner.getJSONArray("panels")
                val desired = List(ownerPlans.length()) { ownerPlans.getJSONObject(it) }.filter {
                    it.getString("action") == "create" && it.isNull("error") && it.getJSONObject("target").optString("scene") == scene.toString()
                }
                for (plan in desired) {
                    if (bindings.size >= WindowBudget.MAX_WINDOWS) break
                    if (BuildHooks.holdPanelCreation(plan.getJSONObject("target").getString("window"))) continue
                    if (bindings.values.none { it.handle == runtime && sameKey(it.key,plan.getJSONObject("target")) }) {
                        val target=plan.getJSONObject("target")
                        val placements=owner.getJSONObject("workspace").getJSONArray("windows")
                        val placementWindow=(0 until placements.length()).map {placements.getJSONObject(it)}.firstOrNull {
                            it.optString("session")==target.optString("session") && it.optString("window")==target.optString("window") &&
                                !it.isNull("slot") && it.optInt("slot",-1)==plan.optInt("slot",-2)
                        } ?: continue
                        val initial = placementWindow.getJSONObject("placement")
                        val pose = initial.optJSONObject("pose") ?: continue
                        if (!PanelPoseCodec.valid(pose)) continue
                        val group = WindowGroupPresentation.select(runtime, target, owner.optJSONObject("window_groups"))
                        val deferAnchor = runtime == handle && anchorTarget != null && sameKey(target, anchorTarget) &&
                            mousepadAnchor?.awaitingPlacement(AnchorWindow.from(runtime, target)) == true
                        val arcPose = if (!deferAnchor && !placementWindow.optBoolean("restored_pose") &&
                            initial.isNull("pose_command") && group == WindowGroupPresentation.Unowned) {
                            initialDialogArc(runtime, owner, plan, pose)
                        } else null
                        create(runtime, plan, arcPose ?: pose, group, deferAnchor, owner.optJSONObject("app")?.optString("mode") == "foot")
                    }
                }
            } else if (runtime == handle && !windows && diagnosticRequested && bindings.isEmpty()) create(handle)
        }
        if (!closed) {
            syncCandidatePanels(batch)
            summonGroups = bindings.values.filter(::liveSummonBinding).mapNotNull { binding ->
                val group = binding.group as? WindowGroupPresentation.Owned ?: return@mapNotNull null
                val input = NativeSessionHost.inputTarget(binding.key.toString(), binding.handle) ?: return@mapNotNull null
                (binding.handle to input.identity) to SummonGroup(group.group, group.revision)
            }.toMap()
            observeSummon(now)
        }
        if (now - lastPublish >= 1000 && scene==NativeSessionHost.currentSceneEpoch()) { NativeSessionHost.publishAdapter(metrics()); lastPublish = now }
    }

    private fun syncCandidatePanels(batch: PanelPoll) {
        for (binding in bindings.values) {
            if (binding.role != "windows" || binding.retire || binding.destroy || !canUseSdk(binding)) continue
            val current = binding.candidate
            val runtime = batch.snapshots[binding.handle]?.optJSONObject("runtime")
            val placement = runtime?.optJSONObject("candidate_overflow")
            val target = placement?.optJSONObject("target")
            val scope = binding.scope
            if (scope != null && binding.attached && binding.groupVisible && !binding.anchorDeferred &&
                placement != null && target != null && sameKey(binding.key, target)
            ) {
                val revision = placement.optString("revision").toLongOrNull()
                if (current?.frame?.value?.revision == revision) continue
                val image = batch.candidates[binding.handle]
                if (image != null && image.revision == revision) {
                    binding.candidate = candidatePanels.show(
                        current, binding.sdkScene, binding.entity, scope, image, placement, binding.surfaceSize, binding.decoration,
                    )
                    continue
                }
            }
            if (current != null) {
                candidatePanels.close(current)
                binding.candidate = null
            }
        }
    }
    private fun initialDialogArc(handle: Long, runtime: JSONObject, plan: JSONObject, fallback: JSONObject): JSONObject? {
        if (runtime.optString("xr_state") != "FOCUSED") return null
        val windows = runtime.optJSONObject("app")?.optJSONArray("windows") ?: return null
        val target = plan.getJSONObject("target")
        val report = (0 until windows.length()).map { windows.getJSONObject(it) }
        val dialog = report.firstOrNull { it.optString("window") == target.getString("window") } ?: return null
        val parentId = dialog.optString("parent").takeIf { it.toLongOrNull()?.let { id -> id > 0 } == true }
        val eye = runCatching { runtimeScene?.getViewerPose()?.t }.getOrNull() ?: return null
        val parent = bindings.values.firstOrNull {
            it.handle == handle && it.key.optString("session") == target.getString("session")
                && it.key.optString("window") == parentId && !it.retire && !it.sdkDisposed && canUseSdk(it)
        }
        val parentWidth = report.firstOrNull { it.optString("window") == parentId }
            ?.optJSONObject("sizing")?.optJSONObject("physical_size_m")?.optDouble("width_m")
        val dialogWidth = dialog.optJSONObject("sizing")?.optJSONObject("physical_size_m")?.optDouble("width_m")
        val position = fallback.getJSONArray("position_m")
        val arc = if (parent != null && parentWidth != null && dialogWidth != null) {
            val center = getAbsoluteTransform(parent.entity).t
            val side = if (position.getDouble(0) < center.x.toDouble()) -1 else 1
            DialogArcPlacement.pose(eye, center, parentWidth, dialogWidth, side)
        } else null
        val pose = arc ?: DialogArcPlacement.facing(eye, position) ?: return null
        return pose.takeIf { NativeSessionHost.setInitialDialogPose(plan, parentId, it, handle) }
    }

    private fun liveSummonBinding(binding: Binding): Boolean =
        binding.role == "windows" && !binding.retire && !binding.destroy && !binding.hidden &&
            !binding.anchorDeferred && binding.groupVisible && binding.attached && canUseSdk(binding)

    private fun Binding.hitsWindow(id: Long): Boolean = entity.id == id || controls?.hasHitEntity(id) == true

    internal fun shortcutsBusy(): Boolean =
        closed || windowGrab != null || resizeBinding != null || summonOperation != null ||
            bindings.values.any { it.move?.blocksPose() == true || it.input?.hasPressedButtons() == true }

    internal fun shortcutTarget(aim: Pose): NativeSessionHost.InputTarget? {
        val sdk = runtimeScene ?: return null
        val entity = sdk.lineSegmentIntersect(aim.t, aim * Vector3(0f, 0f, 8f))?.entity?.id ?: return null
        val target = bindings.values.singleOrNull { it.hitsWindow(entity) && liveSummonBinding(it) } ?: return null
        return NativeSessionHost.inputTarget(target.key.toString(), target.handle)
    }

    internal fun shortcutFocusWindow(focus: NativeSessionHost.ShortcutFocus?, next: Boolean): Boolean {
        val windows = bindings.values.filter(::liveSummonBinding)
            .mapNotNull { NativeSessionHost.inputTarget(it.key.toString(), it.handle) }
            .sortedWith(compareBy({ it.runtime }, { it.identity }))
        if (windows.isEmpty()) return false
        val current = windows.indexOf(focus?.target)
        val index = if (current == -1) {
            if (next) 0 else windows.lastIndex
        } else Math.floorMod(current + if (next) 1 else -1, windows.size)
        val target = windows[index]
        return target != focus?.target && NativeSessionHost.focusShortcutWindow(target, focus)
    }

    internal fun shortcutSummon(target: NativeSessionHost.InputTarget?, returning: Boolean): String {
        val intent = NativeSessionHost.summonInputIntent(preserveFocus = true) ?: return "操作中"
        val action = if (returning) SummonChord.Action.Return else
            SummonChord.Action.Summon(captureSummon(target ?: return "窓を指してください", intent))
        dispatchSummon(action, intent, preserveFocus = true)
        return "配置変更要求"
    }

    private fun summonBinding(input: NativeSessionHost.InputTarget): Binding? {
        val key = JSONObject(input.target)
        return bindings.values.singleOrNull { it.handle == input.runtime && sameKey(it.key, key) && liveSummonBinding(it) }
    }

    private fun summonPoseJson(pose: WindowMotionPose): JSONObject =
        JSONObject().put("position_m", JSONArray(pose.p)).put("rotation_xyzw", JSONArray(pose.q))

    private fun captureSummon(input: NativeSessionHost.InputTarget, intent: Long) =
        SummonTarget(input, intent, summonGroups[input.runtime to input.identity])

    private fun summonGroupReport(runtime: Long, id: String): JSONObject? {
        val groups = summonSnapshots[runtime]?.optJSONObject("window_groups")?.optJSONArray("groups") ?: return null
        return (0 until groups.length()).map { groups.getJSONObject(it) }.singleOrNull { it.optString("id") == id }
    }

    private fun resetSummon() {
        Choreographer.getInstance().removeFrameCallback(summonFrame)
        summonInput.invalidate()
        summonIntent = null
        summoned = null
        settlingReturn = null
        summonGroups = emptyMap()
        summonSnapshots = emptyMap()
        val completed = summonOperation?.completed
        finishSummon()
        completed?.invoke("stale")
    }

    private fun finishSummon() {
        val operation = summonOperation ?: return
        NativeSessionHost.forgetPose(operation.request)
        NativeSessionHost.finishWindowOperation(operation.ticket)
        summonOperation = null
        wake()
    }

    private fun handleSummon(action: SummonChord.Action<SummonTarget>, intent: Long) {
        val sdk = runtimeScene ?: return
        if (closed || summonOperation != null ||
            !runCatching { RightTouchSummonInput.tracked(sdk) }.getOrDefault(false)) return
        dispatchSummon(action, intent)
    }

    internal fun debugSummonInput(key: InputWindowKey?, completed: (String) -> Unit) {
        if (!BuildConfig.DEBUG || closed || runtimeScene == null) {
            completed("not_ready")
            return
        }
        if (summonOperation != null) {
            completed("busy")
            return
        }
        val intent = NativeSessionHost.summonInputIntent()
        if (intent == null) {
            completed("not_ready")
            return
        }
        val target = key?.let {
            val binding = bindings.values.singleOrNull {
                it.handle == key.runtime && liveSummonBinding(it) && WindowGroupWire.key(it.handle, it.key) == key
            }
            val input = binding?.let { NativeSessionHost.inputTarget(it.key.toString(), it.handle) }
            if (input == null) {
                completed("stale")
                return
            }
            captureSummon(input, intent)
        }
        // Use a separate button state for this one-shot gesture.
        val buttons = SummonChord<SummonTarget>()
        val source = 1L
        buttons.sample(source, false, false, null)
        buttons.sample(source, true, false, target)
        val action = if (target == null) {
            val decision = buttons.sample(source, true, true, null)
            buttons.sample(source, false, true, null)
            buttons.sample(source, false, false, null)
            decision.action
        } else buttons.sample(source, false, false, null).action
        if (action == null) {
            completed("failure")
        } else {
            dispatchSummon(action, intent, completed)
        }
    }

    private fun dispatchSummon(
        action: SummonChord.Action<SummonTarget>,
        intent: Long,
        completed: ((String) -> Unit)? = null,
        preserveFocus: Boolean = false,
    ) {
        if (closed || NativeSessionHost.summonInputIntent(preserveFocus) != intent) {
            completed?.invoke("not_ready")
            return
        }
        if (summonOperation != null) {
            completed?.invoke("busy")
            return
        }
        if (settlingReturn != null) {
            reportSummonResult("restoration_pending", completed)
            return
        }
        val next = (action as? SummonChord.Action.Summon)?.target
        if (next != null && (next.intent != intent ||
                NativeSessionHost.inputTarget(next.input.target, next.input.runtime) != next.input ||
                summonBinding(next.input) == null ||
                captureSummon(next.input, intent).group != next.group)
        ) {
            completed?.invoke("stale")
            return
        }
        val previous = summoned?.takeIf { active ->
            summonBinding(active.input) != null && if (active.group != null) {
                summonGroupReport(active.input.runtime, active.group.id)?.optBoolean("summoned") == true
            } else summonSnapshots[active.input.runtime]?.let {
                WindowRecenterWire.summoned(it, JSONObject(active.input.target))
            } == true
        }
        summoned = previous
        if (next != null && previous?.input?.runtime == next.input.runtime &&
            (previous.input.identity == next.input.identity || previous.group != null && previous.group.id == next.group?.id)
        ) {
            completed?.invoke("already_summoned")
            return
        }
        if (previous != null) {
            startSummon(previous.input, previous.group, returning = true, next = next, completed = completed, preserveFocus = preserveFocus)
                ?.let { reportSummonResult(it, completed) }
        } else if (next != null) {
            startSummon(next.input, next.group, returning = false, completed = completed, preserveFocus = preserveFocus)
                ?.let { reportSummonResult(it, completed) }
        } else {
            completed?.invoke("nothing_to_return")
        }
    }

    private fun startSummon(
        input: NativeSessionHost.InputTarget,
        group: SummonGroup?,
        returning: Boolean,
        next: SummonTarget? = null,
        completed: ((String) -> Unit)? = null,
        preserveFocus: Boolean = false,
    ): String? {
        val current = summonBinding(input) ?: return "stale"
        if (preserveFocus && group != null) {
            val focused = NativeSessionHost.shortcutFocus()?.target
            if (focused?.runtime == input.runtime && summonGroups[focused.runtime to focused.identity]?.id == group.id) {
                return "busy"
            }
        }
        val state = summonSnapshots[input.runtime] ?: return "stale"
        val actual = WindowMotionPose.fromSdk(getAbsoluteTransform(current.entity)) ?: return "stale"
        val members = if (group != null) {
            val report = summonGroupReport(input.runtime, group.id) ?: return "stale"
            if (report.optString("revision") != group.revision || report.optString("phase") != "stable" ||
                !report.optBoolean("source_ready")) return "stale"
            val expected = report.getJSONArray("windows").length()
            bindings.values.filter { liveSummonBinding(it) && it.handle == input.runtime &&
                (it.group as? WindowGroupPresentation.Owned)?.let { owner ->
                    owner.group == group.id && owner.revision == group.revision && owner.geometryApplied
                } == true }
                .takeIf { it.size == expected && current in it } ?: return "stale"
        } else {
            if (current.group != WindowGroupPresentation.Unowned) return "stale"
            val baseline = WindowRecenterWire.read(state, current.key) ?: return "stale"
            if (!returning && (!WindowRecenterWire.applied(state, current.key, baseline.poseCommand, baseline.pose) ||
                !actual.near(baseline.pose))) return "stale"
            listOf(current)
        }
        val action = JSONObject().put("op", if (returning) "return" else "move")
        if (!returning) {
            val desired = chooseSummon(current, members, group) ?: return "no_clear_position"
            action.put("pose", summonPoseJson(desired))
        }
        val revision = state.getJSONObject("render").getLong("theme_revision")
        val ticket = NativeSessionHost.beginSummonPose(current.key, input.runtime, revision, preserveFocus) ?: return "busy"
        val request = NativeSessionHost.submitSummonPose(ticket, action, group?.json())
        if (request == null) {
            NativeSessionHost.finishWindowOperation(ticket)
            return "busy"
        }
        summonOperation = SummonOperation(input, ticket, request, returning, actual,
            SystemClock.elapsedRealtime() + 6000, group, next, completed)
        wake()
        return null
    }

    private fun chooseSummon(current: Binding, members: List<Binding>, group: SummonGroup?): WindowMotionPose? {
        val viewer = runtimeScene?.getViewerPose()?.let(WindowMotionPose::fromSdk) ?: return null
        val occupants = bindings.values.filter(::liveSummonBinding).associate { binding ->
            val pose = WindowMotionPose.fromSdk(getAbsoluteTransform(binding.entity))?.takeIf { it.valid(window = true) }
                ?: return null
            val owner = binding.group as? WindowGroupPresentation.Owned
            val size = if (owner == null) {
                WindowRecenterWire.read(summonSnapshots[binding.handle] ?: return null, binding.key)?.physical
                    ?: return null
            } else WindowPhysicalSize(owner.size.getDouble("width_m").toFloat(), owner.size.getDouble("height_m").toFloat())
            binding.allocation to WindowRecenterOccupant(binding.allocation.toString(), pose, size)
        }
        val moving = members.associateBy { WindowGroupWire.key(it.handle, it.key) }
        val movingAllocations = members.map { it.allocation }.toSet()
        val other = occupants.filterKeys { it !in movingAllocations }.values
        val reference = WindowGroupWire.key(current.handle, current.key)
        val home = SummonHome.capture(reference, group?.revision?.toLong(), moving.mapValues { occupants.getValue(it.value.allocation).pose })
            ?: return null
        val preferences = NativeSessionHost.summonPreferences.value
        val offsets = if (members.size > 1) listOf(.25, .45, .65, .85) else listOf(0.0, .12, -.12, .25, -.25)
        return offsets.asSequence()
            .mapNotNull { WindowRecenterPose.candidate(viewer, preferences.distance + it, preferences.heightOffset) }
            .firstOrNull { pose ->
                home.posesAt(pose)?.all { (key, target) ->
                    val candidate = occupants.getValue(moving.getValue(key).allocation).copy(pose = target)
                    other.none { WindowRecenterChoice.overlaps(candidate, it) }
                } == true
            }
    }

    private fun observeSummon(now: Long) {
        settlingReturn?.let { settling ->
            val state = summonSnapshots[settling.input.runtime]
            val key = JSONObject(settling.input.target)
            val binding = bindings.values.singleOrNull {
                it.handle == settling.input.runtime && sameKey(it.key, key) && !it.retire && !it.destroy && canUseSdk(it)
            }
            val group = settling.group?.let { summonGroupReport(settling.input.runtime, it.id) }
            val restored = when {
                binding == null -> true
                settling.group != null -> group == null || group.optString("phase") == "stable"
                state == null -> false
                WindowRecenterWire.summoned(state, binding.key) -> false
                else -> WindowRecenterWire.read(state, binding.key)?.let {
                    WindowRecenterWire.applied(state, binding.key, it.poseCommand, it.pose)
                } == true
            }
            if (restored) settlingReturn = null
        }
        val operation = summonOperation ?: return
        val input = operation.target
        val current = summonBinding(input)
        val state = summonSnapshots[input.runtime]
        val response = NativeSessionHost.poseCompletion(operation.request)
        // The completion is consumed once, while SDK geometry can arrive on a later frame.
        if (response == "ACCEPTED") operation.commandAccepted = true
        val key = JSONObject(input.target)
        val placement = state?.let { WindowRecenterWire.placement(it, key) }
        val temporary = state?.let { WindowRecenterWire.summoned(it, key) } == true
        val groups = state?.optJSONObject("window_groups")
        val completions = groups?.optJSONArray("completions")
        val groupFinished = operation.group?.let { group ->
            (0 until (completions?.length() ?: 0)).map { completions!!.getJSONObject(it) }.singleOrNull {
                it.optString("group") == group.id && it.optString("request") == operation.request
            }
        }
        if (operation.commandAccepted && groupFinished?.optBoolean("completed") == true && current != null) {
            val confirmed = operation.group?.let { group -> summonGroupReport(input.runtime, group.id) }
            if (operation.returning || confirmed?.optBoolean("summoned") == true) {
                finishSummonApplied(operation, confirmed?.let { SummonGroup(it.getString("id"), it.getString("revision")) })
                return
            }
        }
        if (operation.group == null && operation.commandAccepted && current != null && state != null &&
            placement?.optString("pose_command") == operation.request &&
            temporary != operation.returning
        ) {
            val geometry = WindowRecenterWire.read(state, current.key)
            if (geometry != null && WindowRecenterWire.applied(state, current.key, operation.request, geometry.pose)) {
                finishSummonApplied(operation, null)
                return
            }
        }
        if (current == null || groupFinished?.optBoolean("completed") == false ||
            operation.group == null && !NativeSessionHost.windowOperationCurrent(operation.ticket) ||
            response != null && response != "pending" && response != "ACCEPTED" || now >= operation.deadline
        ) {
            if (current != null && (operation.group != null || operation.returning && !temporary)) {
                settlingReturn = Summoned(input, operation.group)
            }
            if (operation.group == null && !operation.returning && temporary) {
                val recovery = NativeSessionHost.submitSummonPose(operation.ticket, JSONObject().put("op", "return"))
                if (recovery != null) {
                    settlingReturn = Summoned(input, null)
                    NativeSessionHost.forgetPose(recovery)
                } else summoned = Summoned(input, null)
            }
            finishSummon()
            reportSummonResult("failure", operation.completed)
        }
    }

    private fun finishSummonApplied(operation: SummonOperation, group: SummonGroup?) {
        summoned = if (operation.returning) null else Summoned(operation.target, group)
        finishSummon()
        val next = operation.next
        if (next == null) {
            if (!operation.ticket.preserveFocus) NativeSessionHost.focusAfterSummon(operation.ticket.control)
            reportSummonResult(if (operation.returning) "returned" else "summoned", operation.completed)
        } else if (NativeSessionHost.summonInputIntent(operation.ticket.preserveFocus) == operation.ticket.control.intent) {
            startSummon(next.input, next.group, returning = false, completed = operation.completed,
                preserveFocus = operation.ticket.preserveFocus)
                ?.let { reportSummonResult(it, operation.completed) }
        } else {
            operation.completed?.invoke("stale")
        }
    }

    private fun reportSummonResult(result: String, completed: ((String) -> Unit)?) {
        if (completed == null) reportSummon(result) else completed(result)
    }

    private fun reportSummon(result: String) {
        event("summon_$result")
        summonFeedback(result, runtimeScene != null && !closed)
    }

    private fun applyControls(current: Binding, runtime: JSONObject) {
        if(current.retire || current.destroy || current.sdkDisposed) {
            current.metrics?.close();current.metrics=null
            current.menu?.close();current.menu=null
            current.move?.close();current.move=null;current.modeBadge?.close();current.modeBadge=null;current.controls?.close();current.controls=null;return
        }
        val app=runtime.optJSONObject("app") ?: return
        if(app.optString("session")!=current.key.optString("session")) return
        val windows=app.getJSONArray("windows")
        val window=(0 until windows.length()).map {windows.getJSONObject(it)}.firstOrNull {it.optString("window")==current.key.optString("window")} ?: return
        val size=window.getJSONObject("sizing").getJSONObject("physical_size_m")
        val width=size.getDouble("width_m");val height=size.getDouble("height_m")
        val render=runtime.getJSONObject("render");val revision=render.optLong("theme_revision",0)
        val config=WindowControls.parse(render.optJSONObject("window_controls")) ?: return
        val controlTarget=current.key.toString()
        val menuStamp="$controlTarget:$revision:$config"
        if(current.menuStamp!=menuStamp) {
            current.menu?.close();current.menu=null;current.menuStamp=menuStamp
            val live={ !closed && scene==NativeSessionHost.currentSceneEpoch() && bindings[current.allocation]===current && !current.retire && !current.destroy &&
                NativeSessionHost.ownsWorkspaceRuntime(current.handle) && sameKey(current.key,JSONObject(controlTarget)) }
            current.menu=WindowMenuController(current.entity,controlTarget,current.handle,revision,config,checkNotNull(runtimeScene),checkNotNull(objects),live,current.scope)
        }
        val anchor = mousepadAnchor
        val anchorTarget = runtime.optJSONObject("anchor_preparing_target")?.optJSONObject("target")
        val pinned = if (anchorTarget != null && sameKey(current.key, anchorTarget)) anchor?.controlPinned() else null
        val hasPin = pinned != null
        val stamp="$controlTarget:$revision:$config:$width:$height:$hasPin"
        if(current.controlsStamp!=stamp) {
            current.move?.close();current.move=null;current.modeBadge?.close();current.modeBadge=null
            current.controls?.close();current.controls=null
            current.controlsStamp=stamp
            runCatching {
                val live={ !closed && scene==NativeSessionHost.currentSceneEpoch() && bindings[current.allocation]===current && !current.retire && !current.destroy &&
                    NativeSessionHost.ownsWorkspaceRuntime(current.handle) && sameKey(current.key,JSONObject(controlTarget)) }
                val move=WindowMoveController(current.entity,controlTarget,current.handle,revision,checkNotNull(runtimeScene),live)
                current.move=move
                val pin = if (hasPin && anchor != null) { ticket: NativeSessionHost.WindowControlTicket ->
                    NativeSessionHost.mousepadAnchorControlCurrent(ticket) &&
                        anchor.toggleForWindow(AnchorWindow.from(current.handle, current.key))
                } else null
                val createControls={WindowControls(current.entity,controlTarget,current.handle,checkNotNull(runtimeScene),checkNotNull(objects),
                    live,config,width,height,revision,move,current.scope,pin,initiallyPinned = pinned == true, hoverChanged = wake,
                    resize = { ticket -> toggleResizeSelection(current, ticket) },
                    grip = { source, button -> beginResizeGrip(current, source, button) }) {ticket -> current.menu?.open(ticket)==true}}
                current.controls=current.scope?.produce(createControls) ?: createControls()
                val createBadge={WindowModeBadge(current.entity,config,width,height,checkNotNull(runtimeScene),checkNotNull(objects),live,current.scope,hasPin)}
                current.modeBadge=current.scope?.produce(createBadge) ?: createBadge()
            }.onFailure {
                if (it !is SdkLeaseRevoked) current.scope?.failed()
                current.move?.close();current.move=null;current.modeBadge?.close();current.modeBadge=null;current.controls?.close();current.controls=null
                event("controls_create_failure_${it.javaClass.simpleName}",current.entity.id)
            }
        }
        val visible=runtime.getBoolean("activity_visible") && runtime.getString("xr_state")=="FOCUSED"
        val group=current.group as? WindowGroupPresentation.Owned
        val groupHidden=!NativeSessionHost.workingWindowVisible(current.handle, current.key) ||
            current.group==WindowGroupPresentation.Pending || group?.let {it.phase=="stable" && !it.inputAllowed}==true
        if (!windowMetricsEnabled()) {
            current.metrics?.close()
            current.metrics = null
        } else if (visible && !groupHidden) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now >= current.nextMetricsMs) {
                current.nextMetricsMs = now + 1000
                current.metricsText = WindowMetrics.label(app, window)
                if (current.metrics == null) {
                    val live = { !current.sdkDisposed && !current.retire && !current.destroy && bindings[current.allocation] === current }
                    val create = { WindowModeBadge(current.entity,config,width,height,checkNotNull(runtimeScene),
                        checkNotNull(objects),live,current.scope,metrics=true) }
                    current.metrics = runCatching { current.scope?.produce(create) ?: create() }.getOrNull()
                }
            }
        }
        current.metrics?.updateMetrics(group?.size?.getDouble("width_m") ?: width, visible && !groupHidden, current.metricsText)
        val resizing = resizeSelection?.key == current.resizeKey()
        val resizeMode = when {
            resizing -> WindowMode.RESIZE_WAIT
            resizeBinding === current && resizeStatus == "preview" -> WindowMode.RESIZE_PREVIEW
            resizeBinding === current && resizeStatus == "committing" -> WindowMode.RESIZING
            else -> null
        }
        current.controls?.setPinned(pinned == true)
        current.controls?.setResizing(resizing)
        current.controls?.setVisible(visible && !groupHidden)
        current.controls?.setMenuOnly(group?.phase=="animating")
        current.controls?.setEnabled(!current.editing && visible && !groupHidden &&
            (group==null || group.phase in setOf("settling","stable") || group.phase=="animating" && group.front && group.sourceReady))
        val controlsReady = current.controls?.ready() == true &&
            current.modeBadge?.metadata()?.optBoolean("object_ready") == true
        current.menu?.tick(runtime,controlsReady)
        val input=runtime.optJSONObject("app")?.optJSONObject("input")
        val focused=input!=null && !input.isNull("focus_token") && NativeSessionHost.keyboardFocusMatches(current.key,input.getString("focus_token"),current.handle)
        val groupMode=when {
            current.menu?.groupMenuActive==true && current.menu?.phase==WindowSizeCapture.Phase.MENU -> WindowMode.MENU
            current.menu?.groupMenuActive==true -> WindowMode.GROUP_BLOCKED
            current.group==WindowGroupPresentation.Pending -> WindowMode.GROUP_BLOCKED
            group==null -> null
            !group.sourceReady || group.phase=="blocked" -> WindowMode.GROUP_BLOCKED
            group.phase=="animating" -> WindowMode.GROUP_MOVING
            group.phase=="settling" -> WindowMode.GROUP_PLACING
            !group.inputAllowed -> WindowMode.GROUP_BACK
            else -> null
        }
        val targetReady = NativeSessionHost.inputTarget(controlTarget, current.handle) != null
        val reason = NativeSessionHost.windowInputReason(current.handle, runtime, current.key, targetReady, focused)
        current.modeBadge?.update(groupMode ?: resizeMode ?: WindowMode.from(targetReady,visible,current.editing,current.move?.phase,reason,focused,current.menu?.phase,recentering=current.menu?.recentering==true),visible && !groupHidden,
            tooltip = if (resizeMode != null) null else current.menu?.hoverLabel ?: current.controls?.hoverLabel(),
            hostLabel = when (runtime.optJSONObject("transport")?.optString("profile_id")) {
                LinuxConnectionProfile.ID -> "Ubuntu"
                "termux-local" -> "Termux"
                else -> null
            })
    }
    private fun groupMetadata(current:Binding):JSONObject?=when(val group=current.group) {
        WindowGroupPresentation.Unowned -> null
        WindowGroupPresentation.Pending -> JSONObject().put("phase","pending_capture").put("visible",current.groupVisible)
        is WindowGroupPresentation.Owned -> JSONObject().put("group",group.group).put("revision",group.revision).put("phase",group.phase)
            .put("front",group.front).put("input_allowed",group.inputAllowed).put("visible",current.groupVisible)
            .put("body_geometry",current.groupBodyGeometry).put("control_geometry",current.groupControlGeometry)
            .put("component_pose",runCatching {if(current.sdkDisposed || !canUseSdk(current)) null else PanelPoseCodec.fromSdk(getAbsoluteTransform(current.entity))}.getOrNull() ?: JSONObject.NULL)
            .put("ack_request",current.groupAckRequest ?: JSONObject.NULL).put("ack_failed",current.groupAckFailed ?: JSONObject.NULL)
    }
    private fun setPresentationVisibility(current: Binding, groupAllows: Boolean, groupCollision: Boolean) {
        val value = groupAllows && !current.anchorDeferred &&
            (current.role != "windows" || NativeSessionHost.workingWindowVisible(current.handle, current.key))
        val collision = groupCollision && value
        if(current.groupVisible!=value) {current.entity.setComponent(Visible(value));current.visual?.setComponent(Visible(value));current.groupVisible=value}
        setCollision(current, if (collision) checkNotNull(current.normalCollision) else MeshCollision.NoCollision)
        if(!value) {current.controls?.setEnabled(false);current.controls?.setVisible(false);current.modeBadge?.update(WindowMode.GROUP_BLOCKED,false);current.metrics?.update(WindowMode.GROUP_BLOCKED,false,tooltip=current.metricsText)}
    }
    private fun setCollision(current: Binding, collision: MeshCollision) {
        if (current.appliedCollision == collision) return
        current.entity.setComponent(Hittable(collision))
        current.appliedCollision = collision
    }

    /** Returns true while the group owns SDK pose, including a scene/Surface capture gap. */
    private fun applyGroup(current:Binding,state:JSONObject):Boolean {
        val selection=WindowGroupPresentation.select(current.handle,current.key,state.optJSONObject("window_groups"))
        if(selection==WindowGroupPresentation.Unowned) {
            if(current.group!=WindowGroupPresentation.Unowned) {
                current.groupAckRequest?.let(NativeSessionHost::forgetWindowGroupGeometry);current.groupAckRequest=null;current.groupAckFor=null
                current.groupAckStamp=null;current.groupAckFailed=null;current.groupBodyGeometry=false;current.groupControlGeometry=false;current.groupSize=null
            }
            setPresentationVisibility(current, true, true)
            current.input?.setSuppressed(!current.groupVisible || current.editing)
            current.group=selection;return false
        }
        current.move?.cancelForGroup()
        val menuClosed=current.menu?.cancelForGroup(state) ?: true
        cancelGrab(current)
        current.editing=false;current.wasGrabbed=false;current.queuedPose=null;current.lastDragPose=null
        current.poseRequest?.let(NativeSessionHost::forgetPose);current.poseRequest=null;current.poseAccepted=false
        val previous=current.group as? WindowGroupPresentation.Owned
        current.group=selection
        val group=selection as? WindowGroupPresentation.Owned
        if(previous?.stamp!=group?.stamp) {
            current.groupAckRequest?.let(NativeSessionHost::forgetWindowGroupGeometry);current.groupAckRequest=null;current.groupAckFor=null
            current.groupAckStamp=null;current.groupAckFailed=null;current.groupBodyGeometry=false;current.groupControlGeometry=false;current.groupSize=null
        }
        if(group==null || !menuClosed) {current.input?.setSuppressed(true);setPresentationVisibility(current,false,false);return true}
        val actual=PanelPoseCodec.fromSdk(getAbsoluteTransform(current.entity))
        if(actual==null || !PanelPoseCodec.near(actual,group.pose)) setAbsoluteTransform(current.entity,PanelPoseCodec.toSdk(group.pose))
        if(current.groupSize!=group.size.toString()) {
            current.entity.setComponent(Scale(Vector3(group.size.getDouble("width_m").toFloat()/1.2f,group.size.getDouble("height_m").toFloat()/.9f,1f)))
            current.groupSize=group.size.toString()
        }
        val visible=state.getBoolean("activity_visible") && state.getString("xr_state")=="FOCUSED"
        // Settling colliders stay alive for real geometry probes; Host/native still reject all member input.
        setPresentationVisibility(current,visible,visible && (group.phase!="stable" || group.inputAllowed))
        current.input?.setSuppressed(!current.groupVisible || !group.inputAllowed || !group.sourceReady)
        return true
    }
    private fun acknowledgeGroup(current:Binding,state:JSONObject) {
        val group=current.group as? WindowGroupPresentation.Owned ?: return
        if(group.geometryApplied) {
            current.groupAckRequest?.let(NativeSessionHost::forgetWindowGroupGeometry);current.groupAckRequest=null;current.groupAckFor=null;current.groupAckStamp=group.stamp
            return
        }
        current.groupAckRequest?.let {request ->
            if(current.groupAckFor!=group.stamp) {
                NativeSessionHost.forgetWindowGroupGeometry(request);current.groupAckRequest=null;current.groupAckFor=null
            } else {
                val code=NativeSessionHost.windowGroupGeometryCompletion(request)
                if(code!=null && code!="pending") {
                    current.groupAckRequest=null;current.groupAckFor=null
                    if(code=="ACCEPTED") current.groupAckStamp=group.stamp else current.groupAckFailed=group.stamp
                }
            }
        }
        if(!group.settling || group.requiredFrame==null || current.groupAckRequest!=null || current.groupAckStamp==group.stamp || current.groupAckFailed==group.stamp) return
        current.groupBodyGeometry=physicalGeometryMatches(current,group.size,true)
        current.groupControlGeometry=current.controls?.geometryMatches()==true && current.modeBadge?.metadata()?.optBoolean("object_ready")==true
        if(!current.groupBodyGeometry || !current.groupControlGeometry) return
        val frames=state.getJSONObject("render").getJSONArray("targets")
        val frame=(0 until frames.length()).map {frames.getJSONObject(it)}.singleOrNull {sameKey(it.getJSONObject("key"),current.key)} ?: return
        val content=(frame.opt("content_frame") as? String)?.takeIf {it.toLongOrNull()?.let {n->n>=group.requiredFrame}==true} ?: return
        if(frame.getLong("frames")<1 || frame.optBoolean("presentation_paused")) return
        val actual=PanelPoseCodec.fromSdk(getAbsoluteTransform(current.entity)) ?: return
        if(!PanelPoseCodec.near(actual,group.pose)) return
        current.groupAckRequest=NativeSessionHost.ackWindowGroupGeometry(group,actual,content)
        current.groupAckFor=if(current.groupAckRequest!=null) group.stamp else null
        if(current.groupAckRequest==null) current.groupAckFailed=group.stamp
    }
    private fun tickMove(current:Binding,runtime:JSONObject) {
        val windows=runtime.getJSONObject("workspace").getJSONArray("windows")
        val placement=(0 until windows.length()).map {windows.getJSONObject(it)}.firstOrNull {
            it.getString("window")==current.key.getString("window") && it.getString("session")==current.key.getString("session")
        }?.getJSONObject("placement") ?: return
        val move = current.move ?: return
        val request = runtime.optJSONObject("app")?.optJSONObject("input")?.optJSONObject("pointer")?.optJSONObject("title_move")
        if (request != null && request.optString("window") == current.key.optString("window") &&
            move.phase == null && !current.editing && current.menu?.phase == null) {
            current.input?.takeTitlePress(request, runtime.getLong("input_resets"))?.let(move::beginTitleDrag)
        }
        move.tick(runtime,placement)
    }
    private fun applyBackground(handle: Long, runtime: JSONObject) {
        val workspace=runtime.getJSONObject("workspace");val sdk=runtimeScene ?: return
        val mode=workspace.getString("background");val command=if(workspace.isNull("background_command")) null else workspace.getString("background_command")
        val stamp="$handle:$scene:${command ?: "initial"}:$mode"
        if(backgroundStamp==stamp) return
        val passthrough=mode=="passthrough"
        val color=if(passthrough) Color4(0f,0f,0f,0f) else Color4(.025f,.035f,.05f,1f)
        sdk.enablePassthrough(passthrough)
        sdk.setBackfillColor(color)
        backgroundApi=JSONObject().put("scene",scene.toString()).put("background",mode).put("background_command",command)
            .put("passthrough_requested",passthrough).put("backfill_rgba",JSONArray(listOf(color.red,color.green,color.blue,color.alpha)))
            .put("optical_verified",false)
        if(NativeSessionHost.ackBackground(scene,command,mode,handle)==NativeBridge.ACCEPTED) backgroundStamp=stamp
    }
    private fun applyPose(current: Binding, runtime: JSONObject) {
        val windows=runtime.getJSONObject("workspace").getJSONArray("windows")
        val state=(0 until windows.length()).map {windows.getJSONObject(it)}.firstOrNull {it.getString("window")==current.key.getString("window") && it.getString("session")==current.key.getString("session")} ?: return
        val placement=state.getJSONObject("placement");val desired=placement.getJSONObject("pose")
        val command=if(placement.isNull("pose_command")) null else placement.getString("pose_command")
        val editing = !current.anchorDeferred && NativeSessionHost.isLayoutEditing() &&
            runtime.getBoolean("activity_visible") && runtime.getString("xr_state") == "FOCUSED"
        if(current.editing!=editing) {
            if(!editing) cancelGrab(current)
            current.input?.setSuppressed(editing);current.editing=editing
        }
        val grabbed=editing && current.grip?.active == true
        val actual=PanelPoseCodec.fromSdk(getAbsoluteTransform(current.entity))
        val operation = summonOperation
        if (operation != null && command == operation.request && actual != null &&
            summonBinding(operation.target) === current && !NativeSessionHost.themeUi.value.reduced
        ) {
            val now = SystemClock.elapsedRealtime()
            val started = operation.started ?: now.also { operation.started = it }
            val fraction = ((now - started) / 300.0).coerceIn(0.0, 1.0)
            if (fraction < 1.0) {
                val end = WindowMotionPose.fromSdk(PanelPoseCodec.toSdk(desired))
                val step = end?.let { operation.startPose.interpolate(it, fraction * fraction * (3 - 2 * fraction)) }
                if (step?.valid(window = true) == true) {
                    setAbsoluteTransform(current.entity, PanelPoseCodec.toSdk(summonPoseJson(step)))
                    current.poseAcked = null
                    return
                }
            }
        }
        if((grabbed || current.wasGrabbed) && actual!=null && (current.lastDragPose?.let { !PanelPoseCodec.near(it,actual,.001) } ?: true)) {
            current.queuedPose=actual;current.lastDragPose=actual
        }
        current.poseRequest?.let { request ->
            val status=NativeSessionHost.poseCompletion(request)
            if(status=="ACCEPTED") current.poseAccepted=true
            if(current.poseAccepted && command==request) {current.poseRequest=null;current.poseAccepted=false}
            else if(status!=null && status!="pending" && status!="ACCEPTED" || SystemClock.elapsedRealtime()-current.poseSentAt>5000) {
                NativeSessionHost.forgetPose(request);current.poseRequest=null;current.poseAccepted=false
                if(!grabbed) current.queuedPose=null
            }
        }
        if(current.poseRequest==null && current.queuedPose!=null && (SystemClock.elapsedRealtime()-current.poseSentAt>=100 || !grabbed)) {
            val request=NativeSessionHost.submitPose(current.key,checkNotNull(current.queuedPose),current.handle)
            if(request!=null) {current.poseRequest=request;current.poseSentAt=SystemClock.elapsedRealtime();current.queuedPose=null}
        }
        current.wasGrabbed=grabbed
        if(grabbed || current.poseRequest!=null || current.queuedPose!=null) {current.poseAcked=null;return}
        val stamp="${command ?: "initial"}:$desired"
        if(current.poseRequested!=stamp || actual==null || !PanelPoseCodec.near(actual,desired)) {
            setAbsoluteTransform(current.entity,PanelPoseCodec.toSdk(desired));current.poseRequested=stamp;current.poseAcked=null
        }
        if (current.anchorDeferred) {
            val verify = mousepadAnchor?.isApplyingPlacement(current.handle, current.key, command) == true
            // The SDK geometry probe needs a collider even while the panel and its input are hidden.
            // Enable it only at the requested anchor pose. Controller and mouse input remain gated.
            setCollision(current, if (verify) MeshCollision.LineTest_IgnoreVisible else MeshCollision.NoCollision)
            if (!verify) return
        }
        val app=runtime.optJSONObject("app") ?: return
        val appWindows=app.getJSONArray("windows")
        val window=(0 until appWindows.length()).map {appWindows.getJSONObject(it)}.firstOrNull {it.getString("window")==current.key.getString("window")} ?: return
        if (current.poseAcked != stamp &&
            physicalGeometryMatches(current, window.getJSONObject("sizing").getJSONObject("physical_size_m"),
                shortProbe = current.anchorDeferred)
        ) {
            val observed=PanelPoseCodec.fromSdk(getAbsoluteTransform(current.entity))
            if(observed!=null && PanelPoseCodec.near(observed,desired) && NativeSessionHost.ackPose(current.key,command,observed,current.handle)==NativeBridge.ACCEPTED) current.poseAcked=stamp
        }
    }
    private fun applyPhysical(current: Binding, runtime: JSONObject) {
        val app=runtime.optJSONObject("app") ?: return
        if(app.optString("session")!=current.key.optString("session")) return
        val windows=app.getJSONArray("windows")
        val window=(0 until windows.length()).map { windows.getJSONObject(it) }.firstOrNull { it.getString("window")==current.key.getString("window") } ?: return
        val sizing=window.getJSONObject("sizing"); val size=sizing.getJSONObject("physical_size_m")
        val command=if(sizing.isNull("size_command")) null else sizing.getString("size_command")
        val stamp="${command ?: "initial"}:$size"
        val x=size.getDouble("width_m").toFloat()/1.2f; val y=size.getDouble("height_m").toFloat()/.9f
        if(current.physicalRequested!=stamp) {
            current.entity.setComponent(Scale(Vector3(x,y,1f)))
            current.physicalRequested=stamp; current.physicalAcked=null
        }
        if(current.physicalAcked!=stamp && physicalGeometryMatches(current,size)) {
            if(NativeSessionHost.ackPhysicalSize(current.key,command,size,current.handle)==NativeBridge.ACCEPTED) current.physicalAcked=stamp
        }
    }
    private fun physicalGeometryMatches(current: Binding, size: JSONObject,shortProbe:Boolean=false): Boolean {
        val sdk=runtimeScene ?: return false
        val pose=getAbsoluteTransform(current.entity)
        // 公開ray APIで実quadを測る。希望componentだけを読んでSDK適用済みとはしない。
        for((u,v) in listOf(.2 to .35,.8 to .65)) {
            val x=((u-.5)*size.getDouble("width_m")).toFloat();val y=((.5-v)*size.getDouble("height_m")).toFloat()
            val world=pose*Vector3(x,y,0f)
            val start=if(shortProbe) pose*Vector3(x,y,-.005f) else pose*Vector3(.27f,.31f,-1.3f)
            val end=if(shortProbe) pose*Vector3(x,y,.005f) else pose*Vector3(x+(x-.27f)*(.8f/1.3f),y+(y-.31f)*(.8f/1.3f),.8f)
            val hit=sdk.lineSegmentIntersect(start,end) ?: return false
            if(hit.entity?.id!=current.entity.id || kotlin.math.abs(hit.textureCoordinate.x-u)>=.005 || kotlin.math.abs(hit.textureCoordinate.y-v)>=.005 ||
                kotlin.math.abs(hit.point.x-world.x)>=.0001 || kotlin.math.abs(hit.point.y-world.y)>=.0001 || kotlin.math.abs(hit.point.z-world.z)>=.0001) return false
        }
        return true
    }
    companion object { private val generations = AtomicLong(0); private val adapters = AtomicLong(0)
        private val allocations = AtomicLong(0)
        private val snapshotWorker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "eidolon-panel-snapshot").apply { isDaemon = true }
        }
    }
}

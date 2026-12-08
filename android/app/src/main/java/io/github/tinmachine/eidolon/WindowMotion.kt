package io.github.tinmachine.eidolon

import com.meta.spatial.core.Vector3
import kotlin.math.acos
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/** Immutable rigid poses. Quaternion order is xyzw; no SDK/Android object enters the capture model. */
data class WindowMotionPose(val p: List<Double>,val q: List<Double>) {
    fun valid(window:Boolean=false):Boolean=p.size==3 && q.size==4 && p.all {it.isFinite() && abs(it)<=100} &&
        q.all {it.isFinite()} && abs(q.sumOf {it*it}-1.0)<.001 && (!window || p[0] in -10.0..10.0 && p[1] in 0.0..4.0 && p[2] in -10.0..10.0)
    fun position() = Vector3(p[0].toFloat(),p[1].toFloat(),p[2].toFloat())
    fun inverse():WindowMotionPose {check(valid());val inverse=listOf(-q[0],-q[1],-q[2],q[3]);return WindowMotionPose(rotate(inverse,p.map {-it}),inverse)}
    operator fun times(other:WindowMotionPose):WindowMotionPose {
        check(valid() && other.valid())
        val r=multiply(q,other.q);val norm=sqrt(r.sumOf {it*it})
        return WindowMotionPose(p.zip(rotate(q,other.p)).map {(a,b)->a+b},r.map {it/norm})
    }
    fun near(other:WindowMotionPose,epsilon:Double=.0001)=valid() && other.valid() && p.zip(other.p).all {(a,b)->abs(a-b)<=epsilon} &&
        listOf(1.0,-1.0).any {sign -> q.zip(other.q).all {(a,b)->abs(a-sign*b)<=epsilon}}

    fun interpolate(to: WindowMotionPose, fraction: Double): WindowMotionPose {
        require(valid() && to.valid() && fraction in 0.0..1.0)
        if (fraction == 0.0) return this
        if (fraction == 1.0) return to
        val signedDot = q.indices.sumOf { q[it] * to.q[it] }
        val sameHemisphere = if (signedDot < 0) to.q.map { -it } else to.q
        val dot = abs(signedDot).coerceAtMost(1.0)
        val rotation = if (dot > .9995) {
            q.indices.map { q[it] + fraction * (sameHemisphere[it] - q[it]) }
        } else {
            val angle = acos(dot)
            val sine = sin(angle)
            val start = sin((1 - fraction) * angle) / sine
            val end = sin(fraction * angle) / sine
            q.indices.map { start * q[it] + end * sameHemisphere[it] }
        }
        val norm = sqrt(rotation.sumOf { it * it })
        return WindowMotionPose(
            p.indices.map { p[it] + fraction * (to.p[it] - p[it]) },
            rotation.map { it / norm },
        )
    }

    companion object {
        fun fromSdk(pose: com.meta.spatial.core.Pose):WindowMotionPose? {
            val q=listOf(pose.q.x.toDouble(),pose.q.y.toDouble(),pose.q.z.toDouble(),pose.q.w.toDouble())
            val norm=kotlin.math.sqrt(q.sumOf {it*it})
            if(!norm.isFinite() || norm<1e-6) return null
            return WindowMotionPose(listOf(pose.t.x.toDouble(),pose.t.y.toDouble(),pose.t.z.toDouble()),q.map {it/norm}).takeIf {it.valid()}
        }
        fun at(x:Double=0.0,y:Double=0.0,z:Double=0.0)=WindowMotionPose(listOf(x,y,z),listOf(0.0,0.0,0.0,1.0))
        private fun multiply(a:List<Double>,b:List<Double>)=listOf(
            a[3]*b[0]+a[0]*b[3]+a[1]*b[2]-a[2]*b[1],
            a[3]*b[1]-a[0]*b[2]+a[1]*b[3]+a[2]*b[0],
            a[3]*b[2]+a[0]*b[1]-a[1]*b[0]+a[2]*b[3],
            a[3]*b[3]-a[0]*b[0]-a[1]*b[1]-a[2]*b[2])
        private fun rotate(q:List<Double>,p:List<Double>):List<Double> {
            val a=multiply(q,listOf(p[0],p[1],p[2],0.0));return multiply(a,listOf(-q[0],-q[1],-q[2],q[3])).take(3)
        }
    }
}

data class WindowMoveIdentity(val runtime:Long,val target:String,val revision:Long,val intent:Long,val source:Long,val downTime:Long)

/** Remember a bounded set of source press epochs across completed moves; old DOWN cannot start again. */
class WindowMoveStarts {
    private val latest=linkedMapOf<Long,Long>()
    fun accept(source:Long,downTime:Long):Boolean {
        if(source==0L || downTime<0 || latest[source]?.let {downTime<=it}==true || source !in latest && latest.size>=8) return false
        latest[source]=downTime;return true
    }
}

/** Preview is never persisted. One release can submit once; ACK/model/SDK geometry are separate observations. */
class WindowMoveCapture(val identity:WindowMoveIdentity,sourcePose:WindowMotionPose,val initial:WindowMotionPose,now:Long,
                        private val eyeAtGrab:Vector3, easeGrabFacing:Boolean=false) {
    enum class Phase { DRAGGING, NEEDS_SUBMIT, COMMITTING, GEOMETRY, COMPLETE, CANCELLED }
    var phase=Phase.DRAGGING;private set
    var reason="dragging";private set
    var pose=initial;private set
    var request:String?=null;private set
    private val drag = requireNotNull(
        ViewerPanelPlacement.Drag.start(initial.position(), eyeAtGrab, ViewerPanelPlacement.DepthScale.WINDOW)
    )
    private val relative:WindowMotionPose
    // A grip can start anywhere on a tilted window. Ease in once per grab, independent of depth gain.
    private var facingProgress = if (easeGrabFacing) 0.0 else 1.0
    private var deadline=now+60000
    private var acknowledged=false
    init {require(identity.runtime>0 && identity.source!=0L && identity.downTime>=0 && now>=0 && sourcePose.valid() && initial.valid(true));relative=sourcePose.inverse()*initial}
    fun cancel(reason:String) {if(phase !in setOf(Phase.COMPLETE,Phase.CANCELLED)) {phase=Phase.CANCELLED;this.reason=reason}}
    fun current(owner:WindowMoveIdentity,now:Long):Boolean {
        if(identity!=owner) cancel("owner_changed")
        if(now>=deadline) cancel("deadline")
        return phase !in setOf(Phase.CANCELLED,Phase.COMPLETE)
    }
    fun preview(owner:WindowMoveIdentity,sourcePose:WindowMotionPose,now:Long,eye:Vector3 = eyeAtGrab):WindowMotionPose? {
        if(!current(owner,now) || phase!=Phase.DRAGGING) return null
        if(!sourcePose.valid()) {cancel("source_pose_unavailable");return null}
        val rawCenter = (sourcePose * relative).position()
        val candidate=drag.pose(rawCenter,eye)
        val next=candidate?.let(WindowMotionPose::fromSdk)
            ?: run { cancel("viewer_pose_unavailable");return null }
        if(!next.valid(true)) {cancel("invalid_window_pose");return null}
        if (facingProgress < 1.0) {
            val delta = rawCenter - initial.position()
            val distance = sqrt((delta.x * delta.x + delta.y * delta.y + delta.z * delta.z).toDouble())
            val progress = ((distance - GRIP_JITTER_M) / (GRIP_FULL_FACING_M - GRIP_JITTER_M)).coerceIn(0.0, 1.0)
            facingProgress = maxOf(facingProgress, progress)
        }
        pose = if (facingProgress == 1.0) next else {
            val smooth = facingProgress * facingProgress * (3.0 - 2.0 * facingProgress)
            next.copy(q = initial.q).interpolate(next, smooth)
        }
        return pose
    }
    fun release(owner:WindowMoveIdentity,now:Long):Boolean {
        if(!current(owner,now) || phase!=Phase.DRAGGING) return false
        phase=Phase.NEEDS_SUBMIT;reason="release";deadline=now+5000;return true
    }
    fun submitted(id:String,now:Long):Boolean {
        if(!current(identity,now) || phase!=Phase.NEEDS_SUBMIT || id.toLongOrNull()?.let {it>0}!=true) return false
        request=id;phase=Phase.COMMITTING;reason="native_ack_pending";return true
    }
    fun observe(owner:WindowMoveIdentity,now:Long,code:String?,modelCommand:String?,modelPose:WindowMotionPose,geometryApplied:Boolean):Boolean {
        if(!current(owner,now)) return false
        if(phase !in setOf(Phase.COMMITTING,Phase.GEOMETRY)) return false
        if(code!=null && code!="pending") {
            if(code!="ACCEPTED") {cancel("native_rejected");return false}
            acknowledged=true
        }
        if(acknowledged && modelCommand==request && pose.near(modelPose)) {phase=Phase.GEOMETRY;reason="geometry_pending"}
        if(phase==Phase.GEOMETRY && modelCommand==request && pose.near(modelPose) && geometryApplied) {phase=Phase.COMPLETE;reason="pose_applied";return true}
        return false
    }
    private companion object {
        const val GRIP_JITTER_M = .003
        const val GRIP_FULL_FACING_M = .04
    }
}

/** A badge describes this window's delivery gate, without copying text or candidate content. */
enum class WindowMode(val label:String) {
    GROUP_MOVING("まとめて移動"), GROUP_PLACING("まとめ方確認"), GROUP_BACK("まとめた窓"), GROUP_BLOCKED("まとめ方待ち"),
    RESIZE_WAIT("左右の掴み待ち"), RESIZE_PREVIEW("広げて片側を離す"),
    CLEANUP("操作終了待ち"), MENU_WAIT("操作準備中"), MENU("窓の操作"), RESIZING("サイズ確認中"), RECENTERING("正面配置を確認中"), RETURNING("入力復帰待ち"), PREPARING("準備中"), PAUSED("入力停止"), EDITING("配置編集"), MOVING("移動中"), PLACING("配置を確認中"),
    IME("IME入力"), IME_WAIT("IME終了待ち"), PANEL("設定欄へ入力"), NO_KEYBOARD("キーボード未検出"), SELECT("入力先を選択"), RAW("キー入力先");
    companion object {
        fun from(targetReady:Boolean,visible:Boolean,editing:Boolean,move:WindowMoveCapture.Phase?,globalReason:String,focused:Boolean,size:WindowSizeCapture.Phase?=null,recentering:Boolean=false):WindowMode=when {
            !visible -> PAUSED
            editing -> EDITING
            move==WindowMoveCapture.Phase.DRAGGING -> MOVING
            move in setOf(WindowMoveCapture.Phase.NEEDS_SUBMIT,WindowMoveCapture.Phase.COMMITTING,WindowMoveCapture.Phase.GEOMETRY) -> PLACING
            size==WindowSizeCapture.Phase.CANCELLED -> CLEANUP
            recentering && size!=WindowSizeCapture.Phase.RETURNING -> RECENTERING
            size==WindowSizeCapture.Phase.RESETTING -> MENU_WAIT
            size==WindowSizeCapture.Phase.MENU -> MENU
            size in setOf(WindowSizeCapture.Phase.NEEDS_SUBMIT,WindowSizeCapture.Phase.COMMITTING,WindowSizeCapture.Phase.GEOMETRY) -> RESIZING
            size==WindowSizeCapture.Phase.RETURNING -> RETURNING
            globalReason in setOf("IME_CONNECTING","IME_CLOSING","IME_RECOVERY") -> IME_WAIT
            globalReason=="IME_CONNECTED" && focused -> IME
            globalReason in setOf("PANEL_INPUT","IME_PROBE") -> PANEL
            globalReason in setOf("DISCONNECTED","BACKGROUND") -> PAUSED
            globalReason in setOf("CONNECTING","PREPARING","TARGET_NOT_READY","NO_WINDOW") -> PREPARING
            !targetReady -> PREPARING
            globalReason=="NO_KEYBOARD" -> NO_KEYBOARD
            focused && (globalReason in setOf("READY","DEVICE_UNKNOWN") || globalReason.startsWith("WINDOW_")) -> RAW
            else -> SELECT
        }
    }
}

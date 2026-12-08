package io.github.tinmachine.eidolon

import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector2
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.*
import com.meta.spatial.toolkit.*
import org.json.JSONArray
import org.json.JSONObject

/** One immutable SDK binding owns its controls. The visual sphere is also the exact input mesh. */
class WindowControls(private val parent: Entity, private val target: String, private val runtime: Long,
    private val sdk: Scene, private val objects: SceneObjectSystem, private val live: ()->Boolean,
    private val layout: WindowControlLayout, private val width: Double, private val height: Double,
    private val revision: Long,private val move:WindowMoveController,private val sdkScope:SdkResourceScope?=null,
    private val pin: ((NativeSessionHost.WindowControlTicket) -> Boolean)? = null,
    initiallyPinned: Boolean = false,
    private val hoverChanged: () -> Unit,
    private val resize: (NativeSessionHost.WindowControlTicket) -> Boolean,
    private val grip: ((Entity, Int) -> Unit)? = null,
    private val menu:(NativeSessionHost.WindowControlTicket)->Boolean) : AutoCloseable {
    private val ui=Handler(Looper.getMainLooper())
    private var closed=false
    private var enabled=true
    private var visible=true
    private var menuOnly=false
    private var pinned=initiallyPinned
    private var resizing=false
    private val buttons=mutableListOf<Button>()
    private val hover = WindowControlHover()
    private val positions = layout.positions(width, height, anchorControl = pin != null)
    private var submitted=0L
    private var rejected=0L
    private var failures=0L
    private inner class Button(val action: String,val entity: Entity,val face: Entity,val icon: Entity,val diameter: Float) {
        var obj: SceneObject?=null
        var listener: Long?=null
        val press=WindowControlPress()
        val tickets=linkedMapOf<Long,Pair<Long,NativeSessionHost.WindowControlTicket>>()
        val sources=linkedMapOf<Long,Pair<Entity,Int>>()
    }
    init {
        check(Looper.myLooper()==Looper.getMainLooper())
        try {
            for(position in positions) {
                val d=position.diameter.toFloat()
                val bodyPose=getAbsoluteTransform(parent)
                fun create(mesh: String,collision: MeshCollision,z: Float,scale: Vector3): Entity {
                    val entity=createEntity { Entity.create(listOf(Mesh(Uri.parse(mesh),collision),TransformParent(parent),Transform(Pose()),Scale(Vector3(1f)))) }
                    entityCreates++
                    try {
                        // SDK helpers account for scaleHierarchyApplied; the physical dimensions do not depend on its setting.
                        setAbsoluteTransform(entity,bodyPose * Pose(Vector3(position.x.toFloat(),position.y.toFloat(),z)))
                        setAbsoluteScale(entity,scale)
                    } catch(error: Exception) {destroyEntity(entity);throw error}
                    return entity
                }
                val root=create(WindowControlMeshes.OUTLINE,MeshCollision.LineTest,-.018f,Vector3(d,d,d*.25f))
                var face: Entity?=null
                var icon: Entity?=null
                var adopted=false
                try {
                    face=create(when(position.action) {"pin"->pinFace(); "resize"->resizeFace(); "menu"->WindowControlMeshes.MENU;"move"->WindowControlMeshes.MOVE;else->WindowControlMeshes.CLOSE},
                        MeshCollision.NoCollision,-.018f-d*.0125f,Vector3(d*.86f,d*.86f,d*.2375f))
                    icon=create(when(position.action) {"pin"->WindowControlMeshes.PIN_ICON;"resize"->WindowControlMeshes.RESIZE_ICON;"menu"->WindowControlMeshes.MENU_ICON;"move"->WindowControlMeshes.MOVE_ICON;else->WindowControlMeshes.CLOSE_ICON},
                        MeshCollision.NoCollision,-.018f-d*.14f,Vector3(d,d,d*.25f))
                    val button=Button(position.action,root,checkNotNull(face),checkNotNull(icon),d);buttons.add(button);adopted=true
                    observe(root, { !closed && live() && buttons.contains(button) }) { obj,error ->
                        if(error==null && obj!=null) {
                            val input=listener(button)
                            runCatching {obj.addInputListener(sdkScope?.listener(input) ?: input)}.onSuccess {
                                button.obj=obj;button.listener=it;listenerAdds++
                            }.onFailure {failures++;sdkScope?.failed();setEnabled(false)}
                        } else {failures++;sdkScope?.failed();setEnabled(false)}
                    }
                } catch(error: Exception) {
                    if(!adopted) for(entity in listOfNotNull(icon,face,root)) runCatching {destroyEntity(entity)}
                    throw error
                }
            }
        } catch(error: Exception) {close();throw error}
    }
    internal fun hasHitEntity(id: Long): Boolean = visible && buttons.any { it.entity.id == id }

    private fun point(hit: HitInfo)=listOf(hit.point.x.toDouble(),hit.point.y.toDouble(),hit.point.z.toDouble())
    private fun listener(button: Button)=object: InputListener {
        override fun onInput(receiver: SceneObject,hitInfo: HitInfo,sourceOfInput: Entity,changed: Int,state: Int,downTime: Long): Boolean {
            if(closed || !enabled || menuOnly && button.action!="menu" || !live()) return false
            val squeeze = changed and state and PanelGrip.SQUEEZE
            if (grip != null && !menuOnly && Integer.bitCount(squeeze) == 1 && receiver.entity?.id == hitInfo.entity?.id) {
                post { if (!closed && enabled && live() && !WristInputOwnership.owns(sourceOfInput)) grip.invoke(sourceOfInput, squeeze) }
            }
            if (changed and PRIMARY == 0) return false
            val source=sourceOfInput.id;val at=point(hitInfo)
            if(button.action!="move" && NativeSessionHost.windowMoveSourceOwned(source)) return true
            post {
                if(closed || !enabled || menuOnly && button.action!="menu" || !live()) return@post
                if(button.action=="move") {
                    if(state and PRIMARY!=0) {if(move.begin(sourceOfInput,downTime)) pressed(button,true)}
                    else {move.release(source,downTime);pressed(button,false)}
                    return@post
                }
                if(state and PRIMARY!=0) {
                    if(button.press.down(source,downTime,"$target:$revision",at)) {
                        button.tickets.remove(source);button.sources.remove(source)
                        val ticket=NativeSessionHost.beginWindowControl(JSONObject(target),runtime,revision,forMenu=button.action=="menu")
                        if(ticket==null) {button.press.cancel(source);rejected++}
                        else {button.tickets[source]=downTime to ticket;button.sources[source]=sourceOfInput to state;pressed(button,true)}
                    }
                } else {
                    if(button.press.contains(source,downTime)) button.press.move(source,at,layout.diameter*.3)
                    val ticket=button.tickets[source]?.takeIf {it.first==downTime}
                    val clicked=button.press.up(source,downTime,"$target:$revision")
                    if(ticket!=null) {button.tickets.remove(source);button.sources.remove(source);pressed(button,false)}
                    if(clicked && ticket!=null && live()) {
                        when (button.action) {
                            "menu" -> if (menu(ticket.second)) submitted++ else rejected++
                            "resize" -> if (resize(ticket.second)) submitted++ else rejected++
                            "pin" -> if (pin?.invoke(ticket.second) == true) submitted++ else rejected++
                            "close" -> { NativeSessionHost.windowControl(ticket.second, "close"); submitted++ }
                        }
                    }
                }
            }
            return true // Consume only our separate control sphere; no Wayland pointer/key event.
        }
        override fun onDragMove(receiver: SceneObject,hitInfo: HitInfo,sourceOfInput: Entity,state: Int) {
            val p=point(hitInfo);post {if(!closed) button.press.move(sourceOfInput.id,p,layout.diameter*.3)}
        }
        override fun onHoverStart(receiver: SceneObject, sourceOfInput: Entity) =
            beginHover(button, sourceOfInput.id)

        override fun onHoverStop(receiver: SceneObject,sourceOfInput: Entity) {
            endHover(button, sourceOfInput.id)
            if(button.action=="move") post {move.pointerLost(sourceOfInput.id)} else cancel(button,sourceOfInput.id)
        }
        override fun stopInput(receiver: SceneObject,sourceOfInput: Entity,downTime: Long) {
            endHover(button, sourceOfInput.id)
            if(button.action=="move") post {move.pointerLost(sourceOfInput.id,downTime)} else cancel(button,sourceOfInput.id)
        }
        override fun onPointerEvent(receiver: SceneObject,hitInfo: HitInfo,type: Int,sourceOfInput: Entity,scrollInfo: Vector2,semanticType: Int) {
            if (type == PointerEventType.Hover.id) beginHover(button, sourceOfInput.id)
            if (type == PointerEventType.Unhover.id || type == PointerEventType.Cancel.id) endHover(button, sourceOfInput.id)
            if(button.action=="move") {
                if(type==PointerEventType.Cancel.id) post {move.cancelSource(sourceOfInput.id,"pointer_cancel")}
                else if(type==PointerEventType.Unhover.id) post {move.pointerLost(sourceOfInput.id)}
            } else if(type==PointerEventType.Cancel.id || type==PointerEventType.Unhover.id) cancel(button,sourceOfInput.id)
        }
    }
    private fun beginHover(button: Button, source: Long) = post {
        if (!closed && enabled && visible && (!menuOnly || button.action == "menu") && live()) {
            val previous = hover.action()
            hover.enter(source, button.action)
            if (previous != hover.action()) hoverChanged()
        }
    }

    private fun endHover(button: Button, source: Long) = post {
        val previous = hover.action()
        hover.leave(source, button.action)
        if (previous != hover.action()) hoverChanged()
    }

    private fun pinFace() = if (pinned) WindowControlMeshes.PIN_ACTIVE else WindowControlMeshes.MENU
    private fun resizeFace() = if (resizing) WindowControlMeshes.PIN_ACTIVE else WindowControlMeshes.FOCUS

    fun setPinned(value: Boolean) {
        if (pinned == value) return
        pinned = value
        buttons.firstOrNull { it.action == "pin" }?.face?.setComponent(
            Mesh(Uri.parse(pinFace()), MeshCollision.NoCollision),
        )
    }

    fun setResizing(value: Boolean) {
        if (resizing == value) return
        resizing = value
        buttons.firstOrNull { it.action == "resize" }?.face?.setComponent(
            Mesh(Uri.parse(resizeFace()), MeshCollision.NoCollision),
        )
    }

    fun hoverLabel(): String? = when (hover.action()) {
        "pin" -> if (pinned) "位置の固定を解除" else "現在の位置に固定"
        "menu" -> "ウィンドウメニュー"
        "move" -> "ウィンドウを移動"
        "resize" -> if (resizing) "リサイズを取消" else "リサイズ"
        "close" -> "ウィンドウを閉じる"
        else -> null
    }

    fun ready(): Boolean = enabled && failures == 0L && buttons.size == positions.size &&
        buttons.all { it.listener != null }

    private fun cancel(button: Button,source: Long) {post {if(!closed) {
        button.press.cancel(source);button.tickets.remove(source);button.sources.remove(source);pressed(button,false)
    }}}
    private fun pressed(button: Button,pressed: Boolean) {
        val scale=if(pressed && !NativeSessionHost.themeUi.value.reduced) .78f else .86f
        setAbsoluteScale(button.face,Vector3(button.diameter*scale,button.diameter*scale,button.diameter*.2375f))
    }
    fun setEnabled(value: Boolean) {
        val next=value && failures==0L
        if(closed || enabled==next) return
        enabled=next
        if (!next) hover.clear()
        buttons.forEach {button ->
            button.entity.setComponent(Hittable(if(next && (!menuOnly || button.action=="menu")) MeshCollision.LineTest else MeshCollision.NoCollision))
            if(!next) {cancelSources(button);pressed(button,false)}
        }
    }
    fun setMenuOnly(value:Boolean) {
        if(closed || menuOnly==value) return
        menuOnly=value
        hover.clear()
        for(button in buttons) {
            button.entity.setComponent(Hittable(if(enabled && (!value || button.action=="menu")) MeshCollision.LineTest else MeshCollision.NoCollision))
            if(value && button.action!="menu") {cancelSources(button);pressed(button,false)}
        }
    }
    fun setVisible(value:Boolean) {
        if(closed || visible==value) return
        visible=value
        if (!value) hover.clear()
        for(button in buttons) for(entity in listOf(button.entity,button.face,button.icon)) entity.setComponent(Visible(value))
    }
    /** Short probes stay near this sphere, avoiding another stacked window 25mm away. */
    fun geometryMatches():Boolean {
        if(closed || !enabled || menuOnly || !visible || buttons.size!=positions.size) return false
        for(button in buttons) {
            if(button.listener==null) return false
            val pose=getAbsoluteTransform(button.entity);val scale=getAbsoluteScale(button.entity)
            for((u,v) in listOf(0f to 0f,.3f to 0f,0f to .3f)) {
                val z=-scale.z*kotlin.math.sqrt(.25f-u*u-v*v)
                val hit=sdk.lineSegmentIntersect(pose*Vector3(u*scale.x,v*scale.y,z-.004f),pose*Vector3(u*scale.x,v*scale.y,z+.004f)) ?: return false
                if(hit.entity?.id!=button.entity.id) return false
            }
            for((u,v) in listOf(.65f to 0f,0f to .65f)) {
                val z=-scale.z*.5f
                if(sdk.lineSegmentIntersect(pose*Vector3(u*scale.x,v*scale.y,z-.004f),pose*Vector3(u*scale.x,v*scale.y,z+.004f))?.entity?.id==button.entity.id) return false
            }
        }
        return true
    }
    private fun cancelSources(button: Button) {
        for((source,state) in button.sources.values.toList()) runCatching {sdk.onNoIntersectionInput(source,state,0)}
            .onFailure {failures++;sdkScope?.failed()}
        if(button.sources.isNotEmpty()) runCatching {sdk.resolveInput()}.onFailure {failures++;sdkScope?.failed()}
        button.sources.clear();button.tickets.clear();button.press.clear()
    }
    fun metadata(): JSONObject=JSONObject().put("revision",revision).put("enabled",enabled).put("visible",visible).put("menu_only",menuOnly).put("requests_submitted",submitted).put("rejected",rejected)
        .put("failures",failures).put("entities",buttons.size*3).put("extra_android_displays",0).put("extra_surfaces",0)
        .put("buttons",JSONArray(buttons.map {JSONObject().put("action",it.action).put("entity",it.entity.id.toString())
            .put("ready",it.listener!=null).put("active",when (it.action) {"pin" -> pinned; "resize" -> resizing; else -> null}).put("target",JSONObject(target))}))
    override fun close() {
        if(closed) return
        closed=true
        hover.clear()
        buttons.forEach {button ->
            cancelSources(button)
            runCatching {button.listener?.let {token -> checkNotNull(button.obj).removeInputListener(token);listenerRemoves++}}.onFailure {failures++;sdkScope?.failed()}
            for(entity in listOf(button.icon,button.face,button.entity)) runCatching {destroyEntity(entity)}.onFailure {failures++;sdkScope?.failed()}
        }
        buttons.clear()
    }
    private fun destroyEntity(entity: Entity) {sdkScope?.destroyEntity(entity) ?: entity.destroy();entityDestroys++}
    private fun createEntity(create:()->Entity):Entity = sdkScope?.createEntity(create) ?: create()
    private fun post(action:()->Unit) { sdkScope?.post(action) ?: ui.post { action() } }
    private fun observe(entity:Entity, valid:()->Boolean, received:(SceneObject?,Throwable?)->Unit) {
        val scope=sdkScope
        if(scope!=null) scope.sceneObject(entity, { objects.getSceneObject(entity) ?: objects.replaceOrReuseSceneObjectFuture(entity) }, valid, received)
        else (objects.getSceneObject(entity) ?: objects.replaceOrReuseSceneObjectFuture(entity)).whenComplete {obj,error ->
            ui.post {if(valid()) received(obj,error)}
        }
    }
    companion object {
        private var entityCreates=0L
        private var entityDestroys=0L
        private var listenerAdds=0L
        private var listenerRemoves=0L
        /** Successful SDK owner calls; actual deferred ray retirement is a separate fixture observation. */
        fun resources(): JSONObject=JSONObject().put("entity_create_calls",entityCreates).put("entity_destroy_calls",entityDestroys)
            .put("entity_owners",entityCreates-entityDestroys).put("listener_add_calls",listenerAdds).put("listener_remove_calls",listenerRemoves)
            .put("listener_owners",listenerAdds-listenerRemoves)
        private val PRIMARY=ButtonBits.ButtonTriggerL or ButtonBits.ButtonTriggerR or ButtonBits.ButtonA or ButtonBits.ButtonX
        fun parse(value: JSONObject?): WindowControlLayout? {
            if(value==null) return WindowControlLayout()
            if(value.keys().asSequence().toSet()!=setOf("anchor","offset_m","diameter_m","gap_m")) return null
            val offset=value.optJSONArray("offset_m") ?: return null
            fun number(v: Any?)=(v as? Number)?.toDouble()
            if(offset.length()!=2) return null
            return WindowControlLayout(value.opt("anchor") as? String ?: return null,
                number(offset.opt(0)) ?: return null,number(offset.opt(1)) ?: return null,
                number(value.opt("diameter_m")) ?: return null,number(value.opt("gap_m")) ?: return null).takeIf {it.valid()}
        }
    }
}

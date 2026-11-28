package com.sihoo.blendermcp

import kotlin.math.*

internal enum class GizmoMode { MOVE, ROTATE, SCALE }

internal object BatchTransform {
    fun transformWorld(scene: Scene, ids: Set<String>, axis: Int, mode: GizmoMode, amount: Double, settings:PivotSettings=scene.pivot, active:String?=null): Scene {
        require(axis in 0..2 && amount.isFinite() && mode != GizmoMode.MOVE)
        if (amount == 0.0 || ids.isEmpty()) return scene
        val byId = scene.objects.associateBy { it.id }
        val visible = SceneHierarchy.visibleIds(scene)
        require(ids.all { it in byId }) { "object_not_found" }
        require(ids.all { it in visible }) { "object_hidden" }
        val world = WorldTransforms.calculate(scene)
        val center=OriginPivot.center(scene,ids,active,settings,world)
        val pivot=doubleArrayOf(center.x,center.y,center.z)
        val matrix = doubleArrayOf(1.0,0.0,0.0,0.0, 0.0,1.0,0.0,0.0, 0.0,0.0,1.0,0.0, 0.0,0.0,0.0,1.0)
        if (mode == GizmoMode.ROTATE) {
            val angle=Math.toRadians(amount % 360.0); val c=cos(angle); val s=sin(angle)
            val i=(axis+1)%3; val j=(axis+2)%3
            matrix[i*4+i]=c; matrix[j*4+j]=c; matrix[i*4+j]=s; matrix[j*4+i] = -s
        } else matrix[axis*4+axis]=exp(amount.coerceIn(-4.0,4.0))

        val roots=ids.filter { id ->
            var parent=byId.getValue(id).parentId
            var selectedAncestor=false
            while (parent != null) { if (parent in ids) { selectedAncestor=true; break }; parent=byId.getValue(parent).parentId }
            !selectedAncestor
        }.toSet()
        val updated = scene.copy(objects=scene.objects.map { obj ->
            if (obj.id !in roots) obj else {
                val p=if(settings.mode==PivotMode.INDIVIDUAL)DoubleArray(3){world.getValue(obj.id)[12+it]}else pivot
                val transform=matrix.copyOf()
                for(i in 0..2)transform[12+i]=p[i]-(0..2).sumOf{j->transform[j*4+i]*p[j]}
                val target=WorldTransforms.multiply(transform, world.getValue(obj.id))
                val local=obj.parentId?.let { parent ->
                    val inv=WorldTransforms.inverse(world.getValue(parent)) ?: throw IllegalArgumentException("부모 변환의 역행렬을 구할 수 없습니다")
                    WorldTransforms.multiply(inv,target)
                } ?: target
                WorldTransforms.decompose(obj, local).also { SceneEditor.validate(scene,it) }
            }
        })
        WorldTransforms.calculate(updated)
        return updated
    }
    fun moveWorld(scene: Scene, ids: Set<String>, axis: Int, amount: Double): Scene {
        require(axis in 0..2 && amount.isFinite())
        if (amount == 0.0 || ids.isEmpty()) return scene
        val objects = scene.objects.associateBy { it.id }
        val visible = SceneHierarchy.visibleIds(scene)
        require(ids.all { it in objects }) { "object_not_found" }
        require(ids.all { it in visible }) { "object_hidden" }
        val world = WorldTransforms.calculate(scene)
        val delta = when (axis) { 0 -> D3(amount,0.0,0.0); 1 -> D3(0.0,amount,0.0); else -> D3(0.0,0.0,amount) }
        val roots = ids.filter { id ->
            var parent = objects.getValue(id).parentId
            var selectedAncestor = false
            while (parent != null) { if (parent in ids) { selectedAncestor = true; break }; parent = objects.getValue(parent).parentId }
            !selectedAncestor
        }.toSet()
        val shifts = roots.associateWith { id ->
            objects.getValue(id).parentId?.let { parent ->
                val inv = WorldTransforms.inverse(world.getValue(parent)) ?: throw IllegalArgumentException("부모 변환의 역행렬을 구할 수 없습니다")
                WorldTransforms.transform(inv, delta, 0.0)
            } ?: delta
        }
        val updated = scene.copy(objects = scene.objects.map { obj ->
            val d = shifts[obj.id] ?: return@map obj
            obj.copy(position = Vec3(obj.position.x+d.x, obj.position.y+d.y, obj.position.z+d.z)).also { SceneEditor.validate(scene, it) }
        })
        WorldTransforms.calculate(updated)
        return updated
    }
    fun apply(scene: Scene, ids: Set<String>, axis: Int, mode: GizmoMode, amount: Double): Scene {
        require(axis in 0..2 && amount.isFinite())
        if (amount == 0.0) return scene
        val objects = scene.objects.filter { it.id in ids }
        if (objects.isEmpty()) return scene
        val pivot = Vec3(objects.sumOf { it.position.x } / objects.size, objects.sumOf { it.position.y } / objects.size, objects.sumOf { it.position.z } / objects.size)
        fun component(v: Vec3, index: Int) = listOf(v.x, v.y, v.z)[index]
        fun replace(v: Vec3, value: Double) = when (axis) { 0 -> v.copy(x=value); 1 -> v.copy(y=value); else -> v.copy(z=value) }
        val factor = exp(amount.coerceIn(-4.0, 4.0))
        val angle = Math.toRadians(amount % 360.0)
        val c = cos(angle); val s = sin(angle)
        fun rotate(v: Vec3) = when (axis) {
            0 -> Vec3(v.x, c*v.y-s*v.z, s*v.y+c*v.z)
            1 -> Vec3(c*v.x+s*v.z, v.y, -s*v.x+c*v.z)
            else -> Vec3(c*v.x-s*v.y, s*v.x+c*v.y, v.z)
        }
        fun add(a: Vec3, b: Vec3) = Vec3(a.x+b.x, a.y+b.y, a.z+b.z)
        fun sub(a: Vec3, b: Vec3) = Vec3(a.x-b.x, a.y-b.y, a.z-b.z)
        fun rotation(original: Vec3): Vec3 {
            val x = Math.toRadians(original.x); val y = Math.toRadians(original.y); val z = Math.toRadians(original.z)
            val cx=cos(x); val sx=sin(x); val cy=cos(y); val sy=sin(y); val cz=cos(z); val sz=sin(z)
            val col0 = rotate(Vec3(cz*cy, sz*cy, -sy))
            val col1 = rotate(Vec3(cz*sy*sx-sz*cx, sz*sy*sx+cz*cx, cy*sx))
            val col2 = rotate(Vec3(cz*sy*cx+sz*sx, sz*sy*cx-cz*sx, cy*cx))
            val ry = asin((-col0.z).coerceIn(-1.0, 1.0))
            val rx: Double; val rz: Double
            if (abs(cos(ry)) > 1e-8) { rx = atan2(col1.z, col2.z); rz = atan2(col0.y, col0.x) }
            else { rx = 0.0; rz = atan2(-col1.x, col1.y) }
            return Vec3(Math.toDegrees(rx), Math.toDegrees(ry), Math.toDegrees(rz))
        }
        return scene.copy(objects = scene.objects.map { obj ->
            if (obj.id !in ids) obj else when (mode) {
                GizmoMode.MOVE -> obj.copy(position = replace(obj.position, component(obj.position, axis) + amount))
                GizmoMode.ROTATE -> obj.copy(position = add(pivot, rotate(sub(obj.position, pivot))), rotation = rotation(obj.rotation))
                // shortcut: axis scaling changes object-local scale without shear; add matrix transforms if arbitrary shear is needed.
                GizmoMode.SCALE -> obj.copy(position = replace(obj.position, component(pivot, axis) + (component(obj.position, axis)-component(pivot, axis))*factor), scale = replace(obj.scale, (component(obj.scale, axis)*factor).coerceIn(1e-6, 1e6)))
            }
        })
    }
}

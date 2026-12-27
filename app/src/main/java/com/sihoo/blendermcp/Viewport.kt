package com.sihoo.blendermcp

import android.content.Context
import android.opengl.Matrix
import android.graphics.Canvas
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import java.io.ByteArrayOutputStream
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.view.View
import android.view.Choreographer
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceView
import android.view.ViewConfiguration
import com.google.android.filament.*
import com.google.android.filament.android.FilamentHelper
import com.google.android.filament.android.UiHelper
import com.google.android.filament.filamat.MaterialBuilder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

class Viewport(context: Context) : SurfaceView(context), UiHelper.RendererCallback, Choreographer.FrameCallback {
    companion object { init { Filament.init() } }
    private val engine = Engine.create()
    private val renderer = engine.createRenderer()
    private val world = engine.createScene()
    private val view = engine.createView()
    private val cameraEntity = EntityManager.get().create()
    private val camera = engine.createCamera(cameraEntity)
    private val skybox = Skybox.Builder().color(.07f, .09f, .12f, 1f).build(engine)
    private val light = EntityManager.get().create()
    private val fill = IndirectLight.Builder().irradiance(1, floatArrayOf(1f, 1f, 1f)).intensity(30_000f).build(engine)
    private val material: Material
    private val transparentMaterial: Material
    private val selectedMaterial: MaterialInstance
    private val objectMaterials = mutableMapOf<String, Pair<PbrMaterial, List<MaterialInstance>>>()
    private val texturedOpaque = lazy { buildPbrMaterial(false, true) }
    private val texturedTransparent = lazy { buildPbrMaterial(true, true) }
    private var sceneData = com.sihoo.blendermcp.Scene()
    private var renderedScene = sceneData
    private var matrixScene:com.sihoo.blendermcp.Scene?=null
    private var matrixCache:Map<String,DoubleArray> = emptyMap()
    private fun matricesFor(scene:com.sihoo.blendermcp.Scene):Map<String,DoubleArray>{
        if(matrixScene!==scene){matrixCache=WorldTransforms.calculate(scene);matrixScene=scene}
        return matrixCache
    }
    private var selectedId: String? = null
    private var selectedIds: Set<String> = emptySet()
    internal var gizmoMode = GizmoMode.MOVE
        set(value) { field = value; gizmoOverlay.invalidate() }
    private data class Drag(val axis: GizmoAxis, val original: SceneObject, val originalScene: com.sihoo.blendermcp.Scene, val ids: Set<String>, val mode: GizmoMode, val x: Float, val y: Float, var preview: com.sihoo.blendermcp.Scene, val magnet: MagnetSession, var match: MagnetMatch? = null, val ring: RotationRing? = null, var ringAngle: Double = 0.0, var rotationDegrees: Double = 0.0, var error: String? = null)
    private var drag: Drag? = null
    private data class VertexDrag(
        val axis: GizmoAxis, val objectId: String, val index: Int, val local: Vec3,
        val world: D3, val inverse: DoubleArray, val x: Float, val y: Float, var offset: Double = 0.0
    ) {
        fun delta() = D3(if (axis.axis == 0) offset else 0.0, if (axis.axis == 1) offset else 0.0,
            if (axis.axis == 2) offset else 0.0)
    }
    private var vertexDrag: VertexDrag? = null
    private var vertexObject: String? = null
    private var vertexIndex: Int? = null
    internal val vertexMode get() = vertexObject != null
    internal var onVertexMoved: ((String, Int, Vec3) -> Unit)? = null

    internal fun setVertexMode(enabled: Boolean): Boolean {
        val id = selectedIds.singleOrNull()
        if (enabled && (id == null || sceneData.objects.none { it.id == id && it.meshId != null })) return false
        if (drag != null) cancelDrag()
        vertexDrag = null
        vertexObject = if (enabled) id else null
        vertexIndex = null
        if (enabled) setFlightMode(false)
        gizmoOverlay.invalidate()
        return true
    }

    private fun vertexWorld(): D3? {
        vertexDrag?.let { return it.world + it.delta() }
        val id = vertexObject ?: return null
        val index = vertexIndex ?: return null
        val obj = sceneData.objects.firstOrNull { it.id == id } ?: return null
        val mesh = sceneData.meshes[obj.meshId] ?: return null
        if (index !in 0 until mesh.vertexCount) return null
        return WorldTransforms.transform(matricesFor(sceneData).getValue(id),
            D3(mesh.vertexX(index), mesh.vertexY(index), mesh.vertexZ(index)), 1.0)
    }

    private fun pickVertex(x: Float, y: Float): Int? {
        val id = vertexObject ?: return null
        val obj = sceneData.objects.firstOrNull { it.id == id } ?: return null
        val mesh = sceneData.meshes[obj.meshId] ?: return null
        val matrix = matricesFor(sceneData).getValue(id)
        val tolerance = 24.0 * resources.displayMetrics.density
        val viewOffset = D3(cos(pitch) * sin(yaw), sin(pitch), cos(pitch) * cos(yaw))
        val right = D3(cos(yaw), 0.0, -sin(yaw))
        val up = D3(-sin(pitch) * sin(yaw), cos(pitch), -sin(pitch) * cos(yaw))
        val eye = D3(tx, ty, tz) + viewOffset * distance
        val focal = height / (2.0 * tan(PI / 8))
        var best: Int? = null
        var bestDistance = tolerance
        var bestDepth = Double.POSITIVE_INFINITY
        for (index in 0 until mesh.vertexCount) {
            val relative = WorldTransforms.transform(matrix,
                D3(mesh.vertexX(index), mesh.vertexY(index), mesh.vertexZ(index)), 1.0) - eye
            val depth = -relative.dot(viewOffset)
            if (depth <= .1 || depth >= CameraNavigation.FAR) continue
            val px = width / 2.0 + focal * relative.dot(right) / depth
            val py = height / 2.0 - focal * relative.dot(up) / depth
            val screenDistance = hypot(px - x, py - y)
            if (screenDistance < bestDistance || (screenDistance == bestDistance && depth < bestDepth)) {
                best = index
                bestDistance = screenDistance
                bestDepth = depth
            }
        }
        val index = best ?: return null
        val candidate = WorldTransforms.transform(matrix,
            D3(mesh.vertexX(index), mesh.vertexY(index), mesh.vertexZ(index)), 1.0) - eye
        val length = sqrt(candidate.dot(candidate))
        val hit = ScenePicking.nearestHit(sceneData, Ray(eye, candidate * (1.0 / length),
            length * .1 / bestDepth, length - maxOf(1e-6, length * 1e-6)))
        return index.takeIf { hit == null }
    }

    var snapSettings = SnapSettings()
    var onObjectsTransformed: ((com.sihoo.blendermcp.Scene, com.sihoo.blendermcp.Scene) -> Unit)? = null
    var onObjectSelected: ((String?) -> Unit)? = null
    var onTransformError: ((String) -> Unit)? = null
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var tapCandidate = false
    private var downX = 0f; private var downY = 0f
    private val meshes: Map<Primitive, Mesh>
    private val entities = mutableMapOf<String, Pair<Int, String>>()
    private data class CachedMesh(val geometry: TriangleMesh, val surface: MeshSurface, val mesh: Mesh)
    private val customMeshes = mutableMapOf<String, CachedMesh>()
    private val helper = UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK)
    private var swapChain: SwapChain? = null
    private var running = false
    private var yaw = .65; private var pitch = .45; private var distance = 4.0
    private var tx = 0.0; private var ty = 0.0; private var tz = 0.0
    var focusActive=false
        private set
    var flightMode=false
        private set
    var flightSpeed=40.0
        private set
    private var flightRight=0.0;private var flightForward=0.0
    private var flightUp=false;private var flightDown=false
    private var flightFrame=0L;private var lookPointer=-1
    private var lookX=0f;private var lookY=0f
    fun flightDirection(right:Double,forward:Double){flightRight=right;flightForward=forward}
    fun flightVertical(up:Boolean,pressed:Boolean){if(up)flightUp=pressed else flightDown=pressed}
    fun resetFlightInput(){flightDirection(0.0,0.0);flightUp=false;flightDown=false;flightFrame=0;lookPointer=-1}
    fun cycleFlightSpeed():Double {
        val speeds=CameraNavigation.speeds;flightSpeed=speeds[(speeds.indexOf(flightSpeed)+1)%speeds.size];return flightSpeed
    }
    fun setFlightMode(enabled:Boolean){
        if(drag!=null)cancelDrag()
        vertexDrag = null
        if (enabled && vertexMode) setVertexMode(false)
        resetFlightInput();if(enabled&&focusActive)releaseFocus();flightMode=enabled;tapCandidate=false;previousCount=0
        gizmoOverlay.invalidate()
    }
    private fun cameraPose()=ObservationPose(D3(tx,ty,tz),yaw,pitch,distance,.1,CameraNavigation.FAR)
    private fun applyPose(p:ObservationPose){tx=p.target.x;ty=p.target.y;tz=p.target.z;yaw=p.yaw;pitch=p.pitch;distance=p.distance;updateCamera()}
    fun focusSelection():Boolean {
        if(selectedIds.isEmpty()||width<=0||height<=0)return false
        val pose=runCatching{ObservationFraming.pose(sceneData,ObservationSpec(),width.toDouble()/height,cameraPose(),selectedIds)}.getOrNull()?:return false
        if(pose.distance>CameraNavigation.MAX_DISTANCE)return false
        setFlightMode(false);applyPose(pose.copy(distance=pose.distance.coerceAtLeast(.2)));focusActive=true;return true
    }
    fun releaseFocus(){
        if(!focusActive)return
        focusActive=false
        // Keep eye and direction fixed, but release the selected model as orbit center.
        applyPose(CameraNavigation.release(cameraPose()))
    }
    private var lastX = 0f; private var lastY = 0f; private var lastSpan = 0f; private var previousCount = 0

    private fun buildPbrMaterial(transparent: Boolean, textured: Boolean = false): Material {
        val color = if (textured) "materialParams.baseColor.rgb * texture(materialParams_albedo, getUV0()).rgb"
            else "materialParams.baseColor.rgb"
        MaterialBuilder.init()
        val pkg = try {
            MaterialBuilder().platform(MaterialBuilder.Platform.MOBILE).shading(MaterialBuilder.Shading.LIT)
                .optimization(MaterialBuilder.Optimization.NONE)
                .uniformParameter(MaterialBuilder.UniformType.FLOAT4, "baseColor")
                .uniformParameter(MaterialBuilder.UniformType.FLOAT, "metallic")
                .uniformParameter(MaterialBuilder.UniformType.FLOAT, "roughness")
                .uniformParameter(MaterialBuilder.UniformType.FLOAT3, "emissive")
                .also {
                    if (textured) it.require(MaterialBuilder.VertexAttribute.UV0).samplerParameter(
                        MaterialBuilder.SamplerType.SAMPLER_2D, MaterialBuilder.SamplerFormat.FLOAT,
                        MaterialBuilder.ParameterPrecision.DEFAULT, "albedo")
                }
                .also { if (transparent) it.blending(MaterialBuilder.BlendingMode.TRANSPARENT).depthWrite(false) }
                .material("void material(inout MaterialInputs material) { prepareMaterial(material); material.baseColor = float4($color * materialParams.baseColor.a, materialParams.baseColor.a); material.metallic = materialParams.metallic; material.roughness = materialParams.roughness; material.emissive = float4(materialParams.emissive, 1.0); }")
                .build(engine)
        } finally { MaterialBuilder.shutdown() }
        check(pkg.isValid) { "Filament material compilation failed" }
        val payload = pkg.buffer
        return Material.Builder().payload(payload, payload.remaining()).build(engine)
    }

    private fun createMaterialInstance(value: PbrMaterial, texture: Texture? = null): MaterialInstance {
        val target = if (texture == null) {
            if (value.baseColor.w < 1.0) transparentMaterial else material
        } else {
            if (value.baseColor.w < 1.0) texturedTransparent.value else texturedOpaque.value
        }
        val instance = target.createInstance()
        return try { instance.apply {
            setParameter("baseColor", value.baseColor.x.toFloat(), value.baseColor.y.toFloat(), value.baseColor.z.toFloat(), value.baseColor.w.toFloat())
            texture?.let { setParameter("albedo", it, TextureSampler(TextureSampler.MagFilter.LINEAR, TextureSampler.WrapMode.REPEAT)) }
            setParameter("metallic", value.metallic.toFloat())
            setParameter("roughness", value.roughness.toFloat())
            setParameter("emissive", value.emissive.x.toFloat(), value.emissive.y.toFloat(), value.emissive.z.toFloat())
        } } catch (failure: Throwable) {
            runCatching { engine.destroyMaterialInstance(instance) }
            throw failure
        }
    }

    private data class MaterialRange(val offset: Int, val count: Int, val material: PbrMaterial? = null)
    private data class Mesh(val vertices: VertexBuffer, val indices: IndexBuffer, val box: Box,
                            val ranges: List<MaterialRange>, val texture: Texture?)

    private fun destroyMesh(mesh: Mesh) {
        engine.destroyVertexBuffer(mesh.vertices)
        engine.destroyIndexBuffer(mesh.indices)
        mesh.texture?.let(engine::destroyTexture)
    }
    val gizmoOverlay: View = object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeWidth = 3f * resources.displayMetrics.density
            textSize = 14f * resources.displayMetrics.scaledDensity
            setShadowLayer(3f, 0f, 0f, Color.BLACK)
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if(flightMode)return
            drag?.match?.takeIf { sceneData.objects.none { it.parentId != null } }?.let { match ->
                val target = sceneData.objects.find { it.id == match.targetId }
                val moving = renderedScene.objects.find { it.id == selectedId }
                val from = moving?.let { projectCenter(it.position) }
                val to = target?.let { projectCenter(it.position) }
                paint.color = Color.CYAN
                if (from != null && to != null && moving != null && target != null) {
                    paint.pathEffect = DashPathEffect(floatArrayOf(8f*resources.displayMetrics.density, 5f*resources.displayMetrics.density), 0f)
                    canvas.drawLine(from.x.toFloat(), from.y.toFloat(), to.x.toFloat(), to.y.toFloat(), paint)
                    val endpoints = MagnetGuide.endpoints(moving, target, drag!!.axis.axis, match.kind, sceneData.meshes)
                    val guideStart = projectCenter(endpoints.first); val guideEnd = projectCenter(endpoints.second)
                    if (guideStart != null && guideEnd != null) {
                        canvas.drawLine(guideStart.x.toFloat(), guideStart.y.toFloat(), guideEnd.x.toFloat(), guideEnd.y.toFloat(), paint)
                    }
                    paint.pathEffect = null
                    paint.style = Paint.Style.STROKE
                    canvas.drawCircle(to.x.toFloat(), to.y.toFloat(), 10f*resources.displayMetrics.density, paint)
                    paint.style = Paint.Style.FILL
                }
                paint.color = Color.WHITE
                val relation = when (match.kind) { 0 -> "중심 정렬"; 1, 2 -> "경계 정렬"; else -> "경계 맞춤" }
                canvas.drawText("자석 · ${target?.name?.take(18) ?: "객체"} · $relation", 12f*resources.displayMetrics.density, 28f*resources.displayMetrics.density, paint)
            }
            if (vertexMode) {
                paint.color = Color.WHITE
                val label = vertexIndex?.let { "정점 #$it · 화살표 드래그" } ?: "정점 편집 · 꼭짓점 터치"
                canvas.drawText(label, 12f * resources.displayMetrics.density, 28f * resources.displayMetrics.density, paint)
                vertexWorld()?.let { projectCenter(Vec3(it.x, it.y, it.z)) }?.let {
                    paint.color = Color.YELLOW
                    canvas.drawCircle(it.x.toFloat(), it.y.toFloat(), 5f * resources.displayMetrics.density, paint)
                }
            }
            if (!vertexMode && selectedIds.isNotEmpty() && drag?.match == null) {
                paint.color = Color.WHITE
                val mode = if (gizmoMode == GizmoMode.SCALE) "크기" else "이동 · 회전"
                val control = if (gizmoMode == GizmoMode.SCALE) "핸들" else "화살표 또는 링"
                canvas.drawText("$mode · $control 드래그", 12f*resources.displayMetrics.density, 28f*resources.displayMetrics.density, paint)
            }
            if (!vertexMode && gizmoMode != GizmoMode.SCALE) {
                rotationRings().forEach { ring ->
                    ring.points.forEachIndexed { i, a ->
                        val b = ring.points[(i+1)%ring.points.size]
                        paint.color = Color.rgb(190,198,208); paint.alpha = 255
                        canvas.drawLine(a.x.toFloat(),a.y.toFloat(),b.x.toFloat(),b.y.toFloat(),paint)
                    }
                }
                drag?.takeIf { it.mode == GizmoMode.ROTATE }?.let { paint.color=Color.WHITE; canvas.drawText("${"%.1f".format(it.rotationDegrees)}°",12f*resources.displayMetrics.density,52f*resources.displayMetrics.density,paint) }
            }
            if (vertexMode || gizmoMode != GizmoMode.ROTATE) gizmoAxes().forEach { a ->
                paint.color = intArrayOf(Color.rgb(255,85,85), Color.rgb(90,230,115), Color.rgb(85,160,255))[a.axis]
                val x = a.x.toFloat(); val y = a.y.toFloat(); val ex = (a.x+a.dx).toFloat(); val ey = (a.y+a.dy).toFloat()
                canvas.drawLine(x, y, ex, ey, paint)
                val d = hypot(a.dx, a.dy).coerceAtLeast(1.0)
                val ux = (a.dx/d).toFloat(); val uy = (a.dy/d).toFloat(); val head = 10f*resources.displayMetrics.density
                if (!vertexMode && gizmoMode == GizmoMode.SCALE) {
                    canvas.drawRect(ex-head/2, ey-head/2, ex+head/2, ey+head/2, paint)
                } else {
                    canvas.drawLine(ex, ey, ex-ux*head-uy*head*.55f, ey-uy*head+ux*head*.55f, paint)
                    canvas.drawLine(ex, ey, ex-ux*head+uy*head*.55f, ey-uy*head-ux*head*.55f, paint)
                }
                canvas.drawText(listOf("X", "Y", "Z")[a.axis], ex+6f*resources.displayMetrics.density, ey-6f*resources.displayMetrics.density, paint)
            }
        }
    }
    private fun projectCenter(p: Vec3): GizmoAxis? = GizmoMath.axes(D3(p.x,p.y,p.z), width, height, yaw, pitch, distance, D3(tx,ty,tz), 0.0).firstOrNull()
    private fun gizmoAxes(): List<GizmoAxis> {
        if (vertexMode) {
            val point = vertexWorld() ?: return emptyList()
            return GizmoMath.axes(point, width, height, yaw, pitch, distance, D3(tx, ty, tz),
                20.0 * resources.displayMetrics.density, .82)
        }
        val objects = renderedScene.objects.filter { it.id in selectedIds }
        if (objects.isEmpty()) return emptyList()
        val matrices = matricesFor(renderedScene)
        val center=OriginPivot.center(renderedScene,objects.map{it.id}.toSet(),selectedId,world=matrices)
        val p=Vec3(center.x,center.y,center.z)
        return GizmoMath.axes(D3(p.x.toDouble(), p.y.toDouble(), p.z.toDouble()), width, height, yaw, pitch, distance, D3(tx,ty,tz), 20.0*resources.displayMetrics.density, .82)
    }
    private fun rotationRings(): List<RotationRing> {
        val objects = renderedScene.objects.filter { it.id in selectedIds }
        if (objects.isEmpty()) return emptyList()
        val matrices = matricesFor(renderedScene)
        val p=OriginPivot.center(renderedScene,objects.map{it.id}.toSet(),selectedId,world=matrices)
        return RotationGizmo.rings(p, width, height, yaw, pitch, distance, D3(tx,ty,tz))
    }
    private fun cancelDrag() { drag = null; renderScene(sceneData) }

    init {
        material = buildPbrMaterial(false)
        transparentMaterial = buildPbrMaterial(true)
        selectedMaterial = createMaterialInstance(PbrMaterial(baseColor = Vec4(1.0,.55,.08,1.0)))
        meshes = mapOf(Primitive.CUBE to makeMesh(PrimitiveMesh.geometry(Primitive.CUBE)), Primitive.SPHERE to makeMesh(PrimitiveMesh.geometry(Primitive.SPHERE)))
        LightManager.Builder(LightManager.Type.DIRECTIONAL).color(1f, 1f, 1f).intensity(110_000f)
            .direction(-.5f, -1f, -.7f).castShadows(false).build(engine, light)
        world.addEntity(light); world.skybox = skybox; world.indirectLight = fill
        view.scene = world; view.camera = camera
        camera.setExposure(16f, 1f / 125f, 100f)
        updateCamera()
        helper.renderCallback = this
        helper.attachTo(this)
    }

    private fun makeMesh(geometry: TriangleMesh, surface: MeshSurface = MeshSurface()): Mesh {
        val count = geometry.vertexCount
        val textured = surface.texture != null
        val stride = if (textured) 36 else 28
        val buffer = ByteBuffer.allocateDirect(Math.multiplyExact(count, stride)).order(ByteOrder.nativeOrder())
        val normals = FloatArray(Math.multiplyExact(count, 3))
        geometry.fillNormals(normals)
        val tangent = FloatArray(4)
        for (i in 0 until count) {
            val j = i * 3
            val nx = normals[j]; val ny = normals[j + 1]; val nz = normals[j + 2]
            // Choose a stable tangent even at the sphere poles.
            val length = sqrt(nx * nx + nz * nz)
            val ux = if (length < .001f) 1f else -nz / length
            val uz = if (length < .001f) 0f else nx / length
            val vx = ny * uz; val vy = nz * ux - nx * uz; val vz = -ny * ux
            MathUtils.packTangentFrame(ux, 0f, uz, vx, vy, vz, nx, ny, nz, tangent)
            buffer.putFloat(geometry.vertexX(i).toFloat()).putFloat(geometry.vertexY(i).toFloat()).putFloat(geometry.vertexZ(i).toFloat())
            buffer.putFloat(tangent[0]).putFloat(tangent[1]).putFloat(tangent[2]).putFloat(tangent[3])
            if (textured) {
                val uv = surface.uv[i]
                buffer.putFloat(uv?.first?.toFloat() ?: 0f).putFloat(uv?.second?.toFloat() ?: 0f)
            }
        }
        buffer.flip()
        var vb: VertexBuffer? = null
        var ib: IndexBuffer? = null
        var texture: Texture? = null
        try {
            vb = VertexBuffer.Builder().bufferCount(1).vertexCount(count)
                .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, stride)
                .attribute(VertexBuffer.VertexAttribute.TANGENTS, 0, VertexBuffer.AttributeType.FLOAT4, 12, stride)
                .also { if (textured) it.attribute(VertexBuffer.VertexAttribute.UV0, 0, VertexBuffer.AttributeType.FLOAT2, 28, stride) }
                .build(engine)
            vb.setBufferAt(engine, 0, buffer)
            val indexData = ByteBuffer.allocateDirect(geometry.indexBufferBytes()).order(ByteOrder.nativeOrder())
            val ranges = mutableListOf<MaterialRange>()
            if (surface.faces.isEmpty()) {
                geometry.writeIndices(indexData)
                ranges += MaterialRange(0, geometry.indexCount)
            } else {
                fun appendFace(face: Int) {
                    for (corner in 0..2) indexData.putInt(geometry.indexAt(face * 3 + corner))
                }
                val baseCount = geometry.indexCount - surface.faces.size * 3
                if (baseCount > 0) {
                    for (face in 0 until geometry.indexCount / 3) if (face !in surface.faces) appendFace(face)
                    ranges += MaterialRange(0, baseCount)
                }
                for ((value, entries) in surface.faces.entries.groupBy { it.value }) {
                    ranges += MaterialRange(indexData.position() / 4, entries.size * 3, value)
                    entries.forEach { appendFace(it.key) }
                }
            }
            indexData.flip()
            ib = IndexBuffer.Builder().indexCount(geometry.indexCount).bufferType(IndexBuffer.Builder.IndexType.UINT).build(engine)
            ib.setBuffer(engine, indexData)
            var minX=Double.POSITIVE_INFINITY; var minY=minX; var minZ=minX
            var maxX=Double.NEGATIVE_INFINITY; var maxY=maxX; var maxZ=maxX
            for (i in 0 until count) {
                val x=geometry.vertexX(i).toDouble(); val y=geometry.vertexY(i).toDouble(); val z=geometry.vertexZ(i).toDouble()
                minX=minOf(minX,x); minY=minOf(minY,y); minZ=minOf(minZ,z)
                maxX=maxOf(maxX,x); maxY=maxOf(maxY,y); maxZ=maxOf(maxZ,z)
            }
            val box = Box(((minX+maxX)/2).toFloat(), ((minY+maxY)/2).toFloat(), ((minZ+maxZ)/2).toFloat(),
                ((maxX-minX)/2).toFloat().coerceAtLeast(.00001f), ((maxY-minY)/2).toFloat().coerceAtLeast(.00001f), ((maxZ-minZ)/2).toFloat().coerceAtLeast(.00001f))
            surface.texture?.let { image ->
                val bytes = image.pixels()
                val pixels = ByteBuffer.allocateDirect(bytes.size).apply { put(bytes); flip() }
                val created = Texture.Builder().width(image.width).height(image.height).levels(1)
                    .sampler(Texture.Sampler.SAMPLER_2D).format(Texture.InternalFormat.SRGB8_A8).build(engine)
                texture = created
                created.setImage(engine, 0, Texture.PixelBufferDescriptor(pixels, Texture.Format.RGBA, Texture.Type.UBYTE, 1))
            }
            return Mesh(requireNotNull(vb), requireNotNull(ib), box, ranges, texture)
        } catch (failure: Throwable) {
            texture?.let { runCatching { engine.destroyTexture(it) } }
            ib?.let { runCatching { engine.destroyIndexBuffer(it) } }
            vb?.let { runCatching { engine.destroyVertexBuffer(it) } }
            throw failure
        }
    }

    fun setScene(scene: com.sihoo.blendermcp.Scene, selected: String?, selection: Set<String>) {
        val previous = renderedScene
        val oldSelected = selectedId; val oldSelection = selectedIds
        val oldScene = sceneData
        drag = null
        vertexDrag = null
        try {
            val visible = SceneHierarchy.visibleIds(scene)
            selectedId = selected?.takeIf { it in visible }
            selectedIds = if (selection.all { it in visible }) selection else emptySet()
            if(focusActive&&selectedIds!=oldSelection)releaseFocus()
            sceneData = scene
            renderScene(scene)
            if (vertexMode && (selectedIds.singleOrNull() != vertexObject ||
                    scene.objects.none { it.id == vertexObject && it.meshId != null })) setVertexMode(false)
        } catch (failure: Throwable) {
            sceneData = oldScene; selectedId = oldSelected; selectedIds = oldSelection
            runCatching { renderScene(previous) }
            renderedScene = previous
            throw failure
        }
    }
    private fun renderScene(scene: com.sihoo.blendermcp.Scene) {
        renderedScene = scene
        val settings = scene.lighting
        val lighting = engine.lightManager
        val directional = lighting.getInstance(light)
        val direction = settings.direction.d3().normalized()
        lighting.setDirection(directional, direction.x.toFloat(), direction.y.toFloat(), direction.z.toFloat())
        lighting.setColor(directional, settings.color.x.toFloat(), settings.color.y.toFloat(), settings.color.z.toFloat())
        lighting.setIntensity(directional, settings.intensity.toFloat())
        fill.setIntensity(settings.ambient.toFloat())
        val bg = settings.background
        skybox.setColor(bg.x.toFloat(), bg.y.toFloat(), bg.z.toFloat(), 1f)
        val matrices = matricesFor(scene)
        val visible = SceneHierarchy.visibleIds(scene)
        val wanted = scene.objects.filter { it.id in visible }.associateBy { it.id }
        fun key(obj: SceneObject) = when {
            obj.surface.hasAppearance -> "surface:${obj.id}"
            else -> obj.meshId ?: obj.primitive.name
        }
        val meshOwners = scene.objects.filter { it.meshId != null }.associateBy(::key)
        val changed = customMeshes.keys.filter { id ->
            val obj = meshOwners[id]
            val cached = customMeshes.getValue(id)
            obj == null || scene.meshes[obj.meshId] !== cached.geometry || (obj.surface.takeIf { it.hasAppearance } ?: MeshSurface()) != cached.surface
        }.toSet()
        entities.keys.toList().filter { id ->
            val entityKey = entities[id]?.second
            wanted[id]?.let(::key) != entityKey || entityKey in changed
        }.forEach { removeEntity(it) }
        changed.forEach { id -> customMeshes.remove(id)?.mesh?.let(::destroyMesh) }

        wanted.values.forEach { obj ->
            val geometry = obj.meshId?.let { scene.meshes.getValue(it) }
            val mesh = if (geometry == null) meshes.getValue(obj.primitive) else customMeshes.getOrPut(key(obj)) {
                val surface = obj.surface.takeIf { it.hasAppearance } ?: MeshSurface()
                CachedMesh(geometry, surface, makeMesh(geometry, surface))
            }.mesh
            val entity = entities[obj.id]?.first ?: run {
                val id = EntityManager.get().create()
                try {
                    val builder = RenderableManager.Builder(mesh.ranges.size).boundingBox(mesh.box)
                    mesh.ranges.forEachIndexed { slot, range ->
                        builder.geometry(slot, RenderableManager.PrimitiveType.TRIANGLES, mesh.vertices, mesh.indices, range.offset, range.count)
                            .material(slot, material.defaultInstance)
                    }
                    builder.castShadows(false).receiveShadows(false).build(engine, id)
                    world.addEntity(id)
                    entities[obj.id] = id to key(obj)
                    id
                } catch (failure: Throwable) {
                    runCatching { world.removeEntity(id) }
                    runCatching { engine.destroyEntity(id) }
                    runCatching { EntityManager.get().destroy(id) }
                    throw failure
                }
            }
            val previous = objectMaterials[obj.id]
            val instances = if (previous?.first == obj.material) previous.second else {
                val created = mutableListOf<MaterialInstance>()
                try {
                    mesh.ranges.forEach { created += createMaterialInstance(it.material ?: obj.material, mesh.texture) }
                } catch (failure: Throwable) {
                    created.forEach(engine::destroyMaterialInstance)
                    throw failure
                }
                objectMaterials[obj.id] = obj.material to created
                created
            }
            val manager = engine.renderableManager
            val renderable = manager.getInstance(entity)
            instances.forEachIndexed { slot, instance ->
                val highlight = obj.id in selectedIds && !obj.surface.hasAppearance
                manager.setMaterialInstanceAt(renderable, slot, if (highlight) selectedMaterial else instance)
            }
            if (previous?.first != obj.material) previous?.second?.forEach(engine::destroyMaterialInstance)
            val source = matrices.getValue(obj.id)
            engine.transformManager.setTransform(engine.transformManager.getInstance(entity), FloatArray(16) { source[it].toFloat() })
        }
        gizmoOverlay.invalidate()
    }

    private fun removeEntity(id: String) {
        entities.remove(id)?.first?.let { world.removeEntity(it); engine.destroyEntity(it); EntityManager.get().destroy(it) }
        objectMaterials.remove(id)?.second?.forEach(engine::destroyMaterialInstance)
    }
    fun resume() { if (!running) { running = true; Choreographer.getInstance().postFrameCallback(this) } }
    fun pause() { vertexDrag = null; if (drag != null) cancelDrag(); resetFlightInput(); running = false; Choreographer.getInstance().removeFrameCallback(this) }
    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        Choreographer.getInstance().postFrameCallback(this)
        if(flightMode){
            val dt=if(flightFrame==0L)0.0 else (frameTimeNanos-flightFrame)/1e9
            flightFrame=frameTimeNanos
            val vertical=(if(flightUp)1.0 else 0.0)-(if(flightDown)1.0 else 0.0)
            if(flightRight!=0.0||flightForward!=0.0||vertical!=0.0){
                val delta=CameraNavigation.movement(yaw,flightRight,flightForward,vertical,flightSpeed,dt)
                val next=D3(tx,ty,tz)+delta
                if(listOf(next.x,next.y,next.z).all{it.isFinite()&&abs(it)<=1e7}){tx=next.x;ty=next.y;tz=next.z;updateCamera()}
            }
        }
        swapChain?.let { if (helper.isReadyToRender && renderer.beginFrame(it, frameTimeNanos)) { renderer.render(view); renderer.endFrame() } }
    }
    override fun onNativeWindowChanged(surface: Surface) { swapChain?.let { engine.destroySwapChain(it) }; swapChain = engine.createSwapChain(surface) }
    override fun onDetachedFromSurface() { swapChain?.let { engine.destroySwapChain(it); engine.flushAndWait() }; swapChain = null }
    override fun onResized(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        view.viewport = ViewportRect(width, height)
        camera.setProjection(45.0, width.toDouble() / height, .1, CameraNavigation.FAR, Camera.Fov.VERTICAL)
        gizmoOverlay.invalidate()
        FilamentHelper.synchronizePendingFrames(engine)
    }
    private fun ViewportRect(width: Int, height: Int) = com.google.android.filament.Viewport(0, 0, width, height)
    fun destroy() {
        pause(); if (observationCleanup != null) { engine.flushAndWait(); observationCleanup?.invoke() }; helper.detach(); entities.keys.toList().forEach { removeEntity(it) }
        world.removeEntity(light); engine.destroyEntity(light); EntityManager.get().destroy(light)
        view.scene = null; view.camera = null; world.skybox = null; world.indirectLight = null
        meshes.values.forEach(::destroyMesh)
        customMeshes.values.forEach { destroyMesh(it.mesh) }
        customMeshes.clear()
        if (texturedOpaque.isInitialized()) engine.destroyMaterial(texturedOpaque.value)
        if (texturedTransparent.isInitialized()) engine.destroyMaterial(texturedTransparent.value)
        engine.destroyMaterialInstance(selectedMaterial); engine.destroyMaterial(transparentMaterial); engine.destroyMaterial(material); engine.destroyIndirectLight(fill); engine.destroySkybox(skybox); engine.destroyView(view); engine.destroyScene(world)
        engine.destroyCameraComponent(cameraEntity); EntityManager.get().destroy(cameraEntity); engine.destroyRenderer(renderer); engine.destroy()
    }
    private var captureBusy = false
    /** Captures only the Filament surface; overlay views are intentionally not included. */
    fun captureViewport(callback: (ByteArray?, String?) -> Unit) {
        if (captureBusy) { callback(null, "capture_busy"); return }
        if (!running || width <= 0 || height <= 0 || !holder.surface.isValid) { callback(null, "capture_unavailable"); return }
        val (w, h) = CaptureSizing.dimensions(width, height)
        val bitmap = try { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) } catch (_: Exception) { callback(null, "capture_failed"); return }
        val main = Handler(Looper.getMainLooper())
        var finished = false
        captureBusy = true
        val timeout = Runnable { if (!finished) { finished = true; callback(null, "capture_timeout") } }
        main.postDelayed(timeout, 10000)
        try {
            PixelCopy.request(this, bitmap, { code ->
                if (finished) { bitmap.recycle(); captureBusy = false }
                else if (code != PixelCopy.SUCCESS || !running) {
                    finished = true; main.removeCallbacks(timeout); bitmap.recycle(); captureBusy = false
                    callback(null, "capture_unavailable")
                } else {
                    Thread {
                        val bytes = try {
                            val stream = ByteArrayOutputStream()
                            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 70, stream)) null else stream.toByteArray().takeIf { it.size in 1..262144 }
                        } catch (_: Exception) { null } finally { bitmap.recycle() }
                        main.post {
                            captureBusy = false
                            if (!finished) {
                                finished = true; main.removeCallbacks(timeout)
                                if (bytes == null) callback(null, "capture_failed") else callback(bytes, null)
                            }
                        }
                    }.start()
                }
            }, main)
        } catch (_: Exception) {
            if (!finished) { finished = true; main.removeCallbacks(timeout); bitmap.recycle(); captureBusy = false; callback(null, "capture_failed") }
        }
    }
    /** Separate offscreen Filament view/camera; never changes the user's camera or selection. */
    private var observationCleanup: (() -> Unit)? = null
    internal fun captureObservation(spec: ObservationSpec, callback: (ByteArray?, String?) -> Unit) {
        if (captureBusy) { callback(null,"capture_busy"); return }
        if (!running || drag != null || width <= 0 || height <= 0) { callback(null,"capture_unavailable"); return }
        val factor = spec.maxDimension.toDouble()/maxOf(width,height)
        val w=(width*factor).toInt().coerceIn(1,spec.maxDimension)
        val h=(height*factor).toInt().coerceIn(1,spec.maxDimension)
        val pixels=w.toLong()*h
        val mem=android.app.ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(mem)
        if (pixels*12 > ScriptLimits.javaAvailable()/2 || pixels*64 > (mem.availMem-mem.threshold).coerceAtLeast(0)/2) {
            callback(null,"capture_memory_budget"); return
        }
        val pose=try {
            ObservationFraming.pose(sceneData,spec,w.toDouble()/h,cameraPose())
        } catch (e: Exception) {
            callback(null,e.message?.takeIf { it in setOf("capture_target_not_found","capture_target_not_visible","capture_camera_not_found") } ?: "capture_failed"); return
        }
        val main=Handler(Looper.getMainLooper())
        var obsView: com.google.android.filament.View?=null
        var obsCameraId: Int?=null
        var color: Texture?=null; var depth: Texture?=null; var target: RenderTarget?=null
        var finished=false; var cleaned=false
        val timeout=Runnable { if(!finished){ finished=true; callback(null,"capture_timeout") } }
        fun cleanup() {
            if(cleaned) return
            cleaned=true; observationCleanup=null
            obsView?.let { runCatching { it.renderTarget=null; it.camera=null; it.scene=null; engine.destroyView(it) } }
            target?.let { runCatching { engine.destroyRenderTarget(it) } }
            color?.let { runCatching { engine.destroyTexture(it) } }
            depth?.let { runCatching { engine.destroyTexture(it) } }
            obsCameraId?.let { runCatching { engine.destroyCameraComponent(it); EntityManager.get().destroy(it) } }
        }
        captureBusy=true
        observationCleanup={ finished=true; main.removeCallbacks(timeout); cleanup(); captureBusy=false }
        try {
            val buffer=ByteBuffer.allocateDirect(Math.multiplyExact(Math.multiplyExact(w,h),4)).order(ByteOrder.nativeOrder())
            val cameraId=EntityManager.get().create(); obsCameraId=cameraId
            val observer=engine.createCamera(cameraId)
            val eye=pose.eye(); val up=pose.up()
            observer.setExposure(16f,1f/125f,100f)
            observer.setProjection(if (spec.view == "saved") requireNotNull(sceneData.shot).fov else 45.0, w.toDouble()/h, pose.near, pose.far, Camera.Fov.VERTICAL)
            observer.lookAt(eye.x,eye.y,eye.z,pose.target.x,pose.target.y,pose.target.z,up.x,up.y,up.z)
            val c=Texture.Builder().width(w).height(h).levels(1).sampler(Texture.Sampler.SAMPLER_2D)
                .format(Texture.InternalFormat.RGBA8).usage(Texture.Usage.COLOR_ATTACHMENT or Texture.Usage.SAMPLEABLE or Texture.Usage.BLIT_SRC).build(engine)
            color=c
            val d=Texture.Builder().width(w).height(h).levels(1).sampler(Texture.Sampler.SAMPLER_2D)
                .format(Texture.InternalFormat.DEPTH24).usage(Texture.Usage.DEPTH_ATTACHMENT).build(engine)
            depth=d
            val t=RenderTarget.Builder().texture(RenderTarget.AttachmentPoint.COLOR,c).texture(RenderTarget.AttachmentPoint.DEPTH,d).build(engine)
            target=t
            val v=engine.createView(); obsView=v; v.scene=world; v.camera=observer
            v.viewport=ViewportRect(w,h); v.renderTarget=t
            // Readback runs asynchronously; the direct buffer and GPU resources remain live until callback.
            main.postDelayed(timeout,10000)
            renderer.renderStandaloneView(v)
            val descriptor=Texture.PixelBufferDescriptor(buffer,Texture.Format.RGBA,Texture.Type.UBYTE,1)
            descriptor.setCallback(main,Runnable {
                cleanup()
                if(finished){captureBusy=false;return@Runnable}
                Thread {
                    val bytes=try {
                        val argb=IntArray(w*h)
                        for(y in 0 until h) for(x in 0 until w){
                            val at=(y*w+x)*4
                            val r=buffer.get(at).toInt() and 255; val g=buffer.get(at+1).toInt() and 255; val b=buffer.get(at+2).toInt() and 255
                            argb[y*w+x]=(255 shl 24) or (r shl 16) or (g shl 8) or b
                        }
                        val bmp=Bitmap.createBitmap(argb,w,h,Bitmap.Config.ARGB_8888)
                        try {
                            var result: ByteArray?=null
                            for(q in listOf(85,70,50,30)){
                                val out=ByteArrayOutputStream()
                                if(bmp.compress(Bitmap.CompressFormat.JPEG,q,out) && out.size() in 1..(2*1024*1024)){result=out.toByteArray();break}
                            }
                            result
                        } finally {bmp.recycle()}
                    } catch(_: Throwable){null}
                    main.post {
                        captureBusy=false
                        if(!finished){finished=true;main.removeCallbacks(timeout);callback(bytes,if(bytes==null)"capture_failed" else null)}
                    }
                }.start()
            })
            renderer.readPixels(t,0,0,w,h,descriptor)
            engine.flush()
        } catch (_: Throwable) {
            runCatching { engine.flushAndWait() }; cleanup(); captureBusy=false
            if(!finished){finished=true; main.removeCallbacks(timeout);callback(null,"capture_failed")}
        }
    }
    private fun updateCamera() {
        val cp = cos(pitch)
        camera.lookAt(tx + distance * cp * sin(yaw), ty + distance * sin(pitch), tz + distance * cp * cos(yaw), tx, ty, tz, 0.0, 1.0, 0.0)
        gizmoOverlay.invalidate()
    }
    override fun performClick(): Boolean { super.performClick(); return true }
    internal var previewOnly=false
        set(value){
            if(value && vertexMode)setVertexMode(false)
            field=value
        }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if(flightMode){
            when(event.actionMasked){
                MotionEvent.ACTION_DOWN->{lookPointer=event.getPointerId(0);lookX=event.x;lookY=event.y;parent?.requestDisallowInterceptTouchEvent(true)}
                MotionEvent.ACTION_MOVE->{val i=event.findPointerIndex(lookPointer);if(i>=0){
                    val x=event.getX(i);val y=event.getY(i)
                    applyPose(CameraNavigation.look(cameraPose(),(x-lookX).toDouble(),(y-lookY).toDouble()))
                    lookX=x;lookY=y
                }}
                MotionEvent.ACTION_POINTER_UP->{if(event.getPointerId(event.actionIndex)==lookPointer)lookPointer=-1}
                MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL->{lookPointer=-1;parent?.requestDisallowInterceptTouchEvent(false)}
            }
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y; tapCandidate = true
                if(previewOnly){
                    previousCount=0
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                val obj = sceneData.objects.find { it.id == selectedId }
                val tolerance = 24.0*resources.displayMetrics.density
                if (vertexMode) {
                    val index = vertexIndex
                    val world = vertexWorld()
                    val axis = gizmoAxes().mapNotNull { a ->
                        a.hit(event.x.toDouble(), event.y.toDouble(), tolerance)?.let { a to it }
                    }.minByOrNull { it.second }?.first
                    if (axis != null && obj != null && index != null && world != null) {
                        val inverse = WorldTransforms.inverse(matricesFor(sceneData).getValue(obj.id))
                        if (inverse != null) {
                            val local = sceneData.meshes.getValue(requireNotNull(obj.meshId)).vertices[index]
                            vertexDrag = VertexDrag(axis, obj.id, index, local, world, inverse, event.x, event.y)
                        } else onTransformError?.invoke("singular_transform")
                        tapCandidate = false
                    }
                    previousCount = 0
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                val ringHit = if (gizmoMode != GizmoMode.SCALE) rotationRings().mapNotNull { ring -> ring.hit(event.x.toDouble(), event.y.toDouble(), tolerance)?.let { ring to it } }.minByOrNull { it.second.distance } else null
                val axisHit = if (gizmoMode != GizmoMode.ROTATE) gizmoAxes().mapNotNull { a -> a.hit(event.x.toDouble(), event.y.toDouble(), tolerance)?.let { a to it } }.minByOrNull { it.second }
                    else null
                val useRing = ringHit != null && (axisHit == null || ringHit.second.distance < axisHit.second)
                val axis = when { useRing -> GizmoAxis(ringHit!!.first.axis,0.0,0.0,0.0,0.0,1.0,1.0,0.0); axisHit != null -> axisHit.first; else -> null }
                val mode = if (useRing) GizmoMode.ROTATE else gizmoMode
                if (axis != null && obj != null) {
                    val byId = sceneData.objects.associateBy { it.id }
                    val visible = SceneHierarchy.visibleIds(sceneData)
                    val targets = sceneData.objects.filter { target ->
                        var p = target.parentId
                        var descendant = false
                        while (p != null) { if (p == obj.id) { descendant = true; break }; p = byId.getValue(p).parentId }
                        target.id in visible && !descendant
                    }
                    drag = Drag(axis, obj, sceneData, selectedIds, mode, event.x, event.y, sceneData, MagnetSession(obj, targets, axis.axis, snapSettings, sceneData.meshes, WorldTransforms.calculate(sceneData)), ring=if (useRing) ringHit!!.first else null, ringAngle=if (useRing) ringHit!!.second.angle else 0.0); tapCandidate = false
                }
                previousCount = 0; parent?.requestDisallowInterceptTouchEvent(true); return true
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                if (drag != null) cancelDrag()
                vertexDrag = null
                gizmoOverlay.invalidate()
                tapCandidate = false; previousCount = 0; parent?.requestDisallowInterceptTouchEvent(true); return true
            }
            MotionEvent.ACTION_UP -> {
                val movedVertex = vertexDrag
                if (movedVertex != null) {
                    vertexDrag = null
                    if (movedVertex.offset != 0.0) {
                        val offset = WorldTransforms.transform(movedVertex.inverse, movedVertex.delta(), 0.0)
                        val local = movedVertex.local
                        onVertexMoved?.invoke(movedVertex.objectId, movedVertex.index,
                            Vec3(local.x + offset.x, local.y + offset.y, local.z + offset.z))
                    }
                    gizmoOverlay.invalidate()
                    previousCount = 0
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return true
                }
                val completed = drag
                if (completed != null) {
                    drag = null; renderScene(sceneData)
                    if (completed.error != null) onTransformError?.invoke(completed.error!!)
                    else if (completed.preview != completed.originalScene) onObjectsTransformed?.invoke(completed.originalScene, completed.preview)
                    previousCount = 0; parent?.requestDisallowInterceptTouchEvent(false); return true
                }
                if (tapCandidate && hypot(event.x - downX, event.y - downY) <= touchSlop && event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout() && width > 0 && height > 0) {
                    val ray = ScenePicking.cameraRay(event.x, event.y, width, height, yaw, pitch, distance, D3(tx, ty, tz))
                    if (vertexMode) {
                        vertexIndex = pickVertex(event.x, event.y)
                        gizmoOverlay.invalidate()
                    } else onObjectSelected?.invoke(ScenePicking.pick(sceneData, ray))
                    performClick()
                }
                tapCandidate = false; previousCount = 0; parent?.requestDisallowInterceptTouchEvent(false); return true
            }
            MotionEvent.ACTION_CANCEL -> { vertexDrag = null; gizmoOverlay.invalidate(); if (drag != null) cancelDrag(); tapCandidate = false; previousCount = 0; parent?.requestDisallowInterceptTouchEvent(false); return true }
            MotionEvent.ACTION_MOVE -> {
                vertexDrag?.let {
                    it.offset = it.axis.drag((event.x - it.x).toDouble(), (event.y - it.y).toDouble())
                    gizmoOverlay.invalidate()
                    return true
                }
                val activeDrag = drag
                if (activeDrag != null) {
                    activeDrag.ring?.nearest(event.x.toDouble(), event.y.toDouble(), activeDrag.ringAngle)?.let { hit ->
                        val delta = wrapAngle(hit.angle-activeDrag.ringAngle)
                        if (kotlin.math.abs(delta) <= Math.PI/2) { activeDrag.rotationDegrees += Math.toDegrees(delta); activeDrag.ringAngle = hit.angle }
                    }
                    val offset = activeDrag.axis.drag((event.x-activeDrag.x).toDouble(), (event.y-activeDrag.y).toDouble())
                    val amount = when (activeDrag.mode) {
                        GizmoMode.MOVE -> offset
                        GizmoMode.ROTATE -> activeDrag.rotationDegrees
                        GizmoMode.SCALE -> offset / activeDrag.axis.units
                    }
                    val moved = try {
                        val result = if (activeDrag.mode == GizmoMode.MOVE) {
                            val delta = if (activeDrag.ids.size == 1) {
                                val result = activeDrag.magnet.move(offset)
                                activeDrag.match = result.match
                                val matrix = WorldTransforms.calculate(activeDrag.originalScene).getValue(activeDrag.original.id)
                                val coord = when (activeDrag.axis.axis) { 0 -> result.position.x; 1 -> result.position.y; else -> result.position.z }
                                coord - matrix[12 + activeDrag.axis.axis]
                            } else amount
                            BatchTransform.moveWorld(activeDrag.originalScene, activeDrag.ids, activeDrag.axis.axis, delta)
                        } else BatchTransform.transformWorld(activeDrag.originalScene, activeDrag.ids, activeDrag.axis.axis, activeDrag.mode, amount,activeDrag.originalScene.pivot,activeDrag.original.id)
                        activeDrag.error = null
                        result
                    } catch (e: IllegalArgumentException) { activeDrag.error = e.message ?: "변환할 수 없습니다"; activeDrag.match = null; activeDrag.originalScene }
                    activeDrag.preview = moved
                    renderScene(moved)
                    return true
                }
                if (hypot(event.x - downX, event.y - downY) > touchSlop) tapCandidate = false
                val count = event.pointerCount.coerceAtMost(2)
                val x = if (count == 2) (event.getX(0) + event.getX(1)) / 2 else event.getX(0)
                val y = if (count == 2) (event.getY(0) + event.getY(1)) / 2 else event.getY(0)
                val span = if (count == 2) hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1)) else 0f
                if (previousCount == count) {
                    val dx = (x - lastX).toDouble(); val dy = (y - lastY).toDouble()
                    if (count == 1) { yaw -= dx * .008; pitch = (pitch + dy * .008).coerceIn(-1.5, 1.5) }
                    else {
                        val factor = 2.0 * distance * tan(PI / 8) / height.coerceAtLeast(1)
                        tx += (-dx * cos(yaw) - dy * sin(pitch) * sin(yaw)) * factor
                        ty += dy * cos(pitch) * factor
                        tz += (dx * sin(yaw) - dy * sin(pitch) * cos(yaw)) * factor
                        if (span > 1f && lastSpan > 1f) distance = (distance * lastSpan / span).coerceIn(.2, CameraNavigation.MAX_DISTANCE)
                    }
                    updateCamera()
                }
                lastX = x; lastY = y; lastSpan = span; previousCount = count
                return true
            }
        }
        return true
    }
}

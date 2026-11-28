package com.sihoo.blendermcp

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/** Bounded GLB 2.0 reader. Geometry is baked into editor-local meshes; external assets are never opened. */
internal object GlbImporter {
    const val MAX_FILE_BYTES = 128 * 1024 * 1024
    const val MAX_PRIMITIVES = 1024
    const val MAX_VERTICES = 1_000_000
    const val MAX_INDICES = 3_000_000
    const val MAX_JSON_BYTES = 16 * 1024 * 1024
    private const val MAX_NODES = 2048
    private const val MAX_NODE_DEPTH = 128
    private const val GLB_MAGIC = 0x46546C67
    private const val JSON_CHUNK = 0x4E4F534A
    private const val BIN_CHUNK = 0x004E4942

    fun parse(bytes: ByteArray, cancelled: () -> Boolean = { false }, progress: (Int, Int) -> Unit = { _, _ -> }, preflight: (Int, Int) -> Unit = { _, _ -> }): List<MeshDraft> {
        require(bytes.size in 20..MAX_FILE_BYTES) { "GLB 파일은 128 MiB 이하이어야 합니다" }
        val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(input.int == GLB_MAGIC && input.int == 2 && input.int == bytes.size) { "올바른 GLB 2.0 파일이 아닙니다" }
        var json: String? = null
        var binOffset = -1
        var binLength = 0
        while (input.remaining() >= 8) {
            check(!cancelled()) { "가져오기가 취소되었습니다" }
            val length = input.int
            val type = input.int
            require(length >= 0 && length <= input.remaining() && length % 4 == 0) { "잘못된 GLB 청크 경계" }
            when (type) {
                JSON_CHUNK -> { require(json == null && binOffset < 0 && length <= MAX_JSON_BYTES); val data = ByteArray(length); input.get(data); json = data.toString(Charsets.UTF_8).trimEnd('\u0000', ' ', '\n', '\r', '\t') }
                BIN_CHUNK -> { require(json != null && binOffset < 0); binOffset = input.position(); binLength = length; input.position(input.position() + length) }
                else -> throw IllegalArgumentException("지원하지 않는 GLB 청크")
            }
        }
        require(!input.hasRemaining() && json != null) { "GLB JSON 청크가 없습니다" }
        val root = JSONObject(json!!)
        require(root.optJSONObject("asset")?.optString("version") == "2.0") { "glTF 2.0만 지원합니다" }
        require(!root.has("extensionsUsed") && !root.has("extensionsRequired")) { "glTF 확장은 현재 지원하지 않습니다" }
        val buffers = root.optJSONArray("buffers") ?: throw IllegalArgumentException("GLB 버퍼가 없습니다")
        require(buffers.length() == 1 && !buffers.getJSONObject(0).has("uri")) { "내장 BIN 버퍼 하나만 지원합니다" }
        require(binOffset >= 0) { "GLB BIN 청크가 없습니다" }
        val declaredBuffer = buffers.getJSONObject(0).getInt("byteLength")
        require(declaredBuffer in 1..binLength)
        val binary = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        val views = root.optJSONArray("bufferViews") ?: JSONArray()
        val accessors = root.optJSONArray("accessors") ?: JSONArray()
        val meshes = root.optJSONArray("meshes") ?: JSONArray()
        val nodes = root.optJSONArray("nodes") ?: JSONArray()
        val materials = root.optJSONArray("materials") ?: JSONArray()
        require(nodes.length() <= MAX_NODES && views.length() <= 4096 && accessors.length() <= 4096 && meshes.length() <= 2048 && materials.length() <= 1024) { "GLB 구조가 가져오기 한도를 초과했습니다" }
        if (root.has("images")) {
            val images = root.getJSONArray("images")
            for (i in 0 until images.length()) require(images.getJSONObject(i).has("bufferView") && !images.getJSONObject(i).has("uri")) { "외부 이미지 URI는 지원하지 않습니다" }
            if (images.length() > 0) throw IllegalArgumentException("GLB 내장 텍스처는 현재 지원하지 않습니다")
        }
        require(!root.has("skins") && !root.has("animations")) { "스킨과 애니메이션 GLB는 지원하지 않습니다" }
        val roots = if (nodes.length() == 0) emptyList() else {
            val parents = IntArray(nodes.length())
            for (i in 0 until nodes.length()) {
                val children = nodes.getJSONObject(i).optJSONArray("children") ?: continue
                for (j in 0 until children.length()) { val child = children.getInt(j); require(child in 0 until nodes.length() && ++parents[child] == 1) { "잘못된 노드 계층" } }
            }
            val sceneIndex = root.optInt("scene", 0)
            val scenes = root.optJSONArray("scenes")
            if (scenes != null) {
                require(sceneIndex in 0 until scenes.length())
                val sceneRoots = scenes.getJSONObject(sceneIndex).optJSONArray("nodes") ?: JSONArray()
                (0 until sceneRoots.length()).map { sceneRoots.getInt(it).also { id -> require(id in 0 until nodes.length() && parents[id] == 0) } }
            } else (0 until nodes.length()).filter { parents[it] == 0 }
        }
        val drafts = ArrayList<MeshDraft>(minOf(MAX_PRIMITIVES, meshes.length()))
        var verticesTotal = 0
        var indicesTotal = 0
        val visited = mutableSetOf<Int>()
        val groupId = java.util.UUID.randomUUID().toString()
        fun walk(nodeIndex: Int, parent: DoubleArray, depth: Int) {
            check(!cancelled()) { "가져오기가 취소되었습니다" }
            require(depth <= MAX_NODE_DEPTH) { "GLB 노드 계층이 너무 깊습니다" }
            require(nodeIndex in 0 until nodes.length() && visited.add(nodeIndex)) { "노드 순환 또는 중복 참조" }
            val node = nodes.getJSONObject(nodeIndex)
            val world = multiply(parent, nodeMatrix(node))
            if (node.has("mesh")) {
                val meshIndex = node.getInt("mesh"); require(meshIndex in 0 until meshes.length())
                val gltfMesh = meshes.getJSONObject(meshIndex)
                val primitives = gltfMesh.getJSONArray("primitives")
                for (p in 0 until primitives.length()) {
                    val primitive = primitives.getJSONObject(p)
                    require(primitive.optInt("mode", 4) == 4) { "삼각형 메시만 지원합니다" }
                    require(!primitive.has("targets")) { "모프 타깃은 지원하지 않습니다" }
                    val attrs = primitive.getJSONObject("attributes")
                    val positionAccessor = attrs.getInt("POSITION")
                    val positionCount = accessorCount(positionAccessor, accessors, "VEC3")
                    val indexCount = if (primitive.has("indices")) accessorCount(primitive.getInt("indices"), accessors, "SCALAR") else positionCount
                    val nextVertices = verticesTotal.toLong() + positionCount
                    val nextIndices = indicesTotal.toLong() + indexCount
                    require(nextVertices <= MAX_VERTICES && nextIndices <= MAX_INDICES && drafts.size < MAX_PRIMITIVES) { "GLB가 가져오기 메시 한도를 초과했습니다" }
                    preflight(nextVertices.toInt(), nextIndices.toInt())
                    val progressBase = verticesTotal + indicesTotal
                    val transformed = readVec3(positionAccessor, accessors, views, binary, binOffset, declaredBuffer, cancelled, progress, progressBase) { x,y,z,out,at -> transformPoint(world,x,y,z,out,at) }
                    val normals = if (attrs.has("NORMAL")) readVec3(attrs.getInt("NORMAL"), accessors, views, binary, binOffset, declaredBuffer, cancelled, { _, _ -> }, progressBase) { x,y,z,out,at -> transformNormal(world,x,y,z,out,at) } else null
                    val indices = if (primitive.has("indices")) readIndices(primitive.getInt("indices"), accessors, views, binary, binOffset, declaredBuffer, cancelled, progress, progressBase + positionCount) else IntArray(positionCount) { i -> if (i % 4096 == 0) { check(!cancelled()) { "가져오기가 취소되었습니다" }; progress(progressBase + positionCount + i, MAX_VERTICES + MAX_INDICES) }; i }
                    require(indices.isNotEmpty() && indices.size % 3 == 0) { "삼각형 인덱스가 잘못되었습니다" }
                    verticesTotal = nextVertices.toInt(); indicesTotal = nextIndices.toInt()
                    progress(verticesTotal + indicesTotal, MAX_VERTICES + MAX_INDICES)
                    val correctedIndices = if (determinant(world) < 0.0) {
                        var i = 0
                        while (i < indices.size) { val second = indices[i + 1]; indices[i + 1] = indices[i + 2]; indices[i + 2] = second; i += 3 }
                        indices
                    } else indices
                    val geometry = TriangleMesh.takeOwnership(transformed, correctedIndices, normals)
                    val materialIndex = primitive.optInt("material", -1)
                    val material = if (materialIndex < 0) PbrMaterial(Vec4(1.0,1.0,1.0,1.0), 1.0, 1.0) else readMaterial(materialIndex, materials)
                    val nodeName = node.optString("name", gltfMesh.optString("name", "GLB 메시"))
                    drafts += MeshDraft(validateObjectName("$nodeName ${p + 1}".take(60)), geometry, material = material, groupId = groupId)
                }
            }
            val children = node.optJSONArray("children") ?: return
            for (i in 0 until children.length()) walk(children.getInt(i), world, depth + 1)
        }
        val identity = DoubleArray(16).also { for (i in 0..3) it[i * 5] = 1.0 }
        roots.forEach { walk(it, identity, 0) }
        progress(verticesTotal + indicesTotal, MAX_VERTICES + MAX_INDICES)
        require(drafts.isNotEmpty()) { "GLB에 가져올 메시가 없습니다" }
        return drafts
    }

    private fun accessorCount(id: Int, accessors: JSONArray, type: String): Int {
        require(id in 0 until accessors.length())
        val accessor = accessors.getJSONObject(id)
        require(!accessor.has("sparse") && accessor.optString("type") == type)
        val count = accessor.getInt("count")
        require(count in 1..if (type == "SCALAR") MAX_INDICES else MAX_VERTICES)
        return count
    }

    private fun readAccessor(id: Int, accessors: JSONArray, views: JSONArray, bin: ByteBuffer, binOffset: Int, declared: Int, type: String, maxCount: Int = MAX_VERTICES): Triple<ByteBuffer, Int, Int> {
        require(id in 0 until accessors.length())
        val a = accessors.getJSONObject(id)
        require(!a.has("sparse") && a.optString("type") == type)
        val component = a.getInt("componentType")
        require(component == 5126 || (type == "SCALAR" && component in setOf(5121, 5123, 5125)))
        val width = when (component) { 5121 -> 1; 5123 -> 2; else -> 4 }
        val components = if (type == "VEC3") 3 else 1
        val count = a.getInt("count")
        require(count in 1..maxCount)
        val viewIndex = a.getInt("bufferView"); require(viewIndex in 0 until views.length())
        val view = views.getJSONObject(viewIndex)
        require(view.optInt("buffer", 0) == 0)
        val viewOffset = view.optInt("byteOffset", 0); val viewLength = view.getInt("byteLength")
        val stride = view.optInt("byteStride", width * components)
        require(viewOffset >= 0 && viewLength >= 0 && viewOffset.toLong() + viewLength <= declared && viewOffset.toLong() + viewLength <= bin.capacity() - binOffset && stride >= width * components && stride <= 252 && stride % width == 0)
        val offset = viewOffset.toLong() + a.optInt("byteOffset", 0)
        val end = offset + (count - 1L) * stride + width * components
        require(offset >= viewOffset && offset % width == 0L && end <= viewOffset.toLong() + viewLength && end <= declared && end <= bin.capacity() - binOffset) { "Accessor 버퍼 경계를 벗어났습니다" }
        return Triple(bin, binOffset + offset.toInt(), count)
    }

    private fun readVec3(id: Int, accessors: JSONArray, views: JSONArray, bin: ByteBuffer, binOffset: Int, declared: Int, cancelled: () -> Boolean, reportProgress: (Int, Int) -> Unit, progressBase: Int, convert: (Double, Double, Double, DoubleArray, Int) -> Unit): DoubleArray {
        val a = accessors.getJSONObject(id); require(a.optString("type") == "VEC3" && a.getInt("componentType") == 5126 && !a.optBoolean("normalized"))
        val (buffer, offset, count) = readAccessor(id, accessors, views, bin, binOffset, declared, "VEC3")
        val view = views.getJSONObject(a.getInt("bufferView")); val stride = view.optInt("byteStride", 12)
        val result = DoubleArray(Math.multiplyExact(count, 3))
        for (i in 0 until count) {
            if (i % 1024 == 0) { check(!cancelled()) { "가져오기가 취소되었습니다" }; reportProgress(progressBase + i, MAX_VERTICES + MAX_INDICES) }
            val at = offset + i * stride
            convert(buffer.getFloat(at).toDouble(), buffer.getFloat(at + 4).toDouble(), buffer.getFloat(at + 8).toDouble(), result, i * 3)
        }
        return result
    }

    private fun readIndices(id: Int, accessors: JSONArray, views: JSONArray, bin: ByteBuffer, binOffset: Int, declared: Int, cancelled: () -> Boolean, reportProgress: (Int, Int) -> Unit, progressBase: Int): IntArray {
        val a = accessors.getJSONObject(id); require(a.optString("type") == "SCALAR" && !a.optBoolean("normalized"))
        val component = a.getInt("componentType"); require(component in setOf(5121, 5123, 5125))
        val (buffer, offset, count) = readAccessor(id, accessors, views, bin, binOffset, declared, "SCALAR", MAX_INDICES)
        val view = views.getJSONObject(a.getInt("bufferView")); val width = when(component) { 5121 -> 1; 5123 -> 2; else -> 4 }; val stride = view.optInt("byteStride", width)
        return IntArray(count) { i ->
            if (i % 4096 == 0) { check(!cancelled()) { "가져오기가 취소되었습니다" }; reportProgress(progressBase + i, MAX_VERTICES + MAX_INDICES) }
            val at = offset + i * stride
            when(component) { 5121 -> buffer.get(at).toInt() and 255; 5123 -> buffer.getShort(at).toInt() and 65535; else -> buffer.getInt(at).also { require(it >= 0) } }
        }
    }

    private fun readMaterial(id: Int, materials: JSONArray): PbrMaterial {
        require(id in 0 until materials.length())
        val material = materials.getJSONObject(id)
        require(!material.has("normalTexture") && !material.has("occlusionTexture") && !material.has("emissiveTexture")) { "재질 텍스처는 지원하지 않습니다" }
        val pbr = material.optJSONObject("pbrMetallicRoughness") ?: JSONObject()
        require(!pbr.has("baseColorTexture") && !pbr.has("metallicRoughnessTexture")) { "재질 텍스처는 지원하지 않습니다" }
        val color = pbr.optJSONArray("baseColorFactor") ?: JSONArray("[1,1,1,1]")
        require(color.length() == 4)
        val emissive = material.optJSONArray("emissiveFactor") ?: JSONArray("[0,0,0]")
        require(emissive.length() == 3)
        val alphaMode = material.optString("alphaMode", "OPAQUE")
        require(alphaMode in setOf("OPAQUE", "BLEND")) { "MASK 알파 모드는 지원하지 않습니다" }
        return PbrMaterial(Vec4(color.getDouble(0), color.getDouble(1), color.getDouble(2), if (alphaMode == "OPAQUE") 1.0 else color.getDouble(3)),
            pbr.optDouble("metallicFactor", 1.0), pbr.optDouble("roughnessFactor", 1.0), Vec3(emissive.getDouble(0), emissive.getDouble(1), emissive.getDouble(2))).also { it.validate() }
    }

    private fun nodeMatrix(node: JSONObject): DoubleArray {
        if (node.has("matrix")) {
            val a = node.getJSONArray("matrix"); require(a.length() == 16)
            return DoubleArray(16) { a.getDouble(it).also { n -> require(n.isFinite()) } }
        }
        val t = node.optJSONArray("translation") ?: JSONArray("[0,0,0]"); val s = node.optJSONArray("scale") ?: JSONArray("[1,1,1]"); val r = node.optJSONArray("rotation") ?: JSONArray("[0,0,0,1]")
        require(t.length() == 3 && s.length() == 3 && r.length() == 4)
        val tx=t.getDouble(0); val ty=t.getDouble(1); val tz=t.getDouble(2); val sx=s.getDouble(0); val sy=s.getDouble(1); val sz=s.getDouble(2)
        val x=r.getDouble(0); val y=r.getDouble(1); val z=r.getDouble(2); val w=r.getDouble(3)
        require(listOf(tx,ty,tz,sx,sy,sz,x,y,z,w).all { it.isFinite() } && sx != 0.0 && sy != 0.0 && sz != 0.0)
        val n=sqrt(x*x+y*y+z*z+w*w); require(n > 1e-12)
        val qx=x/n; val qy=y/n; val qz=z/n; val qw=w/n
        return doubleArrayOf((1-2*(qy*qy+qz*qz))*sx, (2*(qx*qy+qz*qw))*sx, (2*(qx*qz-qy*qw))*sx, 0.0,
            (2*(qx*qy-qz*qw))*sy, (1-2*(qx*qx+qz*qz))*sy, (2*(qy*qz+qx*qw))*sy, 0.0,
            (2*(qx*qz+qy*qw))*sz, (2*(qy*qz-qx*qw))*sz, (1-2*(qx*qx+qy*qy))*sz, 0.0, tx,ty,tz,1.0)
    }
    private fun multiply(a: DoubleArray, b: DoubleArray): DoubleArray = DoubleArray(16) { i -> val row=i%4; val col=i/4; (0..3).sumOf { k -> a[k*4+row]*b[col*4+k] }.also { require(it.isFinite() && abs(it) <= 1e6) } }
    private fun transformPoint(m: DoubleArray, x: Double, y: Double, z: Double, out: DoubleArray, at: Int) {
        val tx=m[0]*x+m[4]*y+m[8]*z+m[12]; val ty=m[1]*x+m[5]*y+m[9]*z+m[13]; val tz=m[2]*x+m[6]*y+m[10]*z+m[14]; val w=m[3]*x+m[7]*y+m[11]*z+m[15]
        require(w.isFinite() && abs(w)>1e-12); val px=tx/w; val py=ty/w; val pz=tz/w
        require(px.isFinite() && py.isFinite() && pz.isFinite() && abs(px)<=1e6 && abs(py)<=1e6 && abs(pz)<=1e6) { "정점 변환 범위 초과" }
        out[at]=px; out[at+1]=py; out[at+2]=pz
    }
    private fun determinant(m: DoubleArray): Double = m[0]*(m[5]*m[10]-m[9]*m[6])-m[4]*(m[1]*m[10]-m[9]*m[2])+m[8]*(m[1]*m[6]-m[5]*m[2])
    private fun transformNormal(m: DoubleArray, x0: Double, y0: Double, z0: Double, out: DoubleArray, at: Int) {
        val a=m[0]; val b=m[4]; val c=m[8]; val d=m[1]; val e=m[5]; val f=m[9]; val g=m[2]; val h=m[6]; val i=m[10]
        val det=a*(e*i-f*h)-b*(d*i-f*g)+c*(d*h-e*g); require(det.isFinite() && abs(det)>1e-12) { "법선 변환이 특이합니다" }
        val x=((e*i-f*h)*x0+(f*g-d*i)*y0+(d*h-e*g)*z0)/det
        val y=((c*h-b*i)*x0+(a*i-c*g)*y0+(b*g-a*h)*z0)/det
        val z=((b*f-c*e)*x0+(c*d-a*f)*y0+(a*e-b*d)*z0)/det
        val length=sqrt(x*x+y*y+z*z); require(length.isFinite() && length>1e-12)
        val nx=x/length; val ny=y/length; val nz=z/length
        require(nx.isFinite() && ny.isFinite() && nz.isFinite())
        out[at]=nx; out[at+1]=ny; out[at+2]=nz
    }
}

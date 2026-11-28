package com.sihoo.blendermcp

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.res.Configuration
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.Switch
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val controller = SceneController()
    private lateinit var store: SceneStore
    private lateinit var snapPreferences: SnapPreferences
    private lateinit var viewport: Viewport
    private lateinit var remote: RemoteConnection
    private lateinit var credentials: DeviceCredentials
    private var foreground = false
    private lateinit var remoteButton: Button
    private var remoteStatus = "연결 안 됨"
    private lateinit var panelContent: LinearLayout
    private lateinit var objectList: LinearLayout
    private val collapsedObjects = mutableSetOf<String>()
    private lateinit var sceneTitle: TextView
    private val changes = SceneChanges(Scene())
    private val recoveryHandler = Handler(Looper.getMainLooper())
    private val storageExecutor = Executors.newSingleThreadExecutor { Thread(it, "scene-storage").apply { isDaemon = true } }
    private var recoveryPending = false
    private var recoveryBlocked = false
    private var recoveryLoadPending = false
    private var initialLoadPending = false
    private var pendingInitialRecovery = false
    private var pendingRestoreSelected: String? = null
    private var pendingRestoreSelection: Set<String> = emptySet()
    private var recoverySnapshot: Scene? = null
    private val recoveryTask = Runnable { flushRecovery() }
    private lateinit var panel: View
    private lateinit var undoButton: Button
    private lateinit var redoButton: Button
    private lateinit var panelButton: Button
    private lateinit var hint: TextView
    private var panelOpen = true
    private var glbImportPending = false
    private val glbImportCancelled = AtomicBoolean(false)
    private var glbProgress: ProgressDialog? = null
    private val backgroundColor = Color.rgb(27, 32, 40)
    private val panelColor = Color.rgb(39, 46, 56)

    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun label(text: String, size: Float = 14f) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(Color.WHITE); setPadding(dp(12), dp(8), dp(12), dp(8))
    }
    private fun button(title: String, description: String = title, action: () -> Unit) = Button(this).apply {
        text = title; contentDescription = description; minHeight = dp(48); minimumHeight = dp(48)
        minWidth = dp(48); minimumWidth = dp(48); textSize = 13f; isAllCaps = false
        setPadding(dp(6), 0, dp(6), 0); setOnClickListener { if (initialLoadPending) message("장면을 불러오는 중입니다") else action() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val developer = getSharedPreferences("developer", MODE_PRIVATE)
        if (developer.getBoolean("script_in_flight", false)) {
            developer.edit().putBoolean("remote_scripts_enabled", false).remove("script_in_flight").commit()
        }
        store = SceneStore(this)
        snapPreferences = SnapPreferences(getSharedPreferences("editor_settings", MODE_PRIVATE))
        val hasSavedScene = store.hasSaved()
        val largeRecovery = savedInstanceState?.getBoolean("largeRecovery", false) == true
        val largeSaved = savedInstanceState?.getBoolean("largeSaved", false) == true
        initialLoadPending = largeRecovery || largeSaved || (savedInstanceState?.getBoolean("initialLoadPending", false)
            ?: (savedInstanceState == null && hasSavedScene))
        pendingInitialRecovery = largeRecovery
        pendingRestoreSelected = savedInstanceState?.getString("largeSelected")
        pendingRestoreSelection = savedInstanceState?.getStringArrayList("largeSelection")?.toSet() ?: emptySet()
        changes.saved = if (savedInstanceState == null && !hasSavedScene) Scene() else null
        if (savedInstanceState == null && !initialLoadPending) changes.saved?.let { controller.restore(SceneController.State(it), emptyList(), emptyList()) }
        savedInstanceState?.let { saved ->
            runCatching {
                panelOpen = saved.getBoolean("panelOpen", true)
                recoveryPending = saved.getBoolean("recoveryPending", false)
                recoveryBlocked = saved.getBoolean("recoveryBlocked", false)
                if (saved.containsKey("baselineKnown")) changes.saved = if (saved.getBoolean("baselineKnown")) store.decode(requireNotNull(saved.getString("baseline"))) else null
                if (!largeRecovery && !largeSaved && !initialLoadPending) {
                    val current = decodeState(saved.getBundle("current") ?: error("Missing state"))
                    val undo = saved.getParcelableArrayList<Bundle>("undo")?.map(::decodeState) ?: emptyList()
                    val redo = saved.getParcelableArrayList<Bundle>("redo")?.map(::decodeState) ?: emptyList()
                    controller.restore(current, undo, redo)
                }
            }.onFailure { recoveryPending = store.hasRecovery(); message("상태 복원 실패: ${it.message}") }
        }
        viewport = Viewport(this).apply {
            snapSettings = snapPreferences.load()
            onObjectSelected = { id -> controller.select(id); refresh() }
            onTransformError = { message("변환 실패: $it") }
            onObjectsTransformed = { original, updated ->
                runCatching { controller.transformSelection(original, updated) }
                    .onSuccess { refresh() }.onFailure { message("변환 실패: ${it.message}"); refresh() }
            }
        }
        credentials = DeviceCredentials(this)
        remote = RemoteConnection(this, RemoteCommandHandler(controller), store, viewport, ::refresh) {
            remoteStatus = it
            updateRemoteIndicator()
        }
        if (savedInstanceState == null && store.hasRecovery()) {
            recoveryPending = true
        }
        buildLayout()
        if (initialLoadPending) loadInitialScene() else if (recoveryPending) offerRecovery()
    }

    private fun loadInitialScene() {
        val restoreRecovery = pendingInitialRecovery && store.hasRecovery()
        storageExecutor.execute {
            val result = runCatching {
                val saved = if (store.hasSaved()) store.load() else Scene()
                val recovered = if (restoreRecovery) runCatching { store.loadRecovery() }.getOrNull() else null
                Triple(saved, recovered, restoreRecovery && recovered == null)
            }
            recoveryHandler.post {
                if (isFinishing || isDestroyed) return@post
                initialLoadPending = false
                result.fold({ (saved, recovered, recoveryFailed) ->
                    val current = recovered ?: saved
                    controller.restore(SceneController.State(current, pendingRestoreSelected, pendingRestoreSelection), emptyList(), emptyList())
                    changes.saved = saved
                    if (recovered != null) { recoveryPending = false; recoveryBlocked = false; recoverySnapshot = current }
                    else if (recoveryFailed) { recoveryPending = false; recoveryBlocked = true; message("복구본을 현재 메모리 예산으로 읽지 못했습니다. 저장 파일은 보존됩니다.") }
                    refresh()
                    if (recoveryPending) offerRecovery() else startRemote()
                }, { error ->
                    changes.saved = null
                    recoveryBlocked = true
                    refresh()
                    message("저장된 장면을 읽지 못했습니다. 기존 파일은 보존됩니다: ${error.message}")
                })
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        buildLayout()
    }

    private fun buildLayout() {
        (viewport.parent as? ViewGroup)?.removeView(viewport)
        (viewport.gizmoOverlay.parent as? ViewGroup)?.removeView(viewport.gizmoOverlay)
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val root = column().apply { setBackgroundColor(backgroundColor) }
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(panelColor) }
        sceneTitle = label("장면", 16f)
        top.addView(sceneTitle)
        undoButton = button("↶", "실행 취소") { controller.undo(); refresh() }
        redoButton = button("↷", "다시 실행") { controller.redo(); refresh() }
        top.addView(undoButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        top.addView(redoButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        top.addView(button("저장") { saveScene() })
        top.addView(button("불러오기") { confirmLoad() })
        top.addView(button("설정") { settingsDialog() })
        remoteButton = button("○", "원격 상태") { remoteDialog() }
        updateRemoteIndicator()
        top.addView(remoteButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        panelButton = button("목록", "객체 패널 접기 또는 펼치기") { panelOpen = !panelOpen; updatePanel() }
        top.addView(panelButton)
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(top) }, LinearLayout.LayoutParams(-1, dp(48)))

        val work = LinearLayout(this).apply { orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL }
        root.addView(work, LinearLayout.LayoutParams(-1, 0, 1f))
        val toolbar = LinearLayout(this).apply {
            orientation = if (landscape) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            setBackgroundColor(panelColor)
        }
        val addCube = button("큐브") { controller.create(Primitive.CUBE); refresh() }
        val addSphere = button("구") { controller.create(Primitive.SPHERE); refresh() }
        val addMesh = button("피라미드", "예제 메시 추가") {
            val mesh = TriangleMesh(listOf(Vec3(-.5,0.0,-.5), Vec3(.5,0.0,-.5), Vec3(.5,0.0,.5), Vec3(-.5,0.0,.5), Vec3(0.0,1.0,0.0)),
                listOf(0,4,1, 1,4,2, 2,4,3, 3,4,0, 0,2,3, 0,1,2))
            controller.createMesh(mesh); refresh()
        }
        val importGlb = button("GLB 가져오기", "기기에서 GLB 파일 가져오기") { openGlbPicker() }
        val move = button("이동") { viewport.gizmoMode = GizmoMode.MOVE; refresh() }
        val scale = button("크기") { viewport.gizmoMode = GizmoMode.SCALE; refresh() }
        val pivot = button("피벗") { pivotDialog() }
        if (landscape) {
            toolbar.addView(addCube, LinearLayout.LayoutParams(dp(64), dp(48)))
            toolbar.addView(addSphere, LinearLayout.LayoutParams(dp(64), dp(48)))
            toolbar.addView(addMesh, LinearLayout.LayoutParams(dp(64), dp(48)))
            listOf(move, scale, pivot, importGlb).forEach { toolbar.addView(it, LinearLayout.LayoutParams(dp(64), dp(48))) }
            work.addView(toolbar, LinearLayout.LayoutParams(dp(64), -1))
        } else {
            toolbar.addView(addCube, LinearLayout.LayoutParams(dp(72), dp(48)))
            toolbar.addView(addSphere, LinearLayout.LayoutParams(dp(72), dp(48)))
            toolbar.addView(addMesh, LinearLayout.LayoutParams(dp(80), dp(48)))
            listOf(move, scale, pivot).forEach { toolbar.addView(it, LinearLayout.LayoutParams(dp(64), dp(48))) }
            toolbar.addView(importGlb, LinearLayout.LayoutParams(dp(104), dp(48)))
            work.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(toolbar) }, LinearLayout.LayoutParams(-1, dp(48)))
        }
        val frame = FrameLayout(this)
        frame.addView(viewport, FrameLayout.LayoutParams(-1, -1))
        frame.addView(viewport.gizmoOverlay, FrameLayout.LayoutParams(-1, -1))
        hint = label("큐브 또는 구를 추가하세요").apply { setBackgroundColor(0x99303946.toInt()); gravity = Gravity.CENTER; isClickable = false }
        frame.addView(hint, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(12) })
        if (landscape) work.addView(frame, LinearLayout.LayoutParams(0, -1, 1f))
        else work.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        panelContent = column().apply { setBackgroundColor(panelColor); setPadding(dp(4), 0, dp(4), dp(4)) }
        objectList = column().apply { setBackgroundColor(panelColor); setPadding(dp(4), 0, dp(4), dp(4)) }
        val panelLayout = column().apply { setBackgroundColor(panelColor) }
        panelLayout.addView(label("선택한 객체", 16f))
        panelLayout.addView(ScrollView(this).apply { addView(panelContent) }, LinearLayout.LayoutParams(-1, 0, 1.2f))
        panelLayout.addView(label("객체 목록", 16f))
        panelLayout.addView(ScrollView(this).apply { addView(objectList) }, LinearLayout.LayoutParams(-1, 0, 1f))
        panel = panelLayout
        if (landscape) {
            val panelWidth = minOf(280, (resources.configuration.screenWidthDp * .38f).toInt()).coerceAtLeast(180)
            work.addView(panel, LinearLayout.LayoutParams(dp(panelWidth), -1))
        } else {
            val panelHeight = minOf(220, (resources.configuration.screenHeightDp * .3f).toInt()).coerceAtLeast(96)
            work.addView(panel, LinearLayout.LayoutParams(-1, dp(panelHeight)))
        }
        setContentView(root)
        root.requestApplyInsets()
        updatePanel(); refresh()
    }
    private fun updatePanel() {
        panel.visibility = if (panelOpen) View.VISIBLE else View.GONE
        panelButton.text = if (panelOpen) "접기" else "목록"
    }

    private fun openGlbPicker() {
        if (glbImportPending) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("model/gltf-binary", "application/octet-stream"))
        }
        runCatching { startActivityForResult(intent, REQUEST_GLB) }
            .onFailure { message("파일 선택기를 열지 못했습니다") }
    }

    private fun meshMemorySnapshot(): MeshMemorySnapshot {
        val runtime = Runtime.getRuntime()
        val javaAvailable = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        val info = ActivityManager.MemoryInfo()
        (getSystemService(ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
        return MeshMemorySnapshot(javaAvailable.coerceAtLeast(0), info.availMem.coerceAtLeast(0))
    }

    private fun readGlbBytes(uri: android.net.Uri, initialMemory: MeshMemorySnapshot): ByteArray {
        val declaredSize = runCatching {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
            }
        }.getOrNull()?.takeIf { it >= 0 }
        val input = contentResolver.openInputStream(uri) ?: throw IllegalArgumentException("선택한 파일을 열 수 없습니다")
        input.use { stream ->
            if (declaredSize != null) {
                require(declaredSize in 20..GlbImporter.MAX_FILE_BYTES.toLong()) { "GLB 파일은 128 MiB 이하이어야 합니다" }
                MeshMemoryBudget.requireFits(initialMemory, declaredSize, 0, 0)
                val bytes = ByteArray(declaredSize.toInt())
                var offset = 0
                while (offset < bytes.size) {
                    check(!glbImportCancelled.get()) { "가져오기가 취소되었습니다" }
                    val read = stream.read(bytes, offset, minOf(64 * 1024, bytes.size - offset))
                    require(read > 0) { "GLB 파일이 선언된 크기보다 짧습니다" }
                    offset += read
                    if (offset % (1024 * 1024) < read) MeshMemoryBudget.requireFits(meshMemorySnapshot(), offset.toLong(), 0, 0)
                }
                require(stream.read() == -1) { "GLB 파일이 선언된 크기보다 깁니다" }
                return bytes
            }
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            var memory = initialMemory
            while (true) {
                check(!glbImportCancelled.get()) { "가져오기가 취소되었습니다" }
                val count = stream.read(buffer)
                if (count < 0) break
                total += count
                require(total <= GlbImporter.MAX_FILE_BYTES) { "GLB 파일은 128 MiB 이하이어야 합니다" }
                if (total % (1024 * 1024) < count) memory = meshMemorySnapshot()
                MeshMemoryBudget.requireFits(memory, total.toLong(), 0, 0)
                out.write(buffer, 0, count)
            }
            require(total >= 20) { "GLB 파일이 너무 짧습니다" }
            return out.toByteArray()
        }
    }

    @Deprecated("Deprecated in Android; kept for the platform SAF activity contract")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_GLB || resultCode != RESULT_OK) return
        val uri = data?.data ?: run { message("선택한 파일을 읽을 수 없습니다"); return }
        glbImportPending = true
        glbImportCancelled.set(false)
        val expectedScene = controller.getScene()
        glbProgress = ProgressDialog(this).apply {
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            max = GlbImporter.MAX_VERTICES + GlbImporter.MAX_INDICES
            setMessage("GLB 파일을 확인하고 있습니다")
            setCancelable(false)
            setButton(ProgressDialog.BUTTON_NEGATIVE, "취소") { _, _ -> glbImportCancelled.set(true); setMessage("취소 중…") }
            show()
        }
        Thread({
            val result = runCatching {
                val memory = meshMemorySnapshot()
                val bytes = readGlbBytes(uri, memory)
                var lastMemoryCheck = 0L
                val drafts = GlbImporter.parse(bytes, { glbImportCancelled.get() }, { value, maximum ->
                    recoveryHandler.post { glbProgress?.let { it.max = maximum; it.progress = value } }
                }) { vertices, indices ->
                    val total = vertices.toLong() + indices.toLong()
                    if (total - lastMemoryCheck >= 100_000L) {
                        MeshMemoryBudget.requireFits(meshMemorySnapshot(), bytes.size.toLong(), vertices.toLong(), indices.toLong())
                        lastMemoryCheck = total
                    }
                }
                val latest = meshMemorySnapshot()
                MeshMemoryBudget.requireFits(latest, bytes.size.toLong(), drafts.sumOf { it.mesh.vertexCount.toLong() }, drafts.sumOf { it.mesh.indexCount.toLong() })
                latest to drafts
            }
            recoveryHandler.post {
                glbImportPending = false
                glbProgress?.dismiss(); glbProgress = null
                if (isFinishing || isDestroyed) return@post
                result.fold({ (memory, drafts) ->
                    if (glbImportCancelled.get()) { message("GLB 가져오기를 취소했습니다"); return@fold }
                    runCatching { controller.createImportedMeshBatch(expectedScene, drafts, meshMemorySnapshot().retainedMeshBytes) }
                        .onSuccess {
                            try {
                                refresh()
                                message("GLB 메시 " + drafts.size + "개를 가져왔습니다")
                            } catch (_: Throwable) {
                                controller.undo()
                                runCatching { refresh() }
                                message("Filament 리소스를 만들지 못해 가져오기를 되돌렸습니다")
                            }
                        }
                        .onFailure { message("장면이 바뀌었거나 GLB를 적용하지 못했습니다: ${it.message}") }
                }, { error ->
                    message(if (glbImportCancelled.get()) "GLB 가져오기를 취소했습니다" else "GLB 가져오기 실패: ${error.message ?: "파일을 읽을 수 없습니다"}")
                })
            }
        }, "glb-import").apply { isDaemon = true }.start()
    }
    private fun refresh() {
        viewport.setScene(controller.getScene(), controller.state.selected, controller.state.selection)
        undoButton.isEnabled = controller.canUndo; redoButton.isEnabled = controller.canRedo
        hint.visibility = if (controller.getScene().objects.isEmpty()) View.VISIBLE else View.GONE
        sceneTitle.text = if (changes.dirty(controller.getScene())) "장면 •" else "장면"
        sceneTitle.contentDescription = if (changes.dirty(controller.getScene())) "장면, 저장되지 않은 변경 있음" else "장면, 저장됨"
        scheduleRecovery()
        panelContent.removeAllViews()
        objectList.removeAllViews()
        SceneHierarchy.rows(controller.getScene(), collapsedObjects).forEach { item ->
            val obj = item.obj
            val row = LinearLayout(this)
            if (item.hasChildren) {
                row.addView(button(if (obj.id in collapsedObjects) "▸" else "▾", if (obj.id in collapsedObjects) "${obj.name} 펼치기" else "${obj.name} 접기") {
                    if (!collapsedObjects.add(obj.id)) collapsedObjects.remove(obj.id)
                    refresh()
                }, LinearLayout.LayoutParams(dp(48), dp(48)))
            } else row.addView(View(this), LinearLayout.LayoutParams(dp(48), dp(48)))
            val indent = "　".repeat(item.depth.coerceAtMost(8))
            row.addView(button("$indent${if (obj.id in controller.state.selection) "● " else "○ "}${obj.name}", "${obj.name} 선택") {
                controller.toggleSelection(obj.id); refresh()
            }, LinearLayout.LayoutParams(0, dp(48), 1f))
            val status = if (!obj.visible) "숨김" else if (!item.visible) "상위 숨김" else "표시"
            row.addView(button(if (obj.visible) "◉" else "○", "${obj.name}: $status, 표시 전환") {
                controller.setVisibility(obj.id, !obj.visible); refresh()
            }, LinearLayout.LayoutParams(dp(64), dp(48)))
            if (obj.visible && !item.visible) row.getChildAt(row.childCount - 1).alpha = .5f
            objectList.addView(row, LinearLayout.LayoutParams(-1, dp(48)))
        }
        val obj = controller.getScene().objects.find { it.id == controller.state.selected }
        if (obj == null) { panelContent.addView(label("목록에서 객체를 선택하세요")); panelContent.addView(button("그룹 관리") { groupManagerDialog() }) }
        else {
            fun fmt(v: Vec3) = "${v.x}, ${v.y}, ${v.z}"
            panelContent.addView(label(if (controller.state.selection.size > 1) "${controller.state.selection.size}개 선택 · ${obj.name}" else obj.name, 16f))
            panelContent.addView(label("위치  ${fmt(obj.position)}\n회전  ${fmt(obj.rotation)}°\n크기  ${fmt(obj.scale)}"))
            val row = LinearLayout(this)
            row.addView(button("이름") { editName(obj) }, LinearLayout.LayoutParams(0, dp(48), 1f))
            row.addView(button("변환") { editTransform(obj) }, LinearLayout.LayoutParams(0, dp(48), 1f))
            row.addView(button("삭제") { runCatching { controller.deleteSelection() }.onSuccess { refresh() }.onFailure { message("삭제 실패: ${it.message}") } }, LinearLayout.LayoutParams(0, dp(48), 1f))
            panelContent.addView(row)
            panelContent.addView(button("원점 재설정") { originDialog(obj) })
            val parent = controller.getScene().objects.find { it.id == obj.parentId }
            panelContent.addView(button("부모: ${parent?.name ?: "없음"}") {
                val candidates = controller.getScene().objects.filter { it.id != obj.id }
                val labels = arrayOf("부모 없음") + candidates.map { "${it.name} · ${it.id.take(6)}" }
                AlertDialog.Builder(this).setTitle("부모 지정 · 월드 변환 유지").setItems(labels) { _, index ->
                    runCatching { controller.reparent(obj.id, if (index == 0) null else candidates[index - 1].id) }
                        .onSuccess { refresh() }.onFailure { message("부모 변경 실패: ${it.message}") }
                }.setNegativeButton("취소", null).show()
            }, LinearLayout.LayoutParams(-1, dp(48)))
            panelContent.addView(button("재질 · 색상 / 금속 / 거칠기") { editMaterial(obj) }, LinearLayout.LayoutParams(-1, dp(48)))
            val actions = LinearLayout(this)
            actions.addView(button("복제") { controller.duplicateSelection(); refresh() }, LinearLayout.LayoutParams(0, dp(48), 1f))
            actions.addView(button("그룹") { groupCreateDialog() }, LinearLayout.LayoutParams(0, dp(48), 1f))
            actions.addView(button("해제") { controller.ungroupSelection(); refresh() }, LinearLayout.LayoutParams(0, dp(48), 1f))
            panelContent.addView(actions)
            panelContent.addView(button("그룹 관리") { groupManagerDialog() })
            panelContent.addView(label("위치 조정 (0.1)"))
            listOf(-1, 1).forEach { sign ->
                val nudges = LinearLayout(this)
                listOf("X", "Y", "Z").forEachIndexed { axis, name ->
                    nudges.addView(button("$name ${if (sign < 0) "−" else "+"}") {
                        val p = obj.position
                        val moved = when (axis) { 0 -> p.copy(x = PositionMath.nudge(p.x, sign)); 1 -> p.copy(y = PositionMath.nudge(p.y, sign)); else -> p.copy(z = PositionMath.nudge(p.z, sign)) }
                        runCatching {
                            if (controller.state.selection.size == 1) controller.setTransform(obj.id, moved, obj.rotation, obj.scale)
                            else controller.pivotTransform(controller.state.selection,axis,GizmoMode.MOVE,sign*0.1,controller.state.selected)
                        }.onSuccess { refresh() }.onFailure { message("위치 조정 실패: ${it.message}") }
                    }, LinearLayout.LayoutParams(0, dp(48), 1f))
                }
                panelContent.addView(nudges)
            }
        }
    }
    private fun groupCreateDialog() {
        val field=EditText(this).apply{setText("새 그룹");isSingleLine=true}
        AlertDialog.Builder(this).setTitle("그룹 이름").setView(field).setPositiveButton("만들기"){_,_->
            runCatching{controller.groupSelection(field.text.toString())}.onSuccess{refresh()}.onFailure{message("그룹 생성 실패")}
        }.setNegativeButton("취소",null).show()
    }
    private fun groupManagerDialog() {
        val scene=controller.getScene(); val groups=SceneGroups.all(scene)
        val sorted=groups.values.sortedBy{it.name}
        if(sorted.isEmpty()){message("그룹이 없습니다");return}
        fun depth(g:SceneGroup):Int {var n=0;var parent=g.parentId;while(parent!=null && n<64){n++;parent=groups[parent]?.parentId};return n}
        val rows=sorted.map{g->"　".repeat(depth(g).coerceAtMost(8))+g.name+" · "+g.id.take(6)}.toTypedArray()
        AlertDialog.Builder(this).setTitle("그룹 관리").setItems(rows){_,i->
            val g=sorted[i]
            fun apply(next:()->Scene){runCatching{controller.applyGroupEdit(next())}.onSuccess{refresh()}.onFailure{message("그룹 변경 실패: "+(it.message?:"검증 오류"))}}
            AlertDialog.Builder(this).setTitle(g.name).setItems(arrayOf("그룹 선택","이름 변경","상위 그룹 변경","선택 객체 이동","그룹 해제 (객체 유지)")){_,action->
                when(action){
                    0->{controller.selectGroup(g.id);refresh()}
                    1->{val field=EditText(this).apply{setText(g.name);isSingleLine=true}
                        AlertDialog.Builder(this).setTitle("그룹 이름").setView(field).setPositiveButton("저장"){_,_->apply{SceneGroups.rename(controller.getScene(),g.id,field.text.toString())}}.setNegativeButton("취소",null).show()}
                    2->{val excluded=SceneGroups.descendants(controller.getScene(),g.id);val choices=SceneGroups.all(controller.getScene()).values.filter{it.id !in excluded}
                        AlertDialog.Builder(this).setTitle("상위 그룹").setItems(arrayOf("없음")+choices.map{it.name+" · "+it.id.take(6)}){_,j->apply{SceneGroups.move(controller.getScene(),g.id,if(j==0)null else choices[j-1].id)}}.setNegativeButton("취소",null).show()}
                    3->apply{SceneGroups.assign(controller.getScene(),controller.state.selection,g.id)}
                    4->apply{SceneGroups.dissolve(controller.getScene(),g.id)}
                }
            }.setNegativeButton("취소",null).show()
        }.setNegativeButton("취소",null).show()
    }
    private fun updateRemoteIndicator() {
        if (!::remoteButton.isInitialized) return
        val connected = remoteStatus == "연결됨"
        val idle = remoteStatus == "연결 안 됨" || remoteStatus == "연결 종료"
        remoteButton.text = if (connected) "●" else if (idle) "○" else "!"
        remoteButton.setTextColor(if (connected) Color.rgb(20, 125, 55) else if (idle) Color.DKGRAY else Color.rgb(140, 95, 0))
        remoteButton.contentDescription = "원격 상태: $remoteStatus"
        remoteButton.tooltipText = "원격 상태: $remoteStatus"
    }
    private fun scheduleRecovery() {
        if (initialLoadPending || recoveryPending || recoveryBlocked) return
        val current = controller.getScene()
        if (recoverySnapshot == current) return
        recoveryHandler.removeCallbacks(recoveryTask)
        recoveryHandler.postDelayed(recoveryTask, 500)
    }
    private fun flushRecovery(): Boolean {
        if (initialLoadPending) return true
        if (recoveryPending || recoveryBlocked) { message("복구 파일을 확인하거나 장면을 저장해 주세요"); return false }
        val current = controller.getScene()
        return runCatching {
            if (changes.dirty(current)) store.saveRecovery(current) else store.clearRecovery()
            recoverySnapshot = current
        }.fold({ true }, { message("임시 복구 저장 실패: ${it.message}"); false })
    }
    private fun offerRecovery() {
        if (recoveryLoadPending || !recoveryPending) return
        recoveryLoadPending = true
        storageExecutor.execute {
            val result = runCatching { store.loadRecovery() }
            recoveryHandler.post {
                recoveryLoadPending = false
                if (isFinishing || isDestroyed) return@post
                val recovered = result.getOrElse {
                    recoveryPending = false; recoveryBlocked = true
                    message("복구 파일을 읽지 못했습니다. 기존 파일을 보존합니다."); return@post
                }
                showRecovery(recovered)
            }
        }
    }
    private fun showRecovery(recovered: Scene) {
        if (recovered === changes.saved || (store.estimatedJsonBytes(recovered) <= 150_000L && recovered == changes.saved)) {
            recoveryPending = false; store.clearRecovery(); return
        }
        AlertDialog.Builder(this).setTitle("저장되지 않은 장면")
            .setMessage("이전에 작업하던 임시 복구본이 있습니다. 복구하시겠습니까?")
            .setPositiveButton("복구") { _, _ ->
                recoveryPending = false; controller.restore(SceneController.State(recovered), emptyList(), emptyList()); recoverySnapshot = null; refresh(); startRemote()
            }
            .setNegativeButton(if (changes.saved == null) "나중에" else "저장본 사용") { _, _ ->
                recoveryPending = false
                if (changes.saved == null) recoveryBlocked = true else store.clearRecovery()
                recoverySnapshot = null; refresh(); startRemote()
            }.setCancelable(false).show()
    }
    private fun saveScene(afterSave: () -> Unit = {}) {
        if (changes.saved == null && store.hasSaved()) {
            AlertDialog.Builder(this).setTitle("기존 저장본을 읽지 못함")
                .setMessage("저장하면 기존 저장본을 덮어씁니다. 계속하시겠습니까?")
                .setPositiveButton("덮어쓰기") { _, _ -> performSave(afterSave) }.setNegativeButton("취소", null).show()
        } else performSave(afterSave)
    }
    private fun performSave(afterSave: () -> Unit) {
        val current = controller.getScene()
        storageExecutor.execute {
            val result = runCatching { store.save(current) }
            recoveryHandler.post {
                if (isFinishing || isDestroyed) return@post
                result.fold({
                    changes.saved = current; recoveryBlocked = false
                    if (controller.getScene() === current) { store.clearRecovery(); recoverySnapshot = current }
                    val unchanged = controller.getScene() === current
                    refresh(); message(if (unchanged) "저장했습니다" else "현재 장면을 저장했습니다 · 이후 변경은 저장되지 않았습니다")
                    if (unchanged) afterSave()
                }, { message("저장 실패: ${it.message}") })
            }
        }
    }
    private fun confirmLoad() {
        fun load() {
            val expected = controller.getScene()
            storageExecutor.execute {
                val result = runCatching { store.load() }
                recoveryHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    result.fold({ loaded ->
                        runCatching {
                            require(controller.getScene() === expected) { "장면이 불러오는 동안 변경되었습니다" }
                            controller.load(loaded, meshMemorySnapshot().retainedMeshBytes)
                        }.onSuccess {
                            changes.saved = loaded; recoveryBlocked = false; store.clearRecovery(); recoverySnapshot = null; refresh(); message("불러왔습니다")
                        }.onFailure { message("불러오기 실패: ${it.message}") }
                    }, { message("불러오기 실패: ${it.message}") })
                }
            }
        }
        if (changes.dirty(controller.getScene())) AlertDialog.Builder(this).setTitle("저장되지 않은 변경")
            .setMessage("저장하지 않은 변경을 버리고 저장본을 불러오시겠습니까?")
            .setPositiveButton("불러오기") { _, _ -> load() }.setNegativeButton("취소", null).show()
        else load()
    }
    @Deprecated("Deprecated in Android")
    override fun onBackPressed() {
        if (!changes.dirty(controller.getScene())) { super.onBackPressed(); return }
        AlertDialog.Builder(this).setTitle("저장되지 않은 변경")
            .setMessage("종료하기 전에 장면을 저장하시겠습니까?")
            .setPositiveButton("저장") { _, _ -> saveScene { finish() } }
            .setNeutralButton("복구본 남기고 종료") { _, _ -> if (flushRecovery()) finish() }
            .setNegativeButton("취소", null).show()
    }
    private fun editName(obj: SceneObject) {
        val field = EditText(this).apply {
            setSingleLine(true); setText(obj.name); setSelection(text.length)
            filters = arrayOf(InputFilter.LengthFilter(60)); hint = "이름 (1~60자)"
        }
        val dialog = AlertDialog.Builder(this).setTitle("객체 이름").setView(field)
            .setPositiveButton("적용", null).setNegativeButton("취소", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                runCatching { controller.rename(obj.id, field.text.toString()) }
                    .onSuccess { refresh(); dialog.dismiss() }.onFailure { message("이름 오류: ${it.message}") }
            }
        }
        dialog.show()
    }
    private fun pointDialog(title:String,initial:Vec3,apply:(Vec3)->Unit){
        val box=column();val fields=listOf(initial.x,initial.y,initial.z).mapIndexed{i,v->
            EditText(this).apply{hint=listOf("X","Y","Z")[i];inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED;setText(v.toString());box.addView(this)}
        }
        AlertDialog.Builder(this).setTitle(title).setView(box).setPositiveButton("적용"){_,_->
            runCatching{val v=fields.map{it.text.toString().toDouble()};val point=Vec3(v[0],v[1],v[2]);require(v.all{it.isFinite()&&kotlin.math.abs(it)<=1e6});apply(point)}
                .onFailure{message("좌표 변경 실패: "+(it.message?:"잘못된 좌표"))}
        }.setNegativeButton("취소",null).show()
    }
    private fun pivotDialog(){
        val modes=PivotMode.entries
        val labels=arrayOf("선택 원점 평균","개별 원점","활성 객체","지정 월드 좌표")
        AlertDialog.Builder(this).setTitle("피벗").setSingleChoiceItems(labels,controller.getScene().pivot.mode.ordinal){d,i->
            d.dismiss()
            if(modes[i]==PivotMode.CUSTOM)pointDialog("피벗 월드 좌표",controller.getScene().pivot.point){controller.setPivot(PivotSettings(modes[i],it));refresh()}
            else {controller.setPivot(PivotSettings(modes[i]));refresh()}
        }.setNegativeButton("취소",null).show()
    }
    private fun originDialog(obj:SceneObject){
        fun reset(mode:OriginMode,point:Vec3?){
            val before=controller.getScene()
            runCatching{val mem=meshMemorySnapshot();controller.resetOrigin(obj.id,mode,point,minOf(mem.operationBytes,(mem.retainedMeshBytes-controller.retainedMeshBytes()).coerceAtLeast(0)));refresh()}
                .onFailure{if(controller.getScene()!==before){controller.undo();runCatching{refresh()}};message("원점 변경 실패: "+(it.message?:"검증 오류"))}
        }
        AlertDialog.Builder(this).setTitle("원점 재설정 · 활성 객체만").setItems(arrayOf("월드 정점 평균","월드 경계 중심","월드 바닥 중심 (Y-up)","지정 월드 좌표")){_,i->
            if(i==3)pointDialog("새 원점 월드 좌표",OriginPivot.origin(controller.getScene(),obj.id)){reset(OriginMode.CUSTOM,it)}
            else reset(OriginMode.entries[i],null)
        }.setNegativeButton("취소",null).show()
    }
    private fun editTransform(obj: SceneObject) {
        val content = column().apply { setPadding(dp(20), 0, dp(20), 0) }
        val values = listOf(obj.position.x, obj.position.y, obj.position.z, obj.rotation.x, obj.rotation.y, obj.rotation.z, obj.scale.x, obj.scale.y, obj.scale.z)
        val fields = mutableListOf<EditText>()
        listOf("위치", "회전 (도)", "크기").forEachIndexed { group, title ->
            content.addView(TextView(this).apply { text = title })
            val row = LinearLayout(this)
            for (i in 0..2) {
                val field = EditText(this).apply {
                    inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                    hint = listOf("X", "Y", "Z")[i]; contentDescription = "$title ${listOf("X", "Y", "Z")[i]}"
                    setText(values[group * 3 + i].toString()); isSingleLine = true; minHeight = dp(48)
                }
                fields.add(field); row.addView(field, LinearLayout.LayoutParams(0, -2, 1f))
            }
            content.addView(row)
        }
        val dialog = AlertDialog.Builder(this).setTitle("변환 편집").setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("적용", null).setNegativeButton("취소", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val n = fields.map { it.text.toString().toDoubleOrNull() }
                if (n.any { it == null || !it.isFinite() } || n.drop(6).any { it!! <= 0.0 }) message("유한한 숫자와 0보다 큰 크기를 입력하세요")
                else {
                    val v = n.map { it!! }
                    runCatching { controller.setTransform(obj.id, Vec3(v[0], v[1], v[2]), Vec3(v[3], v[4], v[5]), Vec3(v[6], v[7], v[8])) }
                        .onSuccess { refresh(); dialog.dismiss() }.onFailure { message("변환 실패: ${it.message}") }
                }
            }
        }
        dialog.show()
    }
    private fun editMaterial(obj: SceneObject) {
        val m = obj.material
        val values = listOf(m.baseColor.x, m.baseColor.y, m.baseColor.z, m.baseColor.w, m.metallic, m.roughness, m.emissive.x, m.emissive.y, m.emissive.z)
        val fields = values.mapIndexed { i, value -> EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            hint = listOf("빨강", "초록", "파랑", "불투명도", "금속성", "거칠기", "발광 R", "발광 G", "발광 B")[i]
            setText(value.toString()); isSingleLine = true; minHeight = dp(48)
        } }
        val content = column().apply { setPadding(dp(20), 0, dp(20), 0); fields.forEach(::addView) }
        val dialog = AlertDialog.Builder(this).setTitle("PBR 재질 (0~1, 발광 0~100)").setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("적용", null).setNegativeButton("취소", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val n = fields.map { it.text.toString().toDoubleOrNull() }
                if (n.any { it == null || !it.isFinite() }) message("유한한 숫자를 입력하세요") else {
                    val v = n.map { it!! }
                    runCatching { controller.setMaterial(controller.state.selection, PbrMaterial(Vec4(v[0],v[1],v[2],v[3]),v[4],v[5],Vec3(v[6],v[7],v[8]))) }
                        .onSuccess { refresh(); dialog.dismiss() }.onFailure { message("재질 값 오류: ${it.message}") }
                }
            }
        }
        dialog.show()
    }
    private fun settingsDialog() {
        val current = snapPreferences.load()
        val content = column().apply { setPadding(dp(20), dp(8), dp(20), 0) }
        val toggle = Switch(this).apply { text = "기즈모 자석"; isChecked = current.enabled; minHeight = dp(48) }
        val interval = EditText(this).apply {
            hint = "자석 감지 거리 (양의 십진수)"; setText(current.interval); isSingleLine = true
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            minHeight = dp(48)
        }
        val scripts = Switch(this).apply {
            text = "개발용 원격 스크립트 실행"; minHeight = dp(48)
            isChecked = getSharedPreferences("developer", MODE_PRIVATE).getBoolean("remote_scripts_enabled", false)
        }
        content.addView(toggle); content.addView(interval); content.addView(scripts)
        content.addView(button("스크립트 실행 한도") { scriptLimitsDialog() })
        content.addView(TextView(this).apply { text = "개발용 기능 · 실기기 격리 미검증 · 오류 시 자동 꺼짐" })
        val dialog = AlertDialog.Builder(this).setTitle("설정").setView(content).setPositiveButton("저장", null).setNegativeButton("취소", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = interval.text.toString().trim()
                if (!SnapSettings.validInterval(text)) { interval.error = "0보다 큰 유한한 십진수를 입력하세요" }
                else {
                    runCatching {
                        SnapSettings(toggle.isChecked, text).also { snapPreferences.save(it); viewport.snapSettings = it }
                        check(getSharedPreferences("developer", MODE_PRIVATE).edit().putBoolean("remote_scripts_enabled", scripts.isChecked).commit())
                        if (!scripts.isChecked) remote.cancelScripts()
                    }
                        .onSuccess { dialog.dismiss() }.onFailure { message("설정 저장 실패") }
                }
            }
        }
        dialog.show()
    }
    private fun scriptLimitsDialog() {
        val prefs = getSharedPreferences("developer",MODE_PRIVATE)
        val settings = ScriptLimitSettings.load(prefs)
        val content = column().apply { setPadding(dp(20),dp(8),dp(20),dp(12)) }
        content.addView(TextView(this).apply { text = "기본값의 100배까지 설정 가능. 실제 실행은 엔진 상한과 가용 메모리로 제한됩니다. 변경은 다음 실행부터 적용됩니다." })
        val fields = LimitField.entries.associateWith { f ->
            content.addView(TextView(this).apply { text = "${f.label} · 기본 ${f.default}, 입력 최대 ${f.maximum}, 현재 엔진 최대 ${f.engine}" })
            EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER; isSingleLine = true
                setText(settings[f].toString()); content.addView(this)
            }
        }
        val dialog = AlertDialog.Builder(this).setTitle("스크립트 실행 한도").setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("저장",null).setNeutralButton("기본값",null).setNegativeButton("취소",null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { fields.forEach { (f,v) -> v.setText(f.default.toString()) } }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val values = mutableMapOf<LimitField,Long>()
                for ((f,v) in fields) {
                    val n = v.text.toString().trim().toLongOrNull()
                    if (n == null || n !in f.minimum..f.maximum) { v.error = "${f.minimum} - ${f.maximum} 범위를 입력하세요"; return@setOnClickListener }
                    values[f]=n
                }
                if (ScriptLimitSettings(values).save(prefs)) dialog.dismiss() else message("한도 저장 실패")
            }
        }
        dialog.show()
    }
    private fun remoteDialog() {
        val box = column().apply { setPadding(dp(20), 0, dp(20), 0) }
        val url = EditText(this).apply { hint = "https://서버/경로/"; setText(credentials.url()); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI; isSingleLine = true }
        val code = EditText(this).apply { hint = "일회용 페어링 코드"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS; isSingleLine = true }
        box.addView(TextView(this).apply { text = "상태: $remoteStatus\n새 기기는 서버에서 받은 일회용 코드를 입력하세요." })
        box.addView(url); box.addView(code)
        box.addView(button("저장된 기기 해제") { remote.disconnect(); credentials.forget(); message("기기 정보 삭제됨 · 서버에서도 폐기하세요") })
        box.addView(button("저장된 기기로 연결") {
            credentials.setEnabled(true); startRemote(); message(remoteStatus)
        })
        val dialog = AlertDialog.Builder(this).setTitle("원격 연결").setView(box).setPositiveButton("페어링", null)
            .setNegativeButton("닫기", null).setNeutralButton("일시 중지") { _, _ -> credentials.setEnabled(false); remote.disconnect() }.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val address = url.text.toString().trim()
                val pairingCode = code.text.toString().trim().uppercase(java.util.Locale.ROOT)
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                try {
                    remote.pair(address, pairingCode) { token ->
                        if (token == null) { if (!isFinishing) { dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true; message("페어링 실패 · 코드와 연결을 확인하세요") } }
                        else {
                            runCatching { credentials.save(address, token) }.onSuccess {
                                code.text.clear(); dialog.dismiss(); if (foreground) startRemote(); message("페어링 완료")
                            }.onFailure { message("기기 정보 저장 실패 · 서버에서 기기를 폐기한 뒤 다시 시도하세요") }
                        }
                    }
                } catch (_: Exception) { dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true; message("HTTPS 주소와 페어링 코드를 확인하세요") }
            }
        }
        dialog.show()
    }
    private fun startRemote() {
        if (!foreground || !credentials.enabled() || recoveryPending || initialLoadPending) return
        try {
            val token = credentials.token() ?: run { remoteStatus = "페어링 필요"; updateRemoteIndicator(); return }
            remote.connect(credentials.url(), token)
        } catch (_: Exception) { remoteStatus = "기기 정보 오류 · 다시 페어링 필요"; updateRemoteIndicator() }
    }
    private fun encodeState(state: SceneController.State) = Bundle().apply {
        putString("scene", store.encode(state.scene)); putString("selected", state.selected); putStringArrayList("selection", ArrayList(state.selection))
    }
    private fun decodeState(state: Bundle): SceneController.State {
        val selected = state.getString("selected")
        return SceneController.State(store.decode(requireNotNull(state.getString("scene"))), selected, state.getStringArrayList("selection")?.toSet() ?: setOfNotNull(selected))
    }
    override fun onSaveInstanceState(outState: Bundle) {
        if (initialLoadPending) {
            outState.putBoolean("initialLoadPending", true)
            outState.putBoolean("largeRecovery", pendingInitialRecovery)
            outState.putString("largeSelected", pendingRestoreSelected)
            outState.putStringArrayList("largeSelection", ArrayList(pendingRestoreSelection))
            outState.putBoolean("panelOpen", panelOpen)
            outState.putBoolean("recoveryPending", recoveryPending)
            outState.putBoolean("recoveryBlocked", recoveryBlocked)
            super.onSaveInstanceState(outState)
            return
        }
        val scene = controller.getScene()
        val currentSize = store.estimatedJsonBytes(scene).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (currentSize > 150_000 && (recoveryPending || recoveryBlocked)) {
            outState.putBoolean("largeSaved", true)
            outState.putString("largeSelected", controller.state.selected)
            outState.putStringArrayList("largeSelection", ArrayList(controller.state.selection))
        } else if (currentSize > 150_000) {
            runCatching { store.saveRecovery(scene) }.onSuccess {
                outState.putBoolean("largeRecovery", true)
                outState.putString("largeSelected", controller.state.selected)
                outState.putStringArrayList("largeSelection", ArrayList(controller.state.selection))
            }.onFailure {
                outState.putBoolean("largeSaved", true)
                outState.putString("largeSelected", controller.state.selected)
                outState.putStringArrayList("largeSelection", ArrayList(controller.state.selection))
                message("대형 장면 복구 저장에 실패했습니다. 앱을 닫기 전에 직접 저장하세요.")
            }
        } else {
            val current = encodeState(controller.state)
            outState.putBundle("current", current)
            var remaining = (150_000 - currentSize).coerceAtLeast(0)
            fun bounded(states: List<SceneController.State>): ArrayList<Bundle> {
                val result = ArrayList<Bundle>()
                for (state in states.asReversed()) {
                    val estimate = store.estimatedJsonBytes(state.scene).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    if (estimate > remaining) break
                    val item = encodeState(state); val size = item.getString("scene")?.length ?: 0
                    if (size > remaining) break
                    remaining -= maxOf(size, estimate); result.add(item)
                }
                result.reverse(); return result
            }
            outState.putParcelableArrayList("undo", bounded(controller.history()))
            outState.putParcelableArrayList("redo", bounded(controller.redoHistory()))
        }
        outState.putBoolean("panelOpen", panelOpen)
        outState.putBoolean("recoveryPending", recoveryPending)
        outState.putBoolean("recoveryBlocked", recoveryBlocked)
        if (changes.saved == null) outState.putBoolean("baselineKnown", false)
        else if (currentSize < 50_000 && store.estimatedJsonBytes(changes.saved!!) < 50_000) {
            val baseline = store.encode(changes.saved!!)
            if (baseline.length < 50_000) {
                outState.putBoolean("baselineKnown", true)
                outState.putString("baseline", baseline)
            }
        }
        super.onSaveInstanceState(outState)
    }
    override fun onResume() { super.onResume(); foreground = true; viewport.resume(); startRemote() }
    override fun onPause() { foreground = false; remote.disconnect(); viewport.pause(); recoveryHandler.removeCallbacks(recoveryTask); flushRecovery(); super.onPause() }
    override fun onDestroy() { glbImportCancelled.set(true); glbProgress?.dismiss(); glbProgress = null; recoveryHandler.removeCallbacks(recoveryTask); viewport.destroy(); super.onDestroy() }
    private fun message(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object { private const val REQUEST_GLB = 4711 }
}

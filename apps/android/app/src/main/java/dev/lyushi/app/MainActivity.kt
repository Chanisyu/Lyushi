package dev.lyushi.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.MotionEvent
import android.view.DragEvent
import android.view.View
import android.widget.*
import org.json.JSONObject
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.concurrent.Executors

/**
 * 安卓界面使用系统控件和文件选择器，不申请所有文件权限，也不每秒启动后台服务。
 * 正式应用与原型包隔离。文件读写在单独线程执行，UI 只显示已成功保存的结果。
 */
class MainActivity : Activity() {
    // 进程退出后不恢复未保存的表单；同一进程内旋转屏幕可使用实例状态恢复。
    companion object {
        private val draftSession = java.util.UUID.randomUUID().toString()
        // 仅供调试表单验收跨旋转比较，正式运行不会读取或设置这些值。
        private var editorTestStage = 0
        private var editorTestOriginal = JSONObject()
    }
    private lateinit var store: Store
    private lateinit var root: LinearLayout
    private lateinit var viewport: ScrollView
    private lateinit var task: EditText
    private lateinit var clock: TextView
    private lateinit var elapsed: TextView
    private lateinit var action: TimerButton
    private lateinit var ledgerSpinner: Spinner
    private lateinit var tagSpinner: Spinner
    private var selectedTag = TaskTag()
    private lateinit var status: TextView
    private lateinit var sync: SyncClient
    private val dialogs = mutableListOf<AlertDialog>()
    private var waterDialog: WaterDialog? = null
    private var activeEditor: AlertDialog? = null
    private var activeDraft: ActiveMetadataDraft? = null
    private var activeDraftName: EditText? = null
    private var activeDraftTag: Spinner? = null
    private var activeDraftHint: TextView? = null
    private val locked = mutableListOf<View>()
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    // 界面验收各用独立偏好与数据库，禁止继承日常账户地址或设备密钥。
    private val uiTestSpace: String? get() = if (!BuildConfig.DEBUG) null else when (intent.getStringExtra("test_action")) {
        "active-editor-ui-test", "active-editor-reopen-test" -> "active-editor-ui"
        "sync-navigation-ui-test" -> "sync-navigation-ui"
        else -> null
    }
    private val preferences by lazy { getSharedPreferences(uiTestSpace?.let { "$it-settings" } ?: "settings", Context.MODE_PRIVATE) }
    private val isNormalLaunch: Boolean get() = !BuildConfig.DEBUG || !intent.hasExtra("test_action")
    private val updateFromNotification: () -> Unit = { safely {
        syncRefreshPending = true
        refreshSynchronizedView()
        if (!busy) sync.request(true)
    } }
    private var registeredForeground = false
    private var refreshAfterBackground = false
    private var loadedProfile = "local"
    private var accountReloadQueued = false
    private fun reloadAccount() { if(!accountReloadQueued && !isDestroyed) { accountReloadQueued=true;recreate() } }
    private val profileListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _,name -> if(name=="accountProfile" && loadedProfile!=activeProfile(preferences)) reloadAccount() }
    private var selected = ""
    private var screen = "main"
    private var viewedLedgerId: String? = null
    private var viewedRecordId: String? = null
    private var busy = false
        set(value) {
            if (field == value) return
            field = value
            // 连接失败也通过此处恢复控件，空闲轮询无需读取设置页的计时状态。
            if (screen == "settings") updateSettingsLocks()
        }
    private var syncRefreshPending = false
    private var startupPrompt: AlertDialog? = null
    private var openConflictPage: Uri? = null
    /** 系统文件选择器可跨同步和旋转返回，操作范围独立于届时的主页面选择。 */
    private data class LedgerFileRequest(val mode: Int, val profile: String, val ledgerId: String?) {
        val requestCode: Int get() = if (mode == 0) 100 else 101
    }
    private var ledgerFileRequest: LedgerFileRequest? = null
    private lateinit var focusHint: TextView
    private val refresh = object : Runnable {
        override fun run() {
            safely { refreshSynchronizedView() }
            if (!busy) sync.request()
            handler.postDelayed(this, 1000)
        }
    }

    /** 手势期间保留按下时可见的动作。键盘和无障碍点击使用最近一次渲染的动作。 */
    private class TimerButton(context: Context) : Button(context) {
        private class Press(val action: TimerAction)
        private var press: Press? = null
        var displayed: TimerAction = TimerAction.Start

        fun consumeAction(): TimerAction = (press?.action ?: displayed).also { press = null }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> press = Press(displayed)
                MotionEvent.ACTION_CANCEL -> press = null
            }
            val handled = super.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                // 系统可能已排队分发点击。排在其后清理无点击的手势，避免影响下一次无障碍操作。
                val completed = press
                post { if (press === completed) press = null }
            }
            return handled
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 从准备账户库起即保留同步权，旋转和回到前台均按同一生命周期登记。
        enterSyncForeground()
        val theme = preferences.getInt("theme", 0)
        val dark = theme == 2 || (theme == 0 && resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
        setTheme(if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(savedInstanceState)
        // Android 13 及以后的系统返回通过新接口接管，保持详情页先返回主页面。
        if (android.os.Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
            if (!busy) { if (screen != "main") showMain() else finish() }
        }
        val testDatabase = uiTestSpace?.let { "$it-check.sqlite" }
        if (testDatabase != null && savedInstanceState == null && intent.getStringExtra("test_action") != "active-editor-reopen-test") {
            deleteDatabase(testDatabase)
            if (uiTestSpace == "active-editor-ui") editorTestStage = 0
        }
        loadedProfile=activeProfile(preferences); store = Store(this, testDatabase ?: accountDatabase(loadedProfile)); preferences.registerOnSharedPreferenceChangeListener(profileListener); selected = preferences.getString("ledger."+loadedProfile, "") ?: ""
        savedInstanceState?.let { state ->
            val mode = state.getInt("fileMode", -1)
            val profile = state.getString("fileProfile")
            if (profile != null && mode in 0..3) ledgerFileRequest = LedgerFileRequest(mode, profile, state.getString("fileLedgerId"))
        }
        sync = SyncClient(applicationContext, store, preferences, worker, handler, { if (!isDestroyed) safely { waterDialog?.refresh() } }) { changed, reconnected ->
            if (!isDestroyed) safely {
                if (changed) {
                    syncRefreshPending = true
                    refreshTimerNotification(store.active())
                }
                refreshSynchronizedView()
                if (reconnected) Toast.makeText(this, "已重新连接服务器，双方内容均已保留；冲突可在结束记录后查看。", Toast.LENGTH_LONG).show()
            }
        }
        sync.startupReview = { safely { startupPrompt?.dismiss(); showStartupReview() } }
        sync.startupOffline = {
            if (startupPrompt?.isShowing != true) AlertDialog.Builder(this).setTitle("暂未连上服务器")
                .setMessage("首同步未完成，本机操作已保留。重新连接后仍会先核对服务器状态。")
                .setPositiveButton("继续离线记录",null).create().also { startupPrompt=it; it.show() }
        }
        sync.ledgerSettled = {
            if (loadedProfile == activeProfile(preferences)) openConflictPage?.let { address ->
                openConflictPage=null
                safely { startActivity(Intent(Intent.ACTION_VIEW,address)) }
            }
        }
        showMain()
        // 恢复旋转前输入时保留原版本，不能把旧草稿无条件套用到远端最新任务。
        if (savedInstanceState?.getString("activeDraftSession") == draftSession) {
            savedInstanceState.getString("activeMetadataDraft")?.let { json -> safely {
                val draft = ActiveMetadataDraft.restore(json)
                if (draft.profile == loadedProfile) editActive(draft)
            } }
        }
        // 调试入口只使用另一份私有测试数据库，不清除或填充用户的正式记录。
        if (BuildConfig.DEBUG && intent.hasExtra("test_action")) safely { debugTest(intent.getStringExtra("test_action")!!) }
    }
    private fun enterSyncForeground() {
        if (isNormalLaunch && !registeredForeground) {
            BackgroundSync.openedScreen()
            registeredForeground = true
        }
    }
    override fun onStart() {
        super.onStart()
        enterSyncForeground()
        if (isNormalLaunch) safely {
            TimerNotification.onTimerAction = updateFromNotification
            if (refreshAfterBackground) {
                // 系统任务或通知操作可能在页面停止后更新了本机库。回来时同时刷新账本和按钮状态。
                syncRefreshPending = true
                refreshAfterBackground = false
            }
            val activeTimer = store.active()
            refreshTimerNotification(activeTimer)
            if (activeTimer != null) TimerNotification.requestPermission(this,preferences)
            BackgroundSync.schedule(this)
        }
        handler.post(refresh)
    }
    override fun onStop() {
        handler.removeCallbacks(refresh)
        if (registeredForeground) {
            BackgroundSync.closedScreen()
            registeredForeground = false
            refreshAfterBackground = true
        }
        if (TimerNotification.onTimerAction === updateFromNotification) TimerNotification.onTimerAction = null
        super.onStop()
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // 通知卡片的正文只打开计时页，保存动作使用绑定版本的独立按钮。
        if (intent.action==TimerNotification.OPEN && !busy && screen!="main") showMain()
    }
    @Deprecated("Activity 的系统权限结果回调")
    override fun onRequestPermissionsResult(requestCode: Int,permissions: Array<out String>,grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode,permissions,grantResults)
        if (requestCode==TimerNotification.PERMISSION_REQUEST) safely { refreshTimerNotification(store.active()) }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        ledgerFileRequest?.let { request ->
            outState.putInt("fileMode", request.mode)
            outState.putString("fileProfile", request.profile)
            outState.putString("fileLedgerId", request.ledgerId)
        }
        captureActiveDraft()?.let { outState.putString("activeMetadataDraft", it.json()); outState.putString("activeDraftSession", draftSession) }
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() {
        preferences.unregisterOnSharedPreferenceChangeListener(profileListener)
        sync.close(); startupPrompt?.dismiss(); waterDialog?.dismiss(); dialogs.toList().forEach { it.dismiss() }
        // 排在全部文件操作之后关闭数据库，避免后台任务与页面销毁竞争句柄。
        worker.execute { store.close() }; worker.shutdown(); super.onDestroy()
    }
    @Deprecated("系统旧版返回回调")
    override fun onBackPressed() { if (busy) return; if (screen != "main") showMain() else super.onBackPressed() }
    /** 统一处理用户可恢复错误，失败不会被显示为保存成功。 */
    private fun safely(block: () -> Unit) { try { block() } catch (e: Exception) { Toast.makeText(this, e.message ?: "操作失败", Toast.LENGTH_LONG).show() } }
    /** 跟踪对话框，远端开始计时时关闭管理表单，执行全设备已知的记录期间限制。 */
    private fun AlertDialog.present(onDismiss: () -> Unit = {}) { dialogs.add(this); setOnDismissListener { dialogs.remove(this); onDismiss() }; show() }
    private fun label(text: String, size: Float = 17f) = TextView(this).apply { this.text = text; textSize = size; setPadding(0, 12, 0, 12) }
    // 按钮可能包含用户事项，关闭系统默认大写转换，保持原文字形与大小写。
    private fun button(text: String, block: () -> Unit) = Button(this).apply { isAllCaps = false; this.text = text; setOnClickListener { safely(block) } }
    /** 系统栏的实际 inset 决定边距，兼容 Android 17 的全屏窗口布局。 */
    private fun page(title: String) {
        locked.clear(); viewedLedgerId = null; viewedRecordId = null
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root = content
        viewport = ScrollView(this).apply { addView(content) }; setContentView(viewport)
        val gap = (24 * resources.displayMetrics.density).toInt()
        viewport.setOnApplyWindowInsetsListener { _, insets -> val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars()); content.setPadding(gap + bars.left, gap + bars.top, gap + bars.right, gap + bars.bottom); insets }
        viewport.requestApplyInsets(); root.addView(label(title, 30f))
    }
    private fun idle() { check(!busy && store.active() == null) { "请先结束记录或等待文件处理完成" } }
    /** 标准前缀映射到后台，其余路径访问同步服务的内嵌后台，不附带设备凭证。 */
    private fun conflictAddress(): Uri {
        val url = Uri.parse(accountAddress(preferences,loadedProfile))
        val path = url.path.orEmpty().trimEnd('/')
        val consolePath = if (path.endsWith("/lyushi-api")) "${path.removeSuffix("/lyushi-api")}/lyushi" else path
        return url.buildUpon().path("$consolePath/").clearQuery().fragment("conflicts").build()
    }

    private fun showStartupReview() {
        if (!sync.reviewPending || startupPrompt?.isShowing == true) return
        val pending = store.startupConflicts()
        if (pending.length() == 0) { sync.finishStartupReview(pending,false); return }
        val items = pending.objects().take(8).joinToString("\n") { it.getString("name").take(120) }
        val more = if (pending.length() > 8) "\n另有 ${pending.length()-8} 项" else ""
        startupPrompt = AlertDialog.Builder(this).setTitle("首同步冲突")
            .setMessage("以下本机操作与服务器状态冲突：\n$items$more\n\n网页核对会先保留并上传本机操作。舍弃只移除这批尚未发出的冲突操作。")
            .setNegativeButton("稍后",null)
            .setNeutralButton("舍弃冲突操作") { _,_ -> safely { sync.finishStartupReview(pending,true); showMain() } }
            .setPositiveButton("保留并在网页处理") { _,_ -> safely {
                val url=conflictAddress()
                sync.finishStartupReview(pending,false); openConflictPage=url
            } }.create().also { it.show() }
    }
    /** 同步发生在文件或连接操作期间时，保留刷新请求，待当前操作完成后应用。 */
    private fun refreshSynchronizedView() {
        if (syncRefreshPending && !busy) {
            applySynchronizedChange()
            syncRefreshPending = false
        } else if (screen == "main") render()
    }

    /** 重建列表时恢复原滚动位置；对话框仍持有打开时的账本、记录与版本。 */
    private fun refreshAtSameScroll(build: () -> Unit) {
        val top = viewport.scrollY
        build()
        val refreshed = viewport
        refreshed.post { if (viewport === refreshed) refreshed.scrollTo(0, top) }
    }

    /** 同步刷新当前页面。远端开始计时时退出受限页面；设置页只调整权限，保留输入。 */
    private fun applySynchronizedChange() {
        val running = store.active() != null
        if (running) dialogs.toList().filter { it !== activeEditor }.forEach { it.dismiss() }
        // 账户字段保留在当前视图中，不写入状态包或偏好，计时期间仅禁止账户操作。
        if (screen == "settings") {
            updateSettingsLocks()
            return
        }
        if (!running && (screen == "details" || screen == "segments")) {
            val ledgerId = checkNotNull(viewedLedgerId)
            if (store.find("ledger", ledgerId)?.getBoolean("deleted") == false) {
                val record = viewedRecordId?.let { store.find("record", it) }
                if (record != null && !record.getBoolean("deleted") && record.getString("ledgerId") == ledgerId) {
                    refreshAtSameScroll { showSegments(record) }
                } else if (screen == "segments") {
                    showDetails(ledgerId)
                    Toast.makeText(this, "当前记录已由其他设备移除。", Toast.LENGTH_SHORT).show()
                } else refreshAtSameScroll { showDetails(ledgerId) }
                return
            }
            Toast.makeText(this, "当前账本已由其他设备删除。", Toast.LENGTH_SHORT).show()
        }
        if (!running && screen == "conflicts") {
            refreshAtSameScroll(::showConflicts)
            return
        }
        val draft = if (screen == "main" && task.isEnabled && !running) task.text.toString() else null
        showMain(); if (draft != null) task.setText(draft)
    }
    /** 同名账本的选择按编号保存，刷新页面不改变未结束记录所属账本。 */
    private fun showMain() {
        screen = "main"; page("柳时"); clock = label(""); root.addView(clock)
        root.addView(button("饮水记录") { showWater() })
        val current = store.active(); if (current != null) selected = current.getString("ledgerId")
        // 系统负责逐秒更新通知时钟。只在页面状态或数据改变时重建卡片。
        refreshTimerNotification(current)
        val ledgers = store.entities("ledger")
        if (ledgers.none { it.getString("id") == selected }) selected = ledgers.firstOrNull()?.getString("id") ?: ""
        ledgerSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, if (ledgers.isEmpty()) listOf("请先新建时间账本") else ledgers.map { it.getString("name") })
            if (ledgers.isNotEmpty()) setSelection(ledgers.indexOfFirst { it.getString("id") == selected })
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { if (store.active() == null && position in ledgers.indices) { selected = ledgers[position].getString("id"); preferences.edit().putString("ledger."+activeProfile(preferences), selected).apply() } }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        root.addView(ledgerSpinner); locked.add(ledgerSpinner)
        root.addView(button("新建账本") { idle(); promptName("新建账本", "") { selected = store.addLedger(it); showMain() } }.also { locked.add(it) })
        val taskRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        task = EditText(this).apply { hint = "现在正在做什么？"; maxLines = 4; setText(current?.let { segmentRecord(it, taskSegments(it).lastIndex).getString("task") } ?: "") }
        taskRow.addView(task, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (current != null) taskRow.addView(button("修改") { editActive() })
        root.addView(taskRow)
        // 管理标签时保留尚未提交的事项输入，开始记录仍可直接从下拉选择任一级。
        root.addView(label("标签（可选）", 14f))
        val tagRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val visibleTag = current?.let { TaskTag.read(segmentRecord(it,taskSegments(it).lastIndex)) }
        if (visibleTag == null && !store.canUseTag(selectedTag)) {
            val primary = TaskTag(selectedTag.primary)
            selectedTag = if (store.canUseTag(primary)) primary else TaskTag()
        }
        tagSpinner = tagChoice(visibleTag ?: selectedTag, current != null, updateMainSelection = true)
        tagRow.addView(tagSpinner, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)); locked.add(tagSpinner)
        tagRow.addView(button("管理标签") { idle(); showTagManagement() }.also { locked.add(it) }); root.addView(tagRow)
        elapsed = label("00:00:00", 42f).apply { gravity = android.view.Gravity.CENTER }; root.addView(elapsed)
        action = TimerButton(this).apply {
            isAllCaps = false
            setOnClickListener { view -> safely {
                val intended = consumeAction()
                check(!busy) { "正在处理文件" }
                check(screen == "main" && view === action && loadedProfile == activeProfile(preferences)) {
                    "计时页面已更新，请核对后再操作"
                }
                val label = chosenTag(tagSpinner)
                store.applyTimerAction(intended, selected, task.text.toString(), label.primary, label.child)
                showMain()
                // 计时按钮的构建作用域是控件，系统权限必须由所属 Activity 请求。
                if (isNormalLaunch && intended==TimerAction.Start) {
                    TimerNotification.requestPermission(this@MainActivity,preferences)
                }
                sync.request(true)
            } }
        }
        root.addView(action)
        focusHint = label("", 14f); root.addView(focusHint)
        val distracted = isDistracted(current)
        if (current != null && !distracted) root.addView(button("分心一下") { startDistraction() })
        if (current != null && distracted) root.addView(button("结束全部") {
            val id = current.getString("id")
            val version = current.getString("version")
            AlertDialog.Builder(this).setTitle("结束全部").setMessage("结束分心和本次任务？已记录的全部时间区间将保留。")
                .setNegativeButton("取消",null).setPositiveButton("结束") { _, _ -> safely { store.finish(expectedVersion = version, expectedId = id); showMain(); sync.request(true) } }.create().present()
        })
        root.addView(button("账本明细与管理") { idle(); check(selected.isNotEmpty()) { "请先新建账本" }; showDetails() }.also { locked.add(it) })
        root.addView(button("从 JSON 备份恢复") { chooseFile(0) }.also { locked.add(it) })
        root.addView(button("设置") { check(!busy); showSettings() })
        root.addView(button("立即同步") { if (sync.reviewPending) showStartupReview() else sync.request(true) })
        root.addView(button("查看保留的冲突版本") { showConflicts() }.also { locked.add(it) })
        status = label("", 13f); root.addView(status); render()
    }
    /** 与主计时窗口并行显示。远端开始记录时只关闭账本管理表单。 */
    private fun showWater() {
        if (waterDialog?.isShowing == true) return
        val dialog = WaterDialog(this,store,sync,::chooseWaterFile)
        waterDialog = dialog
        dialog.setOnDismissListener { if (waterDialog === dialog) waterDialog = null }
        dialog.show(); sync.request(true)
    }

    /** 饮水的文件选择与账本锁分开，使用单文件授权并在工作线程进行原子导入。 */
    private fun chooseWaterFile(mode: Int) {
        val importing = mode == 0
        val csv = mode == 2
        val intent = Intent(if (importing) Intent.ACTION_OPEN_DOCUMENT else Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (importing) "*/*" else if (csv) "text/csv" else "application/json"
            if (!importing) putExtra(Intent.EXTRA_TITLE,if (csv) "饮水记录.csv" else "饮水备份.json")
        }
        startActivityForResult(intent,110+mode)
    }

    private fun transferWaterFile(mode: Int, uri: android.net.Uri) {
        worker.execute {
            val result = runCatching {
                if (mode == 0) contentResolver.openInputStream(uri)!!.use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val length = input.read(buffer)
                        if (length < 0) break
                        check(output.size()+length <= 32*1024*1024) { "饮水备份超过 32 MiB" }
                        output.write(buffer,0,length)
                    }
                    store.waterImport(JSONObject(output.toString("UTF-8")))
                    "饮水备份已合并"
                } else {
                    val content = if (mode == 1) store.waterBackup().toString(2) else store.waterCsv()
                    contentResolver.openOutputStream(uri,"wt")!!.bufferedWriter(Charsets.UTF_8).use { it.write(content) }
                    "饮水文件已保存"
                }
            }
            runOnUiThread { if (!isDestroyed) {
                Toast.makeText(this,result.getOrElse { it.message ?: "饮水文件处理失败" },Toast.LENGTH_LONG).show()
                if (result.isSuccess) { safely { waterDialog?.refresh() }; sync.request(true) }
            } }
        }
    }
    /** 保存旋转前的最新输入；捕获本身没有任何数据库副作用。 */
    private fun captureActiveDraft(): ActiveMetadataDraft? = activeDraft?.also {
        it.name = activeDraftName?.text?.toString() ?: it.name
        activeDraftTag?.let { choice -> val tag = chosenTag(choice); it.tag = tag.primary; it.childTag = tag.child }
    }
    /** 远端更新只标记表单过期，保留文字和标签供用户核对、复制或取消。 */
    private fun checkActiveDraft() {
        val draft = activeDraft ?: return; val current = store.active()
        if (current?.optString("id") != draft.id || current.optString("version") != draft.version) {
            activeDraftHint?.text = "任务状态已更新，输入已保留。请核对主页面，取消后重新打开修改。"
            activeEditor?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
        }
    }
    /**
     * 明确保存才更新当前阶段的名称和标签；编辑过程中计时不停止。
     * 实例状态仅保留草稿，取消及退出会丢弃；历史删除标签只保留原任务快照。
     */
    private fun editActive(restored: ActiveMetadataDraft? = null) {
        // dismiss 回调由消息队列投递；已关闭的旧窗口不能阻止立即再次打开。
        check(!busy); if (activeEditor?.isShowing == true) return
        val draft = restored ?: checkNotNull(store.active()) { "没有进行中的记录" }.let { current ->
            val visible = segmentRecord(current, taskSegments(current).lastIndex)
            val tag = TaskTag.read(visible)
            ActiveMetadataDraft(loadedProfile, current.getString("id"), current.getString("version"), isDistracted(current), tag.primary, visible.getString("task"), tag.primary, tag.child, tag.child)
        }
        val fields = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24,0,24,0) }
        val hint = label(if (draft.distracted) "仅修改当前分心，原任务和先前分心保持原样。计时继续。" else "名称与标签应用于本次任务的全部专注区间。计时继续。",14f)
        fields.addView(hint)
        val name = EditText(this).apply { setText(draft.name); maxLines = 4; contentDescription = "当前事项草稿" }; fields.addView(name)
        fields.addView(label("标签")); val choice = tagChoice(TaskTag(draft.tag,draft.childTag), true, setOf(TaskTag(draft.originalTag,draft.originalChildTag))); fields.addView(choice)
        val dialog = AlertDialog.Builder(this).setTitle(if (draft.distracted) "修改当前分心" else "修改当前事项")
            .setView(ScrollView(this).apply { addView(fields) })
            .setPositiveButton("保存",null).setNegativeButton("取消",null).create()
        activeDraft = draft; activeDraftName = name; activeDraftTag = choice; activeDraftHint = hint; activeEditor = dialog
        dialog.present {
            if (activeEditor === dialog) { activeEditor = null; activeDraft = null; activeDraftName = null; activeDraftTag = null; activeDraftHint = null }
        }
        // show 已创建按钮，立即替换默认关闭行为；不等待异步 OnShow，避免首帧点击漏保存。
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { safely {
            check(!busy); captureActiveDraft()
            store.editActiveMetadata(draft.id, draft.version, draft.name, draft.tag, draft.childTag)
            dialog.dismiss(); showMain(); sync.request(true)
        } }; checkActiveDraft()
    }
    /** 表单确认时才切换状态；取消不改变原任务，远端版本变化会阻止提交。 */
    private fun startDistraction() {
        val current = checkNotNull(store.active()); check(!isDistracted(current)) { "请先返回原任务" }
        val fields = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24,0,24,0) }
        val name = EditText(this).apply { hint = "分心事项，留空记为分心" }; fields.addView(name)
        fields.addView(label("标签")); val choice = tagChoice(TaskTag()); fields.addView(choice)
        val dialog = AlertDialog.Builder(this).setTitle("分心一下").setView(fields).setPositiveButton("开始分心",null).setNegativeButton("取消",null).create()
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { safely {
            check(!busy); val tag = chosenTag(choice)
            store.distract(name.text.toString(), tag.primary, System.currentTimeMillis(), current.getString("version"), tag.child)
            dialog.dismiss(); showMain(); sync.request(true)
        } } }; dialog.present()
    }
    /** 主任务汇总独立于时间区间列表，修改后重新读取聚合版本，避免覆盖另一设备的新数据。 */
    private fun showSegments(record: JSONObject) {
        idle(); screen = "segments"; page("分段明细 · ${record.getString("task")}")
        viewedLedgerId = record.getString("ledgerId")
        viewedRecordId = record.getString("id")
        taskSegments(record).forEachIndexed { index, segment ->
            val item = segmentRecord(record,index); val kind = if (segment.getString("kind") == "focus") "专注" else "分心"
            root.addView(button("$kind · ${item.getString("task")}\n${dateText(item.getLong("started"))} → ${dateText(item.getLong("ended"))}\n${durationText(item.getLong("ended")-item.getLong("started"))} · ${TaskTag.read(item).label()}") { edit(record.getString("ledgerId"),record,index) })
        }
        root.addView(button("返回账本明细") { showDetails(record.getString("ledgerId")) })
    }
    /** 下拉项与显示文字分离，已删除快照不会被误认为可供新任务使用的标签。 */
    private fun tagChoice(initial: TaskTag, keepHistorical: Boolean = false, snapshots: Set<TaskTag> = emptySet(), updateMainSelection: Boolean = false): Spinner {
        val live = buildList {
            add(TaskTag())
            for (root in store.tagsIn()) {
                val primary = root.getString("name"); add(TaskTag(primary))
                for (child in store.tagsIn(root.getString("id"))) add(TaskTag(primary,child.getString("name")))
            }
        }.distinct()
        val values = live + if (keepHistorical) (snapshots + initial).filter { it !in live } else emptyList()
        return Spinner(this).apply {
            tag = values
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, values.map {
                when { it !in live -> "${it.label()}（已删除）"; it.child.isNotEmpty() -> "　${it.label()}"; else -> it.label() }
            })
            setSelection(values.indexOf(initial).coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (updateMainSelection && screen == "main" && parent === tagSpinner && store.active() == null) selectedTag = values[position]
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
    }
    /** 读取的是标签原始值，不将“无标签”占位文字写入数据库。 */
    @Suppress("UNCHECKED_CAST")
    private fun chosenTag(choice: Spinner): TaskTag = (choice.tag as List<TaskTag>)[choice.selectedItemPosition.coerceAtLeast(0)]

    /** 标签管理只拖动当前同级列表。载入时保留各项版本，远端变化后旧拖动会被拒绝。 */
    private fun showTagManagement() {
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24,0,24,0) }
        content.addView(label("长按名称后拖动，顺序会在同级内同步。", 14f))
        val groups = Spinner(this); content.addView(groups)
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }; content.addView(rows)
        var parentId = ""
        var groupIds = listOf("")
        fun refreshMainTags() {
            if (screen == "main" && store.active() == null) {
                val draft = task.text.toString(); showMain(); task.setText(draft)
            }
            sync.request(true)
        }
        fun refreshGroups() {
            val parents = store.tagsIn()
            groupIds = listOf("") + parents.map { it.getString("id") }
            groups.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
                listOf("一级标签") + parents.map { "${it.getString("name")}的二级标签" })
            groups.setSelection(groupIds.indexOf(parentId).coerceAtLeast(0))
            parentId = groupIds[groups.selectedItemPosition.coerceAtLeast(0)]
        }
        fun draw() {
            rows.removeAllViews()
            val scope = parentId
            val siblings = store.tagsIn(scope)
            fun move(from: Int, to: Int) {
                if (parentId != scope || from == to || from !in siblings.indices || to !in siblings.indices) return
                safely {
                    idle()
                    val changed = siblings.toMutableList(); changed.add(to, changed.removeAt(from))
                    store.reorderTags(scope,changed); refreshMainTags()
                }
                rows.post { draw() }
            }
            siblings.forEachIndexed { index, candidate ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                val title = label(candidate.getString("name")); row.addView(title,LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f))
                if (index > 0) row.addView(button("↑") { move(index,index-1) }.apply { minWidth = 0; contentDescription = "上移${candidate.getString("name")}" })
                if (index + 1 < siblings.size) row.addView(button("↓") { move(index,index+1) }.apply { minWidth = 0; contentDescription = "下移${candidate.getString("name")}" })
                title.setOnLongClickListener { view ->
                    siblings.size > 1 && view.startDragAndDrop(android.content.ClipData.newPlainText("标签",candidate.getString("id")), View.DragShadowBuilder(view), candidate, 0)
                }
                row.setOnDragListener { view, event ->
                    val source = event.localState
                    if (source !is JSONObject || siblings.none { it === source }) return@setOnDragListener false
                    when (event.action) {
                        DragEvent.ACTION_DRAG_ENTERED -> view.alpha = 0.6f
                        DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> view.alpha = 1f
                        DragEvent.ACTION_DROP -> { view.alpha = 1f; move(siblings.indexOf(source),index) }
                    }
                    true
                }
                row.addView(button("删除") {
                    val message = if (scope.isEmpty()) "删除此一级标签及其下的二级候选？历史记录仍会保留名称。" else "删除此二级标签？历史记录仍会保留名称。"
                    AlertDialog.Builder(this).setTitle("删除标签").setMessage(message).setNegativeButton("取消",null)
                        .setPositiveButton("删除") { _,_ -> safely {
                            idle(); store.deleteTagById(candidate.getString("id"),candidate.getString("version"))
                            refreshGroups(); draw(); refreshMainTags()
                        } }.create().present()
                }); rows.addView(row)
            }
            rows.addView(button(if (scope.isEmpty()) "新增一级标签" else "新增二级标签") {
                idle(); promptName("新增标签（最多 200 字）", "") {
                    store.addTag(it,scope); refreshGroups(); draw(); refreshMainTags()
                }
            })
        }
        refreshGroups(); draw()
        groups.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val next = groupIds.getOrNull(position) ?: return
                if (next != parentId) { parentId = next; draw() }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        AlertDialog.Builder(this).setTitle("管理标签").setView(ScrollView(this).apply { addView(content) })
            .setNegativeButton("关闭",null).create().present()
    }
    /** 显示按时间差重算；后台暂停回调只影响刷新，不会丢失开始时刻。 */
    private fun render() {
        val now = System.currentTimeMillis(); clock.text = dateText(now) + " · 北京时间"
        val current = store.active(); val running = current != null
        locked.forEach { it.isEnabled = !running && !busy }; task.isEnabled = !running && !busy
        val displayed = TimerAction.displayed(current)
        action.displayed = displayed
        action.isEnabled = !busy && (running || selected.isNotEmpty())
        action.text = when (displayed) {
            TimerAction.Start -> "开始记录"
            is TimerAction.Finish -> "结束记录"
            is TimerAction.Resume -> "结束分心并继续"
        }
        val display = current?.let { segmentRecord(it, taskSegments(it).lastIndex) }
        if (display != null && task.text.toString() != display.getString("task")) task.setText(display.getString("task"))
        focusHint.text = if (isDistracted(current)) "分心中 · 待恢复：${current!!.getString("task")}" else if (running) "原任务累计有效时长" else ""
        elapsed.text = if (current == null) "00:00:00" else durationText(if (isDistracted(current)) now - display!!.getLong("started") else focusDuration(current, now))
        status.text = if (busy) "正在处理文件…" else if (current != null && now < display!!.getLong("started")) "设备时间早于开始时间，请核对系统时间"
            else sync.status + if (store.hasConflicts()) " · 已保留冲突版本" else ""
        checkActiveDraft()
    }
    private fun refreshTimerNotification(current: JSONObject?) {
        if (isNormalLaunch && loadedProfile==activeProfile(preferences)) {
            TimerNotification.refresh(this,preferences,loadedProfile,current)
        }
    }
    /** 账本名输入框不会预先执行更改，取消或空白校验失败均保留原数据。 */
    private fun promptName(title: String, initial: String, save: (String) -> Unit) {
        val input = EditText(this).apply { setText(initial); setSingleLine(true) }
        val dialog = AlertDialog.Builder(this).setTitle(title).setView(input).setPositiveButton("保存", null).setNegativeButton("取消", null).create()
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { safely { idle(); save(input.text.toString()); dialog.dismiss() } } }; dialog.present()
    }
    /** 明细绑定打开时的账本编号，远端刷新和已打开的表单均沿用该编号。 */
    private fun showDetails(ledgerId: String = selected) {
        idle(); val ledger = store.liveLedger(ledgerId); screen = "details"; page(ledger.getString("name"))
        viewedLedgerId = ledgerId
        root.addView(label("起止时间均为北京时间", 13f))
        root.addView(button("补记") { edit(ledgerId) })
        val records = store.entities("record").filter { it.getString("ledgerId") == ledgerId }.sortedByDescending { it.getLong("started") }
        if (records.isEmpty()) root.addView(label("这个账本还没有记录。"))
        records.forEach { record -> root.addView(button(record.getString("task") + "\n" + dateText(record.getLong("started")) + " → " + dateText(record.getLong("ended")) + "\n" + durationText(focusDuration(record, record.getLong("ended"))) + "（有效时长）\n标签：" + TaskTag.read(record).label()) {
            idle(); AlertDialog.Builder(this).setTitle(record.getString("task")).setItems(arrayOf("修改事项与标签", "查看分段", "删除任务")) { _, which -> safely {
                if (which == 0) edit(ledgerId,record) else if (which == 1) showSegments(record) else AlertDialog.Builder(this).setTitle("删除记录").setMessage("确认删除整个任务及全部专注、分心区间？")
                    .setNegativeButton("取消", null).setPositiveButton("删除") { _, _ -> safely { idle(); store.deleteRecord(record.getString("id")); showDetails(ledgerId) } }.create().present()
            } }.create().present()
        }) }
        root.addView(button("账本改名") {
            idle(); val current = store.liveLedger(ledgerId)
            promptName("账本改名", current.getString("name")) { store.renameLedger(ledgerId, it, current.getString("version")); showDetails(ledgerId) }
        })
        root.addView(button("删除整个账本") {
            idle(); val input = EditText(this); val current = store.liveLedger(ledgerId); val name = current.getString("name")
            AlertDialog.Builder(this).setTitle("删除整个账本").setMessage("将删除该账本及其全部记录。输入账本名“$name”确认：").setView(input)
                .setNegativeButton("取消", null).setPositiveButton("删除") { _, _ -> safely {
                    idle(); check(input.text.toString() == name) { "名称不一致，未删除" }
                    store.deleteLedger(ledgerId, current.getString("version")); showMain()
                } }.create().present()
        })
        root.addView(button("备份全部 JSON") { chooseFile(1) }); root.addView(button("导出本账本 CSV") { chooseFile(2, ledgerId) }); root.addView(button("导出全部 CSV") { chooseFile(3) })
        root.addView(button("导入 JSON") { chooseFile(0) }); root.addView(button("查看已保留的导入冲突") { showConflicts() }); root.addView(button("返回") { showMain() })
    }
    /** 表单保留精确输入渠道，严格解析日期，避免把不存在的日期自动修正。 */
    private fun edit(ledgerId: String, record: JSONObject? = null, segment: Int = -1) {
        idle(); store.liveLedger(ledgerId); val fields = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 0, 24, 0) }
        val display = if (record == null || segment < 0) record else segmentRecord(record,segment)
        val taskInput = EditText(this).apply { hint = "事项"; setText(display?.getString("task") ?: "") }; fields.addView(taskInput)
        fields.addView(label("标签", 14f)); val recordTag = tagChoice(display?.let(TaskTag::read) ?: TaskTag(), true); fields.addView(recordTag)
        fun timeInput(title: String, value: Long): EditText { fields.addView(label(title, 14f)); return EditText(this).apply { setSingleLine(true); setText(dateText(value, true)); fields.addView(this) } }
        val begin = timeInput("开始（北京时间）", display?.getLong("started") ?: (System.currentTimeMillis() - 60000))
        val end = timeInput("结束（北京时间）", display?.getLong("ended") ?: System.currentTimeMillis())
        if (segment < 0 && record?.has("segments") == true) { begin.isEnabled = false; end.isEnabled = false; fields.addView(label("起止时间请在分段明细修改；事项与标签应用到全部专注区间。",14f)) }
        val dialog = AlertDialog.Builder(this).setTitle(if (record == null) "补记" else "修改记录").setView(fields).setPositiveButton("保存", null).setNegativeButton("取消", null).create()
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { safely {
            idle(); val format = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS").withResolverStyle(ResolverStyle.STRICT)
            fun parse(input: EditText) = LocalDateTime.parse(input.text.toString(), format).toInstant(ZoneOffset.ofHours(8)).toEpochMilli()
            val tag = chosenTag(recordTag)
            if (segment >= 0) store.editSegment(record!!.getString("id"), segment, taskInput.text.toString(), tag.primary, parse(begin), parse(end), record.getString("version"), tag.child)
            else store.edit(record?.getString("id"), ledgerId, taskInput.text.toString(), parse(begin), parse(end), record?.optString("version"), tag.primary, tag.child); dialog.dismiss(); if (segment >= 0) showSegments(store.find("record", record!!.getString("id"))!!) else showDetails(ledgerId)
        } } }; dialog.present()
    }
    /** 冲突只读展示双方保留策略；完整导入版本也会随 JSON 备份导出。 */
    private fun showConflicts() {
        idle(); screen = "conflicts"; page("已保留的冲突版本")
        root.addView(label("联网或导入时发现的不同内容已保留。这里是存档，查看不会重新开始计时；JSON 备份也包含这些内容。", 14f))
        if (store.conflicts().isEmpty()) root.addView(label("没有导入冲突。"))
        val names = store.entities("ledger",true).associate { it.getString("id") to it.getString("name") }
        store.conflicts().forEachIndexed { index, content ->
            val entity = content.getJSONObject("entity")
            val description = buildString {
                append("版本 ${index+1}"); if (entity.getBoolean("deleted")) append(" · 删除状态，原内容仍保留"); append("\n")
                if (content.getString("kind") in listOf("ledger", "tag")) append("名称：${entity.getString("name")}")
                else { append(entity.getString("task")); append("\n标签：${TaskTag.read(entity).label()}"); append("\n账本：${names[entity.getString("ledgerId")] ?: "已删除或未知账本"}")
                    append("\n开始：${dateText(entity.getLong("started"))}"); append(if (entity.isNull("ended")) "\n结束：此版本尚未结束（存档）" else "\n结束：${dateText(entity.getLong("ended"))}") }
            }
            val segments = if (!entity.has("segments")) "" else taskSegments(entity).mapIndexed { i, part ->
                val row = segmentRecord(entity,i)
                "\n${if (part.getString("kind") == "focus") "专注" else "分心"} · ${row.getString("task")} · ${dateText(row.getLong("started"))} → ${if (row.isNull("ended")) "尚未结束（存档）" else dateText(row.getLong("ended"))} · 标签：${TaskTag.read(row).label()}" }.joinToString("")
            root.addView(label(description + segments, 16f).apply { setTextIsSelectable(true) })
        }
        root.addView(button("返回") { showMain() })
    }
    /** 密钥通过 Keystore 单独保存，不写普通设置、不带入备份；记录时锁定连接设置。 */
    private fun showSettings() {
        screen = "settings"; page("设置"); root.addView(label("语言：简体中文")); root.addView(label("版本 ${BuildConfig.VERSION_NAME}",14f))
        root.addView(label("主题",14f)); val theme = Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,listOf("跟随系统","白天","黑夜"));setSelection(preferences.getInt("theme",0)) };root.addView(theme)
        root.addView(button("保存外观") { check(!busy) { "正在处理账户连接" };check(preferences.edit().putInt("theme",theme.selectedItemPosition).commit()) { "设置保存失败" };recreate() })
        val background = CheckBox(this).apply {
            text = "开机后在后台同步"
            isChecked = preferences.getBoolean(BackgroundSync.SETTING,false)
        }
        root.addView(background)
        root.addView(label("首次解锁后安排同步，之后由系统约每 15 分钟调度。小米手机可在系统设置中允许柳时后台自启动。",14f))
        background.setOnClickListener {
            safely {
                val wasEnabled = preferences.getBoolean(BackgroundSync.SETTING,false)
                check(preferences.edit().putBoolean(BackgroundSync.SETTING,background.isChecked).commit()) { "后台同步设置保存失败" }
                try {
                    if (isNormalLaunch) BackgroundSync.schedule(this,soon=background.isChecked)
                } catch (error: Exception) {
                    preferences.edit().putBoolean(BackgroundSync.SETTING,wasEnabled).apply()
                    if (isNormalLaunch) runCatching { BackgroundSync.schedule(this) }
                    throw error
                }
            }
            background.isChecked = preferences.getBoolean(BackgroundSync.SETTING,false)
        }
        val timerNotification = CheckBox(this).apply {
            text = "显示计时通知"
            isChecked = preferences.getBoolean(TimerNotification.SETTING,true)
        }
        root.addView(timerNotification)
        root.addView(label("通知栏和锁屏显示事项与计时时间。快捷操作需要先解锁。",14f))
        timerNotification.setOnClickListener {
            safely {
                check(preferences.edit().putBoolean(TimerNotification.SETTING,timerNotification.isChecked).commit()) { "计时通知设置保存失败" }
                refreshTimerNotification(store.active())
                if (isNormalLaunch && timerNotification.isChecked) TimerNotification.requestPermission(this,preferences,explicit=true)
            }
            timerNotification.isChecked = preferences.getBoolean(TimerNotification.SETTING,true)
        }
        root.addView(button("系统通知设置") {
            startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,packageName))
        })
        val current = activeProfile(preferences)
        val ids = listOf("local") + (preferences.getStringSet("accountProfiles",emptySet()) ?: emptySet()).sorted()
        root.addView(label("已保存账户",14f));val profiles=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,ids.map { if(it=="local") "单机数据" else preferences.getString("accounts.$it.name",it.take(12))!! });setSelection(ids.indexOf(current).coerceAtLeast(0)) };root.addView(profiles.also { locked.add(it) })
        root.addView(button("切换至所选数据空间") { idle();check(preferences.edit().putString("accountProfile",ids[profiles.selectedItemPosition]).commit()) { "账户切换保存失败" };reloadAccount() }.also { locked.add(it) })
        val server=EditText(this).apply { hint="服务器地址 https://";setSingleLine(true);setText(accountAddress(preferences)) };root.addView(server.also { locked.add(it) })
        val key=EditText(this).apply { hint="后台生成的设备密钥";inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD };root.addView(key.also { locked.add(it) })
        safely { key.setText(SecretVault(this,profileVault(current)).read()) }
        root.addView(label("连接前先验证账户；不同账户的数据与密钥独立保存。记录期间禁止切换账户。",14f))
        root.addView(button("验证并连接账户") {
            idle();val address=server.text.toString().trim().trimEnd('/');val secret=key.text.toString().trim();busy=true
            worker.execute {
                val result=runCatching { check(store.active()==null) { "请先结束当前记录" }; deviceIdentity(address,secret) }
                runOnUiThread { if(!isDestroyed) { busy=false;result.fold(onSuccess={identity ->
                    fun connect(merge: Boolean) {
                        idle();busy=true
                        worker.execute {
                            val saved=runCatching {
                                check(store.active()==null) { "记录状态发生变化，请稍后重试" }
                                val backup=if(merge) store.backup() else null
                                val profile=accountProfileId(address,identity)
                                Store(this,accountDatabase(profile)).use { target -> target.bindAccount(identity.getString("userId"),identity.getString("serverId"));if(backup!=null)target.importBackup(backup) }
                                SecretVault(this,profileVault(profile)).write(secret)
                                val known=(preferences.getStringSet("accountProfiles",emptySet())?:emptySet()).toMutableSet().apply { add(profile) }
                                check(preferences.edit().putString("accounts.$profile.server",address).putString("accounts.$profile.name",identity.getString("displayName")+" · "+identity.getString("username")).putStringSet("accountProfiles",known).putString("accountProfile",profile).commit()) { "账户设置保存失败" }
                            }
                            runOnUiThread { if(!isDestroyed) { busy=false;if(saved.isSuccess)reloadAccount() else Toast.makeText(this,saved.exceptionOrNull()?.message?:"连接未完成",Toast.LENGTH_LONG).show() } }
                        }
                    }
                    if(current=="local"&&store.entities("ledger",true).isNotEmpty()) AlertDialog.Builder(this).setTitle("首次连接账户").setMessage("连接账户“${identity.getString("displayName")}”。是否将当前单机数据合并到该账户？选择否将使用账户独立数据，单机数据仍保留。")
                        .setPositiveButton("合并") { _,_ -> safely { connect(true) } }.setNeutralButton("不合并") { _,_ -> safely { connect(false) } }.setNegativeButton("取消",null).create().present()
                    else safely { connect(false) }
                },onFailure={Toast.makeText(this,it.message?:"账户验证未完成",Toast.LENGTH_LONG).show()}) } }
            }
        }.also { locked.add(it) })
        root.addView(button("返回") { check(!busy) { "正在验证账户" };showMain() })
        updateSettingsLocks()
    }

    /** 当前页面的账户控件仅在空闲时可用，原输入在下次解锁时继续使用。 */
    private fun updateSettingsLocks() {
        val enabled = !busy && store.active() == null
        locked.forEach { it.isEnabled = enabled }
    }
    /** Android 文件选择器授予单文件访问权；取消选择不修改数据。 */
    private fun chooseFile(mode: Int, ledgerId: String? = null) {
        idle()
        if (mode == 2) store.liveLedger(checkNotNull(ledgerId) { "请重新选择导出的账本" })
        val request = LedgerFileRequest(mode, loadedProfile, ledgerId)
        ledgerFileRequest = request
        if (mode == 0) startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }, request.requestCode)
        else startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = if (mode == 1) "application/json" else "text/csv"; putExtra(Intent.EXTRA_TITLE, if (mode == 1) "柳时备份.json" else "时间记录.csv") }, request.requestCode)
    }
    /** 文件操作占用独立线程；完整校验失败时数据库回滚且返回可读错误。 */
    private fun fileWork(block: () -> String) {
        busy = true; showMain()
        worker.execute {
            val result = runCatching(block)
            runOnUiThread { if (!isDestroyed) { busy = false; showMain(); AlertDialog.Builder(this).setTitle(if (result.isSuccess) "操作完成" else "操作未完成").setMessage(result.getOrElse { it.message ?: "文件处理失败" }).setPositiveButton("知道了", null).create().present() } }
        }
    }
    @Deprecated("系统文件选择器的兼容回调")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode in 110..112) {
            if (resultCode == RESULT_OK) data?.data?.let { transferWaterFile(requestCode-110,it) }
            return
        }
        if (requestCode !in 100..101) return
        val request = ledgerFileRequest?.takeIf { it.requestCode == requestCode }
        ledgerFileRequest = null
        if (resultCode != RESULT_OK || data?.data == null) return
        val uri = data.data!!
        safely {
            idle()
            check(request != null && request.profile == loadedProfile && request.profile == activeProfile(preferences)) {
                "文件操作的账户或账本未能确认，请重新开始"
            }
            if (requestCode == 100) AlertDialog.Builder(this).setTitle("合并导入").setMessage("相同内容去重，不同版本另存为冲突，不覆盖本机。继续？").setNegativeButton("取消", null)
                .setPositiveButton("导入") { _, _ -> fileWork {
                    val bytes = contentResolver.openInputStream(uri)!!.use { input ->
                        val output = java.io.ByteArrayOutputStream(); val chunk = ByteArray(8192)
                        while (true) { val count = input.read(chunk); if (count < 0) break; check(output.size() + count <= 32 * 1024 * 1024) { "文件超过 32 MiB" }; output.write(chunk, 0, count) }; output.toByteArray()
                    }
                    val result = store.importBackup(JSONObject(bytes.toString(Charsets.UTF_8))); "新增 ${result.getInt("added")}，重复 ${result.getInt("duplicate")}，另存冲突 ${result.getInt("conflicts")}。"
                } }.create().present()
            else if (requestCode == 101) { fileWork {
                val text = when (request.mode) {
                    1 -> store.backup().toString(2)
                    2 -> store.csv(checkNotNull(request.ledgerId) { "请重新选择导出的账本" })
                    else -> store.csv(null)
                }
                contentResolver.openOutputStream(uri, "wt")!!.bufferedWriter(Charsets.UTF_8).use { it.write(text) }; "文件已保存。"
            } }
        }
    }
    /** 调试检查用独立 SQLite 文件，覆盖导入、隔离和跨进程恢复；不记录设备密钥。 */
    private fun debugTest(mode: String) {
        if (mode == "sync-navigation-ui-test") {
            // 利用独立数据库模拟同步已经落库的状态，在真实 Activity 检查路由、草稿和控件锁。
            val result = runCatching {
                val ledger = store.addLedger("同步前账本")
                showSettings()
                val inputs = (0 until root.childCount).map(root::getChildAt).filterIsInstance<EditText>()
                val (server, key) = inputs
                val addressDraft = "https://draft.invalid"
                val keyDraft = "test-unsaved-device-key"
                server.setText(addressDraft); key.setText(keyDraft)
                busy = true
                store.renameLedger(ledger, "同步后账本")
                syncRefreshPending = true
                refreshSynchronizedView()
                check(syncRefreshPending && !server.isEnabled && !key.isEnabled)
                busy = false
                refreshSynchronizedView()
                check(!syncRefreshPending && screen == "settings" && server.isEnabled && key.isEnabled)
                check(server.text.toString() == addressDraft && key.text.toString() == keyDraft)
                store.start(ledger, "模拟远端计时")
                applySynchronizedChange()
                check(screen == "settings" && !server.isEnabled && !key.isEnabled && key.text.toString() == keyDraft)
                val running = checkNotNull(store.active())
                store.finish(running.getLong("started") + 1000)
                applySynchronizedChange()
                check(screen == "settings" && server.isEnabled && key.isEnabled && server.text.toString() == addressDraft)
                showDetails(ledger)
                store.renameLedger(ledger, "同步后的新名称")
                applySynchronizedChange()
                check(screen == "details" && viewedLedgerId == ledger && (root.getChildAt(0) as TextView).text == "同步后的新名称")
                showSegments(store.entities("record").single())
                store.deleteRecord(running.getString("id"))
                applySynchronizedChange()
                check(screen == "details" && viewedLedgerId == ledger)
                store.start(ledger, "再开始计时")
                applySynchronizedChange()
                check(screen == "main" && action.displayed is TimerAction.Finish)
                JSONObject().put("passed", true)
            }
            File(filesDir, "sync-navigation-ui-result.json").writeText(
                result.getOrElse { JSONObject().put("passed", false).put("error", it.stackTraceToString()) }.toString(2),
                Charsets.UTF_8
            )
            return
        }
        if (mode == "active-editor-ui-test" || mode == "active-editor-reopen-test") {
            // 真实 Activity 旋转及表单交互验收；偏好和数据库均已在入口隔离。
            val report = File(filesDir,"active-editor-ui-result.json")
            fun complete(block: () -> Unit) {
                val result = runCatching { block(); JSONObject().put("passed",true).put("phase",mode).put("record",store.active()) }
                report.writeText(result.getOrElse { JSONObject().put("passed",false).put("error",it.stackTraceToString()) }.toString(2),Charsets.UTF_8)
            }
            if (mode == "active-editor-reopen-test") {
                complete { check(activeEditor == null && activeDraft == null); check(store.active()!!.getString("task") == "已保存事项") }
            } else if (editorTestStage == 0) {
                report.delete(); val book=store.addLedger("表单旋转验收"); store.addTag("学习"); store.start(book,"原事项")
                editorTestOriginal=store.active()!!; showMain(); editActive()
                activeDraftName!!.setText("旋转前草稿"); val choice=activeDraftTag!!
                @Suppress("UNCHECKED_CAST") val names=choice.tag as List<TaskTag>
                choice.setSelection(names.indexOf(TaskTag("学习"))); editorTestStage=1
                handler.postDelayed({ requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT },300)
            } else if (editorTestStage == 1) {
                handler.postDelayed({ complete {
                    check(activeEditor?.isShowing == true && activeDraftName!!.text.toString() == "旋转前草稿" && chosenTag(activeDraftTag!!) == TaskTag("学习")) { "旋转丢失草稿" }
                    check(activeDraft!!.version == editorTestOriginal.getString("version")) { "旋转重置前置版本" }
                    var current=store.active()!!; store.editActiveMetadata(current.getString("id"),current.getString("version"),"另一设备更正","")
                    applySynchronizedChange()
                    check(activeEditor?.isShowing == true && activeDraftName!!.text.toString() == "旋转前草稿" && !activeEditor!!.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled) { "远端更新未保留过期草稿" }
                    activeEditor!!.cancel(); editActive()
                    activeDraftName!!.setText("已保存事项"); activeEditor!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                    current=store.active()!!; check(current.getString("task") == "已保存事项" && current.getLong("started") == editorTestOriginal.getLong("started") && current.getString("id") == editorTestOriginal.getString("id") && current.isNull("ended") && !current.has("segments"))
                    editActive(); activeDraftName!!.setText("取消草稿"); activeEditor!!.cancel()
                    check(store.active()!!.getString("task") == "已保存事项")
                    // 远端结束后仍保留输入和过期提示，取消不会重新启动任务。
                    editActive(); activeDraftName!!.setText("结束后草稿"); store.finish(current.getLong("started")+1000,current.getString("version")); applySynchronizedChange()
                    check(activeEditor?.isShowing == true && activeDraftName!!.text.toString() == "结束后草稿" && !activeEditor!!.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
                    activeEditor!!.cancel(); check(store.active() == null)
                    // 另开一项并留下未保存草稿，外部强制退出后验证数据库仅保留已保存值。
                    store.start(current.getString("ledgerId"),"已保存事项"); showMain(); editActive(); activeDraftName!!.setText("退出时未保存草稿"); editorTestStage=2
                } },300)
            }
            return
        }
        if (mode == "sync-store-test") {
            val report = File(filesDir,"sync-store-result.json"); report.delete()
            // 大数据边界场景在工作线程运行，测试脚本以报告为准，不依赖界面启动等待时间。
            worker.execute {
                val result = runCatching { runSyncChecks(this) }.getOrElse { JSONObject().put("passed",false).put("error",it.message ?: "存储协议检查失败") }
                report.writeText(result.toString(2),Charsets.UTF_8)
            }
            return
        }
        // HTTPS 三端验收使用专用数据库和临时验收密钥；配置不经 Intent 参数或日志传递。
        if (mode == "sync-test") {
            val commandFile = File(filesDir, "sync-command.json")
            val command = JSONObject(commandFile.readText(Charsets.UTF_8)); commandFile.delete()
            val report = File(filesDir, "sync-result.json"); report.delete()
            worker.execute {
                val result = runCatching { Store(this, if(command.has("testId")) { val id=command.getString("testId");check(Regex("^[a-z0-9-]{1,64}$").matches(id));"network-$id.sqlite" } else "network-test.sqlite").use { isolated ->
                    when (command.getString("action")) {
                        "seed" -> isolated.start(isolated.addLedger("三端验收"), "跨进程恢复")
                        "distract" -> isolated.distract(command.optString("task","分心"),"",System.currentTimeMillis(),isolated.active()!!.getString("version"))
                        "resume-focus" -> isolated.resumeFocus(System.currentTimeMillis(),isolated.active()!!.getString("version"))
                        "finish" -> isolated.finish()
                        "edit" -> { val record = isolated.entities("record").first { !it.isNull("ended") && !it.getBoolean("deleted") }; isolated.edit(record.getString("id"), record.getString("ledgerId"), command.getString("task"), record.getLong("started"), record.getLong("ended")) }
                        "edit-active" -> isolated.editActiveMetadata(command.getString("id"),command.getString("expectedVersion"),command.getString("task"),command.optString("tag"))
                        "pull" -> Unit
                        else -> error("未知验收操作")
                    }
                    syncBlocking(isolated, command.getString("url"), command.getString("key"))
                    JSONObject().put("passed", true).put("records", org.json.JSONArray(isolated.entities("record", true)))
                        .put("ledgers", org.json.JSONArray(isolated.entities("ledger", true))).put("conflicts", org.json.JSONArray(isolated.conflicts())).put("pending", isolated.pendingCount())
                } }
                report.writeText(result.getOrElse { JSONObject().put("passed", false).put("error", it.message ?: "HTTPS 验收失败") }.toString(2), Charsets.UTF_8)
            }
            return
        }
        // 每次完整自检只重置专用测试库；跨进程恢复库与用户数据库都保持独立。
        if (mode == "self-test") { deleteDatabase("self-test.sqlite"); deleteFile("self-test.json") }
        Store(this, if (mode == "self-test" || mode == "export") "self-test.sqlite" else "test.sqlite").use { test ->
            when (mode) {
                "seed" -> test.start(test.addLedger("恢复检查"), "跨进程恢复")
                "resume" -> { check(test.active()?.getString("task") == "跨进程恢复"); test.finish() }
                "self-test" -> {
                    val one = test.addLedger("工作"); val two = test.addLedger("生活")
                    test.start(one, "中文，逗号\n第二行"); check(runCatching { test.addLedger("禁止") }.isFailure); test.finish(test.active()!!.getLong("started") + 90061000)
                    test.edit(null, two, "=表格公式内容", 1700000000000, 1700000001000)
                    val backup = test.backup(); check(test.importBackup(backup).getInt("added") == 0)
                    val bad = JSONObject(backup.toString()); bad.getJSONArray("records").put(JSONObject().put("id", "bad")); check(runCatching { test.importBackup(bad) }.isFailure)
                    check(test.entities("record").size == backup.getJSONArray("records").length())
                    val conflicting = JSONObject(backup.toString()); conflicting.getJSONArray("records").getJSONObject(0).put("task", "另一版本")
                    check(test.importBackup(conflicting).getInt("conflicts") == 1); check(test.importBackup(conflicting).getInt("conflicts") == 0)
                    test.deleteLedger(one); test.importBackup(backup); check(test.entities("record").none { it.getString("ledgerId") == one })
                    check(test.csv(two).contains("'=表格公式内容")); check(durationText(90061000) == "25:01:01")
                    SecretVault(this, "test-credentials").let { vault -> vault.write("lyushi-self-test"); check(vault.read() == "lyushi-self-test"); vault.write("") }
                    File(filesDir, "self-test.json").writeText(JSONObject().put("passed", true).put("checks", "ledger isolation, active lock, import rollback/dedup/conflicts, tombstones, CSV, Keystore").toString(2), Charsets.UTF_8)
                }
                "export" -> File(filesDir, "test-backup.json").writeText(test.backup().toString(2), Charsets.UTF_8)
                "import-desktop" -> Store(this, "interop.sqlite").use { isolated ->
                    val backup = JSONObject(File(filesDir, "import-backup.json").readText(Charsets.UTF_8))
                    val first = isolated.importBackup(backup); val repeated = isolated.importBackup(backup)
                    check(repeated.getInt("added") == 0 && repeated.getInt("conflicts") == 0)
                    File(filesDir, "interop-result.json").writeText(JSONObject().put("first", first).put("repeated", repeated).put("backup", isolated.backup()).toString(2), Charsets.UTF_8)
                }
            }
        }
    }
}

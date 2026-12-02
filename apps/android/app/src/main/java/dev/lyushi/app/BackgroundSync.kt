package dev.lyushi.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/** 系统任务不依附界面。前台、周期任务与重启检查使用同一把网络锁，防止游标并发推进。 */
internal object BackgroundSync {
    const val SETTING = "backgroundSync"
    private const val PERIODIC_ID = 7110
    private const val IMMEDIATE_ID = 7111
    private val visibleScreens = AtomicInteger()
    private val network = ReentrantLock()

    fun preferences(context: Context): SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun openedScreen() { visibleScreens.incrementAndGet() }
    fun closedScreen() { visibleScreens.decrementAndGet() }
    fun isInForeground(): Boolean = visibleScreens.get() > 0

    fun exclusive(work: () -> Unit): Boolean {
        if (!network.tryLock()) return false
        try { work() } finally { network.unlock() }
        return true
    }

    /** 本机模式和关闭开关时取消任务。每次只为当前连接账户安排一份周期与一次性任务。 */
    fun schedule(context: Context, soon: Boolean = false) {
        val preferences = preferences(context)
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (!preferences.getBoolean(SETTING,false) || accountAddress(preferences).isEmpty()) {
            scheduler.cancel(PERIODIC_ID)
            scheduler.cancel(IMMEDIATE_ID)
            return
        }

        val service = ComponentName(context,BackgroundSyncService::class.java)
        if (scheduler.getPendingJob(PERIODIC_ID) == null) {
            val periodic = JobInfo.Builder(PERIODIC_ID,service)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setPeriodic(TimeUnit.MINUTES.toMillis(15))
                .build()
            check(scheduler.schedule(periodic)==JobScheduler.RESULT_SUCCESS) { "系统未能安排后台同步" }
        }
        if (soon && scheduler.getPendingJob(IMMEDIATE_ID) == null) {
            val immediate = JobInfo.Builder(IMMEDIATE_ID,service).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).build()
            check(scheduler.schedule(immediate)==JobScheduler.RESULT_SUCCESS) { "系统未能安排本次同步" }
        }
    }

    /** 写入另一个数据空间、停用开关、或界面接管后，已经发送的回执仍落原库，其余请求停发。 */
    fun run(context: Context, permitted: () -> Boolean): Boolean {
        if (!context.getSystemService(UserManager::class.java).isUserUnlocked) return false
        val preferences = preferences(context)
        val profile = activeProfile(preferences)
        val address = accountAddress(preferences,profile)
        fun allowed() = permitted() && !isInForeground() && preferences.getBoolean(SETTING,false) &&
            activeProfile(preferences)==profile && accountAddress(preferences,profile)==address
        if (address.isEmpty() || !allowed()) return false
        var retry = false
        exclusive {
            if (!allowed()) return@exclusive
            val key = SecretVault(context,profileVault(profile)).read()
            if (key.isEmpty()) return@exclusive
            val identity = deviceIdentity(address,key)
            if (!allowed()) return@exclusive
            val serverId = identity.getString("serverId")
            Store(context,accountDatabase(profile)).use { store ->
                store.bindAccount(identity.getString("userId"),serverId)
                // 若上次离开页面时仍有开屏检查点，拉齐之后才释放可安全提交的操作。
                // 冲突仍保留到用户打开界面选择，后台不自动归并或丢弃。
                val ledger = runCatching {
                    if (store.hasStartupReview()) {
                        syncBlocking(store,address,key,verifyIdentity=false,pullOnly=true,running=::allowed)
                        if (!store.completeStartupReview(false,::allowed)) return@runCatching
                    }
                    if (allowed()) syncBlocking(store,address,key,verifyIdentity=false,running=::allowed)
                }
                val water = runCatching {
                    if (allowed()) syncWaterBlocking(store,address,key,serverId,::allowed)
                }
                retry = allowed() && (ledger.exceptionOrNull() is java.io.IOException || water.exceptionOrNull() is java.io.IOException)
            }
        }
        return retry
    }
}

/** 只在设备解锁并加载用户数据后安排短任务。重启不需要启动界面或常驻数据服务。 */
class LyushiBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action!=Intent.ACTION_BOOT_COMPLETED) return
        runCatching { BackgroundSync.schedule(context,soon=true) }
        // 计时通知只读本机记录，因此无需开启后台联网也能在重启后恢复。
        runCatching { TimerNotification.refreshStored(context) }
    }
}

/** JobService 在系统允许的时间处理同步，网络读写固定在后台线程。 */
class BackgroundSyncService : JobService() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val jobs = mutableMapOf<Int,AtomicBoolean>()

    override fun onStartJob(parameters: JobParameters): Boolean {
        val running = AtomicBoolean(true)
        jobs.put(parameters.jobId,running)?.set(false)
        worker.execute {
            val result = runCatching { BackgroundSync.run(applicationContext,running::get) }
            val retry = result.getOrDefault(false) || result.exceptionOrNull() is java.io.IOException
            main.post {
                if (jobs[parameters.jobId] === running) {
                    jobs.remove(parameters.jobId)
                    runCatching { TimerNotification.refreshStored(applicationContext) }
                    jobFinished(parameters,retry)
                }
            }
        }
        return true
    }

    override fun onStopJob(parameters: JobParameters): Boolean {
        jobs.remove(parameters.jobId)?.set(false)
        return BackgroundSync.preferences(this).getBoolean(BackgroundSync.SETTING,false)
    }

    override fun onDestroy() {
        jobs.values.forEach { it.set(false) }
        jobs.clear()
        worker.shutdown()
        super.onDestroy()
    }
}

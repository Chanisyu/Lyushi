package dev.lyushi.app

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.icu.text.BreakIterator
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import org.json.JSONObject
import java.util.concurrent.Executors

/** 由系统绘制走时；应用只在计时开始、结束、阶段或其他记录版本变化时刷新通知。 */
internal object TimerNotification {
    const val SETTING = "timerNotification"
    const val PERMISSION_REQUEST = 202
    const val OPEN = "dev.lyushi.app.OPEN_TIMER"
    const val FINISH = "dev.lyushi.app.FINISH_TIMER"
    const val RESUME = "dev.lyushi.app.RESUME_FOCUS"
    const val DISMISS = "dev.lyushi.app.DISMISS_TIMER"
    const val DISMISSED = "dismissedTimerNotification"
    const val ASKED = "timerNotificationPermissionAsked"
    private const val CHANNEL = "active_timer"
    private const val NOTIFICATION_ID = 7301
    private var displayedToken: String? = null
    var onTimerAction: (() -> Unit)? = null

    /** 以完整字符截断长事项，避免拆开代理对、重音或表情组合。 */
    internal fun compactTitle(name: String): String {
        val title = name.replace(Regex("\\s+")," ").trim()
        val characters = BreakIterator.getCharacterInstance()
        characters.setText(title)
        characters.first()
        repeat(16) { if (characters.next()==BreakIterator.DONE) return title }
        val end = characters.current()
        return if (end==title.length) title else title.substring(0,end)+"..."
    }

    fun requestPermission(activity: Activity, preferences: SharedPreferences, explicit: Boolean = false) {
        if (Build.VERSION.SDK_INT < 33 || !preferences.getBoolean(SETTING,true) ||
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED) return
        if (!explicit && preferences.getBoolean(ASKED,false)) return
        preferences.edit().putBoolean(ASKED,true).apply()
        activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),PERMISSION_REQUEST)
    }

    /** 开机或后台同步结束时从当前账户恢复展示。权限关闭时由界面提示处理。 */
    fun refreshStored(context: Context) {
        val preferences = BackgroundSync.preferences(context)
        val profile = activeProfile(preferences)
        val name = accountDatabase(profile)
        val current = if (context.getDatabasePath(name).isFile) Store(context,name).use { it.active() } else null
        refresh(context,preferences,profile,current)
    }

    fun refresh(context: Context, preferences: SharedPreferences, profile: String, current: JSONObject?) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val allowed = preferences.getBoolean(SETTING,true) && manager.areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED)
        if (!allowed || current==null) {
            if (displayedToken!="") manager.cancel(NOTIFICATION_ID)
            displayedToken = ""
            return
        }

        val id = current.getString("id")
        val version = current.getString("version")
        val token = "$profile/$id/$version"
        if (displayedToken==token || preferences.getString(DISMISSED,null)==token) return
        val distracted = isDistracted(current)
        val visible = segmentRecord(current,taskSegments(current).lastIndex)
        val now = System.currentTimeMillis()
        val duration = if (distracted) now-visible.getLong("started") else focusDuration(current,now)
        val channel = NotificationChannel(CHANNEL,"进行中的计时",NotificationManager.IMPORTANCE_LOW)
        channel.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        manager.createNotificationChannel(channel)

        val actionIntent = command(context,if (distracted) RESUME else FINISH,profile,id,version)
        val action = Notification.Action.Builder(
            Icon.createWithResource(context,R.drawable.ic_timer_notification),
            if (distracted) "结束分心并继续" else "结束记录",actionIntent
        )
        // 锁屏显示获准的事项及时间，直接变更账本时仍由系统验证解锁。
        if (Build.VERSION.SDK_INT >= 31) action.setAuthenticationRequired(true)
        val open = Intent(context,MainActivity::class.java).setAction(OPEN)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val notification = Notification.Builder(context,CHANNEL)
            .setSmallIcon(R.drawable.ic_timer_notification)
            .setContentTitle(compactTitle(visible.getString("task")))
            .setContentText(if (distracted) "分心计时" else "专注计时")
            .setWhen(now-duration.coerceAtLeast(0))
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(PendingIntent.getActivity(context,0,open,PendingIntent.FLAG_IMMUTABLE))
            .setDeleteIntent(command(context,DISMISS,profile,id,version))
            .addAction(action.build())
            .build()
        manager.notify(NOTIFICATION_ID,notification)
        displayedToken = token
    }

    /** 不可变显式命令。将账户、任务编号及版本纳入身份，旧通知不能被新命令替换。 */
    private fun command(context: Context, action: String, profile: String, id: String, version: String): PendingIntent {
        val data = Uri.Builder().scheme("lyushi-timer").authority(context.packageName)
            .appendPath(profile).appendPath(id).appendPath(version).build()
        val intent = Intent(context,TimerNotificationReceiver::class.java).setAction(action).setData(data)
        return PendingIntent.getBroadcast(context,0,intent,PendingIntent.FLAG_IMMUTABLE)
    }
}

/** 快捷操作只保存通知提交时显示的任务和阶段，由记录事务拒绝同设备或远端的过期按钮。 */
class TimerNotificationReceiver : BroadcastReceiver() {
    companion object {
        private val worker = Executors.newSingleThreadExecutor()
        private val main = Handler(Looper.getMainLooper())
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        val parts = intent.data?.pathSegments.orEmpty()
        if (parts.size!=3) return
        val (profile,id,version) = parts
        val preferences = BackgroundSync.preferences(context)
        if (action==TimerNotification.DISMISS) {
            preferences.edit().putString(TimerNotification.DISMISSED,"$profile/$id/$version").apply()
            return
        }
        if (action!=TimerNotification.FINISH && action!=TimerNotification.RESUME) return
        // Android 8 至 11 没有通知动作解锁标志，直接用设备锁状态保护账本写入。
        if (context.getSystemService(KeyguardManager::class.java).isDeviceLocked) {
            Toast.makeText(context,"请解锁后操作计时",Toast.LENGTH_SHORT).show()
            return
        }
        val clickedAt = System.currentTimeMillis()
        val pending = goAsync()
        worker.execute {
            val result = runCatching {
                check(activeProfile(preferences)==profile)
                Store(context.applicationContext,accountDatabase(profile)).use { store ->
                    store.transaction {
                        check(activeProfile(preferences)==profile)
                        if (action==TimerNotification.FINISH) {
                            store.finish(clickedAt,version,id,requireFocus=true)
                        } else {
                            store.resumeFocus(clickedAt,version,id)
                        }
                    }
                }
            }
            main.post {
                try {
                    if (result.isSuccess) {
                        runCatching { BackgroundSync.schedule(context,soon=true) }
                        TimerNotification.onTimerAction?.invoke()
                    } else Toast.makeText(context,"计时状态已变化，请打开柳时查看",Toast.LENGTH_SHORT).show()
                    runCatching { TimerNotification.refreshStored(context) }
                } finally { pending.finish() }
            }
        }
    }
}

package io.github.mangi.eta.agent.runtime

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.ui.MainActivity

/**
 * Android 16 (API 36+) / ColorOS 16 官方流体云与状态栏实况胶囊管理器。
 *
 * 遵循 Promoted Ongoing Notification 规范，无需逆向 SystemUI。
 * 智能感知前后台：当用户在前台看着对话框时，保持完全静默（零横幅、零通知打扰）；
 * 仅当用户切换到后台（桌面、其他应用、锁屏）时，才升起流体云状态栏胶囊与锁屏实时卡片。
 */
internal object EtaLiveUpdateManager : Application.ActivityLifecycleCallbacks {

    private const val CHANNEL_ID = "eta_live_status_v2"
    private const val CHANNEL_NAME = "Eta 实时流体云与状态栏胶囊"
    const val NOTIFICATION_ID = 19999
    private const val SUCCESS_DISMISS_DELAY_MS = 5000L

    const val ACTION_CANCEL_RUN = "io.github.mangi.eta.agent.runtime.CANCEL_RUN"
    const val EXTRA_RUN_ID = "run_id"

    private val mainHandler = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var boundService: Service? = null
    private var currentRunId: String? = null
    private var isPromoted = false

    // 前后台感知与运行期退避状态
    @Volatile
    var isAppInForeground = false
        private set
    private var startedActivityCount = 0
    @Volatile
    private var isAssistantOverlayVisible = false
    @Volatile
    private var isRuntimeOverlaySuppressed = false
    private val silentRunIds = mutableSetOf<String>()

    // 缓存最新进度，以便从前台切到后台时瞬间恢复流体云
    private var latestShortText = "🧠 构思"
    private var latestDetailText = "正在执行任务..."
    private var latestProgress: Int? = null

    // 完成通知降级缓存，保证 5 秒后仅收回状态栏胶囊，保留通知栏普通通知
    private var lastFinishedRunId: String? = null
    private var lastFinishedShortText: String = "✅ 完成"
    private var lastFinishedDetailText: String = "任务已完成"

    fun finishNotificationId(runId: String): Int {
        val hash = runId.hashCode() and 0x7FFFFFFF
        return 20000 + (hash % 10000)
    }

    private val demoteCapsuleRunnable = Runnable {
        demoteCapsuleToStandardNotification()
    }

    private fun demoteCapsuleToStandardNotification() {
        val context = boundService ?: appContext ?: return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        // 关键修复：5秒后仅收回状态栏流体云胶囊（cancel 胶囊 NOTIFICATION_ID，而完成通知 ID 依然保留在通知栏供用户查看）
        runCatching {
            nm.cancel(NOTIFICATION_ID)
        }
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        (context.applicationContext as? Application)?.registerActivityLifecycleCallbacks(this)
        initChannel(context)
    }

    fun setAssistantOverlayVisible(visible: Boolean) {
        mainHandler.post {
            if (isAssistantOverlayVisible == visible) return@post
            isAssistantOverlayVisible = visible
            checkForegroundState(startedActivityCount > 0 || isAssistantOverlayVisible)
        }
    }

    /**
     * 运行期 GUI 悬浮胶囊 / 虚拟屏接管顶部视觉位或全量任务静默时退避，避免双胶囊冲突。
     */
    @Synchronized
    fun setRuntimeOverlaySuppressed(suppressed: Boolean) {
        if (isRuntimeOverlaySuppressed == suppressed) return
        isRuntimeOverlaySuppressed = suppressed
        if (suppressed) {
            hideNotificationOnly()
        } else if (!shouldSuppressLiveCapsule() && currentRunId != null) {
            showNotification(latestShortText, latestDetailText, latestProgress)
        }
    }

    private fun shouldSuppressLiveCapsule(): Boolean =
        isAppInForeground || isRuntimeOverlaySuppressed

    fun initChannel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "在状态栏与锁屏呈现 Agent 代码编写、任务执行与终端编译进度"
                setShowBadge(false)
                enableVibration(false)
                enableLights(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(channel)
        }
    }

    override fun onActivityStarted(activity: Activity) {
        startedActivityCount++
        checkForegroundState(startedActivityCount > 0 || isAssistantOverlayVisible)
    }

    override fun onActivityStopped(activity: Activity) {
        startedActivityCount = maxOf(0, startedActivityCount - 1)
        checkForegroundState(startedActivityCount > 0 || isAssistantOverlayVisible)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}

    @Synchronized
    private fun checkForegroundState(foreground: Boolean) {
        if (isAppInForeground == foreground) return
        isAppInForeground = foreground

        if (foreground) {
            // 用户回到前台看着对话框：立即撤销通知栏与胶囊，保持前台视觉纯净
            hideNotificationOnly()
        } else {
            // 用户切到后台（桌面、其他应用、锁屏）：若当前有非静默运行任务且未被 GUI 悬浮窗退避，立即升起流体云胶囊
            if (!shouldSuppressLiveCapsule() && currentRunId != null) {
                showNotification(latestShortText, latestDetailText, latestProgress)
            }
        }
    }

    /**
     * 在前台服务启动时注册任务
     */
    @Synchronized
    fun start(
        service: Service,
        runId: String,
        initialPrompt: String,
        suppressLiveUpdate: Boolean = false,
    ) {
        if (suppressLiveUpdate) {
            silentRunIds.add(runId)
            return
        }
        silentRunIds.remove(runId)
        boundService = service
        currentRunId = runId
        mainHandler.removeCallbacks(demoteCapsuleRunnable)
        initChannel(service)

        latestShortText = "🧠 构思"
        latestDetailText = initialPrompt.ifBlank { "正在执行任务..." }
        latestProgress = null

        // 仅在用户处于后台且未被 GUI 浮窗退避时才挂载流体云通知；若用户正在看对话框，保持完全静默
        if (!shouldSuppressLiveCapsule()) {
            showNotification(latestShortText, latestDetailText, latestProgress)
        } else {
            AndroidAgentLogger.debug { "EtaLiveUpdateManager: Foreground or overlay active, suppressing live notification" }
        }
    }

    /**
     * 更新当前胶囊状态（受节流器保护，异步非阻塞调用）
     */
    @Synchronized
    fun update(runId: String, shortText: String, detailText: String, progress: Int? = null) {
        if (runId in silentRunIds) return
        val activeRunId = currentRunId ?: return
        if (activeRunId != runId) return
        latestShortText = shortText
        latestDetailText = detailText
        latestProgress = progress

        // 若用户在前台看着对话框或处于 GUI 浮窗退避期，绝不发送通知打扰
        if (shouldSuppressLiveCapsule()) return

        showNotification(shortText, detailText, progress)
    }

    /**
     * 任务完成或失败时的终态流转
     */
    @Synchronized
    fun finish(runId: String, success: Boolean, summary: String) {
        if (silentRunIds.remove(runId)) return
        val isCurrent = currentRunId == runId
        if (isCurrent) {
            currentRunId = null
            EtaFluidCloudStateMapper.reset()
        }
        mainHandler.removeCallbacks(demoteCapsuleRunnable)

        // 若用户在后台，弹出终态通知并解绑前台服务
        val service = boundService
        val context = service ?: appContext ?: return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

        // 任务已终态，解绑前台服务附着（STOP_FOREGROUND_DETACH），保留通知供用户查看
        if (service != null && isPromoted) {
            runCatching {
                service.stopForeground(Service.STOP_FOREGROUND_DETACH)
            }
            isPromoted = false
        }

        val shortText = if (success) "✅ 完成" else "⚠️ 异常"
        val detail = if (summary.isNotBlank()) summary else (if (success) "任务已完成" else "任务中断")

        // 1. 发送独立完成通知（独立 finishNotificationId，autoCancel = true，用户划除或点击才消失，绝不在切前台时自动删除）
        val finishId = finishNotificationId(runId)
        val finalNotification = buildNotification(
            context = context,
            runId = runId,
            shortText = shortText,
            detailText = detail,
            progress = null,
            isOngoing = false,
            requestPromoted = false,
        )
        runCatching {
            nm.notify(finishId, finalNotification)
        }

        // 2. 若用户在后台且属于当前激活的胶囊任务，以 Promoted 状态展示胶囊 5 秒完成态动画，随后收回胶囊，保留通知栏普通通知
        if (!shouldSuppressLiveCapsule() && isCurrent) {
            lastFinishedRunId = runId
            lastFinishedShortText = shortText
            lastFinishedDetailText = detail

            val capsuleNotification = buildNotification(
                context = context,
                runId = runId,
                shortText = shortText,
                detailText = detail,
                progress = null,
                isOngoing = false,
                requestPromoted = true,
            )
            runCatching {
                nm.notify(NOTIFICATION_ID, capsuleNotification)
            }
            mainHandler.postDelayed(demoteCapsuleRunnable, SUCCESS_DISMISS_DELAY_MS)
        } else if (isCurrent) {
            runCatching { nm.cancel(NOTIFICATION_ID) }
        }
    }

    private fun showNotification(shortText: String, detailText: String, progress: Int?) {
        val service = boundService ?: return
        val runId = currentRunId ?: return
        val notification = buildNotification(service, runId, shortText, detailText, progress, isOngoing = true)

        try {
            if (!isPromoted) {
                service.startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
                isPromoted = true
            } else {
                val nm = service.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.notify(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            val nm = service.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            runCatching { nm?.notify(NOTIFICATION_ID, notification) }
        }
    }

    private fun hideNotificationOnly() {
        mainHandler.removeCallbacks(demoteCapsuleRunnable)
        val service = boundService
        if (service != null && isPromoted) {
            runCatching {
                service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
            }
            isPromoted = false
        }
        val nm = (service ?: appContext)?.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.cancel(NOTIFICATION_ID)
    }

    /**
     * 主动销毁胶囊并退出前台
     */
    @Synchronized
    fun dismiss() {
        mainHandler.removeCallbacks(demoteCapsuleRunnable)
        EtaFluidCloudStateMapper.reset()
        hideNotificationOnly()
        currentRunId = null
        silentRunIds.clear()
        isRuntimeOverlaySuppressed = false
    }

    internal fun buildNotification(
        context: Context,
        runId: String,
        shortText: String,
        detailText: String,
        progress: Int?,
        isOngoing: Boolean,
        requestPromoted: Boolean = isOngoing,
    ): Notification {
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("💻 Eta Coding Agent")
            .setContentText(detailText)
            .setSubText("Eta Agent")
            .setOngoing(isOngoing)
            .setAutoCancel(!isOngoing)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            .setCategory(if (isOngoing) Notification.CATEGORY_PROGRESS else Notification.CATEGORY_STATUS)
            .setContentIntent(createClickPendingIntent(context, runId))

        if (isOngoing) {
            builder.addAction(createCancelAction(context, runId))
        }

        // Android 16 (API 36+) 官方原生 Promoted Ongoing 与实时胶囊规范
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
                builder.setRequestPromotedOngoing(requestPromoted)
            }
            // 请求方法从 API 36.1 才公开；标准 extra 也可供支持该协议的 API 36 系统读取。
            builder.extras.putBoolean("android.requestPromotedOngoing", requestPromoted)
            if (requestPromoted) {
                builder.setShortCriticalText(shortText)
            }

            if (progress != null) {
                val style = Notification.ProgressStyle()
                    .setProgress(progress.coerceIn(0, 100))
                    .setStyledByProgress(true)
                builder.setStyle(style)
            } else {
                builder.setStyle(Notification.BigTextStyle().bigText(detailText))
            }
        } else {
            builder.setStyle(Notification.BigTextStyle().bigText(detailText))
        }

        return builder.build()
    }

    /**
     * 点击流体云胶囊时，以 ColorOS 自由小窗（Freeform Floating Window）模式优雅弹出 Eta
     */
    private fun createClickPendingIntent(context: Context, runId: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            // ColorOS 自由悬浮小窗意图参数
            putExtra("android.activity.windowingMode", 5) // WINDOWING_MODE_FREEFORM
            putExtra("com.oplus.intent.extra.WINDOW_MODE", 100)
            putExtra("oplus_freeform_window", true)
            putExtra(EXTRA_RUN_ID, runId)
        }
        val requestCode = 101 + (runId.hashCode() and 0xFFFF)
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * 胶囊展开卡片上的“终止”按钮 Action
     */
    private fun createCancelAction(context: Context, runId: String): Notification.Action {
        val intent = Intent(ACTION_CANCEL_RUN).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_RUN_ID, runId)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            102,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Action.Builder(
            Icon.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel),
            "终止",
            pi
        ).build()
    }
}

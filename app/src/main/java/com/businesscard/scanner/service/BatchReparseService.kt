package com.businesscard.scanner.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.businesscard.scanner.R
import com.businesscard.scanner.data.AppDatabase
import com.businesscard.scanner.data.BusinessCardRepository
import com.businesscard.scanner.ocr.CardReparseEngine
import com.businesscard.scanner.ocr.GeminiContactParser
import com.businesscard.scanner.ocr.OcrHelper
import com.businesscard.scanner.ui.BusinessCardViewModel
import com.businesscard.scanner.ui.SettingsActivity
import com.businesscard.scanner.util.GeminiApiSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * 画面オフや他アプリ操作中でも既存名刺の一括再解析を継続する Foreground Service。
 * 通知バーに進捗とキャンセルボタンを表示し、StateFlow で SettingsActivity と状態を同期する。
 */
class BatchReparseService : Service() {

    sealed class State {
        object Idle : State()

        data class Running(
            val current: Int,
            val total: Int,
            val updatedCount: Int,
            val usingCloud: Boolean,
            val model: String
        ) : State()

        data class Completed(
            val updatedCount: Int,
            val cloudSuccessCount: Int,
            val localFallbackCount: Int,
            val usingCloud: Boolean,
            val eventId: Long
        ) : State()

        data class Cancelled(
            val processedCount: Int,
            val updatedCount: Int,
            val eventId: Long
        ) : State()

        data class Failed(
            val errorMessage: String,
            val eventId: Long
        ) : State()
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var reparseJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var lastNotificationUpdateMs: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannels(this)
        when (intent?.action) {
            ACTION_CANCEL -> {
                handleCancel()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val modeName = intent.getStringExtra(EXTRA_MODE)
                val mode = modeName?.let {
                    runCatching { BusinessCardViewModel.ReparseMode.valueOf(it) }.getOrNull()
                } ?: BusinessCardViewModel.ReparseMode.LOW_ACCURACY
                startBatchReparse(mode)
                return START_NOT_STICKY
            }
            else -> {
                if (reparseJob?.isActive != true) {
                    stopSelf()
                }
                return START_NOT_STICKY
            }
        }
    }

    private fun startBatchReparse(mode: BusinessCardViewModel.ReparseMode) {
        val usingCloud = GeminiApiSettings.isReadyToUse(this)
        val model = GeminiApiSettings.getModel(this)

        // startForegroundService() 経由の起動時は 5 秒以内に必ず startForeground() を呼ぶ
        val initialNotification = buildProgressNotification(
            current = 0,
            total = 0,
            usingCloud = usingCloud,
            model = model
        )
        startForegroundCompat(initialNotification)

        if (reparseJob?.isActive == true) {
            return
        }

        _state.value = State.Running(
            current = 0,
            total = 0,
            updatedCount = 0,
            usingCloud = usingCloud,
            model = model
        )
        lastNotificationUpdateMs = SystemClock.elapsedRealtime()
        acquireWakeLock()

        var latestCompleted = 0
        var latestUpdated = 0

        reparseJob = serviceScope.launch {
            val db = AppDatabase.getDatabase(applicationContext)
            val repository = BusinessCardRepository(db.businessCardDao(), db.interactionLogDao())
            val ocrHelper = OcrHelper()
            val geminiParser = GeminiContactParser()
            val nm = getSystemService(NotificationManager::class.java)

            try {
                if (!usingCloud) {
                    geminiParser.warmup()
                }

                val summary = CardReparseEngine.batchReparseCards(
                    context = applicationContext,
                    repository = repository,
                    mode = mode,
                    ocrHelper = ocrHelper,
                    geminiParser = geminiParser
                ) { completed, total, updated ->
                    latestCompleted = completed
                    latestUpdated = updated
                    _state.value = State.Running(
                        current = completed,
                        total = total,
                        updatedCount = updated,
                        usingCloud = usingCloud,
                        model = model
                    )
                    // 通知更新は高頻度だとシステムに間引かれるため 500ms 間隔または完了時に更新
                    val now = SystemClock.elapsedRealtime()
                    if (completed == 0 || completed >= total || now - lastNotificationUpdateMs >= NOTIFICATION_THROTTLE_MS) {
                        lastNotificationUpdateMs = now
                        nm?.notify(
                            NOTIFICATION_ID_PROGRESS,
                            buildProgressNotification(completed, total, usingCloud, model)
                        )
                    }
                }

                val completedState = State.Completed(
                    updatedCount = summary.updatedCount,
                    cloudSuccessCount = summary.cloudSuccessCount,
                    localFallbackCount = summary.localFallbackCount,
                    usingCloud = usingCloud,
                    eventId = nextEventId()
                )
                _state.value = completedState

                val resultText = if (summary.updatedCount > 0) {
                    if (usingCloud) {
                        getString(
                            R.string.reparse_completed_cloud,
                            summary.updatedCount,
                            summary.cloudSuccessCount,
                            summary.localFallbackCount
                        )
                    } else {
                        getString(R.string.reparse_completed, summary.updatedCount)
                    }
                } else {
                    getString(R.string.reparse_no_eligible)
                }
                postResultNotification(
                    title = getString(R.string.reparse_notification_title_done),
                    message = resultText
                )
            } catch (_: CancellationException) {
                val cancelledState = State.Cancelled(
                    processedCount = latestCompleted,
                    updatedCount = latestUpdated,
                    eventId = nextEventId()
                )
                _state.value = cancelledState
                postResultNotification(
                    title = getString(R.string.reparse_notification_title_cancelled),
                    message = getString(R.string.reparse_cancelled, latestUpdated)
                )
            } catch (e: Exception) {
                Log.e(TAG, "Batch reparse failed", e)
                val errMsg = e.message ?: e.javaClass.simpleName
                _state.value = State.Failed(
                    errorMessage = errMsg,
                    eventId = nextEventId()
                )
                postResultNotification(
                    title = getString(R.string.reparse_notification_title_failed),
                    message = getString(R.string.reparse_failed, errMsg)
                )
            } finally {
                runCatching { ocrHelper.close() }
                runCatching { geminiParser.close() }
                releaseWakeLock()
                reparseJob = null
                ServiceCompat.stopForeground(this@BatchReparseService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun handleCancel() {
        val activeJob = reparseJob
        if (activeJob != null && activeJob.isActive) {
            activeJob.cancel()
        } else {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID_PROGRESS, notification, serviceType)
    }

    private fun buildProgressNotification(
        current: Int,
        total: Int,
        usingCloud: Boolean,
        model: String
    ): Notification {
        val openIntent = Intent(this, SettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            REQ_OPEN_SETTINGS,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, BatchReparseService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPending = PendingIntent.getService(
            this,
            REQ_CANCEL_REPARSE,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = if (usingCloud) {
            getString(R.string.reparse_progress_cloud, model, current, total)
        } else {
            getString(R.string.reparse_progress, current, total)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID_PROGRESS)
            .setSmallIcon(R.drawable.ic_ai_sparkle)
            .setContentTitle(getString(R.string.reparse_notification_title_running))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(total, current, total == 0)
            .setContentIntent(openPending)
            .addAction(0, getString(R.string.cancel), cancelPending)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun postResultNotification(title: String, message: String) {
        val openIntent = Intent(this, SettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            REQ_OPEN_RESULT,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID_RESULT)
            .setSmallIcon(R.drawable.ic_ai_sparkle)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(openPending)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID_RESULT, notification)
    }

    private fun acquireWakeLock() {
        releaseWakeLock()
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            wl?.setReferenceCounted(false)
            // 安全上限として最大 30 分のタイムアウトを設定し、完了時に必ず解放する
            wl?.acquire(WAKE_LOCK_TIMEOUT_MS)
            wakeLock = wl
        }
    }

    private fun releaseWakeLock() {
        val wl = wakeLock ?: return
        wakeLock = null
        runCatching {
            if (wl.isHeld) wl.release()
        }
    }

    override fun onDestroy() {
        reparseJob?.cancel()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "BatchReparseService"
        private const val WAKE_LOCK_TAG = "BusinessCardScanner:BatchReparseWakeLock"
        private const val WAKE_LOCK_TIMEOUT_MS = 30L * 60L * 1000L
        private const val NOTIFICATION_THROTTLE_MS = 500L

        const val CHANNEL_ID_PROGRESS = "batch_reparse_progress"
        const val CHANNEL_ID_RESULT = "batch_reparse_result"

        private const val NOTIFICATION_ID_PROGRESS = 4101
        private const val NOTIFICATION_ID_RESULT = 4102
        private const val REQ_OPEN_SETTINGS = 4111
        private const val REQ_CANCEL_REPARSE = 4112
        private const val REQ_OPEN_RESULT = 4113

        const val ACTION_START = "com.businesscard.scanner.action.START_BATCH_REPARSE"
        const val ACTION_CANCEL = "com.businesscard.scanner.action.CANCEL_BATCH_REPARSE"
        const val EXTRA_MODE = "extra_reparse_mode"

        private val eventCounter = AtomicLong(1L)
        private fun nextEventId(): Long = eventCounter.incrementAndGet()

        private val _state = MutableStateFlow<State>(State.Idle)
        val state: StateFlow<State> = _state.asStateFlow()

        fun isRunning(): Boolean = _state.value is State.Running

        fun start(context: Context, mode: BusinessCardViewModel.ReparseMode) {
            val intent = Intent(context, BatchReparseService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_MODE, mode.name)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancel(context: Context) {
            val intent = Intent(context, BatchReparseService::class.java).apply {
                action = ACTION_CANCEL
            }
            runCatching { context.startService(intent) }
        }

        fun createNotificationChannels(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                val progressChannel = NotificationChannel(
                    CHANNEL_ID_PROGRESS,
                    context.getString(R.string.notification_channel_reparse_progress),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    setShowBadge(false)
                }
                val resultChannel = NotificationChannel(
                    CHANNEL_ID_RESULT,
                    context.getString(R.string.notification_channel_reparse_result),
                    NotificationManager.IMPORTANCE_DEFAULT
                )
                nm.createNotificationChannel(progressChannel)
                nm.createNotificationChannel(resultChannel)
            }
        }
    }
}

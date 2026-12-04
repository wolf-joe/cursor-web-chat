package ltd.yooo.cursorwebchat.run

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import ltd.yooo.cursorwebchat.AppSettings
import ltd.yooo.cursorwebchat.net.HttpClient
import ltd.yooo.cursorwebchat.net.SseReader
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 决策·fgs-split 的 Run 一半:本机发出的 live run 用 dataSync 前台服务挂
 * /api/agent/stream;进程被杀则本轮可以收不到(用户接受)。
 * 划掉进行中通知不等于 cancel。
 * 决策·drop-watch-on-switch: 切站前同步拆掉全部监听,不发终态、不重连。
 */
class RunWatchService : Service() {
    private val calls = ConcurrentHashMap<String, Call>()
    private var foregroundStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = this
        RunNotifications.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promoteForeground()
        val action = intent?.action
        val agentId = intent?.getStringExtra(EXTRA_AGENT_ID)?.trim().orEmpty()
        val intentEpoch = intent?.getIntExtra(EXTRA_EPOCH, -1) ?: -1
        // watch() 发出时记下的代际。切站会加代际,迟到的旧 intent 不能再连。
        if (action == ACTION_WATCH && intentEpoch != epoch) {
            if (calls.isEmpty()) stopSelfSafely()
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_WATCH -> if (agentId.isNotEmpty()) startWatch(agentId)
            ACTION_UNWATCH -> if (agentId.isNotEmpty()) stopWatch(agentId)
        }
        if (calls.isEmpty()) stopSelfSafely()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (running === this) running = null
        foregroundStarted = false
        for (call in calls.values) call.cancel()
        calls.clear()
        super.onDestroy()
    }

    private fun promoteForeground() {
        val n = RunNotifications.ongoing(this, maxOf(calls.size, 1))
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                RunNotifications.ID_ONGOING,
                n,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(RunNotifications.ID_ONGOING, n)
        }
        foregroundStarted = true
    }

    private fun refreshOngoing() {
        if (calls.isEmpty()) return
        NotificationManagerCompat.from(this).notify(
            RunNotifications.ID_ONGOING,
            RunNotifications.ongoing(this, calls.size),
        )
    }

    private fun startWatch(agentId: String) {
        if (calls.containsKey(agentId)) {
            refreshOngoing()
            return
        }
        connect(agentId, attempt = 0, boundEpoch = epoch)
        refreshOngoing()
    }

    private fun stopWatch(agentId: String) {
        calls.remove(agentId)?.cancel()
        if (calls.isEmpty()) stopSelfSafely() else refreshOngoing()
    }

    /** 只在主线程调用。取消连接,不发终态。尚未 startForeground 时不 stop,交给 onStartCommand。 */
    private fun dropAllWatches() {
        val snapshot = calls.values.toList()
        calls.clear()
        for (call in snapshot) call.cancel()
        if (foregroundStarted && calls.isEmpty()) stopSelfSafely()
    }

    private fun stopSelfSafely() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun connect(agentId: String, attempt: Int, boundEpoch: Int) {
        if (boundEpoch != epoch) return
        val origin = AppSettings.origin(this)
        if (boundEpoch != epoch) return
        if (origin.isEmpty()) {
            Log.w(TAG, "watch $agentId skipped: empty origin")
            return
        }
        val url = "$origin/api/agent/stream?agentId=${java.net.URLEncoder.encode(agentId, "UTF-8")}"
        val req = Request.Builder().url(url).get().build()
        val call = HttpClient.sse.newCall(req)
        calls[agentId] = call
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (call.isCanceled() || boundEpoch != epoch) return
                retryOrDrop(agentId, attempt, e.message, boundEpoch)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    if (boundEpoch != epoch) return
                    if (!resp.isSuccessful) {
                        val code = resp.code
                        if (code == 401 || code == 403) {
                            Log.w(TAG, "watch $agentId auth $code")
                            calls.remove(agentId)
                            onTerminal(agentId, "error", boundEpoch)
                            return
                        }
                        retryOrDrop(agentId, attempt, "http $code", boundEpoch)
                        return
                    }
                    val body = resp.body ?: run {
                        retryOrDrop(agentId, attempt, "empty body", boundEpoch)
                        return
                    }
                    try {
                        SseReader.readFrames(body.source()) { json ->
                            handleEvent(agentId, json, boundEpoch)
                        }
                    } catch (e: IOException) {
                        if (call.isCanceled() || boundEpoch != epoch) return
                        retryOrDrop(agentId, attempt, e.message, boundEpoch)
                        return
                    }
                    if (boundEpoch != epoch) return
                    if (calls.containsKey(agentId) && !call.isCanceled()) {
                        retryOrDrop(agentId, attempt, "eof", boundEpoch)
                    }
                }
            }
        })
    }

    private fun handleEvent(agentId: String, json: JSONObject, boundEpoch: Int): Boolean {
        if (boundEpoch != epoch) return false
        if (json.optString("type") != "done") return true
        val status = json.optString("status").ifEmpty { "unknown" }
        // 先从 map 拿掉,避免读循环结束后被当成 eof 去重连。
        calls.remove(agentId)
        onTerminal(agentId, status, boundEpoch)
        return false
    }

    private fun retryOrDrop(agentId: String, attempt: Int, reason: String?, boundEpoch: Int) {
        if (boundEpoch != epoch) return
        if (!calls.containsKey(agentId)) return
        if (attempt >= MAX_RETRY) {
            Log.w(TAG, "watch $agentId give up after $attempt ($reason)")
            calls.remove(agentId)
            onTerminal(agentId, "unknown", boundEpoch)
            return
        }
        val delay = (1000L shl attempt.coerceAtMost(4)).coerceAtMost(15_000L)
        Log.i(TAG, "watch $agentId retry ${attempt + 1} in ${delay}ms ($reason)")
        Handler(mainLooper).postDelayed({
            if (boundEpoch != epoch) return@postDelayed
            if (!calls.containsKey(agentId)) return@postDelayed
            calls.remove(agentId)?.cancel()
            connect(agentId, attempt + 1, boundEpoch)
        }, delay)
    }

    private fun onTerminal(agentId: String, status: String, boundEpoch: Int) {
        Handler(mainLooper).post {
            if (boundEpoch != epoch) return@post
            PendingRunTerminal.last = RunTerminal(agentId, status)
            // 决策·native-only-done-alert: 壳内结束只发系统通知,前台也发;网页不再叮咚。
            val chime = status == "finished" || status == "error" || status == "unknown"
            if (chime) {
                RunNotifications.ensureChannels(this)
                NotificationManagerCompat.from(this).notify(
                    RunNotifications.doneId(agentId),
                    RunNotifications.done(this, agentId, status),
                )
            }
            ltd.yooo.cursorwebchat.MainActivityBridge.dispatch(agentId, status)
            if (calls.isEmpty()) stopSelfSafely() else refreshOngoing()
        }
    }

    companion object {
        private const val TAG = "CwcRunWatch"
        private const val MAX_RETRY = 8
        const val ACTION_WATCH = "ltd.yooo.cursorwebchat.WATCH_RUN"
        const val ACTION_UNWATCH = "ltd.yooo.cursorwebchat.UNWATCH_RUN"
        const val EXTRA_AGENT_ID = "agentId"
        private const val EXTRA_EPOCH = "epoch"

        @Volatile
        private var running: RunWatchService? = null

        /** 切站加一。旧连接与已排队的重连都带着切之前的值,对不上就作废。 */
        @Volatile
        private var epoch: Int = 0

        fun watch(context: Context, agentId: String) {
            val i = Intent(context, RunWatchService::class.java)
                .setAction(ACTION_WATCH)
                .putExtra(EXTRA_AGENT_ID, agentId)
                .putExtra(EXTRA_EPOCH, epoch)
            try {
                ContextCompat.startForegroundService(context, i)
            } catch (e: Exception) {
                Log.w(TAG, "start watch failed: ${e.message}")
            }
        }

        fun unwatch(context: Context, agentId: String) {
            val i = Intent(context, RunWatchService::class.java)
                .setAction(ACTION_UNWATCH)
                .putExtra(EXTRA_AGENT_ID, agentId)
            ContextCompat.startForegroundService(context, i)
        }

        /**
         * 切站前调用,必须发生在写入新 origin 之前。
         * 同步取消本机全部 Run watch:不通知页面、不弹结束、不向旧站发 cancel。
         */
        fun abandonForOriginSwitch() {
            epoch++
            PendingRunTerminal.last = null
            val svc = running ?: return
            if (Looper.myLooper() == Looper.getMainLooper()) {
                svc.dropAllWatches()
                return
            }
            val latch = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post {
                if (running === svc) svc.dropAllWatches()
                latch.countDown()
            }
            latch.await(2, TimeUnit.SECONDS)
        }
    }
}

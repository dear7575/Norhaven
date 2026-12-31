package com.norhaven.app.notify

import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.norhaven.app.Transfer
import com.norhaven.app.Transfers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 传文件时让 App 在后台继续运行，并在通知栏显示进度；真正的传输在 [Transfers] 里。 */
class TransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watch: Job? = null
    private lateinit var wakeLock: PowerManager.WakeLock

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "norhaven:transfer").apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CANCEL) Transfers.cancelAll()
        try {
            ServiceCompat.startForeground(this, Notifier.TRANSFER_ID, Notifier.transfer(this, Transfers.live), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (error: IllegalStateException) {
            // 系统不允许时，只要 App 还开着就接着传。
            Log.w("Transfer", "系统暂不允许后台传输", error)
            stopSelf()
            return START_NOT_STICKY
        }
        if (watch?.isActive != true) watch = scope.launch { watch() }
        return START_NOT_STICKY
    }

    private suspend fun watch() {
        val mine = HashSet<Transfer>()
        while (Transfers.live.isNotEmpty()) {
            mine += Transfers.live
            wakeLock.acquire(WAKE_MS)
            Notifier.showTransfer(this, Transfers.live)
            delay(EVERY_MS)
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (!Hub.visible) Notifier.showTransferred(this, Transfers.items.filter { it in mine })
        stopSelf()
    }

    /** 系统规定一天最多在后台传 6 小时，到时间必须停下。 */
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    override fun onDestroy() {
        scope.cancel()
        wakeLock.release()
        super.onDestroy()
    }

    companion object {
        private const val CANCEL = "cancel"
        private const val EVERY_MS = 700L
        private const val WAKE_MS = 60_000L

        fun cancelIntent(context: Context) = Intent(context, TransferService::class.java).setAction(CANCEL)

        /** [uris] 是要读取的文件；选文件的页面关掉后，读取权限跟着这个服务，不会失效。 */
        fun start(context: Context, uris: List<Uri>) {
            NotificationManagerCompat.from(context).cancel(Notifier.TRANSFERRED_ID)
            val intent = Intent(context, TransferService::class.java)
            uris.filter { it.scheme == "content" }.takeIf { it.isNotEmpty() }?.let { list ->
                intent.clipData = ClipData.newRawUri("", list.first()).apply { list.drop(1).forEach { addItem(ClipData.Item(it)) } }
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (error: IllegalStateException) {
                Log.w("Transfer", "系统暂不允许后台传输", error)
            } catch (error: SecurityException) {
                // 有的应用分享来的文件不能转交权限，直接传。
                Log.w("Transfer", "不能转交读取权限", error)
                intent.clipData = null
                runCatching { ContextCompat.startForegroundService(context, intent) }
            }
        }
    }
}

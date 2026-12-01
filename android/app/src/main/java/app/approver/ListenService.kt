package app.approver

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Czeka w tle na prośby komputera (long-poll przez WireGuard) i pokazuje powiadomienie.
 * Bez WireGuarda serwer jest nieosiągalny, więc nic nie przychodzi: tak ma być.
 */
class ListenService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val notified = HashSet<String>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val n = status("Czekam na prośby przez WireGuard")
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(1, n)
        scope.launch { loop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun loop() {
        val prefs = Prefs(this)
        val api = Api(prefs)
        var backoff = 5_000L
        var lastProblem: String? = null
        while (scope.isActive) {
            try {
                val asks = api.pending(25)
                Hub.asks.value = asks
                Hub.problem.value = ""
                backoff = 5_000L
                if (lastProblem != "") { update("Czekam na prośby przez WireGuard"); lastProblem = "" }
                asks.filter { it.id !in notified }.forEach { notifyAsk(it); notified += it.id }
                val live = asks.map { it.id }.toSet()
                notified.filter { it !in live }.forEach { cancelAsk(it); notified -= it }
                if (asks.isNotEmpty()) delay(1_500) // prośba czeka: nie młócić serwera
            } catch (e: Exception) {
                val p = describe(e, this)
                Hub.problem.value = p
                if (p != lastProblem) { update(p); lastProblem = p }
                notified.forEach(::cancelAsk); notified.clear()
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000L)
            }
        }
    }

    private fun openApp(id: String? = null): PendingIntent = PendingIntent.getActivity(
        this, id?.hashCode() ?: 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("id", id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun status(text: String): Notification = Notification.Builder(this, ApproverApp.CH_LISTEN)
        .setSmallIcon(R.drawable.ic_shield)
        .setContentTitle("Approver")
        .setContentText(text)
        .setContentIntent(openApp())
        .setOngoing(true)
        .build()

    private fun update(text: String) = getSystemService(NotificationManager::class.java).notify(1, status(text))

    private fun notifyAsk(a: Ask) {
        val n = Notification.Builder(this, ApproverApp.CH_ASK)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentTitle(if (a.retry > 0) "sudo: hasło jeszcze raz" else "Komputer prosi o sudo")
            .setContentText(a.command)
            .setStyle(Notification.BigTextStyle().bigText(a.command))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setContentIntent(openApp(a.id))
            .setAutoCancel(true)
            .setTimeoutAfter(((a.expires - Hub.clock) * 1000 - System.currentTimeMillis()).toLong().coerceAtLeast(5_000))
            .build()
        getSystemService(NotificationManager::class.java).notify(a.id.hashCode(), n)
    }

    private fun cancelAsk(id: String) = getSystemService(NotificationManager::class.java).cancel(id.hashCode())

    companion object {
        fun start(context: Context) = context.startForegroundService(Intent(context, ListenService::class.java))
        fun stop(context: Context) = context.stopService(Intent(context, ListenService::class.java))
    }
}

class BootReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Prefs(context).listen) runCatching { ListenService.start(context) }
    }
}

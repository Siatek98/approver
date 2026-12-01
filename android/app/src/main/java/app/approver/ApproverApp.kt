package app.approver

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

class ApproverApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_ASK, "Prośby o sudo", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Komputer prosi o hasło do sudo"
                enableVibration(true)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_LISTEN, "Nasłuchiwanie", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Approver czeka na prośby przez WireGuard"
            },
        )
    }

    companion object {
        const val CH_ASK = "ask"
        const val CH_LISTEN = "listen"
    }
}

/** Adres komputera (tylko w sieci WireGuard) i token parowania. */
class Prefs(context: Context) {
    private val p = context.getSharedPreferences("approver", Context.MODE_PRIVATE)
    var server: String
        get() = p.getString("server", null) ?: BuildConfig.DEFAULT_SERVER
        set(v) = p.edit().putString("server", v.trim().trimEnd('/')).apply()
    var token: String
        get() = p.getString("token", null) ?: BuildConfig.DEFAULT_TOKEN
        set(v) = p.edit().putString("token", v.trim()).apply()
    var listen: Boolean
        get() = p.getBoolean("listen", true)
        set(v) = p.edit().putBoolean("listen", v).apply()
}

data class Ask(
    val id: String,
    val command: String,
    val cwd: String,
    val prompt: String,
    val retry: Int,
    val expires: Double,
)

class ApiException(msg: String) : Exception(msg)

/** Stan wspólny dla ekranu i usługi w tle. */
object Hub {
    val asks = MutableStateFlow<List<Ask>>(emptyList())
    /** null = jeszcze nie wiadomo; "" = połączono; inaczej opis problemu. */
    val problem = MutableStateFlow<String?>(null)
    /** Różnica zegarów: czas serwera minus nasz (sekundy). */
    @Volatile var clock = 0.0
}

class Api(private val prefs: Prefs) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    private fun req(path: String) = Request.Builder().url(prefs.server + path).header("X-Approver-Token", prefs.token)

    private fun call(r: Request): JSONObject {
        client.newCall(r).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrElse { JSONObject() }
            if (!resp.isSuccessful) throw ApiException(json.optString("error").ifBlank { "błąd ${resp.code}" })
            return json
        }
    }

    /** Czeka do `wait` sekund na prośby (long-poll). */
    suspend fun pending(wait: Int): List<Ask> = withContext(Dispatchers.IO) {
        val o = call(req("/api/pending?wait=$wait").build())
        Hub.clock = o.optDouble("now", System.currentTimeMillis() / 1000.0) - System.currentTimeMillis() / 1000.0
        val arr = o.optJSONArray("requests")
        (0 until (arr?.length() ?: 0)).map { i ->
            val a = arr!!.getJSONObject(i)
            Ask(a.optString("id"), a.optString("command"), a.optString("cwd"), a.optString("prompt"),
                a.optInt("retry"), a.optDouble("expires"))
        }
    }

    suspend fun decide(id: String, approve: Boolean, password: String?) = withContext(Dispatchers.IO) {
        val body = JSONObject().put("id", id).put("approve", approve)
        if (password != null) body.put("password", password)
        call(req("/api/decide").post(body.toString().toRequestBody("application/json".toMediaType())).build())
    }
}

/** Czy telefon ma teraz aktywne VPN (WireGuard)? Bez niego komputer jest nieosiągalny. */
fun vpnOn(context: Context): Boolean {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    return cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
}

fun describe(e: Throwable, context: Context): String = when {
    e is ApiException -> e.message.orEmpty()
    !vpnOn(context) -> "WireGuard wyłączony – Approver działa tylko przez WireGuard"
    else -> "Komputer nieosiągalny przez WireGuard"
}

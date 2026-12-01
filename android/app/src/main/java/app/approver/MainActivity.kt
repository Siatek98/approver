package app.approver

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val prefs by lazy { Prefs(this) }
    private val api by lazy { Api(prefs) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // hasło na ekranie: bez zrzutów ekranu i podglądu w ostatnich aplikacjach
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        if (prefs.listen) ListenService.start(this)
        // na ekranie pyta sam (też gdy nasłuch w tle jest wyłączony)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    try {
                        Hub.asks.value = api.pending(if (Hub.asks.value.isEmpty()) 20 else 2)
                        Hub.problem.value = ""
                    } catch (e: Exception) {
                        Hub.problem.value = describe(e, this@MainActivity)
                        Hub.asks.value = emptyList()
                        delay(4_000)
                    }
                    if (Hub.asks.value.isNotEmpty()) delay(1_500)
                }
            }
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF5CC79A), background = Color(0xFF101312), surface = Color(0xFF171B1A))) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { Screen() }
            }
        }
    }

    @Composable
    private fun Screen() {
        val asks by Hub.asks.collectAsState()
        val problem by Hub.problem.collectAsState()
        var settings by remember { mutableStateOf(prefs.token.isBlank()) }
        LazyColumn(
            Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Row(Modifier.fillMaxWidth().padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Approver", fontSize = 26.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(onClick = { settings = !settings }) { Text(if (settings) "Gotowe" else "Ustawienia") }
                }
                StatusLine(problem)
            }
            if (settings) item { Settings() }
            items(asks, key = { it.id }) { AskCard(it) }
            if (asks.isEmpty() && problem == "") item {
                Text(
                    "Brak próśb. Gdy komputer poprosi o sudo, przyjdzie tu powiadomienie.",
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = .6f), modifier = Modifier.padding(top = 24.dp),
                )
            }
        }
    }

    @Composable
    private fun StatusLine(problem: String?) {
        val (color, text) = when (problem) {
            null -> Color.Gray to "Łączę z komputerem…"
            "" -> Color(0xFF5CC79A) to "Połączono przez WireGuard"
            else -> Color(0xFFE5A54B) to problem
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).background(color, CircleShape))
            Spacer(Modifier.size(8.dp))
            Text(text, fontSize = 14.sp)
        }
    }

    @Composable
    private fun AskCard(a: Ask) {
        val scope = rememberCoroutineScope()
        var password by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(a.id) { while (true) { now = System.currentTimeMillis(); delay(1_000) } }
        val left = (a.expires - Hub.clock - now / 1000.0).toInt().coerceAtLeast(0)
        val focus = remember { FocusRequester() }
        LaunchedEffect(a.id) { runCatching { focus.requestFocus() } }

        fun send(approve: Boolean) {
            busy = true
            scope.launch {
                try {
                    api.decide(a.id, approve, if (approve) password else null)
                    password = ""
                    Hub.asks.value = Hub.asks.value.filter { it.id != a.id }
                } catch (e: Exception) {
                    error = describe(e, this@MainActivity)
                } finally {
                    busy = false
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (a.retry > 0) "Hasło było złe – spróbuj jeszcze raz" else "Komputer prosi o sudo",
                    fontWeight = FontWeight.SemiBold, color = if (a.retry > 0) Color(0xFFE5A54B) else MaterialTheme.colorScheme.onSurface)
                Text(
                    a.command, fontFamily = FontFamily.Monospace, fontSize = 15.sp,
                    modifier = Modifier.fillMaxWidth().background(Color(0xFF0B0D0C), RoundedCornerShape(10.dp)).padding(12.dp),
                )
                if (a.cwd.isNotBlank()) Text("w folderze: ${a.cwd}", fontSize = 13.sp, color = Color.Gray)
                Text("Wygasa za ${left / 60}:${"%02d".format(left % 60)}", fontSize = 13.sp, color = Color.Gray)
                OutlinedTextField(
                    value = password, onValueChange = { password = it },
                    label = { Text("Hasło do sudo") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done, autoCorrect = false),
                    keyboardActions = KeyboardActions(onDone = { if (password.isNotEmpty() && !busy) send(true) }),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
                error?.let { Text(it, color = Color(0xFFE57373), fontSize = 13.sp) }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = { send(false) }, enabled = !busy, modifier = Modifier.weight(1f).height(48.dp)) { Text("Odrzuć") }
                    Button(
                        onClick = { send(true) }, enabled = !busy && password.isNotEmpty(),
                        modifier = Modifier.weight(1f).height(48.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                    ) { Text("Zatwierdź") }
                }
            }
        }
    }

    @Composable
    private fun Settings() {
        var server by remember { mutableStateOf(prefs.server) }
        var token by remember { mutableStateOf(prefs.token) }
        var listen by remember { mutableStateOf(prefs.listen) }
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(server, { server = it; prefs.server = it }, label = { Text("Komputer (adres WireGuard)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(token, { token = it; prefs.token = it }, label = { Text("Token parowania") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Text("Token: ~/.config/approver/token na komputerze.", fontSize = 12.sp, color = Color.Gray)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Nasłuchuj w tle")
                        Text("Powiadomienie, gdy komputer poprosi o sudo", fontSize = 12.sp, color = Color.Gray)
                    }
                    Switch(listen, {
                        listen = it; prefs.listen = it
                        if (it) ListenService.start(this@MainActivity) else ListenService.stop(this@MainActivity)
                    })
                }
            }
        }
    }
}

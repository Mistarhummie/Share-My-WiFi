package wifi.sharemy.host

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import wifi.sharemy.gateway.GuestCredentials
import wifi.sharemy.gateway.GuestLimits
import wifi.sharemy.gateway.PlanOffer
import java.time.Duration

class MainActivity : ComponentActivity() {
    private lateinit var prefs: Prefs
    private lateinit var api: HostApi

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        api = HostApi(BuildConfig.API_BASE_URL) { prefs.token }
        setContent {
            MaterialTheme {
                var signedIn by remember { mutableStateOf(prefs.token != null) }
                Scaffold { padding ->
                    Column(Modifier.padding(padding).fillMaxSize()) {
                        if (!signedIn) RegisterScreen { signedIn = true } else HomeScreen()
                    }
                }
            }
        }
    }

    private fun neededPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.POST_NOTIFICATIONS)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun hasPermissions() = neededPermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    @Composable
    private fun RegisterScreen(onDone: () -> Unit) {
        val scope = rememberCoroutineScope()
        var phone by remember { mutableStateOf("") }
        var name by remember { mutableStateOf("") }
        var error by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Share My WiFi", style = MaterialTheme.typography.headlineMedium)
            Text("Share your internet safely. Guests only ever reach the internet, never your phone or home devices.")
            OutlinedTextField(name, { name = it }, label = { Text("Name guests will see") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                phone, { phone = it }, label = { Text("Your M-Pesa number") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone), modifier = Modifier.fillMaxWidth(),
            )
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                busy = true
                scope.launch {
                    try {
                        val token = withContext(Dispatchers.IO) { api.register(phone, name) }
                        prefs.token = token
                        prefs.hostName = name.trim()
                        onDone()
                    } catch (e: Exception) {
                        error = e.message ?: "Could not reach the server"
                    } finally {
                        busy = false
                    }
                }
            }) { Text("Continue") }
        }
    }

    @Composable
    private fun HomeScreen() {
        var tab by remember { mutableStateOf(0) }
        TabRow(selectedTabIndex = tab) {
            listOf("Share", "Guests", "Plans", "Settings").forEachIndexed { i, title ->
                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(title) })
            }
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (tab) {
                0 -> ShareTab()
                1 -> GuestsTab()
                2 -> PlansTab()
                else -> SettingsTab()
            }
        }
    }

    @Composable
    private fun ShareTab() {
        val status by Sharing.statusFlow.collectAsState()
        val askPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (hasPermissions()) SharingService.start(this@MainActivity)
        }
        when (val s = status) {
            is SharingStatus.Off -> {
                s.reason?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Text("When you start, your phone makes a private Wi-Fi network for guests. They pay with M-Pesa on a page it shows them.")
                Button(modifier = Modifier.fillMaxWidth(), onClick = {
                    if (hasPermissions()) SharingService.start(this) else askPermissions.launch(neededPermissions())
                }) { Text("Start sharing") }
            }
            SharingStatus.Starting -> Text("Starting the Wi-Fi network…")
            is SharingStatus.On -> {
                Text("Step 1: guests scan this to join the Wi-Fi", fontWeight = FontWeight.Bold)
                QrImage(s.wifiQr)
                Text("Network: ${s.networkName}")
                Text("Password: ${s.passphrase}", fontFamily = FontFamily.Monospace)
                Text("Step 2: guests scan this to pay and get online", fontWeight = FontWeight.Bold)
                QrImage(s.portalUrl)
                Text(s.portalUrl, fontFamily = FontFamily.Monospace)
                OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { SharingService.stop(this) }) { Text("Stop sharing") }
            }
        }
    }

    @Composable
    private fun QrImage(text: String) {
        val bitmap = remember(text) { qrBitmap(text).asImageBitmap() }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            Image(bitmap, contentDescription = "QR code", modifier = Modifier.size(220.dp))
        }
    }

    @Composable
    private fun GuestsTab() {
        val guests by Sharing.guests.collectAsState()
        val status by Sharing.statusFlow.collectAsState()
        var adding by remember { mutableStateOf(false) }
        var issued by remember { mutableStateOf<GuestCredentials?>(null) }

        if (status !is SharingStatus.On) {
            Text("Start sharing to see guests.")
            return
        }
        Button(modifier = Modifier.fillMaxWidth(), onClick = { adding = true }) { Text("Add a free guest (family, friends)") }
        if (guests.isEmpty()) Text("No guests yet.")
        guests.forEach { g ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(g.label, fontWeight = FontWeight.Bold)
                    val limit = g.dataLimit?.let { " of ${it / (1024 * 1024)} MB" } ?: ""
                    Text("${g.bytesUsed / (1024 * 1024)} MB used$limit")
                    g.expiresAtMillis?.let {
                        val left = Duration.ofMillis(it - System.currentTimeMillis())
                        Text(if (left.isNegative) "Time's up" else "${left.toMinutes()} min left")
                    }
                    if (g.active) {
                        TextButton(onClick = { Sharing.registry?.revoke(g.username) }) { Text("Disconnect now") }
                    } else {
                        Text("Ended", color = MaterialTheme.colorScheme.outline)
                    }
                }
            }
        }

        if (adding) {
            FreeGuestDialog(onDismiss = { adding = false }) { label, minutes, mb ->
                adding = false
                issued = Sharing.registry?.add(
                    label,
                    GuestLimits(dataBytes = mb?.let { it.toLong() * 1024 * 1024 }, duration = minutes?.let { Duration.ofMinutes(it.toLong()) }),
                )
            }
        }
        issued?.let { c ->
            AlertDialog(
                onDismissRequest = { issued = null },
                confirmButton = { TextButton(onClick = { issued = null }) { Text("Done") } },
                title = { Text("Give these to your guest") },
                text = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("They join the Wi-Fi, open the payment page and tap Sign in.")
                        Spacer(Modifier.height(8.dp))
                        Text("Username: ${c.username}", fontFamily = FontFamily.Monospace)
                        Text("Password: ${c.password}", fontFamily = FontFamily.Monospace)
                        Text("Shown once. You can disconnect them any time.", style = MaterialTheme.typography.bodySmall)
                    }
                },
            )
        }
    }

    @Composable
    private fun FreeGuestDialog(onDismiss: () -> Unit, onAdd: (String, Int?, Int?) -> Unit) {
        var label by remember { mutableStateOf("") }
        var minutes by remember { mutableStateOf("") }
        var mb by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Add a free guest") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(label, { label = it.take(30) }, label = { Text("Who is it?") }, singleLine = true)
                    OutlinedTextField(minutes, { minutes = it.filter(Char::isDigit).take(5) }, label = { Text("Minutes (blank = no limit)") }, singleLine = true)
                    OutlinedTextField(mb, { mb = it.filter(Char::isDigit).take(6) }, label = { Text("MB (blank = no limit)") }, singleLine = true)
                }
            },
            confirmButton = {
                TextButton(enabled = label.isNotBlank(), onClick = { onAdd(label.trim(), minutes.toIntOrNull(), mb.toIntOrNull()) }) { Text("Add") }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        )
    }

    @Composable
    private fun PlansTab() {
        val scope = rememberCoroutineScope()
        var plans by remember { mutableStateOf<List<PlanOffer>>(emptyList()) }
        var earnings by remember { mutableStateOf<Earnings?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        var name by remember { mutableStateOf("") }
        var price by remember { mutableStateOf("") }
        var minutes by remember { mutableStateOf("") }
        var mb by remember { mutableStateOf("") }

        suspend fun reload() {
            try {
                plans = withContext(Dispatchers.IO) { api.plans() }
                earnings = withContext(Dispatchers.IO) { api.earnings() }
                error = null
            } catch (e: Exception) {
                error = e.message ?: "Could not reach the server"
            }
        }
        LaunchedEffect(Unit) { reload() }

        earnings?.let {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("Your earnings", fontWeight = FontWeight.Bold)
                    Text("${it.paidPurchases} paid · KES ${it.hostShareKes} to you (KES ${it.platformFeeKes} fee)")
                }
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Text("Plans guests can buy", fontWeight = FontWeight.Bold)
        if (plans.isEmpty()) Text("No plans yet. Add one below.")
        plans.forEach { p ->
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${p.name} · KES ${p.priceKes}", fontWeight = FontWeight.Bold)
                        Text(p.describe())
                    }
                    TextButton(onClick = {
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { api.archivePlan(p.id) } }
                            reload()
                        }
                    }) { Text("Remove") }
                }
            }
        }
        Text("New plan", fontWeight = FontWeight.Bold)
        OutlinedTextField(name, { name = it.take(30) }, label = { Text("Name, e.g. 30 minutes") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(price, { price = it.filter(Char::isDigit).take(4) }, label = { Text("Price (KES)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(minutes, { minutes = it.filter(Char::isDigit).take(5) }, label = { Text("Minutes (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(mb, { mb = it.filter(Char::isDigit).take(6) }, label = { Text("MB (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Button(modifier = Modifier.fillMaxWidth(), onClick = {
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { api.createPlan(name, price.toIntOrNull() ?: 0, minutes.toIntOrNull(), mb.toIntOrNull()) }
                    name = ""; price = ""; minutes = ""; mb = ""
                    reload()
                } catch (e: Exception) {
                    error = e.message
                }
            }
        }) { Text("Add plan") }
    }

    @Composable
    private fun SettingsTab() {
        var cutoff by remember { mutableStateOf(prefs.batteryCutoffPercent.toString()) }
        var cap by remember { mutableStateOf(prefs.sessionCapMb?.toString() ?: "") }
        Text("Protect your phone and bundle", fontWeight = FontWeight.Bold)
        OutlinedTextField(cutoff, {
            cutoff = it.filter(Char::isDigit).take(2)
            cutoff.toIntOrNull()?.let { v -> prefs.batteryCutoffPercent = v }
        }, label = { Text("Stop when battery is below (%)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(cap, {
            cap = it.filter(Char::isDigit).take(6)
            prefs.sessionCapMb = cap.toIntOrNull()
        }, label = { Text("Stop after guests use this many MB (blank = no cap)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Text(
            "Guests can only reach the internet. They can't see your phone, your home router or other devices on your network. " +
                "Each session uses a new Wi-Fi password.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

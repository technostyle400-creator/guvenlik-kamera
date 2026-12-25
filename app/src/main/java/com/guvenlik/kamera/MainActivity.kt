package com.guvenlik.kamera

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Screen { HOME, CAMERA_RUNNING, ADMIN_PIN, ADMIN_VIEW }

class MainActivity : ComponentActivity() {

    private fun prefs(): android.content.SharedPreferences =
        getSharedPreferences("gk", Context.MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme(colorScheme = darkColorScheme()) { App() } }
    }

    @Composable
    private fun App() {
        var screen by remember { mutableStateOf(if (CameraService.running) Screen.CAMERA_RUNNING else Screen.HOME) }
        var room by remember { mutableStateOf(prefs().getString("room", "") ?: "") }
        var useFront by remember { mutableStateOf(false) }
        var motion by remember { mutableStateOf(true) }
        var sens by remember { mutableStateOf(2) }
        var screenShare by remember { mutableStateOf(false) }

        // İsteğe bağlı güncelleme
        var update by remember { mutableStateOf<Updater.Info?>(null) }
        var dlProgress by remember { mutableStateOf(-1) }
        LaunchedEffect(Unit) { Updater.check(this@MainActivity) { if (it != null) update = it } }

        when (screen) {
            Screen.HOME -> HomeScreen(
                room = room, onRoom = { room = it },
                useFront = useFront, onUseFront = { useFront = it },
                motion = motion, onMotion = { motion = it },
                sens = sens, onSens = { sens = it },
                screenShare = screenShare, onScreenShare = { screenShare = it },
                onStartCamera = {
                    prefs().edit().putString("room", room.trim()).apply()
                    CameraService.start(this, room.trim(), useFront, motion, sens)
                    screen = Screen.CAMERA_RUNNING
                },
                onStartScreen = { data ->
                    prefs().edit().putString("room", room.trim()).apply()
                    CameraService.startScreen(this, room.trim(), data)
                    screen = Screen.CAMERA_RUNNING
                },
                onAdmin = {
                    prefs().edit().putString("room", room.trim()).apply()
                    screen = Screen.ADMIN_PIN
                }
            )
            Screen.CAMERA_RUNNING -> CameraRunningScreen(
                room = room,
                onBackground = { moveTaskToBack(true) },
                onStop = { CameraService.stop(this); screen = Screen.HOME }
            )
            Screen.ADMIN_PIN -> PinScreen(
                onOk = { screen = Screen.ADMIN_VIEW },
                onCancel = { screen = Screen.HOME },
                check = { it == (prefs().getString("pin", "1234")) }
            )
            Screen.ADMIN_VIEW -> AdminScreen(room = room.trim(), onExit = { screen = Screen.HOME })
        }

        update?.let { info ->
            UpdateDialog(
                info = info, progress = dlProgress,
                onLater = { if (dlProgress < 0) update = null },   // zorunlu değil: kapatılabilir
                onUpdate = {
                    dlProgress = 0
                    Updater.downloadAndInstall(
                        this, info,
                        onProgress = { dlProgress = it },
                        onError = { msg ->
                            dlProgress = -1
                            android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
                        }
                    )
                }
            )
        }
    }

    @Composable
    private fun UpdateDialog(info: Updater.Info, progress: Int, onLater: () -> Unit, onUpdate: () -> Unit) {
        val downloading = progress in 0..100
        AlertDialog(
            onDismissRequest = onLater,
            title = { Text("Yeni sürüm: ${info.versionName}") },
            text = {
                Column {
                    Text("Mevcut sürümden daha yeni bir sürüm var.")
                    if (info.notes.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(info.notes, style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                    }
                    if (downloading) {
                        Spacer(Modifier.height(12.dp))
                        LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(4.dp))
                        Text("İndiriliyor… %$progress")
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = !downloading, onClick = onUpdate) { Text("Güncelle") }
            },
            dismissButton = {
                TextButton(enabled = !downloading, onClick = onLater) { Text("Daha sonra") }
            }
        )
    }

    // ---------------- HOME ----------------
    @Composable
    private fun HomeScreen(
        room: String, onRoom: (String) -> Unit,
        useFront: Boolean, onUseFront: (Boolean) -> Unit,
        motion: Boolean, onMotion: (Boolean) -> Unit,
        sens: Int, onSens: (Int) -> Unit,
        screenShare: Boolean, onScreenShare: (Boolean) -> Unit,
        onStartCamera: () -> Unit, onStartScreen: (Intent) -> Unit, onAdmin: () -> Unit
    ) {
        val ctx = this
        var pinDialog by remember { mutableStateOf(false) }
        var pendingScreen by remember { mutableStateOf(false) }

        // Ekran yakalama izni (sistem diyaloğu)
        val screenLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { res ->
            if (res.resultCode == android.app.Activity.RESULT_OK && res.data != null) onStartScreen(res.data!!)
        }
        fun launchProjection() {
            val mpm = getSystemService(android.media.projection.MediaProjectionManager::class.java)
            screenLauncher.launch(mpm.createScreenCaptureIntent())
        }

        val permLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { result ->
            val okMic = result[Manifest.permission.RECORD_AUDIO] ?: hasPerm(Manifest.permission.RECORD_AUDIO)
            if (pendingScreen) {
                pendingScreen = false
                if (okMic) launchProjection()
            } else {
                val okCam = result[Manifest.permission.CAMERA] ?: hasPerm(Manifest.permission.CAMERA)
                if (okCam && okMic) onStartCamera()
            }
        }

        Column(
            Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(16.dp))
            Text("Güvenlik Kamerası", style = MaterialTheme.typography.headlineMedium)
            Spacer(Modifier.height(8.dp))
            Text("Bir telefonu KAMERA yap, başka telefondan ADMIN olarak canlı izle, dinle ve hareket bildirimi al.",
                style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(24.dp))

            OutlinedTextField(
                value = room,
                onValueChange = { onRoom(it.filter { c -> c.isLetterOrDigit() }) },
                label = { Text("Oda kodu (iki telefonda da aynı olsun)") },
                singleLine = true, modifier = Modifier.fillMaxWidth()
            )
            Text("Tahmin edilemeyecek bir kod seçin, örn: evsalon7K3",
                style = MaterialTheme.typography.labelSmall, color = Color.Gray)
            Spacer(Modifier.height(16.dp))

            Text("Yayın kaynağı", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !screenShare, onClick = { onScreenShare(false) }, label = { Text("Kamera") })
                FilterChip(selected = screenShare, onClick = { onScreenShare(true) }, label = { Text("Ekran") })
            }
            Spacer(Modifier.height(12.dp))

            if (!screenShare) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = useFront, onCheckedChange = onUseFront)
                    Spacer(Modifier.width(8.dp))
                    Text(if (useFront) "Ön kamera" else "Arka kamera")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = motion, onCheckedChange = onMotion)
                    Spacer(Modifier.width(8.dp))
                    Text("Hareket algılama")
                }
                if (motion) {
                    Spacer(Modifier.height(8.dp))
                    Text("Hassasiyet", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(1 to "Düşük", 2 to "Orta", 3 to "Yüksek").forEach { (v, label) ->
                            FilterChip(selected = sens == v, onClick = { onSens(v) }, label = { Text(label) })
                        }
                    }
                }
            } else {
                Text("Telefonun ekranı yayınlanır (hareket algılama kapalı).",
                    style = MaterialTheme.typography.labelSmall, color = Color.Gray)
            }
            Spacer(Modifier.height(24.dp))

            Button(
                onClick = {
                    if (room.trim().length < 4) return@Button
                    if (screenShare) {
                        val perms = buildList {
                            add(Manifest.permission.RECORD_AUDIO)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                                add(Manifest.permission.POST_NOTIFICATIONS)
                        }.toTypedArray()
                        if (perms.all { hasPerm(it) }) launchProjection()
                        else { pendingScreen = true; permLauncher.launch(perms) }
                    } else {
                        val perms = buildList {
                            add(Manifest.permission.CAMERA); add(Manifest.permission.RECORD_AUDIO)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                                add(Manifest.permission.POST_NOTIFICATIONS)
                        }.toTypedArray()
                        if (perms.all { hasPerm(it) }) onStartCamera() else permLauncher.launch(perms)
                    }
                },
                enabled = room.trim().length >= 4, modifier = Modifier.fillMaxWidth()
            ) { Text(if (screenShare) "🖥  Ekranı paylaş" else "📷  Bu telefonu KAMERA yap") }

            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = { if (room.trim().length >= 4) onAdmin() },
                enabled = room.trim().length >= 4, modifier = Modifier.fillMaxWidth()
            ) { Text("👁  ADMIN olarak izle / dinle") }

            Spacer(Modifier.height(24.dp)); Divider(); Spacer(Modifier.height(12.dp))
            var autostart by remember { mutableStateOf(prefs().getBoolean("autostart", false)) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = autostart, onCheckedChange = {
                    autostart = it; prefs().edit().putBoolean("autostart", it).apply()
                })
                Spacer(Modifier.width(8.dp))
                Text("Telefon yeniden başlayınca otomatik aç (kamera modu)")
            }
            TextButton(onClick = { requestIgnoreBattery(ctx) }) {
                Text("🔋 Pil tasarrufundan muaf tut (arka planda kalsın)")
            }
            val adminActive = isDeviceAdminActive()
            TextButton(onClick = { activateDeviceAdmin() }) {
                Text(if (adminActive) "🔒 Cihaz yöneticisi: ETKİN (uzaktan kilit açık)"
                     else "🔒 Cihaz yöneticisini etkinleştir (uzaktan kilit için)")
            }
            TextButton(onClick = { pinDialog = true }) { Text("🔑 Admin PIN'ini değiştir") }
            Text("Yalnızca kendi telefonlarınızda ve rızası olanların ortamında kullanın. Başkasını izlemek yasa dışıdır.",
                style = MaterialTheme.typography.labelSmall, color = Color.Gray, modifier = Modifier.padding(top = 12.dp))
        }

        if (pinDialog) ChangePinDialog(
            onDismiss = { pinDialog = false },
            onSave = { prefs().edit().putString("pin", it).apply(); pinDialog = false }
        )
    }

    // ---------------- KAMERA ÇALIŞIYOR ----------------
    @Composable
    private fun CameraRunningScreen(room: String, onBackground: () -> Unit, onStop: () -> Unit) {
        Column(
            Modifier.fillMaxSize().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center
        ) {
            Text("🟢 Kamera aktif", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(8.dp))
            Text("Oda: $room", style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(16.dp))
            Text("Ekranı kapatabilir veya uygulamayı arka plana alabilirsiniz. Kamera kilit ekranında ve arka planda yayına devam eder.",
                style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(32.dp))
            Button(onClick = onBackground, modifier = Modifier.fillMaxWidth()) { Text("Arka plana al (ekranı gizle)") }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text("Kamerayı durdur") }
        }
    }

    // ---------------- ADMIN PIN ----------------
    @Composable
    private fun PinScreen(onOk: () -> Unit, onCancel: () -> Unit, check: (String) -> Boolean) {
        var pin by remember { mutableStateOf("") }
        var err by remember { mutableStateOf(false) }
        Column(
            Modifier.fillMaxSize().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center
        ) {
            Text("Admin PIN", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(
                value = pin,
                onValueChange = { pin = it.filter { c -> c.isDigit() }.take(8); err = false },
                label = { Text("PIN") }, isError = err, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
            )
            if (err) Text("Hatalı PIN", color = MaterialTheme.colorScheme.error)
            Spacer(Modifier.height(16.dp))
            Button(onClick = { if (check(pin)) onOk() else err = true }, modifier = Modifier.fillMaxWidth()) { Text("Giriş") }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onCancel) { Text("Vazgeç") }
            Text("Varsayılan PIN: 1234 (ana ekrandan değiştirebilirsiniz)", color = Color.Gray,
                style = MaterialTheme.typography.labelSmall)
        }
    }

    // ---------------- ADMIN İZLEME ----------------
    @Composable
    private fun AdminScreen(room: String, onExit: () -> Unit) {
        val ctx = this
        var status by remember { mutableStateOf("Hazırlanıyor…") }
        var camOn by remember { mutableStateOf(true) }
        var micOn by remember { mutableStateOf(true) }
        var device by remember { mutableStateOf<JSONObject?>(null) }
        var lastMotion by remember { mutableStateOf<String?>(null) }
        var alertsOn by remember { mutableStateOf(AlertService.running) }
        var talking by remember { mutableStateOf(false) }
        var recording by remember { mutableStateOf(false) }

        val notifLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                AlertService.start(ctx, room); alertsOn = true
            }
        }
        val micLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted -> if (granted) { talking = true; /* viewer.talk set below via effect */ } }

        val renderer = remember {
            SurfaceViewRenderer(ctx).apply { setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT) }
        }
        val viewer = remember {
            AdminViewer(
                ctx, renderer,
                onState = { s -> status = s },
                onMotion = { ts -> lastMotion = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ts)) },
                onStatus = { j -> device = j }
            )
        }

        DisposableEffect(Unit) {
            viewer.start(room)
            onDispose { viewer.stop() }
        }
        LaunchedEffect(talking) { viewer.talk(talking) }
        LaunchedEffect(device) { device?.let { recording = it.optBoolean("recording", recording) } }

        Column(Modifier.fillMaxSize().padding(12.dp).verticalScroll(rememberScrollState())) {
            Text("Oda: $room  •  $status", style = MaterialTheme.typography.labelLarge)
            lastMotion?.let {
                Spacer(Modifier.height(4.dp))
                Text("⚠ Son hareket: $it", color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelLarge)
            }
            Spacer(Modifier.height(8.dp))
            Box(
                Modifier.fillMaxWidth().height(260.dp).background(Color.Black),
                contentAlignment = Alignment.Center
            ) { AndroidView(factory = { renderer }, modifier = Modifier.fillMaxSize()) }

            Spacer(Modifier.height(12.dp))
            DeviceStatusCard(device)

            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                FilledTonalButton(onClick = {
                    camOn = !camOn; if (camOn) viewer.camOn() else viewer.camOff()
                }) { Text(if (camOn) "Kamera: Açık" else "Kamera: Kapalı") }
                FilledTonalButton(onClick = {
                    micOn = !micOn; if (micOn) viewer.micOn() else viewer.micOff()
                }) { Text(if (micOn) "Mikrofon: Açık" else "Mikrofon: Kapalı") }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                OutlinedButton(onClick = { viewer.switchCamera() }) { Text("Ön/Arka çevir") }
                OutlinedButton(onClick = { viewer.requestStatus() }) { Text("Durumu yenile") }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                FilledTonalButton(onClick = {
                    if (talking) talking = false
                    else {
                        if (hasPerm(Manifest.permission.RECORD_AUDIO)) talking = true
                        else micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }) { Text(if (talking) "🎙 Konuşuyor (kapat)" else "🎙 Bas-konuş") }

                FilledTonalButton(onClick = {
                    if (recording) { viewer.recStop(); recording = false }
                    else { viewer.recStart(); recording = true }
                }) { Text(if (recording) "⏹ Kaydı durdur" else "⏺ Kayıt başlat") }
            }
            Text("Kayıt, kamera-telefonun deposuna yazılır. Konuşma karşı telefonun hoparlöründen duyulur.",
                style = MaterialTheme.typography.labelSmall, color = Color.Gray)
            Spacer(Modifier.height(8.dp))
            val sirenOn = device?.optBoolean("siren") ?: false
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                FilledTonalButton(onClick = { if (sirenOn) viewer.sirenOff() else viewer.sirenOn() }) {
                    Text(if (sirenOn) "🚨 Sireni durdur" else "🚨 Siren çal")
                }
                OutlinedButton(onClick = { viewer.restart() }) { Text("♻️ Yeniden başlat") }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = { viewer.lock() }, modifier = Modifier.fillMaxWidth()) {
                Text("🔒 Kamera telefonunun ekranını kilitle")
            }
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    if (alertsOn) { AlertService.stop(ctx); alertsOn = false }
                    else {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            !hasPerm(Manifest.permission.POST_NOTIFICATIONS)
                        ) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        else { AlertService.start(ctx, room); alertsOn = true }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (alertsOn) "🔔 Hareket bildirimleri: AÇIK (kapat)" else "🔕 Hareket bildirimlerini aç") }
            Text("Açıkken uygulama kapalı/ekran kilitliyken bile hareket uyarısı gelir.",
                style = MaterialTheme.typography.labelSmall, color = Color.Gray)

            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = onExit, modifier = Modifier.fillMaxWidth()) { Text("Çıkış") }
            Spacer(Modifier.height(24.dp))
        }
    }

    @Composable
    private fun DeviceStatusCard(j: JSONObject?) {
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Text("📱 Kamera cihazı", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(6.dp))
                if (j == null) {
                    Text("Bilgi bekleniyor…", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                } else {
                    val bat = j.optInt("battery", -1)
                    val charging = j.optBoolean("charging", false)
                    val batTxt = if (bat < 0) "?" else "%$bat" + (if (charging) " ⚡şarjda" else "")
                    InfoRow("Pil", batTxt)
                    InfoRow("Depolama boş", "${j.optDouble("storageFreeGB", 0.0)} / ${j.optDouble("storageTotalGB", 0.0)} GB")
                    InfoRow("Ağ", j.optString("network", "?") + (if (j.has("linkMbps")) " (~${j.optInt("linkMbps")} Mbps)" else ""))
                    InfoRow("Kamera / Mikrofon", (if (j.optBoolean("cam")) "Açık" else "Kapalı") + " / " + (if (j.optBoolean("mic")) "Açık" else "Kapalı"))
                    InfoRow("Kaynak", j.optString("mode", "kamera"))
                    InfoRow("Kayıt", if (j.optBoolean("recording")) "⏺ Sürüyor" else "Kapalı")
                    j.optString("lastRec").takeIf { it.isNotBlank() }?.let { InfoRow("Son kayıt", it) }
                    InfoRow("Çalışma süresi", fmtUptime(j.optLong("uptime", 0)))
                    InfoRow("Model", j.optString("model", "?"))
                    InfoRow("Sürüm", j.optString("android", "?"))
                }
            }
        }
    }

    @Composable
    private fun InfoRow(k: String, v: String) {
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(k, style = MaterialTheme.typography.bodySmall, color = Color.Gray)
            Text(v, style = MaterialTheme.typography.bodyMedium)
        }
    }

    private fun fmtUptime(ms: Long): String {
        val s = ms / 1000; val h = s / 3600; val m = (s % 3600) / 60
        return if (h > 0) "${h}s ${m}dk" else "${m}dk"
    }

    @Composable
    private fun ChangePinDialog(onDismiss: () -> Unit, onSave: (String) -> Unit) {
        var p1 by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Admin PIN değiştir") },
            text = {
                Column {
                    Text("Yeni PIN (4-8 rakam)")
                    OutlinedTextField(
                        value = p1, onValueChange = { p1 = it.filter { c -> c.isDigit() }.take(8) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
                    )
                }
            },
            confirmButton = { TextButton(enabled = p1.length in 4..8, onClick = { onSave(p1) }) { Text("Kaydet") } },
            dismissButton = { TextButton(onClick = onDismiss) { Text("İptal") } }
        )
    }

    private fun hasPerm(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun isDeviceAdminActive(): Boolean = try {
        (getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager)
            .isAdminActive(DeviceAdmin.component(this))
    } catch (_: Exception) { false }

    private fun activateDeviceAdmin() {
        try {
            startActivity(
                Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                    .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, DeviceAdmin.component(this))
                    .putExtra(
                        DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                        "Uzaktan ekran kilitleme için gereklidir. Yalnızca ekranı kilitler; veri silmez."
                    )
            )
        } catch (_: Exception) {}
    }

    private fun requestIgnoreBattery(ctx: Context) {
        try {
            ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            })
        } catch (_: Exception) {
            ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}

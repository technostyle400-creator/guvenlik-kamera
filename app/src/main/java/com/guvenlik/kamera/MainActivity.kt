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
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Screen { HOME, CAMERA_RUNNING, ADMIN_PIN, ADMIN_VIEW }

// ---- Modern koyu tema renkleri ----
private val Accent = Color(0xFF34D399)
private val Bg = Color(0xFF0C1116)
private val SurfaceC = Color(0xFF161D26)
private val SurfaceC2 = Color(0xFF212B38)
private val OnBg = Color(0xFFE6EDF3)
private val Muted = Color(0xFF8B98A6)
private val Danger = Color(0xFFF87171)

private val AppColors = darkColorScheme(
    primary = Accent,
    onPrimary = Color(0xFF04140C),
    primaryContainer = Color(0xFF123A2A),
    onPrimaryContainer = Accent,
    secondaryContainer = SurfaceC2,
    onSecondaryContainer = OnBg,
    background = Bg,
    onBackground = OnBg,
    surface = SurfaceC,
    onSurface = OnBg,
    surfaceVariant = SurfaceC2,
    onSurfaceVariant = Muted,
    error = Danger,
    outline = Color(0xFF2E3A47)
)

class MainActivity : ComponentActivity() {

    private fun prefs(): android.content.SharedPreferences =
        getSharedPreferences("gk", Context.MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = AppColors) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { App() }
            }
        }
    }

    @Composable
    private fun App() {
        var screen by remember { mutableStateOf(if (CameraService.running) Screen.CAMERA_RUNNING else Screen.HOME) }
        var room by remember { mutableStateOf(prefs().getString("room", "") ?: "") }
        var useFront by remember { mutableStateOf(false) }
        var motion by remember { mutableStateOf(true) }
        var sens by remember { mutableStateOf(2) }
        var screenShare by remember { mutableStateOf(false) }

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
                onAdmin = { prefs().edit().putString("room", room.trim()).apply(); screen = Screen.ADMIN_PIN }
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
                onLater = { if (dlProgress < 0) update = null },
                onUpdate = {
                    dlProgress = 0
                    Updater.downloadAndInstall(this, info,
                        onProgress = { dlProgress = it },
                        onError = { msg -> dlProgress = -1
                            android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show() })
                }
            )
        }
    }

    // =============================== HOME ===============================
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
        var qrDialog by remember { mutableStateOf(false) }

        val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
            result.contents?.let { onRoom(QrUtil.parse(it)) }
        }

        val screenLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { res -> if (res.resultCode == android.app.Activity.RESULT_OK && res.data != null) onStartScreen(res.data!!) }
        fun launchProjection() {
            val mpm = getSystemService(android.media.projection.MediaProjectionManager::class.java)
            screenLauncher.launch(mpm.createScreenCaptureIntent())
        }
        val permLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { result ->
            val okMic = result[Manifest.permission.RECORD_AUDIO] ?: hasPerm(Manifest.permission.RECORD_AUDIO)
            if (pendingScreen) { pendingScreen = false; if (okMic) launchProjection() }
            else {
                val okCam = result[Manifest.permission.CAMERA] ?: hasPerm(Manifest.permission.CAMERA)
                if (okCam && okMic) onStartCamera()
            }
        }

        val valid = room.trim().length >= 4

        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Hero("Güvenlik Kamerası", "Ev güvenliği · bebek monitörü")

            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {

                SectionCard("Oda kodu") {
                    OutlinedTextField(
                        value = room,
                        onValueChange = { onRoom(it.filter { c -> c.isLetterOrDigit() }) },
                        placeholder = { Text("örn: evsalon7K3") },
                        singleLine = true, shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("İki telefonda da aynı kod girilir. Gizli tutun.",
                        style = MaterialTheme.typography.bodySmall, color = Muted)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = {
                                scanLauncher.launch(ScanOptions().apply {
                                    setPrompt("Oda kodu QR'ını tara"); setBeepEnabled(false)
                                    setOrientationLocked(false); setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                })
                            }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp)
                        ) { Text("📷 QR tara") }
                        OutlinedButton(
                            onClick = { if (valid) qrDialog = true }, enabled = valid,
                            modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp)
                        ) { Text("⬛ QR göster") }
                    }
                }

                SectionCard("Yayın kaynağı") {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ChoicePill("📷 Kamera", !screenShare, Modifier.weight(1f)) { onScreenShare(false) }
                        ChoicePill("🖥 Ekran", screenShare, Modifier.weight(1f)) { onScreenShare(true) }
                    }
                    if (!screenShare) {
                        ToggleRow("Ön kamera", useFront, onUseFront)
                        ToggleRow("Hareket algılama", motion, onMotion)
                        if (motion) {
                            Text("Hassasiyet", style = MaterialTheme.typography.labelMedium, color = Muted)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(1 to "Düşük", 2 to "Orta", 3 to "Yüksek").forEach { (v, label) ->
                                    ChoicePill(label, sens == v, Modifier.weight(1f)) { onSens(v) }
                                }
                            }
                        }
                    } else {
                        Text("Telefonun ekranı yayınlanır (hareket algılama kapalı).",
                            style = MaterialTheme.typography.bodySmall, color = Muted)
                    }
                }

                Button(
                    onClick = {
                        if (!valid) return@Button
                        if (screenShare) {
                            val perms = buildList {
                                add(Manifest.permission.RECORD_AUDIO)
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
                            }.toTypedArray()
                            if (perms.all { hasPerm(it) }) launchProjection() else { pendingScreen = true; permLauncher.launch(perms) }
                        } else {
                            val perms = buildList {
                                add(Manifest.permission.CAMERA); add(Manifest.permission.RECORD_AUDIO)
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
                            }.toTypedArray()
                            if (perms.all { hasPerm(it) }) onStartCamera() else permLauncher.launch(perms)
                        }
                    },
                    enabled = valid, shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().height(56.dp)
                ) { Text(if (screenShare) "Ekranı paylaşmaya başla" else "Bu telefonu KAMERA yap",
                    fontWeight = FontWeight.SemiBold) }

                OutlinedButton(
                    onClick = { if (valid) onAdmin() }, enabled = valid, shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().height(52.dp)
                ) { Text("👁  ADMIN olarak izle / dinle") }

                SectionCard("Ayarlar") {
                    var autostart by remember { mutableStateOf(prefs().getBoolean("autostart", false)) }
                    ToggleRow("Yeniden başlayınca otomatik aç", autostart) {
                        autostart = it; prefs().edit().putBoolean("autostart", it).apply()
                    }
                    val adminActive = isDeviceAdminActive()
                    SettingRow(
                        if (adminActive) "🔒 Cihaz yöneticisi: ETKİN" else "🔒 Cihaz yöneticisini etkinleştir",
                        "Uzaktan ekran kilidi için"
                    ) { activateDeviceAdmin() }
                    SettingRow("🔋 Pil tasarrufundan muaf tut", "Arka planda kesintisiz kalsın") { requestIgnoreBattery(ctx) }
                    SettingRow("🔑 Admin PIN'ini değiştir", "Varsayılan: 1234") { pinDialog = true }
                }

                SectionCard("Uzaktan kontrol izinleri") {
                    val locLauncher = rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestMultiplePermissions()
                    ) {}
                    SettingRow("📍 Konum izni ver", "Uzaktan 'cihazı bul' için") {
                        locLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION))
                    }
                    SettingRow("🔆 Parlaklık izni ver", "Uzaktan ekran karartma için (WRITE_SETTINGS)") { grantWriteSettings() }
                    SettingRow("💬 Ekran üzeri mesaj izni", "Uzaktan mesaj göstermek için (overlay)") { grantOverlay() }
                    Text("Bu izinleri yalnızca kendi kamera telefonunda ver.",
                        style = MaterialTheme.typography.labelSmall, color = Muted)
                }

                Text("Yalnızca kendi cihazlarınızda ve rızası olanların ortamında kullanın.",
                    style = MaterialTheme.typography.labelSmall, color = Muted,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                Spacer(Modifier.height(16.dp))
            }
        }

        if (pinDialog) ChangePinDialog(
            onDismiss = { pinDialog = false },
            onSave = { prefs().edit().putString("pin", it).apply(); pinDialog = false }
        )

        if (qrDialog && valid) {
            val bmp = remember(room) { QrUtil.make(room.trim()) }
            AlertDialog(
                onDismissRequest = { qrDialog = false },
                title = { Text("Eşleştirme QR'ı") },
                text = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Image(bmp.asImageBitmap(), contentDescription = "QR",
                            modifier = Modifier.size(240.dp))
                        Spacer(Modifier.height(10.dp))
                        Text("Diğer telefonda 'QR tara' ile okutun.",
                            style = MaterialTheme.typography.bodySmall, color = Muted)
                    }
                },
                confirmButton = { TextButton(onClick = { qrDialog = false }) { Text("Kapat") } }
            )
        }
    }

    // =========================== KAMERA RUNNING ===========================
    @Composable
    private fun CameraRunningScreen(room: String, onBackground: () -> Unit, onStop: () -> Unit) {
        Column(Modifier.fillMaxSize()) {
            Hero("Yayın aktif", "Oda: $room")
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.elevatedCardColors(containerColor = SurfaceC)) {
                    Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                        Dot(Accent); Spacer(Modifier.width(10.dp))
                        Column {
                            Text("Canlı yayında", fontWeight = FontWeight.SemiBold)
                            Text("Ekran kilitliyken ve arka planda çalışır; ekranda görüntü göstermez.",
                                style = MaterialTheme.typography.bodySmall, color = Muted)
                        }
                    }
                }
                Button(onClick = onBackground, shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().height(54.dp)) { Text("Arka plana al (ekranı gizle)") }
                OutlinedButton(onClick = onStop, shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().height(50.dp)) { Text("Yayını durdur") }
            }
        }
    }

    // =============================== ADMIN PIN ===============================
    @Composable
    private fun PinScreen(onOk: () -> Unit, onCancel: () -> Unit, check: (String) -> Boolean) {
        var pin by remember { mutableStateOf("") }
        var err by remember { mutableStateOf(false) }
        Column(Modifier.fillMaxSize()) {
            Hero("Admin girişi", "PIN ile korumalı")
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                SectionCard("PIN") {
                    OutlinedTextField(
                        value = pin,
                        onValueChange = { pin = it.filter { c -> c.isDigit() }.take(8); err = false },
                        isError = err, singleLine = true, shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
                    )
                    if (err) Text("Hatalı PIN", color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                }
                Button(onClick = { if (check(pin)) onOk() else err = true }, shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().height(54.dp)) { Text("Giriş") }
                TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("Vazgeç") }
            }
        }
    }

    // =============================== ADMIN VIEW ===============================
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
        var lastLoc by remember { mutableStateOf<Triple<Double, Double, Float>?>(null) }
        var msgDialog by remember { mutableStateOf(false) }
        var files by remember { mutableStateOf<JSONArray?>(null) }
        var xfer by remember { mutableStateOf<String?>(null) }
        var downloaded by remember { mutableStateOf(false) }

        val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { g ->
            if (g || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) { AlertService.start(ctx, room); alertsOn = true }
        }
        val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { g -> if (g) talking = true }

        val renderer = remember {
            SurfaceViewRenderer(ctx).apply { setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT) }
        }
        val viewer = remember {
            AdminViewer(ctx, renderer,
                onState = { s -> status = s },
                onMotion = { ts -> lastMotion = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ts)) },
                onStatus = { j -> device = j },
                onLocation = { lat, lon, acc -> lastLoc = Triple(lat, lon, acc) },
                onFiles = { arr -> files = arr },
                onTransfer = { name, pct, done, path ->
                    xfer = if (done) "$name indirildi → ${path ?: ""}" else "$name indiriliyor… %$pct"
                    downloaded = done
                })
        }
        DisposableEffect(Unit) { viewer.start(room); onDispose { viewer.stop() } }
        LaunchedEffect(talking) { viewer.talk(talking) }
        LaunchedEffect(device) { device?.let { recording = it.optBoolean("recording", recording) } }

        val sirenNow = device?.optBoolean("siren") ?: false

        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            // Üst bar
            Row(Modifier.fillMaxWidth().background(SurfaceC).padding(16.dp, 14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Canlı izleme", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                    Text("Oda: $room · $status", style = MaterialTheme.typography.bodySmall, color = Muted)
                }
                TextButton(onClick = onExit) { Text("Çıkış") }
            }

            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                lastMotion?.let {
                    Surface(color = Color(0xFF3A1D1D), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                        Text("⚠  Hareket algılandı · $it", color = Danger, fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(12.dp))
                    }
                }

                // Video
                Box(Modifier.fillMaxWidth().height(250.dp).clip(RoundedCornerShape(18.dp)).background(Color.Black),
                    contentAlignment = Alignment.Center) {
                    AndroidView(factory = { renderer }, modifier = Modifier.fillMaxSize())
                    if (recording) Surface(color = Danger, shape = RoundedCornerShape(50),
                        modifier = Modifier.align(Alignment.TopEnd).padding(10.dp)) {
                        Text("● REC", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
                    }
                }

                // Durum rozetleri
                device?.let { j ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val bat = j.optInt("battery", -1)
                        StatChip(if (bat < 0) "🔋 ?" else "🔋 %$bat" + (if (j.optBoolean("charging")) "⚡" else ""))
                        StatChip("📶 " + j.optString("network", "?"))
                        StatChip("🎥 " + j.optString("mode", "kamera"))
                    }
                }

                // Hızlı kontroller
                SectionCard("Kontrol") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CtrlButton(if (camOn) "Kamera açık" else "Kamera kapalı", camOn, Modifier.weight(1f)) {
                            camOn = !camOn; if (camOn) viewer.camOn() else viewer.camOff()
                        }
                        CtrlButton(if (micOn) "Mikrofon açık" else "Mikrofon kapalı", micOn, Modifier.weight(1f)) {
                            micOn = !micOn; if (micOn) viewer.micOn() else viewer.micOff()
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CtrlButton(if (talking) "🎙 Konuşuyor" else "🎙 Bas-konuş", talking, Modifier.weight(1f)) {
                            if (talking) talking = false
                            else if (hasPerm(Manifest.permission.RECORD_AUDIO)) talking = true
                            else micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                        CtrlButton(if (recording) "⏹ Kaydı durdur" else "⏺ Kayıt", recording, Modifier.weight(1f)) {
                            if (recording) { viewer.recStop(); recording = false } else { viewer.recStart(); recording = true }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = { viewer.switchCamera() }, Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)) { Text("Ön/Arka") }
                        OutlinedButton(onClick = { viewer.requestStatus() }, Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)) { Text("Yenile") }
                    }
                }

                // Güvenlik / cihaz
                SectionCard("Güvenlik") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CtrlButton(if (sirenNow) "🚨 Sireni durdur" else "🚨 Siren", sirenNow, Modifier.weight(1f)) {
                            if (sirenNow) viewer.sirenOff() else viewer.sirenOn()
                        }
                        OutlinedButton(onClick = { viewer.restart() }, Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)) { Text("♻️ Yeniden başlat") }
                    }
                    OutlinedButton(onClick = { viewer.lock() }, Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp)) { Text("🔒 Telefon ekranını kilitle") }
                    if (device?.optBoolean("owner") == true) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(onClick = { viewer.reboot() }, Modifier.weight(1f),
                                shape = RoundedCornerShape(14.dp)) { Text("🔁 Reboot") }
                            OutlinedButton(onClick = { viewer.stayOn(true) }, Modifier.weight(1f),
                                shape = RoundedCornerShape(14.dp)) { Text("☀️ Şarjda açık") }
                        }
                        Text("Device Owner modu etkin.", style = MaterialTheme.typography.labelSmall, color = Accent)
                    }
                    Button(
                        onClick = {
                            if (alertsOn) { AlertService.stop(ctx); alertsOn = false }
                            else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                !hasPerm(Manifest.permission.POST_NOTIFICATIONS))
                                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            else { AlertService.start(ctx, room); alertsOn = true }
                        },
                        shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()
                    ) { Text(if (alertsOn) "🔔 Bildirimler açık (kapat)" else "🔕 Hareket bildirimlerini aç") }
                }

                SectionCard("Uzaktan cihaz") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = { viewer.locate() }, Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)) { Text("📍 Konumu getir") }
                        OutlinedButton(onClick = { msgDialog = true }, Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)) { Text("💬 Mesaj gönder") }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = { viewer.dim() }, Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)) { Text("🌑 Karart") }
                        OutlinedButton(onClick = { viewer.bright() }, Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)) { Text("🔆 Parlat") }
                    }
                    OutlinedButton(onClick = { viewer.autoLock() }, Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp)) { Text("⏱ Oto-kilit (15 sn)") }
                    lastLoc?.let { (lat, lon, acc) ->
                        Surface(color = SurfaceC2, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp)) {
                                Text("📍 Konum: %.5f, %.5f (±%.0fm)".format(lat, lon, acc),
                                    style = MaterialTheme.typography.bodySmall, color = OnBg)
                                TextButton(onClick = {
                                    try {
                                        startActivity(Intent(Intent.ACTION_VIEW,
                                            Uri.parse("geo:$lat,$lon?q=$lat,$lon(Kamera)")))
                                    } catch (_: Exception) {}
                                }) { Text("Haritada aç") }
                            }
                        }
                    }
                }

                SectionCard("Kayıtlar") {
                    OutlinedButton(onClick = { viewer.requestFiles() }, modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp)) { Text("🔄 Kayıtları getir") }
                    xfer?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Accent) }
                    if (downloaded) {
                        OutlinedButton(onClick = { viewer.shareLast(ctx) }, modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp)) { Text("📤 Paylaş / gönder (uygulama seç)") }
                    }
                    val arr = files
                    if (arr == null) Text("Henüz liste alınmadı.", style = MaterialTheme.typography.bodySmall, color = Muted)
                    else if (arr.length() == 0) Text("Kayıt yok.", style = MaterialTheme.typography.bodySmall, color = Muted)
                    else {
                        for (i in 0 until arr.length()) {
                            val f = arr.optJSONObject(i) ?: continue
                            val name = f.optString("name")
                            val mb = f.optLong("size") / 1048576.0
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween) {
                                Column(Modifier.weight(1f)) {
                                    Text(name, style = MaterialTheme.typography.bodySmall, color = OnBg)
                                    Text("%.1f MB".format(mb), style = MaterialTheme.typography.labelSmall, color = Muted)
                                }
                                TextButton(onClick = { viewer.requestFile(name) }) { Text("İndir") }
                            }
                        }
                    }
                    Text("İndirilenler telefonun İndirilenler/GuvenlikKamera klasörüne kaydedilir.",
                        style = MaterialTheme.typography.labelSmall, color = Muted)
                }

                DeviceStatusCard(device)
                Spacer(Modifier.height(16.dp))
            }
        }

        if (msgDialog) {
            var txt by remember { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { msgDialog = false },
                title = { Text("Kamera telefonuna mesaj") },
                text = {
                    OutlinedTextField(value = txt, onValueChange = { txt = it },
                        placeholder = { Text("Ekranda gösterilecek mesaj") }, modifier = Modifier.fillMaxWidth())
                },
                confirmButton = {
                    TextButton(enabled = txt.isNotBlank(), onClick = {
                        viewer.sendMessage(txt.trim()); msgDialog = false
                    }) { Text("Gönder") }
                },
                dismissButton = { TextButton(onClick = { msgDialog = false }) { Text("İptal") } }
            )
        }
    }

    // =============================== Ortak bileşenler ===============================
    @Composable
    private fun Hero(title: String, subtitle: String) {
        Box(
            Modifier.fillMaxWidth().background(
                Brush.verticalGradient(listOf(Color(0xFF123A2A), MaterialTheme.colorScheme.background))
            ).padding(20.dp, 28.dp, 20.dp, 18.dp)
        ) {
            Column {
                Text("🛡  $title", fontSize = 26.sp, fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground)
                Text(subtitle, color = Accent, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }

    @Composable
    private fun SectionCard(title: String, content: @Composable ColumnScope.() -> Unit) {
        ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.elevatedCardColors(containerColor = SurfaceC)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(title.uppercase(Locale.getDefault()), style = MaterialTheme.typography.labelMedium,
                    color = Muted, fontWeight = FontWeight.SemiBold)
                content()
            }
        }
    }

    @Composable
    private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = OnBg)
            Switch(checked = checked, onCheckedChange = onChange)
        }
    }

    @Composable
    private fun SettingRow(title: String, sub: String, onClick: () -> Unit) {
        Surface(onClick = onClick, color = Color.Transparent, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(vertical = 6.dp)) {
                Text(title, color = OnBg)
                Text(sub, style = MaterialTheme.typography.bodySmall, color = Muted)
            }
        }
    }

    @Composable
    private fun ChoicePill(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
        Surface(
            onClick = onClick, modifier = modifier, shape = RoundedCornerShape(12.dp),
            color = if (selected) MaterialTheme.colorScheme.primaryContainer else SurfaceC2,
            border = if (selected) null else null
        ) {
            Text(label, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                color = if (selected) Accent else Muted, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp))
        }
    }

    @Composable
    private fun CtrlButton(label: String, active: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
        if (active) FilledTonalButton(onClick = onClick, modifier = modifier, shape = RoundedCornerShape(14.dp)) { Text(label) }
        else OutlinedButton(onClick = onClick, modifier = modifier, shape = RoundedCornerShape(14.dp)) { Text(label) }
    }

    @Composable
    private fun StatChip(text: String) {
        Surface(color = SurfaceC2, shape = RoundedCornerShape(50)) {
            Text(text, style = MaterialTheme.typography.labelMedium, color = OnBg,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
        }
    }

    @Composable
    private fun Dot(color: Color) {
        Box(Modifier.size(12.dp).clip(RoundedCornerShape(50)).background(color))
    }

    @Composable
    private fun DeviceStatusCard(j: JSONObject?) {
        SectionCard("Kamera cihazı") {
            if (j == null) { Text("Bilgi bekleniyor…", color = Muted, style = MaterialTheme.typography.bodySmall) }
            else {
                val bat = j.optInt("battery", -1)
                InfoRow("Pil", if (bat < 0) "?" else "%$bat" + (if (j.optBoolean("charging")) " ⚡şarjda" else ""))
                InfoRow("Depolama", "${j.optDouble("storageFreeGB", 0.0)} / ${j.optDouble("storageTotalGB", 0.0)} GB boş")
                InfoRow("Ağ", j.optString("network", "?") + (if (j.has("linkMbps")) " (~${j.optInt("linkMbps")} Mbps)" else ""))
                InfoRow("Kaynak", j.optString("mode", "kamera"))
                InfoRow("Kayıt", if (j.optBoolean("recording")) "⏺ Sürüyor" else "Kapalı")
                j.optString("lastRec").takeIf { it.isNotBlank() }?.let { InfoRow("Son kayıt", it) }
                InfoRow("Çalışma süresi", fmtUptime(j.optLong("uptime", 0)))
                InfoRow("Model", j.optString("model", "?"))
                InfoRow("Sürüm", j.optString("android", "?"))
            }
        }
    }

    @Composable
    private fun InfoRow(k: String, v: String) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(k, style = MaterialTheme.typography.bodySmall, color = Muted)
            Text(v, style = MaterialTheme.typography.bodyMedium, color = OnBg)
        }
    }

    private fun fmtUptime(ms: Long): String {
        val s = ms / 1000; val h = s / 3600; val m = (s % 3600) / 60
        return if (h > 0) "${h}s ${m}dk" else "${m}dk"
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
                    if (info.notes.isNotBlank()) { Spacer(Modifier.height(8.dp))
                        Text(info.notes, style = MaterialTheme.typography.bodySmall, color = Muted) }
                    if (downloading) { Spacer(Modifier.height(12.dp))
                        LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(4.dp)); Text("İndiriliyor… %$progress") }
                }
            },
            confirmButton = { TextButton(enabled = !downloading, onClick = onUpdate) { Text("Güncelle") } },
            dismissButton = { TextButton(enabled = !downloading, onClick = onLater) { Text("Daha sonra") } }
        )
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
                    OutlinedTextField(value = p1, onValueChange = { p1 = it.filter { c -> c.isDigit() }.take(8) },
                        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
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
            startActivity(Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, DeviceAdmin.component(this))
                .putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "Uzaktan ekran kilitleme için gereklidir. Yalnızca ekranı kilitler; veri silmez."))
        } catch (_: Exception) {}
    }

    private fun grantWriteSettings() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")))
        } catch (_: Exception) {}
    }

    private fun grantOverlay() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        } catch (_: Exception) {}
    }

    private fun requestIgnoreBattery(ctx: Context) {
        try {
            ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            })
        } catch (_: Exception) { ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }
}

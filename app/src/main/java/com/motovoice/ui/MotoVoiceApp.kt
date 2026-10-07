package com.motovoice.ui

import android.graphics.Bitmap
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BluetoothAudio
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.HeadsetMic
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.PhoneDisabled
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.motovoice.model.AppScreen
import com.motovoice.model.DiscoveredRoom
import com.motovoice.model.RoomSession
import com.motovoice.mesh.MeshDiagnostics
import com.motovoice.mesh.MeshLinkQuality
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

private val MotoColors = darkColorScheme(
    primary = Color(0xFFB4F34A),
    onPrimary = Color(0xFF172000),
    secondary = Color(0xFF77D5F7),
    background = Color(0xFF101418),
    surface = Color(0xFF191F24),
)

@Composable
fun MotoVoiceApp(
    viewModel: MotoVoiceViewModel,
    permissionsGranted: Boolean,
    onRequestPermissions: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onScanQr: () -> Unit,
) {
    val screen by viewModel.screen.collectAsStateWithLifecycle()
    val rooms by viewModel.rooms.collectAsStateWithLifecycle()
    val name by viewModel.displayName.collectAsStateWithLifecycle()
    val session by viewModel.session.collectAsStateWithLifecycle()
    val route by viewModel.audioRoute.collectAsStateWithLifecycle()
    val rangeStatus by viewModel.rangeStatus.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val inviteCode by viewModel.inviteCode.collectAsStateWithLifecycle()
    val meshProblem by viewModel.meshProblem.collectAsStateWithLifecycle()
    val qrSearching by viewModel.qrSearching.collectAsStateWithLifecycle()
    val noiseSuppression by viewModel.noiseSuppression.collectAsStateWithLifecycle()
    val diagnostics by viewModel.diagnostics.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            viewModel.consumeMessage()
        }
    }

    MaterialTheme(colorScheme = MotoColors) {
        if (!permissionsGranted) {
            AlertDialog(
                onDismissRequest = {},
                title = { Text("Нужны разрешения") },
                text = {
                    Text(
                        "Moto Voice не может строить mesh-сеть без доступа к микрофону, " +
                            "Bluetooth, устройствам поблизости, уведомлениям и камере.",
                    )
                },
                confirmButton = {
                    Button(onClick = onRequestPermissions) { Text("Выдать разрешения") }
                },
                dismissButton = {
                    OutlinedButton(onClick = onOpenAppSettings) { Text("Открыть настройки") }
                },
            )
        } else if (qrSearching) {
            AlertDialog(
                onDismissRequest = viewModel::cancelQrSearch,
                title = { Text("Поиск комнаты") },
                text = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator()
                        Text("  Ищу прямой mesh-узел из QR…")
                    }
                },
                confirmButton = {
                    OutlinedButton(onClick = viewModel::cancelQrSearch) { Text("Отмена") }
                },
            )
        }
        Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { padding ->
            Surface(Modifier.fillMaxSize().padding(padding)) {
                when (val current = screen) {
                    AppScreen.Lobby -> LobbyScreen(
                        name = name,
                        rooms = rooms,
                        onNameChanged = viewModel::setDisplayName,
                        onNameSaved = viewModel::saveDisplayName,
                        onCreate = viewModel::showCreateRoom,
                        onJoin = viewModel::selectRoom,
                        onScanQr = onScanQr,
                        meshProblem = meshProblem,
                        onRetryMesh = viewModel::restartDiscovery,
                        onForceScan = viewModel::forceScan,
                    )
                    AppScreen.CreateRoom -> CreateRoomScreen(
                        onBack = viewModel::back,
                        onCreate = viewModel::host,
                    )
                    is AppScreen.Password -> PasswordScreen(
                        room = current.room,
                        onBack = viewModel::back,
                        onJoin = { viewModel.join(current.room, it) },
                    )
                    AppScreen.ActiveRoom -> ActiveRoomScreen(
                        session = session,
                        audioRoute = route,
                        rangeStatus = rangeStatus,
                        diagnostics = diagnostics,
                        inviteCode = inviteCode,
                        noiseSuppression = noiseSuppression,
                        onNoiseSuppressionChanged = viewModel::setNoiseSuppression,
                        onMute = viewModel::setMuted,
                        onLeave = viewModel::leave,
                    )
                }
            }
        }
    }
}

@Composable
private fun LobbyScreen(
    name: String,
    rooms: List<DiscoveredRoom>,
    onNameChanged: (String) -> Unit,
    onNameSaved: () -> Unit,
    onCreate: () -> Unit,
    onJoin: (DiscoveredRoom) -> Unit,
    onScanQr: () -> Unit,
    meshProblem: String?,
    onRetryMesh: () -> Unit,
    onForceScan: () -> Unit,
) {
    var editingName by remember { mutableStateOf(name.isBlank()) }
    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.HeadsetMic, null, tint = MaterialTheme.colorScheme.primary)
            Text(
                " MOTO VOICE",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Black,
            )
        }
        Text("Голосовые комнаты в текущей Wi‑Fi сети", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(24.dp))
        if (editingName) {
            OutlinedTextField(
                value = name,
                onValueChange = onNameChanged,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Твоё имя") },
                singleLine = true,
            )
            OutlinedButton(
                onClick = {
                    onNameSaved()
                    if (name.isNotBlank()) editingName = false
                },
                enabled = name.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Сохранить ник") }
        } else {
            Card(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Твой ник", style = MaterialTheme.typography.bodySmall)
                        Text(name, fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(onClick = { editingName = true }) {
                        Icon(Icons.Default.Edit, null)
                        Text(" Изменить")
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        if (meshProblem != null) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp)) {
                    Text(meshProblem, color = MaterialTheme.colorScheme.onErrorContainer)
                    Text(
                        "Общая Wi‑Fi сеть не нужна: нужны только включённые радиомодули.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = onRetryMesh) { Text("Проверить снова") }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        Button(onClick = onCreate, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.Add, null)
            Text(" Создать комнату")
        }
        OutlinedButton(onClick = onScanQr, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.QrCodeScanner, null)
            Text(" Войти по QR-коду")
        }
        OutlinedButton(onClick = onForceScan, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.Refresh, null)
            Text(" Сканировать принудительно")
        }
        Spacer(Modifier.height(24.dp))
        Text("Комнаты рядом", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        if (rooms.isEmpty()) {
            Box(Modifier.fillMaxWidth().padding(vertical = 40.dp), contentAlignment = Alignment.Center) {
                Text("Пока пусто. Телефоны должны быть в одной Wi‑Fi сети.")
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(rooms, key = { it.roomId }) { room ->
                    Card(
                        onClick = { onJoin(room) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                if (room.locked) Icons.Default.Lock else Icons.Default.LockOpen,
                                contentDescription = null,
                            )
                            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                                Text(room.name, fontWeight = FontWeight.Bold)
                                Text(
                                    "Хост: ${room.hostName} · " +
                                        if (room.hops == 0) "прямой узел" else "${room.hops} переход.",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            Text("ВОЙТИ", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CreateRoomScreen(onBack: () -> Unit, onCreate: (String, String) -> Unit) {
    BackHandler(onBack = onBack)
    var roomName by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        TopAppBar(title = { Text("Новая комната") }, navigationIcon = {
            OutlinedButton(onClick = onBack, modifier = Modifier.padding(start = 8.dp)) { Text("Назад") }
        })
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            OutlinedTextField(
                roomName,
                { roomName = it.take(40) },
                Modifier.fillMaxWidth(),
                label = { Text("Название") },
                singleLine = true,
            )
            OutlinedTextField(
                password,
                { password = it.take(64) },
                Modifier.fillMaxWidth(),
                label = { Text("Пароль (необязательно)") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
            )
            Text(
                "Комната закроется, когда хост выйдет. Максимум 6 человек.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = { onCreate(roomName, password) },
                enabled = roomName.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Запустить комнату") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PasswordScreen(
    room: DiscoveredRoom,
    onBack: () -> Unit,
    onJoin: (String) -> Unit,
) {
    BackHandler(onBack = onBack)
    var password by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        TopAppBar(title = { Text(room.name) })
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Закрытая комната · хост ${room.hostName}")
            OutlinedTextField(
                value = password,
                onValueChange = { password = it.take(64) },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Пароль") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onJoin(password) }),
            )
            Button(
                onClick = { onJoin(password) },
                enabled = password.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Войти") }
            OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("Отмена") }
        }
    }
}

@Composable
private fun ActiveRoomScreen(
    session: RoomSession?,
    audioRoute: String,
    rangeStatus: String,
    diagnostics: MeshDiagnostics,
    inviteCode: String?,
    noiseSuppression: Boolean,
    onNoiseSuppressionChanged: (Boolean) -> Unit,
    onMute: (Boolean) -> Unit,
    onLeave: () -> Unit,
) {
    BackHandler(onBack = onLeave)
    var showQr by remember { mutableStateOf(false) }
    var showDiagnostics by remember { mutableStateOf(false) }
    if (showQr && inviteCode != null) {
        QrInviteDialog(inviteCode, onDismiss = { showQr = false })
    }
    if (session == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator()
                Spacer(Modifier.height(12.dp))
                Text("Подключение к комнате…")
            }
        }
        return
    }
    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Text(session.room.name, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Black)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.BluetoothAudio, null, tint = MaterialTheme.colorScheme.secondary)
            Text(" ${audioRoute.ifBlank { "Подготовка аудио…" }}")
        }
        Text(
            rangeStatus,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary,
        )
        Card(
            onClick = { showDiagnostics = !showDiagnostics },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.fillMaxWidth().padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Техническая информация", Modifier.weight(1f), fontWeight = FontWeight.Bold)
                    Icon(
                        if (showDiagnostics) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                    )
                }
                if (showDiagnostics) {
                    Spacer(Modifier.height(8.dp))
                    DiagnosticLine("Устройство", "${Build.MANUFACTURER} ${Build.MODEL}")
                    DiagnosticLine("Android", "${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT}")
                    DiagnosticLine("Транспорт", diagnostics.rangeStatus)
                    DiagnosticLine("Качество", diagnostics.quality.displayName())
                    DiagnosticLine("Nearby-соседи", diagnostics.nearbyPeers.toString())
                    DiagnosticLine("BLE LR-соседи", diagnostics.bleLongRangePeers.toString())
                    DiagnosticLine(
                        "Сигнал BLE LR",
                        diagnostics.bleSignalDbm?.let { "$it dBm · ${signalLevel(it)}" }
                            ?: "нет данных",
                    )
                    DiagnosticLine("Mesh-переходы", session.room.hops.toString())
                    DiagnosticLine(
                        "Отправка",
                        if (diagnostics.averageSendMs == 0L) "нет данных"
                        else "${diagnostics.averageSendMs} мс",
                    )
                    DiagnosticLine("Очередь пакетов", diagnostics.queuedPayloads.toString())
                    DiagnosticLine("Ошибки отправки", diagnostics.recentSendFailures.toString())
                    DiagnosticLine("Opus", diagnostics.quality.opusProfile())
                    DiagnosticLine("Jitter buffer", diagnostics.quality.jitterProfile())
                }
            }
        }
        Spacer(Modifier.height(24.dp))
        if (inviteCode != null) {
            OutlinedButton(onClick = { showQr = true }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.QrCode, null)
                Text(" Показать QR комнаты")
            }
            Spacer(Modifier.height(12.dp))
        }
        Card(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Шумодав", fontWeight = FontWeight.Bold)
                    Text(
                        "Ветер, гул двигателя и фоновый шум",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(
                    checked = noiseSuppression,
                    onCheckedChange = onNoiseSuppressionChanged,
                )
            }
        }
        Text(
            "Адаптивное качество активно",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(12.dp))
        Text("В разговоре · ${session.participants.size}/6", fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(session.participants, key = { it.id }) { person ->
                Card(
                    Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(if (person.muted) Icons.Default.MicOff else Icons.Default.Mic, null)
                        Text(person.name, Modifier.weight(1f).padding(horizontal = 12.dp))
                        if (person.isHost) {
                            Text("ХОСТ", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Black)
                        }
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledIconButton(onClick = { onMute(!session.isMuted) }) {
                Icon(if (session.isMuted) Icons.Default.MicOff else Icons.Default.Mic, "Микрофон")
            }
            Button(onClick = onLeave) {
                Icon(Icons.Default.PhoneDisabled, null)
                Text(" Выйти")
            }
        }
    }
}

private fun signalLevel(dbm: Int): String = when {
    dbm >= -60 -> "отличный"
    dbm >= -75 -> "хороший"
    dbm >= -85 -> "средний"
    dbm >= -95 -> "слабый"
    else -> "очень слабый"
}

@Composable
private fun DiagnosticLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall)
        Text(value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
    }
}

private fun MeshLinkQuality.displayName() = when (this) {
    MeshLinkQuality.GOOD -> "хорошее"
    MeshLinkQuality.FAIR -> "среднее"
    MeshLinkQuality.POOR -> "плохое"
}

private fun MeshLinkQuality.opusProfile() = when (this) {
    MeshLinkQuality.GOOD -> "24 кбит/с · пакет 40 мс"
    MeshLinkQuality.FAIR -> "18 кбит/с · FEC · пакет 60 мс"
    MeshLinkQuality.POOR -> "12 кбит/с · FEC · пакет 80 мс"
}

private fun MeshLinkQuality.jitterProfile() = when (this) {
    MeshLinkQuality.GOOD -> "80–240 мс, адаптивный"
    MeshLinkQuality.FAIR -> "120–240 мс, адаптивный"
    MeshLinkQuality.POOR -> "180–240 мс, адаптивный"
}

@Composable
private fun QrInviteDialog(code: String, onDismiss: () -> Unit) {
    val bitmap = remember(code) {
        val matrix = QRCodeWriter().encode(code, BarcodeFormat.QR_CODE, 768, 768)
        Bitmap.createBitmap(768, 768, Bitmap.Config.ARGB_8888).apply {
            for (y in 0 until 768) {
                for (x in 0 until 768) {
                    setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
                }
            }
        }.asImageBitmap()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("QR-код комнаты") },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Image(bitmap, "QR-код для входа", Modifier.fillMaxWidth())
                Text("Участник должен находиться рядом с любым узлом mesh-сети.")
            }
        },
        confirmButton = { Button(onClick = onDismiss) { Text("Готово") } },
    )
}

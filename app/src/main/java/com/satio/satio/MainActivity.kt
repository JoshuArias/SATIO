package com.satio.satio

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.satio.satio.ads.RewardedAdManager
import com.satio.satio.data.HistoryEntry
import com.satio.satio.data.SatioStore
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private const val PRIVACY_URL = "https://joshuarias.github.io/sat.io/"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { SatioAppRoot() } }
    }
}

private enum class Screen { HOME, HISTORY, SETTINGS }

@Composable
private fun SatioAppRoot() {
    var screen by remember { mutableStateOf(Screen.HOME) }

    Column(modifier = Modifier.fillMaxSize()) {
        TopBar(
            screen = screen,
            onHome = { screen = Screen.HOME },
            onHistory = { screen = Screen.HISTORY },
            onSettings = { screen = Screen.SETTINGS }
        )

        when (screen) {
            Screen.HOME -> HomeScreen()
            Screen.HISTORY -> HistoryScreen()
            Screen.SETTINGS -> SettingsScreen()
        }
    }
}

@Composable
private fun TopBar(
    screen: Screen,
    onHome: () -> Unit,
    onHistory: () -> Unit,
    onSettings: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        FilterChip(selected = screen == Screen.HOME, onClick = onHome, label = { Text("Inicio") })
        FilterChip(selected = screen == Screen.HISTORY, onClick = onHistory, label = { Text("Historial") })
        FilterChip(selected = screen == Screen.SETTINGS, onClick = onSettings, label = { Text("Ajustes") })
    }
}

@Composable
private fun HomeScreen() {
    val context = LocalContext.current
    val activity = context as ComponentActivity
    val scope = rememberCoroutineScope()

    val store = remember { SatioStore(context) }

    // Si tienes lifecycle runtime, usa collectAsStateWithLifecycle (mejor)
    // val ui by store.uiState.collectAsStateWithLifecycle()

    val ui by store.uiState.collectAsState(
        initial = SatioStore.UiState(
            points = 0, level = 1,
            adsToday = 0, adsTodayLimit = 10,
            sessionAds = 0, sessionAdsLimit = 5,
            cooldownLeftSec = 0, sessionLockLeftMin = 0,
            streakDays = 0, statusText = "Listo",
            smallBoxesAvailable = 0, mediumBoxesAvailable = 0, largeBoxesAvailable = 0,
            canRequestWithdraw = false, withdrawReason = "", withdrawStatus = "NONE",
            withdrawReward = "", withdrawEmail = "", withdrawCode = ""
        )
    )

    val adManager = remember { RewardedAdManager(context) }

    var adStatus by remember { mutableStateOf("Cargando anuncio...") }
    var showWithdrawDialog by remember { mutableStateOf(false) }
    var snackMsg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    // ✅ Un solo arranque
    LaunchedEffect(store) {
        store.onSessionStart()
        store.ensureInitializedAndDailyBonus()

        // ✅ Nuevo: inicia listeners internos (usuario + withdraw) y el ticker del countdown
        store.startRealtime() // <-- esta función la agregas en SatioStore
    }

    // precarga ad
    LaunchedEffect(adManager) {
        adManager.load(
            onLoaded = { adStatus = "Anuncio listo" },
            onFailed = { err -> adStatus = "Error al cargar: $err" }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(text = "SATIO", fontWeight = FontWeight.Bold)

        Surface(
            tonalElevation = 2.dp,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("Puntos: ${ui.points}")
                Text("Nivel: ${ui.level}")
                Text("Hoy: ${ui.adsToday} / ${ui.adsTodayLimit} anuncios")
                Text("Sesión: ${ui.sessionAds} / ${ui.sessionAdsLimit} anuncios")
                Text("Cooldown: ${if (ui.cooldownLeftSec > 0) "${ui.cooldownLeftSec}s" else "Listo"}")
                Text("Racha: ${ui.streakDays} días")
                Text("Estado: ${ui.statusText}")
            }
        }

        Text("Ads: $adStatus")

        Button(
            enabled = !busy
                    && ui.cooldownLeftSec == 0
                    && ui.sessionLockLeftMin == 0
                    && ui.adsToday < ui.adsTodayLimit
                    && ui.sessionAds < ui.sessionAdsLimit
                    && ui.statusText == "Listo",
            onClick = {
                scope.launch {
                    busy = true

                    val (ok, reason) = store.canWatchAdNow()
                    if (!ok) {
                        snackMsg = reason
                        busy = false
                        return@launch
                    }

                    adManager.show(
                        activity = activity,
                        onUserEarned = { _ ->
                            // ✅ Aquí debe sumar puntos y escribir a Firestore de forma atómica
                            scope.launch { snackMsg = store.onAdRewardEarned() }
                        },
                        onNotReady = {
                            adStatus = "Aún no hay anuncio. Intentando cargar..."
                            adManager.load(
                                onLoaded = { adStatus = "Anuncio listo" },
                                onFailed = { err -> adStatus = "Error al cargar: $err" }
                            )
                            busy = false
                        },
                        onClosed = {
                            adManager.load(
                                onLoaded = { adStatus = "Anuncio listo" },
                                onFailed = { err -> adStatus = "Error al cargar: $err" }
                            )
                            busy = false
                        }
                    )
                }
            }
        ) { Text("Ver anuncio (+3)") }

        Text(
            text = "Importante: no necesitas dar click. Solo ver el anuncio para acumular.",
            style = MaterialTheme.typography.bodySmall
        )

        Divider()

        Text(text = "Cajas sorpresa", fontWeight = FontWeight.SemiBold)

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                enabled = ui.smallBoxesAvailable > 0,
                onClick = { scope.launch { snackMsg = store.openBox(SatioStore.BoxType.SMALL) } }
            ) { Text("Pequeña (${ui.smallBoxesAvailable})") }

            OutlinedButton(
                enabled = ui.mediumBoxesAvailable > 0,
                onClick = { scope.launch { snackMsg = store.openBox(SatioStore.BoxType.MEDIUM) } }
            ) { Text("Media (${ui.mediumBoxesAvailable})") }

            OutlinedButton(
                enabled = ui.largeBoxesAvailable > 0,
                onClick = { scope.launch { snackMsg = store.openBox(SatioStore.BoxType.LARGE) } }
            ) { Text("Grande (${ui.largeBoxesAvailable})") }
        }

        Text(
            text = "Se desbloquean por constancia: pequeña cada 100 anuncios, media cada 300, grande cada 1000.",
            style = MaterialTheme.typography.bodySmall
        )

        Divider()

        Text(text = "Canjes", fontWeight = FontWeight.SemiBold)
        Text(
            text = "Mínimo: 5000 puntos ($5). Nivel 2+. 14 días. 1 cada 30 días.",
            style = MaterialTheme.typography.bodySmall
        )
        Text(text = "Estado actual: ${prettyWithdraw(ui.withdrawStatus)}")

        if (ui.withdrawStatus == "DELIVERED" && ui.withdrawCode.isNotBlank()) {
            Surface(
                tonalElevation = 2.dp,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Tu código:", fontWeight = FontWeight.SemiBold)
                    Text(ui.withdrawCode)
                    Text("Guárdalo. Si tienes problemas, contáctanos.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        Button(
            enabled = ui.canRequestWithdraw,
            onClick = { showWithdrawDialog = true }
        ) { Text("Solicitar canje ($5)") }

        Text(text = ui.withdrawReason, style = MaterialTheme.typography.bodySmall)

        snackMsg?.let { msg ->
            Surface(
                tonalElevation = 2.dp,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth()
            ) { Text(text = msg, modifier = Modifier.padding(12.dp)) }
        }
    }

    if (showWithdrawDialog) {
        WithdrawDialogSimple(
            initialEmail = ui.withdrawEmail,
            onDismiss = { showWithdrawDialog = false },
            onSubmit = { reward, email ->
                scope.launch {
                    val msg = store.requestWithdraw(rewardType = reward, email = email)
                    snackMsg = msg
                    showWithdrawDialog = false
                }
            }
        )
    }
}


/**
 * Versión SIMPLE del selector (NO usa ExposedDropdownMenuBox ni menuAnchor),
 * para evitar crashes por incompatibilidad de versiones.
 */
@Composable
private fun WithdrawDialogSimple(
    initialEmail: String,
    onDismiss: () -> Unit,
    onSubmit: (reward: String, email: String) -> Unit
) {
    var email by remember { mutableStateOf(initialEmail) }
    var reward by remember { mutableStateOf("AMAZON") }
    var menuOpen by remember { mutableStateOf(false) }

    fun rewardLabel(code: String): String = when (code) {
        "AMAZON" -> "Amazon"
        "GOOGLE_PLAY" -> "Google Play"
        "STEAM" -> "Steam"
        else -> code
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Solicitar canje ($5)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Selecciona tu recompensa y escribe el correo donde se entregará el código.")

                Box {
                    OutlinedButton(
                        onClick = { menuOpen = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Gift card: ${rewardLabel(reward)}")
                    }

                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Amazon") },
                            onClick = { reward = "AMAZON"; menuOpen = false }
                        )
                        DropdownMenuItem(
                            text = { Text("Google Play") },
                            onClick = { reward = "GOOGLE_PLAY"; menuOpen = false }
                        )
                        DropdownMenuItem(
                            text = { Text("Steam") },
                            onClick = { reward = "STEAM"; menuOpen = false }
                        )
                    }
                }

                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text("Correo para entrega") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )

                Text("Proceso manual: Pendiente → Aprobado → Entregado.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { Button(onClick = { onSubmit(reward, email) }) { Text("Enviar solicitud") } },
        dismissButton = { OutlinedButton(onClick = onDismiss) { Text("Cancelar") } }
    )
}

@Composable
private fun HistoryScreen() {
    val context = LocalContext.current
    val store = remember { SatioStore(context) }
    val history by store.history.collectAsState(initial = emptyList())

    Column(
        modifier = Modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(text = "Historial", fontWeight = FontWeight.Bold)

        if (history.isEmpty()) {
            Text(text = "Aún no hay actividad registrada.")
            return@Column
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(history) { item -> HistoryRow(item) }
        }
    }
}

@Composable
private fun HistoryRow(item: HistoryEntry) {
    val dateText = remember(item.timestampMs) { formatDateTime(item.timestampMs) }

    Surface(
        tonalElevation = 2.dp,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(text = item.title, fontWeight = FontWeight.SemiBold)
            Text(text = item.subtitle, style = MaterialTheme.typography.bodySmall)
            Text(text = dateText, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun SettingsScreen() {
    val context = LocalContext.current

    Column(
        modifier = Modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(text = "Ajustes", fontWeight = FontWeight.Bold)

        Text(text = "Privacidad")
        Button(onClick = {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_URL))
            context.startActivity(intent)
        }) { Text("Abrir Privacy Policy") }

        Divider()

        Text(text = "Contacto")
        Text(text = "support@satio.app")
    }
}

private fun formatDateTime(ts: Long): String {
    if (ts <= 0L) return "N/A"
    val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    sdf.timeZone = TimeZone.getDefault()
    return sdf.format(Date(ts))
}

private fun prettyWithdraw(status: String): String {
    return when (status) {
        "NONE" -> "Sin solicitud activa."
        "PENDING" -> "Pendiente (revisión manual)."
        "APPROVED" -> "Aprobado."
        "DELIVERED" -> "Entregado."
        else -> status
    }
}
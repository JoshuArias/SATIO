package com.satio.satio.data

import android.content.Context
import android.provider.Settings
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Calendar
import java.util.UUID
import kotlin.math.max
import kotlin.random.Random

private val Context.dataStore by preferencesDataStore(name = "satio_store_v1")

class SatioStore(private val context: Context) {

    private val db: FirebaseFirestore = FirebaseFirestore.getInstance()

    companion object {
        // Blueprint constants
        private const val POINTS_PER_AD = 3

        private const val COOLDOWN_SECONDS = 35
        private const val SESSION_ADS_MAX = 5
        private const val SESSION_LOCK_HOURS = 2

        private const val WITHDRAW_MIN_POINTS = 5000
        private const val WITHDRAW_MIN_LEVEL = 2
        private const val WITHDRAW_MIN_DAYS_SINCE_REG = 14
        private const val WITHDRAW_COOLDOWN_DAYS = 30

        private const val SMALL_BOX_EVERY = 100
        private const val MEDIUM_BOX_EVERY = 300
        private const val LARGE_BOX_EVERY = 1000

        private const val HISTORY_MAX_ITEMS = 200

        // Anti time tampering (simple v1)
        private const val TIME_DRIFT_TOLERANCE_MS = 2 * 60 * 1000L // 2 minutes

        // Keys
        private val K_POINTS = intPreferencesKey("points")
        private val K_ADS_TODAY = intPreferencesKey("ads_today")
        private val K_SESSION_ADS = intPreferencesKey("session_ads")

        private val K_NEXT_AD_AT = longPreferencesKey("next_ad_at")
        private val K_SESSION_LOCK_UNTIL = longPreferencesKey("session_lock_until")

        private val K_DAY_STAMP = intPreferencesKey("day_stamp") // yyyyMMdd
        private val K_REG_AT = longPreferencesKey("registered_at")

        private val K_LAST_BONUS_DAY = intPreferencesKey("last_bonus_day") // yyyyMMdd
        private val K_STREAK = intPreferencesKey("streak")

        private val K_TOTAL_ADS_LIFETIME = intPreferencesKey("total_ads_lifetime")

        private val K_SMALL_OPENED = intPreferencesKey("small_opened")
        private val K_MEDIUM_OPENED = intPreferencesKey("medium_opened")
        private val K_LARGE_OPENED = intPreferencesKey("large_opened")

        private val K_WITHDRAW_STATUS = stringPreferencesKey("withdraw_status") // NONE/PENDING/APPROVED/DELIVERED
        private val K_WITHDRAW_REQUESTED_AT = longPreferencesKey("withdraw_requested_at")
        private val K_WITHDRAW_LAST_AT = longPreferencesKey("withdraw_last_at") // cooldown 30d

        private val K_WITHDRAW_REWARD = stringPreferencesKey("withdraw_reward") // AMAZON/GOOGLE_PLAY/STEAM
        private val K_WITHDRAW_EMAIL = stringPreferencesKey("withdraw_email")
        private val K_WITHDRAW_DEVICE = stringPreferencesKey("withdraw_device")

        private val K_WITHDRAW_REQUEST_ID = stringPreferencesKey("withdraw_request_id") // Firestore doc id
        private val K_WITHDRAW_CODE = stringPreferencesKey("withdraw_code") // delivered code

        private val K_HISTORY_JSON = stringPreferencesKey("history_json")

        // stable install id
        private val K_DEVICE_INSTALL_ID = stringPreferencesKey("device_install_id")

        // metrics
        private val K_TOTAL_POINTS_EARNED = intPreferencesKey("m_total_points_earned")
        private val K_FIRST_AD_AT = longPreferencesKey("m_first_ad_at")
        private val K_SESSIONS_STARTED = intPreferencesKey("m_sessions_started")

        // anti time manipulation
        private val K_LAST_KNOWN_TIME = longPreferencesKey("m_last_known_time")
        private val K_TIME_TAMPERED = booleanPreferencesKey("m_time_tampered")
        private val K_TIME_TAMPERED_AT = longPreferencesKey("m_time_tampered_at")

        private val K_LAST_SYNC_AT = longPreferencesKey("m_last_sync_at")

        // ✅ NUEVO: para evitar pisar con snapshots viejos
        private val K_REMOTE_USER_UPDATED_AT = longPreferencesKey("remote_user_updated_at")
        private val K_REMOTE_WITHDRAW_UPDATED_AT = longPreferencesKey("remote_withdraw_updated_at")
    }

    // ---------- Realtime engine (NEW) ----------
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val clockMs = MutableStateFlow(System.currentTimeMillis())

    private var realtimeStarted = false
    private var clockJob: Job? = null

    private var userReg: ListenerRegistration? = null
    private var withdrawReg: ListenerRegistration? = null
    private var withdrawWatcherJob: Job? = null

    /**
     * ✅ Llamar una sola vez (por ejemplo desde HomeScreen en LaunchedEffect).
     *
     * Hace 3 cosas:
     * 1) Arranca un clock interno que emite cada 1s => UI se refresca (cooldown/lockdown) sin escribir en DataStore.
     * 2) Listener realtime de users/{installId} => aplica puntos/nivel remotos con protección contra "snapshots viejos".
     * 3) Listener realtime withdraw_requests/{requestId} que se reinicia si cambia el requestId.
     */
    suspend fun startRealtime() {
        if (realtimeStarted) return
        realtimeStarted = true

        // 1) Clock cada 1s (sin DataStore writes)
        clockJob = storeScope.launch {
            while (true) {
                clockMs.value = System.currentTimeMillis()
                delay(1000L)
            }
        }

        val installId = getInstallId()

        // 2) Listener del usuario
        userReg?.remove()
        userReg = userDoc(installId).addSnapshotListener { snap, _ ->
            if (snap == null || !snap.exists()) return@addSnapshotListener

            val points = (snap.getLong("points") ?: 0L).toInt()
            val level = (snap.getLong("level") ?: computeLevel(points).toLong()).toInt()
            val updatedAt = snap.getLong("updatedAtMs") ?: 0L

            storeScope.launch {
                applyRemoteUserUpdate(
                    RemoteUser(
                        installId = installId,
                        points = points,
                        level = level,
                        updatedAtMs = updatedAt
                    )
                )
            }
        }

        // 3) Watcher del requestId para (re)enganchar listener de withdraw
        withdrawWatcherJob?.cancel()
        withdrawWatcherJob = storeScope.launch {
            context.dataStore.data
                .map { it[K_WITHDRAW_REQUEST_ID].orEmpty() }
                .distinctUntilChanged()
                .collect { requestId ->
                    // reinicia listener
                    withdrawReg?.remove()
                    withdrawReg = null

                    if (requestId.isBlank()) return@collect

                    withdrawReg = withdrawDoc(requestId).addSnapshotListener { snap, _ ->
                        if (snap == null || !snap.exists()) return@addSnapshotListener

                        val status = (snap.getString("status") ?: "PENDING").uppercase()
                        val code = snap.getString("code")
                        val updatedAt = snap.getLong("updatedAtMs") ?: 0L

                        storeScope.launch {
                            applyRemoteWithdrawUpdate(
                                RemoteWithdraw(
                                    requestId = requestId,
                                    status = status,
                                    code = code,
                                    updatedAtMs = updatedAt
                                )
                            )
                        }
                    }
                }
        }
    }

    /** Útil si luego quieres detener listeners al salir / logout. */
    fun stopRealtime() {
        realtimeStarted = false
        clockJob?.cancel()
        clockJob = null

        withdrawWatcherJob?.cancel()
        withdrawWatcherJob = null

        userReg?.remove()
        userReg = null

        withdrawReg?.remove()
        withdrawReg = null
    }

    // ---------- Public UI State ----------
    data class UiState(
        val points: Int,
        val level: Int,
        val adsToday: Int,
        val adsTodayLimit: Int,
        val sessionAds: Int,
        val sessionAdsLimit: Int,
        val cooldownLeftSec: Int,
        val sessionLockLeftMin: Int,
        val streakDays: Int,
        val statusText: String,

        val smallBoxesAvailable: Int,
        val mediumBoxesAvailable: Int,
        val largeBoxesAvailable: Int,

        val canRequestWithdraw: Boolean,
        val withdrawReason: String,
        val withdrawStatus: String,

        val withdrawReward: String,
        val withdrawEmail: String,

        // remoto / entrega
        val withdrawCode: String
    )

    data class Metrics(
        val points: Int,
        val level: Int,
        val adsToday: Int,
        val adsLifetime: Int,
        val totalPointsEarned: Int,
        val sessionsStarted: Int,
        val firstAdAtMs: Long,
        val registeredAtMs: Long,
        val withdrawStatus: String,
        val withdrawEmail: String,
        val withdrawReward: String,
        val deviceFingerprint: String,
        val installId: String,
        val lastKnownTimeMs: Long,
        val timeTampered: Boolean,
        val timeTamperedAtMs: Long,
        val lastSyncAtMs: Long
    )

    data class RemoteWithdraw(
        val requestId: String,
        val status: String,     // PENDING/APPROVED/DELIVERED/REJECTED
        val code: String?,      // if DELIVERED
        val updatedAtMs: Long
    )

    data class RemoteUser(
        val installId: String,
        val points: Int,
        val level: Int,
        val updatedAtMs: Long
    )

    /**
     * ✅ IMPORTANTE:
     * Antes tu uiState solo se recalculaba cuando DataStore cambiaba.
     * Ahora se recalcula cada 1s gracias al clockMs => cooldown/lockdown se ve en tiempo real.
     */
    val uiState: Flow<UiState> = combine(context.dataStore.data, clockMs) { p, nowMs ->
        val now = nowMs
        val todayStamp = dayStamp()
        val storedDay = p[K_DAY_STAMP] ?: todayStamp

        val points = p[K_POINTS] ?: 0
        val level = computeLevel(points)

        val adsToday = if (storedDay == todayStamp) (p[K_ADS_TODAY] ?: 0) else 0
        val sessionAds = if (storedDay == todayStamp) (p[K_SESSION_ADS] ?: 0) else 0

        val adsTodayLimit = dailyLimitByLevel(level)
        val nextAdAt = p[K_NEXT_AD_AT] ?: 0L
        val sessionLockUntil = p[K_SESSION_LOCK_UNTIL] ?: 0L

        val cooldownLeft = max(0, ((nextAdAt - now) / 1000L).toInt())
        val lockLeftMin = max(0, ((sessionLockUntil - now) / 60000L).toInt())

        val streak = p[K_STREAK] ?: 0

        val totalAdsLifetime = p[K_TOTAL_ADS_LIFETIME] ?: 0
        val smallOpened = p[K_SMALL_OPENED] ?: 0
        val mediumOpened = p[K_MEDIUM_OPENED] ?: 0
        val largeOpened = p[K_LARGE_OPENED] ?: 0

        val smallAvail = max(0, (totalAdsLifetime / SMALL_BOX_EVERY) - smallOpened)
        val mediumAvail = max(0, (totalAdsLifetime / MEDIUM_BOX_EVERY) - mediumOpened)
        val largeAvail = max(0, (totalAdsLifetime / LARGE_BOX_EVERY) - largeOpened)

        val withdrawStatus = p[K_WITHDRAW_STATUS] ?: "NONE"
        val regAt = p[K_REG_AT] ?: 0L
        val daysSinceReg = if (regAt > 0) ((now - regAt) / (24L * 60L * 60L * 1000L)).toInt() else 0
        val lastWithdrawAt = p[K_WITHDRAW_LAST_AT] ?: 0L
        val daysSinceLastWithdraw = if (lastWithdrawAt > 0) ((now - lastWithdrawAt) / (24L * 60L * 60L * 1000L)).toInt() else 9999

        val canByPoints = points >= WITHDRAW_MIN_POINTS
        val canByLevel = level >= WITHDRAW_MIN_LEVEL
        val canByDays = daysSinceReg >= WITHDRAW_MIN_DAYS_SINCE_REG
        val canByCooldown = daysSinceLastWithdraw >= WITHDRAW_COOLDOWN_DAYS
        val canByStatus = withdrawStatus == "NONE" || withdrawStatus == "DELIVERED"

        val canRequestWithdrawBase = canByPoints && canByLevel && canByDays && canByCooldown && canByStatus

        val withdrawReasonBase = when {
            !canByPoints -> "Necesitas mínimo $WITHDRAW_MIN_POINTS puntos ($5)."
            !canByLevel -> "Necesitas mínimo nivel $WITHDRAW_MIN_LEVEL."
            !canByDays -> "Necesitas mínimo $WITHDRAW_MIN_DAYS_SINCE_REG días desde registro."
            !canByCooldown -> "Solo 1 canje cada $WITHDRAW_COOLDOWN_DAYS días."
            !canByStatus -> "Ya tienes una solicitud en proceso."
            else -> "Listo para solicitar canje."
        }

        val lastKnownTime = p[K_LAST_KNOWN_TIME] ?: now
        val timeError = (now + TIME_DRIFT_TOLERANCE_MS) < lastKnownTime || (p[K_TIME_TAMPERED] == true)

        val statusText = when {
            timeError -> "Error de hora del dispositivo"
            lockLeftMin > 0 -> "Bloqueo sesión: ${lockLeftMin} min"
            cooldownLeft > 0 -> "Cooldown: ${cooldownLeft}s"
            adsToday >= adsTodayLimit -> "Límite diario alcanzado"
            sessionAds >= SESSION_ADS_MAX -> "Sesión completa"
            else -> "Listo"
        }

        UiState(
            points = points,
            level = level,
            adsToday = adsToday,
            adsTodayLimit = adsTodayLimit,
            sessionAds = sessionAds,
            sessionAdsLimit = SESSION_ADS_MAX,
            cooldownLeftSec = cooldownLeft,
            sessionLockLeftMin = lockLeftMin,
            streakDays = streak,
            statusText = statusText,

            smallBoxesAvailable = smallAvail,
            mediumBoxesAvailable = mediumAvail,
            largeBoxesAvailable = largeAvail,

            canRequestWithdraw = canRequestWithdrawBase && !timeError,
            withdrawReason = if (timeError) "Corrige la hora del dispositivo para continuar." else withdrawReasonBase,
            withdrawStatus = withdrawStatus,

            withdrawReward = p[K_WITHDRAW_REWARD] ?: "",
            withdrawEmail = p[K_WITHDRAW_EMAIL] ?: "",

            withdrawCode = p[K_WITHDRAW_CODE] ?: ""
        )
    }

    val history: Flow<List<HistoryEntry>> = context.dataStore.data.map { p ->
        parseHistory(p[K_HISTORY_JSON])
    }

    // ---------- Cloud ----------
    private fun userDoc(installId: String) = db.collection("users").document(installId)
    private fun withdrawDoc(requestId: String) = db.collection("withdraw_requests").document(requestId)
    private fun adEventDoc(eventId: String) = db.collection("ad_events").document(eventId)

    private suspend fun getInstallId(): String {
        val p = context.dataStore.data.first()
        val current = p[K_DEVICE_INSTALL_ID]
        if (!current.isNullOrBlank()) return current
        val newId = UUID.randomUUID().toString()
        context.dataStore.edit { prefs -> prefs[K_DEVICE_INSTALL_ID] = newId }
        return newId
    }

    // ---------- Metrics ----------
    suspend fun getMetrics(): Metrics {
        val p = context.dataStore.data.first()
        val now = System.currentTimeMillis()

        val points = p[K_POINTS] ?: 0
        val level = computeLevel(points)

        val installId = p[K_DEVICE_INSTALL_ID] ?: "unknown"
        val deviceFp = if (installId == "unknown") "unknown" else sha256(installId).take(16)

        return Metrics(
            points = points,
            level = level,
            adsToday = p[K_ADS_TODAY] ?: 0,
            adsLifetime = p[K_TOTAL_ADS_LIFETIME] ?: 0,
            totalPointsEarned = p[K_TOTAL_POINTS_EARNED] ?: 0,
            sessionsStarted = p[K_SESSIONS_STARTED] ?: 0,
            firstAdAtMs = p[K_FIRST_AD_AT] ?: 0L,
            registeredAtMs = p[K_REG_AT] ?: 0L,
            withdrawStatus = p[K_WITHDRAW_STATUS] ?: "NONE",
            withdrawEmail = p[K_WITHDRAW_EMAIL] ?: "",
            withdrawReward = p[K_WITHDRAW_REWARD] ?: "",
            deviceFingerprint = deviceFp,
            installId = installId,
            lastKnownTimeMs = p[K_LAST_KNOWN_TIME] ?: now,
            timeTampered = p[K_TIME_TAMPERED] ?: false,
            timeTamperedAtMs = p[K_TIME_TAMPERED_AT] ?: 0L,
            lastSyncAtMs = p[K_LAST_SYNC_AT] ?: 0L
        )
    }

    /**
     * IMPORTANT:
     * - NO sobrescribimos "points" en Cloud con valores locales.
     * - Esto evita que local pise Cloud.
     */
    suspend fun syncUserMetricsToCloud(reason: String = "heartbeat") {
        val now = System.currentTimeMillis()
        val m = getMetrics()
        if (m.installId == "unknown") return

        val payload = hashMapOf(
            "installId" to m.installId,
            "deviceFingerprint" to m.deviceFingerprint,

            // NO points/level aquí

            "adsToday" to m.adsToday,
            "adsLifetime" to m.adsLifetime,
            "totalPointsEarned" to m.totalPointsEarned,
            "sessionsStarted" to m.sessionsStarted,
            "firstAdAtMs" to m.firstAdAtMs,
            "registeredAtMs" to m.registeredAtMs,
            "withdrawStatus" to m.withdrawStatus,
            "withdrawReward" to m.withdrawReward,
            "withdrawEmail" to m.withdrawEmail,
            "timeTampered" to m.timeTampered,
            "timeTamperedAtMs" to m.timeTamperedAtMs,
            "lastKnownTimeMs" to m.lastKnownTimeMs,
            "updatedAtMs" to now,
            "updateReason" to reason
        )

        userDoc(m.installId).set(payload, SetOptions.merge())
        context.dataStore.edit { prefs -> prefs[K_LAST_SYNC_AT] = now }
    }

    /**
     * Observa users/{installId} para refrescar puntos (si lo ocupas como Flow).
     * NOTA: startRealtime() ya lo hace internamente.
     */
    fun observeRemoteUser(): Flow<RemoteUser?> = callbackFlow {
        val installId = runBlocking { getInstallId() }

        var reg: ListenerRegistration? = null
        reg = userDoc(installId).addSnapshotListener { snap, _ ->
            if (snap == null || !snap.exists()) return@addSnapshotListener

            val points = (snap.getLong("points") ?: 0L).toInt()
            val level = (snap.getLong("level") ?: computeLevel(points).toLong()).toInt()
            val updatedAt = snap.getLong("updatedAtMs") ?: 0L

            trySend(RemoteUser(installId = installId, points = points, level = level, updatedAtMs = updatedAt))
        }

        awaitClose { reg?.remove() }
    }

    /**
     * ✅ Protegido: solo aplica si updatedAtMs es >= al último remote aplicado.
     * Evita que un snapshot viejo te regrese puntos a un valor anterior.
     */
    suspend fun applyRemoteUserUpdate(remote: RemoteUser) {
        context.dataStore.edit { prefs ->
            val lastRemote = prefs[K_REMOTE_USER_UPDATED_AT] ?: 0L
            if (remote.updatedAtMs in 1..lastRemote) return@edit

            prefs[K_REMOTE_USER_UPDATED_AT] = remote.updatedAtMs
            prefs[K_POINTS] = remote.points
            // level siempre derivado, pero si quieres guardarlo en cloud está ok.
        }
    }

    /**
     * Reward +3 SIN Blaze:
     * - Crea ad_events/{eventId}
     * - Actualiza users/{installId} con points +3
     */
    private suspend fun awardAdPointsCloud(): Boolean {
        val installId = getInstallId()
        val eventId = UUID.randomUUID().toString()

        return try {
            db.runTransaction { tx ->
                val userRef = userDoc(installId)
                val userSnap = tx.get(userRef)

                val currentPoints = (userSnap.getLong("points") ?: 0L).toInt()
                val nextPoints = currentPoints + POINTS_PER_AD
                val nextLevel = computeLevel(nextPoints)

                val eventRef = adEventDoc(eventId)
                tx.set(
                    eventRef,
                    mapOf(
                        "eventId" to eventId,
                        "installId" to installId,
                        "type" to "AD_REWARDED"
                    ),
                    SetOptions.merge()
                )

                val now = System.currentTimeMillis()
                val nextAllowed = now + 35000L

                tx.set(
                    userRef,
                    mapOf(
                        "points" to nextPoints,
                        "level" to nextLevel,
                        "lastAdEventId" to eventId,
                        "lastAdAtMs" to now,
                        "nextAdAllowedAtMs" to nextAllowed,
                        "updatedAtMs" to now,
                        "updateReason" to "ad_reward"
                    ),
                    SetOptions.merge()
                )
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    // ---------- Withdraw observer ----------
    fun observeRemoteWithdraw(): Flow<RemoteWithdraw?> = callbackFlow {
        val p = context.dataStore.data.first()
        val requestId = p[K_WITHDRAW_REQUEST_ID].orEmpty()
        if (requestId.isBlank()) {
            trySend(null)
            close()
            return@callbackFlow
        }

        var reg: ListenerRegistration? = null
        reg = withdrawDoc(requestId).addSnapshotListener { snap, _ ->
            if (snap == null || !snap.exists()) return@addSnapshotListener

            val status = (snap.getString("status") ?: "PENDING").uppercase()
            val code = snap.getString("code")
            val updatedAt = snap.getLong("updatedAtMs") ?: 0L

            trySend(RemoteWithdraw(requestId = requestId, status = status, code = code, updatedAtMs = updatedAt))
        }

        awaitClose { reg?.remove() }
    }

    /**
     * ✅ Protegido: solo aplica si updatedAtMs es >= al último remote aplicado.
     */
    suspend fun applyRemoteWithdrawUpdate(remote: RemoteWithdraw) {
        context.dataStore.edit { prefs ->
            val lastRemote = prefs[K_REMOTE_WITHDRAW_UPDATED_AT] ?: 0L
            if (remote.updatedAtMs in 1..lastRemote) return@edit

            prefs[K_REMOTE_WITHDRAW_UPDATED_AT] = remote.updatedAtMs

            val currentId = prefs[K_WITHDRAW_REQUEST_ID].orEmpty()
            if (currentId.isNotBlank() && currentId != remote.requestId) return@edit

            val status = remote.status.uppercase()

            when (status) {
                "PENDING" -> prefs[K_WITHDRAW_STATUS] = "PENDING"
                "APPROVED" -> {
                    prefs[K_WITHDRAW_STATUS] = "APPROVED"
                    appendHistoryLocked(prefs, "Canje aprobado", "Tu canje fue aprobado.")
                }
                "DELIVERED" -> {
                    prefs[K_WITHDRAW_STATUS] = "DELIVERED"
                    val code = remote.code.orEmpty()
                    prefs[K_WITHDRAW_CODE] = code
                    appendHistoryLocked(prefs, "Canje entregado", "Código entregado.")
                }
                "REJECTED" -> {
                    prefs[K_WITHDRAW_STATUS] = "NONE"
                    prefs[K_WITHDRAW_REQUEST_ID] = ""
                    prefs[K_WITHDRAW_CODE] = ""
                    appendHistoryLocked(prefs, "Canje rechazado", "Tu solicitud fue rechazada.")
                }
            }
        }

        syncUserMetricsToCloud("withdraw_remote_update")
    }

    // ---------- Session tracking ----------
    suspend fun onSessionStart() {
        val now = System.currentTimeMillis()
        context.dataStore.edit { prefs ->
            ensureInstallIdLocked(prefs)

            val s = prefs[K_SESSIONS_STARTED] ?: 0
            prefs[K_SESSIONS_STARTED] = s + 1

            val last = prefs[K_LAST_KNOWN_TIME] ?: 0L
            if (now >= last) prefs[K_LAST_KNOWN_TIME] = now
        }

        syncUserMetricsToCloud("session_start")
    }

    // ---------- Bootstrap ----------
    suspend fun ensureInitializedAndDailyBonus() {
        val now = System.currentTimeMillis()
        val today = dayStamp()

        context.dataStore.edit { prefs ->
            ensureInstallIdLocked(prefs)
            detectTimeTamperingLocked(prefs, now)

            if ((prefs[K_REG_AT] ?: 0L) == 0L) {
                prefs[K_REG_AT] = now
                prefs[K_WITHDRAW_STATUS] = "NONE"
                appendHistoryLocked(prefs, "Registro", "Cuenta creada")
            }

            val storedDay = prefs[K_DAY_STAMP] ?: today
            if (storedDay != today) {
                prefs[K_DAY_STAMP] = today
                prefs[K_ADS_TODAY] = 0
                prefs[K_SESSION_ADS] = 0
                prefs[K_NEXT_AD_AT] = 0L
                prefs[K_SESSION_LOCK_UNTIL] = 0L
            }

            val last = prefs[K_LAST_KNOWN_TIME] ?: 0L
            if (now >= last) prefs[K_LAST_KNOWN_TIME] = now
        }

        syncUserMetricsToCloud("ensure_initialized")
    }

    // ---------- Ads reward ----------
    suspend fun canWatchAdNow(): Pair<Boolean, String> {
        val p = context.dataStore.data.first()
        val now = System.currentTimeMillis()

        val lastKnown = p[K_LAST_KNOWN_TIME] ?: now
        if ((now + TIME_DRIFT_TOLERANCE_MS) < lastKnown) return false to "Error: hora del dispositivo modificada."
        if (p[K_TIME_TAMPERED] == true) return false to "Error: manipulación de hora detectada."

        val today = dayStamp()
        val storedDay = p[K_DAY_STAMP] ?: today
        val points = p[K_POINTS] ?: 0
        val level = computeLevel(points)
        val dailyLimit = dailyLimitByLevel(level)

        val adsToday = if (storedDay == today) (p[K_ADS_TODAY] ?: 0) else 0
        val sessionAds = if (storedDay == today) (p[K_SESSION_ADS] ?: 0) else 0

        val nextAdAt = p[K_NEXT_AD_AT] ?: 0L
        val lockUntil = p[K_SESSION_LOCK_UNTIL] ?: 0L

        if (now < lockUntil) return false to "Sesión bloqueada (2h)."
        if (adsToday >= dailyLimit) return false to "Límite diario alcanzado."
        if (sessionAds >= SESSION_ADS_MAX) return false to "Sesión completa."
        if (now < nextAdAt) return false to "Cooldown activo."
        return true to "OK"
    }

    suspend fun onAdRewardEarned(): String {
        val now = System.currentTimeMillis()
        val today = dayStamp()
        var message = "OK"

        var shouldAwardCloud = false

        context.dataStore.edit { prefs ->
            ensureInstallIdLocked(prefs)
            detectTimeTamperingLocked(prefs, now)

            if (prefs[K_TIME_TAMPERED] == true) {
                message = "Error: hora del dispositivo modificada."
                return@edit
            }

            val storedDay = prefs[K_DAY_STAMP] ?: today
            if (storedDay != today) {
                prefs[K_DAY_STAMP] = today
                prefs[K_ADS_TODAY] = 0
                prefs[K_SESSION_ADS] = 0
                prefs[K_NEXT_AD_AT] = 0L
                prefs[K_SESSION_LOCK_UNTIL] = 0L
            }

            val pointsBefore = prefs[K_POINTS] ?: 0
            val level = computeLevel(pointsBefore)
            val dailyLimit = dailyLimitByLevel(level)

            val adsToday = prefs[K_ADS_TODAY] ?: 0
            val sessionAds = prefs[K_SESSION_ADS] ?: 0
            val lockUntil = prefs[K_SESSION_LOCK_UNTIL] ?: 0L
            val nextAdAt = prefs[K_NEXT_AD_AT] ?: 0L

            if (now < lockUntil) { message = "Sesión bloqueada."; return@edit }
            if (adsToday >= dailyLimit) { message = "Límite diario alcanzado."; return@edit }
            if (sessionAds >= SESSION_ADS_MAX) { message = "Sesión completa."; return@edit }
            if (now < nextAdAt) { message = "Cooldown activo."; return@edit }

            if ((prefs[K_FIRST_AD_AT] ?: 0L) == 0L) prefs[K_FIRST_AD_AT] = now

            // Counters locales (UI / límites)
            prefs[K_ADS_TODAY] = adsToday + 1
            prefs[K_SESSION_ADS] = sessionAds + 1
            prefs[K_NEXT_AD_AT] = now + (COOLDOWN_SECONDS * 1000L)

            prefs[K_TOTAL_POINTS_EARNED] = (prefs[K_TOTAL_POINTS_EARNED] ?: 0) + POINTS_PER_AD

            val totalAds = prefs[K_TOTAL_ADS_LIFETIME] ?: 0
            prefs[K_TOTAL_ADS_LIFETIME] = totalAds + 1

            appendHistoryLocked(prefs, "Rewarded Ad", "+$POINTS_PER_AD puntos")

            if (sessionAds + 1 >= SESSION_ADS_MAX) {
                prefs[K_SESSION_LOCK_UNTIL] = now + (SESSION_LOCK_HOURS * 60L * 60L * 1000L)
                prefs[K_SESSION_ADS] = 0
                appendHistoryLocked(prefs, "Bloqueo de sesión", "Se alcanzaron $SESSION_ADS_MAX anuncios. Lock 2h.")
                message = "Sesión completa. Lock 2h."
            } else {
                message = "+$POINTS_PER_AD puntos"
            }

            val last = prefs[K_LAST_KNOWN_TIME] ?: 0L
            if (now >= last) prefs[K_LAST_KNOWN_TIME] = now

            shouldAwardCloud = true
        }

        if (shouldAwardCloud) {
            val ok = awardAdPointsCloud()
            if (!ok) {
                return "No se pudieron sumar puntos (bloqueado por reglas)."
            }
        }

        syncUserMetricsToCloud("ad_reward")
        return message
    }

    // ---------- Boxes ----------
    enum class BoxType { SMALL, MEDIUM, LARGE }

    suspend fun openBox(type: BoxType): String {
        var msg = "OK"
        context.dataStore.edit { prefs ->
            val totalAds = prefs[K_TOTAL_ADS_LIFETIME] ?: 0
            val smallOpened = prefs[K_SMALL_OPENED] ?: 0
            val mediumOpened = prefs[K_MEDIUM_OPENED] ?: 0
            val largeOpened = prefs[K_LARGE_OPENED] ?: 0

            val smallAvail = max(0, (totalAds / SMALL_BOX_EVERY) - smallOpened)
            val mediumAvail = max(0, (totalAds / MEDIUM_BOX_EVERY) - mediumOpened)
            val largeAvail = max(0, (totalAds / LARGE_BOX_EVERY) - largeOpened)

            val canOpen = when (type) {
                BoxType.SMALL -> smallAvail > 0
                BoxType.MEDIUM -> mediumAvail > 0
                BoxType.LARGE -> largeAvail > 0
            }

            if (!canOpen) {
                msg = "No tienes cajas disponibles."
                return@edit
            }

            val reward = when (type) {
                BoxType.SMALL -> rollSmallBox()
                BoxType.MEDIUM -> rollMediumBox()
                BoxType.LARGE -> rollLargeBox()
            }

            when (type) {
                BoxType.SMALL -> prefs[K_SMALL_OPENED] = smallOpened + 1
                BoxType.MEDIUM -> prefs[K_MEDIUM_OPENED] = mediumOpened + 1
                BoxType.LARGE -> prefs[K_LARGE_OPENED] = largeOpened + 1
            }

            prefs[K_TOTAL_POINTS_EARNED] = (prefs[K_TOTAL_POINTS_EARNED] ?: 0) + reward
            val title = when (type) {
                BoxType.SMALL -> "Caja pequeña"
                BoxType.MEDIUM -> "Caja media"
                BoxType.LARGE -> "Caja grande"
            }
            appendHistoryLocked(prefs, title, "+$reward puntos")
            msg = "Ganaste +$reward puntos"

            // Nota: para cajas (sin Blaze) necesitarías reglas similares (delta variable).
        }

        syncUserMetricsToCloud("open_box")
        return msg
    }

    // ---------- Withdraw ----------
    suspend fun requestWithdraw(rewardType: String, email: String): String {
        val now = System.currentTimeMillis()

        val cleanEmail = email.trim()
        if (cleanEmail.isBlank()) return "Ingresa un correo válido."
        if (!cleanEmail.contains("@") || !cleanEmail.contains(".")) return "Correo inválido."

        val p = context.dataStore.data.first()

        val lastKnown = p[K_LAST_KNOWN_TIME] ?: now
        val timeError = (now + TIME_DRIFT_TOLERANCE_MS) < lastKnown || (p[K_TIME_TAMPERED] == true)
        if (timeError) return "Error: hora del dispositivo modificada. Corrige la hora y reinicia."

        val points = p[K_POINTS] ?: 0
        val level = computeLevel(points)
        val regAt = p[K_REG_AT] ?: 0L
        val daysSinceReg = if (regAt > 0) ((now - regAt) / (24L * 60L * 60L * 1000L)).toInt() else 0

        val status = p[K_WITHDRAW_STATUS] ?: "NONE"
        val lastAt = p[K_WITHDRAW_LAST_AT] ?: 0L
        val daysSinceLast = if (lastAt > 0) ((now - lastAt) / (24L * 60L * 60L * 1000L)).toInt() else 9999

        val ok = points >= WITHDRAW_MIN_POINTS &&
                level >= WITHDRAW_MIN_LEVEL &&
                daysSinceReg >= WITHDRAW_MIN_DAYS_SINCE_REG &&
                daysSinceLast >= WITHDRAW_COOLDOWN_DAYS &&
                (status == "NONE" || status == "DELIVERED")

        if (!ok) return "No cumples requisitos para canje."

        val installId = getInstallId()
        val deviceFp = sha256(installId).take(16)
        val requestId = UUID.randomUUID().toString()

        val m = getMetrics()

        val payload = hashMapOf(
            "requestId" to requestId,
            "installId" to installId,
            "deviceFingerprint" to deviceFp,
            "rewardType" to rewardType,
            "email" to cleanEmail,
            "pointsAtRequest" to points,
            "levelAtRequest" to level,
            "adsLifetime" to m.adsLifetime,
            "sessionsStarted" to m.sessionsStarted,
            "registeredAtMs" to m.registeredAtMs,
            "requestedAtMs" to now,
            "status" to "PENDING",
            "code" to "",
            "updatedAtMs" to now
        )

        withdrawDoc(requestId).set(payload)

        context.dataStore.edit { prefs ->
            prefs[K_WITHDRAW_STATUS] = "PENDING"
            prefs[K_WITHDRAW_REQUESTED_AT] = now
            prefs[K_WITHDRAW_LAST_AT] = now

            prefs[K_WITHDRAW_REWARD] = rewardType
            prefs[K_WITHDRAW_EMAIL] = cleanEmail
            prefs[K_WITHDRAW_DEVICE] = deviceFp

            prefs[K_WITHDRAW_REQUEST_ID] = requestId
            prefs[K_WITHDRAW_CODE] = ""

            appendHistoryLocked(prefs, "Canje solicitado", "Pendiente • $rewardType • $cleanEmail")
        }

        syncUserMetricsToCloud("withdraw_requested")
        return "Solicitud enviada (Pendiente)."
    }

    // ---------- Utilities ----------
    private fun computeLevel(points: Int): Int {
        return when {
            points >= 4000 -> 4
            points >= 1500 -> 3
            points >= 500 -> 2
            else -> 1
        }
    }

    private fun dailyLimitByLevel(level: Int): Int {
        return when (level) {
            1 -> 10
            2 -> 15
            3 -> 20
            else -> 25
        }
    }

    private fun computeNextStreak(lastBonusDay: Int, today: Int, currentStreak: Int): Int {
        if (lastBonusDay == 0) return 1
        val yesterday = dayStamp(offsetDays = -1)
        return when {
            lastBonusDay == yesterday -> currentStreak + 1
            lastBonusDay == today -> currentStreak
            else -> 1
        }
    }

    private fun dayStamp(offsetDays: Int = 0): Int {
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, offsetDays)
        val y = cal.get(Calendar.YEAR)
        val m = cal.get(Calendar.MONTH) + 1
        val d = cal.get(Calendar.DAY_OF_MONTH)
        return (y * 10000) + (m * 100) + d
    }

    private fun parseHistory(json: String?): List<HistoryEntry> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(json)
            val list = ArrayList<HistoryEntry>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val ts = o.optLong("ts")
                if (ts > 0L) {
                    list.add(
                        HistoryEntry(
                            timestampMs = ts,
                            title = o.optString("t"),
                            subtitle = o.optString("s")
                        )
                    )
                }
            }
            list.sortedByDescending { it.timestampMs }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun appendHistoryLocked(prefs: MutablePreferences, title: String, subtitle: String) {
        val now = System.currentTimeMillis()
        val current = prefs[K_HISTORY_JSON]
        val arr = if (current.isNullOrBlank()) JSONArray() else JSONArray(current)

        val obj = JSONObject()
        obj.put("ts", now)
        obj.put("t", title)
        obj.put("s", subtitle)
        arr.put(obj)

        val capped = JSONArray()
        val start = max(0, arr.length() - HISTORY_MAX_ITEMS)
        for (i in start until arr.length()) {
            capped.put(arr.getJSONObject(i))
        }
        prefs[K_HISTORY_JSON] = capped.toString()
    }

    private fun rollSmallBox(): Int {
        val r = Random.nextInt(100)
        return when {
            r < 40 -> 10
            r < 70 -> 15
            r < 90 -> 20
            else -> 30
        }
    }

    private fun rollMediumBox(): Int {
        val r = Random.nextInt(100)
        return when {
            r < 40 -> 60
            r < 70 -> 80
            r < 90 -> 100
            else -> 150
        }
    }

    private fun rollLargeBox(): Int {
        val r = Random.nextInt(100)
        return when {
            r < 40 -> 300
            r < 70 -> 400
            r < 90 -> 500
            else -> 700
        }
    }

    private fun ensureInstallIdLocked(prefs: MutablePreferences) {
        val current = prefs[K_DEVICE_INSTALL_ID]
        if (current.isNullOrBlank()) {
            prefs[K_DEVICE_INSTALL_ID] = UUID.randomUUID().toString()
        }
    }

    private fun detectTimeTamperingLocked(prefs: MutablePreferences, now: Long) {
        val last = prefs[K_LAST_KNOWN_TIME] ?: 0L
        if (last > 0L && (now + TIME_DRIFT_TOLERANCE_MS) < last) {
            prefs[K_TIME_TAMPERED] = true
            prefs[K_TIME_TAMPERED_AT] = now
        } else {
            if (now >= last) prefs[K_LAST_KNOWN_TIME] = now
        }
    }

    private fun deviceFingerprintAndroidId(): String {
        val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
        return sha256(androidId).take(16)
    }

    private fun sha256(input: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(input.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
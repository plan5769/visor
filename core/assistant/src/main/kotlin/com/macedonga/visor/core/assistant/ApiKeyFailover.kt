package com.macedonga.visor.core.assistant

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class FailoverReason {
    CREDIT,
    LIMIT,
}

data class KeyFailoverStatus(
    val activeSlot: String = "",
    val primaryKeyFingerprint: String = "",
    val usingBackup: Boolean = false,
    val reason: FailoverReason? = null,
    val nextRetryAtMs: Long = 0L,
    val limitRetryCount: Int = 0,
    val lastPrimaryError: String = "",
    val probing: Boolean = false,
    val manualLock: String? = null, // "PAID" or "FREE" or null
    val dailyExhausted: Boolean = false,
)

fun isFreeFirstConfig(config: AssistantConfig): Boolean {
    if (!config.autoKeySwitch) return false
    val freeKey = config.freeApiKey.ifBlank { config.backupApiKey }.trim()
    val paidKey = config.apiKey.trim()
    return freeKey.isNotEmpty() && paidKey.isNotEmpty() && freeKey != paidKey
}

internal fun resolvedPrimaryKey(config: AssistantConfig): String =
    if (isFreeFirstConfig(config)) config.freeApiKey.ifBlank { config.backupApiKey } else config.apiKey

internal fun resolvedBackupKey(config: AssistantConfig): String =
    if (isFreeFirstConfig(config)) config.apiKey else config.freeApiKey.ifBlank { config.backupApiKey }

fun isDailyQuotaExhausted(detail: String): Boolean {
    val low = detail.lowercase(Locale.US)
    return "perday" in low ||
        "per_day" in low ||
        "per day" in low ||
        "requestsperday" in low ||
        "tokensperday" in low ||
        "daily" in low ||
        "rpd" in low ||
        "limit: 0" in low
}

fun isMinuteQuotaOnly(detail: String): Boolean {
    val low = detail.lowercase(Locale.US)
    return "perminute" in low ||
        "per_minute" in low ||
        "per minute" in low ||
        "requestsperminute" in low ||
        "tokensperminute" in low ||
        "rpm" in low ||
        "tpm" in low
}

private val RETRY_DELAY_JSON = Regex("\"retryDelay\"\\s*:\\s*\"(\\d+(?:\\.\\d+)?)s\"", RegexOption.IGNORE_CASE)
private val RETRY_IN_TEXT = Regex("""retry\s+in\s+(?:(\d+)\s*h\s*)?(?:(\d+)\s*m\s*)?(?:(\d+(?:\.\d+)?)\s*s)?""", RegexOption.IGNORE_CASE)

fun parseQuotaRetryDelayMs(detail: String): Long? {
    val maxMs = 48L * 3_600_000L
    RETRY_DELAY_JSON.find(detail)?.groupValues?.get(1)?.toDoubleOrNull()?.let { sec ->
        if (sec > 0.0) return kotlin.math.ceil(sec * 1_000.0).toLong().coerceIn(1_000L, maxMs)
    }
    RETRY_IN_TEXT.find(detail)?.let { m ->
        val h = m.groupValues[1].toLongOrNull() ?: 0L
        val min = m.groupValues[2].toLongOrNull() ?: 0L
        val sec = m.groupValues[3].toDoubleOrNull() ?: 0.0
        val totalMs = h * 3_600_000L + min * 60_000L + kotlin.math.ceil(sec * 1_000.0).toLong()
        if (totalMs > 0L) return totalMs.coerceIn(1_000L, maxMs)
    }
    return null
}

fun nextPacificMidnightEpochMs(nowMs: Long): Long {
    val zone = java.time.ZoneId.of("America/Los_Angeles")
    val nextDate = java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().plusDays(1)
    return nextDate.atStartOfDay(zone).toInstant().toEpochMilli() + 60_000L
}

fun KeyFailoverStatus.isActiveBackupFor(config: AssistantConfig): Boolean =
    usingBackup &&
        activeSlot == config.provider.name &&
        primaryKeyFingerprint == keyFingerprint(resolvedPrimaryKey(config))

fun failoverReasonFor(error: ModelRefused): FailoverReason? {
    val detail = error.detail.lowercase(Locale.US)
    return when {
        error.why == Refusal.CREDIT ||
            error.code == 402 ||
            "prepayment" in detail ||
            "credits are depleted" in detail ||
            "insufficient_quota" in detail ||
            "credit balance" in detail ||
            "insufficient credits" in detail ||
            "any credits" in detail -> FailoverReason.CREDIT
        error.why == Refusal.LIMIT || error.code == 429 -> FailoverReason.LIMIT
        else -> null
    }
}

fun creditCooldownMs(baseMinutes: Int): Long =
    baseMinutes.coerceIn(1, 240) * 60_000L

fun limitCooldownMs(failureCount: Int): Long = when {
    failureCount <= 1 -> 60_000L
    failureCount == 2 -> 2 * 60_000L
    else -> 5 * 60_000L
}

fun formatRetryTime(epochMs: Long): String {
    if (epochMs <= 0L) return ""
    return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMs))
}

fun keyFingerprint(key: String): String {
    val trimmed = key.trim()
    if (trimmed.isEmpty()) return ""
    return "${trimmed.length}:${trimmed.hashCode()}"
}

enum class KeyAttemptKind {
    PRIMARY,
    BACKUP,
    PRIMARY_PROBE,
}

data class KeyAttempt(
    val key: String,
    val kind: KeyAttemptKind,
)

class ApiKeyFailoverController(
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    @Volatile
    private var sharedDailyLockLookup: ((primaryKeyFingerprint: String, nowMs: Long) -> Pair<Long, String>?)? = null

    @Volatile
    private var onDailyExhausted: ((primaryKeyFingerprint: String, nextRetryAtMs: Long, detail: String) -> Unit)? = null

    internal fun attachSharedDailyLock(
        lookup: (primaryKeyFingerprint: String, nowMs: Long) -> Pair<Long, String>?,
        onExhausted: (primaryKeyFingerprint: String, nextRetryAtMs: Long, detail: String) -> Unit,
    ) {
        sharedDailyLockLookup = lookup
        onDailyExhausted = onExhausted
    }
    private val lock = Any()
    private val _status = MutableStateFlow(KeyFailoverStatus())
    val status: StateFlow<KeyFailoverStatus> = _status.asStateFlow()
    @Volatile private var onChange: ((KeyFailoverStatus) -> Unit)? = null

    private fun updateStatus(next: KeyFailoverStatus) {
        _status.value = next
        onChange?.invoke(next)
    }

    internal fun attachPersistence(
        initial: KeyFailoverStatus?,
        onUpdate: (KeyFailoverStatus) -> Unit,
    ) {
        synchronized(lock) {
            onChange = onUpdate
            if (initial != null) {
                val now = clock()
                val stillValid = initial.manualLock != null ||
                    (initial.usingBackup && initial.nextRetryAtMs > now)
                if (stillValid) {
                    _status.value = initial.copy(probing = false)
                } else if (initial.usingBackup) {
                    onUpdate(KeyFailoverStatus())
                }
            }
        }
    }

    private fun canFailover(primaryKey: String, backupKey: String, enabled: Boolean): Boolean {
        val primary = primaryKey.trim()
        val backup = backupKey.trim()
        return enabled && primary.isNotEmpty() && backup.isNotEmpty() && backup != primary
    }

    fun syncConfig(slotId: String, primaryKey: String, backupKey: String, enabled: Boolean) {
        synchronized(lock) {
            val fp = keyFingerprint(primaryKey)
            val cur = _status.value
            if (cur.activeSlot != slotId ||
                cur.primaryKeyFingerprint != fp ||
                !canFailover(primaryKey, backupKey, enabled)
            ) {
                updateStatus(
                    KeyFailoverStatus(
                        activeSlot = slotId,
                        primaryKeyFingerprint = fp,
                    ),
                )
            }
        }
    }

    fun resetToPrimary(slotId: String = _status.value.activeSlot, primaryKey: String? = null) {
        synchronized(lock) {
            val fp = primaryKey?.let(::keyFingerprint) ?: _status.value.primaryKeyFingerprint
            updateStatus(
                KeyFailoverStatus(
                    activeSlot = slotId,
                    primaryKeyFingerprint = fp,
                ),
            )
        }
    }

    fun setManualLock(slotId: String, primaryKey: String, mode: String?) {
        synchronized(lock) {
            val fp = keyFingerprint(primaryKey)
            updateStatus(
                KeyFailoverStatus(
                    activeSlot = slotId,
                    primaryKeyFingerprint = fp,
                    usingBackup = mode == "FREE",
                    manualLock = mode,
                    probing = false,
                ),
            )
        }
    }

    fun chooseAttempt(
        slotId: String,
        primaryKey: String,
        backupKey: String,
        enabled: Boolean,
    ): KeyAttempt {
        val primary = primaryKey.trim()
        val backup = backupKey.trim()
        if (!canFailover(primary, backup, enabled)) {
            syncConfig(slotId, primary, backup, enabled)
            return KeyAttempt(primary, KeyAttemptKind.PRIMARY)
        }
        synchronized(lock) {
            val now = clock()
            if (enabled && backupKey.isNotBlank()) {
                val sharedFp = keyFingerprint(primaryKey)
                val shared = sharedDailyLockLookup?.invoke("$slotId:$sharedFp", now)
                val curBefore = _status.value
                val sameBefore = curBefore.activeSlot == slotId && curBefore.primaryKeyFingerprint == sharedFp
                if (shared != null && shared.first > now && !(sameBefore && curBefore.manualLock == "FREE")) {
                    if (!sameBefore || !curBefore.usingBackup || !curBefore.dailyExhausted || curBefore.nextRetryAtMs < shared.first) {
                        updateStatus(
                            KeyFailoverStatus(
                                activeSlot = slotId,
                                primaryKeyFingerprint = sharedFp,
                                usingBackup = true,
                                reason = if (sameBefore) curBefore.reason ?: FailoverReason.LIMIT else FailoverReason.LIMIT,
                                nextRetryAtMs = if (sameBefore) maxOf(curBefore.nextRetryAtMs, shared.first) else shared.first,
                                limitRetryCount = 0,
                                lastPrimaryError = shared.second.ifBlank { curBefore.lastPrimaryError }.take(120),
                                probing = false,
                                manualLock = if (sameBefore) curBefore.manualLock else null,
                                dailyExhausted = true,
                            ),
                        )
                    }
                }
            }
            val fp = keyFingerprint(primary)
            val cur = _status.value
            if (cur.activeSlot != slotId || cur.primaryKeyFingerprint != fp) {
                updateStatus(KeyFailoverStatus(activeSlot = slotId, primaryKeyFingerprint = fp))
                return KeyAttempt(primary, KeyAttemptKind.PRIMARY)
            }
            if (cur.manualLock == "FREE") {
                return KeyAttempt(backup, KeyAttemptKind.BACKUP)
            }
            if (cur.manualLock == "PAID") {
                return KeyAttempt(primary, KeyAttemptKind.PRIMARY)
            }
            if (!cur.usingBackup) {
                return KeyAttempt(primary, KeyAttemptKind.PRIMARY)
            }
            if (now >= cur.nextRetryAtMs && !cur.probing) {
                _status.value = cur.copy(probing = true)
                return KeyAttempt(primary, KeyAttemptKind.PRIMARY_PROBE)
            }
            return KeyAttempt(backup, KeyAttemptKind.BACKUP)
        }
    }

    fun onPrimarySuccess(slotId: String, primaryKey: String) {
        synchronized(lock) {
            val fp = keyFingerprint(primaryKey)
            val cur = _status.value
            if (cur.activeSlot == slotId && cur.primaryKeyFingerprint == fp) {
                if (cur.usingBackup && cur.dailyExhausted && clock() < cur.nextRetryAtMs && !cur.probing) {
                    return
                }
                if (cur.usingBackup || cur.probing || cur.limitRetryCount > 0 || cur.lastPrimaryError.isNotEmpty()) {
                    updateStatus(KeyFailoverStatus(activeSlot = slotId, primaryKeyFingerprint = fp))
                }
            }
        }
    }

    private fun isTransientPrimaryError(error: Throwable): Boolean {
        if (error is kotlin.coroutines.cancellation.CancellationException) return false
        if (error is java.io.IOException) return true
        if (error is ModelRefused) {
            val detail = error.detail.ifBlank { error.message.orEmpty() }
            return error.code in setOf(500, 502, 503, 504, 529) ||
                detail.contains("high demand", ignoreCase = true) ||
                detail.contains("UNAVAILABLE", ignoreCase = true) ||
                detail.contains("overloaded", ignoreCase = true)
        }
        return false
    }

    fun onPrimaryTransientBackoff(slotId: String, primaryKey: String, detail: String) {
        synchronized(lock) {
            val now = clock()
            val fp = keyFingerprint(primaryKey)
            val cur = _status.value
            val sameKey = cur.activeSlot == slotId && cur.primaryKeyFingerprint == fp
            val nextLimit = if (sameKey) (cur.limitRetryCount + 1).coerceAtLeast(1) else 1
            val waitMs = limitCooldownMs(nextLimit)
            updateStatus(
                KeyFailoverStatus(
                    activeSlot = slotId,
                    primaryKeyFingerprint = fp,
                    usingBackup = true,
                    reason = (if (sameKey) cur.reason else null) ?: FailoverReason.LIMIT,
                    nextRetryAtMs = maxOf(if (sameKey) cur.nextRetryAtMs else 0L, now + waitMs),
                    limitRetryCount = nextLimit,
                    lastPrimaryError = detail.take(120),
                    probing = false,
                    dailyExhausted = sameKey && cur.dailyExhausted && now < cur.nextRetryAtMs,
                ),
            )
        }
    }

    fun onPrimaryNonFailoverFinish(slotId: String, primaryKey: String, retryDelayMs: Long = 0L) {
        synchronized(lock) {
            val fp = keyFingerprint(primaryKey)
            val cur = _status.value
            if (cur.activeSlot == slotId && cur.primaryKeyFingerprint == fp && cur.probing) {
                val nextAt = if (retryDelayMs > 0L) maxOf(cur.nextRetryAtMs, clock() + retryDelayMs) else cur.nextRetryAtMs
                if (nextAt != cur.nextRetryAtMs) {
                    updateStatus(cur.copy(probing = false, nextRetryAtMs = nextAt))
                } else {
                    _status.value = cur.copy(probing = false)
                }
            }
        }
    }

    fun onPrimaryFailoverRefusal(
        slotId: String,
        primaryKey: String,
        reason: FailoverReason,
        baseCreditMinutes: Int,
        detail: String,
        freeFirst: Boolean = false,
    ) {
        synchronized(lock) {
            val now = clock()
            val fp = keyFingerprint(primaryKey)
            val cur = _status.value
            val sameKey = cur.activeSlot == slotId && cur.primaryKeyFingerprint == fp
            val alreadyDailyLocked = sameKey && cur.dailyExhausted && now < cur.nextRetryAtMs
            val parsedRetryMs = parseQuotaRetryDelayMs(detail)
            val daily = alreadyDailyLocked || (
                freeFirst && (
                    reason == FailoverReason.CREDIT ||
                        isDailyQuotaExhausted(detail) ||
                        (!isMinuteQuotaOnly(detail) && "current quota" in detail.lowercase(Locale.US))
                    )
                )
            val nextLimit = when {
                reason == FailoverReason.LIMIT && !daily && sameKey -> cur.limitRetryCount + 1
                reason == FailoverReason.LIMIT && !daily -> 1
                else -> 0
            }
            val baseRetryAt = if (daily) {
                val pacificReset = nextPacificMidnightEpochMs(now)
                if (parsedRetryMs != null) maxOf(pacificReset, now + parsedRetryMs) else pacificReset
            } else {
                val waitMs = when (reason) {
                    FailoverReason.CREDIT -> creditCooldownMs(baseCreditMinutes)
                    FailoverReason.LIMIT -> limitCooldownMs(nextLimit)
                }
                val effectiveWait = if (parsedRetryMs != null) maxOf(waitMs, parsedRetryMs) else waitMs
                now + effectiveWait
            }
            val nextRetryAt = if (alreadyDailyLocked) maxOf(cur.nextRetryAtMs, baseRetryAt) else baseRetryAt
            updateStatus(
                KeyFailoverStatus(
                    activeSlot = slotId,
                    primaryKeyFingerprint = fp,
                    usingBackup = true,
                    reason = if (alreadyDailyLocked) cur.reason ?: reason else reason,
                    nextRetryAtMs = nextRetryAt,
                    limitRetryCount = nextLimit,
                    lastPrimaryError = detail.take(120),
                    probing = false,
                    dailyExhausted = daily,
                ),
            )
            if (daily) onDailyExhausted?.invoke("$slotId:$fp", nextRetryAt, detail.take(120))
        }
    }

    suspend fun <T> execute(
        slotId: String,
        primaryKey: String,
        backupKey: String,
        enabled: Boolean,
        baseCreditMinutes: Int,
        call: suspend (apiKey: String) -> T,
    ): T = execute(slotId, primaryKey, backupKey, enabled, baseCreditMinutes, false, call)

    suspend fun <T> execute(
        slotId: String,
        primaryKey: String,
        backupKey: String,
        enabled: Boolean,
        baseCreditMinutes: Int,
        freeFirst: Boolean,
        call: suspend (apiKey: String) -> T,
    ): T {
        val primary = primaryKey.trim()
        val backup = backupKey.trim()
        if (!canFailover(primary, backup, enabled)) {
            syncConfig(slotId, primary, backup, enabled)
            return call(primary)
        }
        val lockedMode = synchronized(lock) {
            val cur = _status.value
            if (cur.activeSlot == slotId && cur.primaryKeyFingerprint == keyFingerprint(primary)) cur.manualLock else null
        }
        if (lockedMode == "FREE") {
            return call(backup)
        }
        if (lockedMode == "PAID") {
            return call(primary)
        }
        val attempt = chooseAttempt(slotId, primary, backup, true)
        return when (attempt.kind) {
            KeyAttemptKind.BACKUP -> call(attempt.key)
            KeyAttemptKind.PRIMARY, KeyAttemptKind.PRIMARY_PROBE -> {
                val canTransientFailover = attempt.kind == KeyAttemptKind.PRIMARY_PROBE || freeFirst
                val probeCooldownMs = if (attempt.kind == KeyAttemptKind.PRIMARY_PROBE) 30_000L else 0L
                try {
                    val result = call(attempt.key)
                    onPrimarySuccess(slotId, primary)
                    result
                } catch (e: ModelRefused) {
                    val reason = failoverReasonFor(e)
                    if (reason != null) {
                        onPrimaryFailoverRefusal(
                            slotId = slotId,
                            primaryKey = primary,
                            reason = reason,
                            baseCreditMinutes = baseCreditMinutes,
                            detail = e.detail.ifBlank { e.message.orEmpty() },
                            freeFirst = freeFirst,
                        )
                        return call(backup)
                    }
                    if (canTransientFailover && isTransientPrimaryError(e)) {
                        onPrimaryTransientBackoff(slotId, primary, e.detail.ifBlank { e.message.orEmpty() })
                        return call(backup)
                    }
                    onPrimaryNonFailoverFinish(slotId, primary, probeCooldownMs)
                    throw e
                } catch (e: Throwable) {
                    if (e is kotlin.coroutines.cancellation.CancellationException) {
                        onPrimaryNonFailoverFinish(slotId, primary)
                        throw e
                    }
                    if (canTransientFailover && isTransientPrimaryError(e)) {
                        onPrimaryTransientBackoff(slotId, primary, e.message.orEmpty().ifBlank { e.javaClass.simpleName })
                        return call(backup)
                    }
                    onPrimaryNonFailoverFinish(slotId, primary, probeCooldownMs)
                    throw e
                }
            }
        }
    }
}

object ApiKeyFailover {
    private val sharedDailyLocks = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String>>()

    private fun lookupSharedDailyLock(fp: String, nowMs: Long): Pair<Long, String>? {
        if (fp.isBlank()) return null
        val entry = sharedDailyLocks[fp] ?: return null
        if (nowMs >= entry.first) {
            sharedDailyLocks.remove(fp, entry)
            return null
        }
        return entry
    }

    private fun recordSharedDailyLock(fp: String, nextRetryAtMs: Long, detail: String) {
        if (fp.isBlank() || nextRetryAtMs <= 0L) return
        sharedDailyLocks.compute(fp) { _, prev ->
            if (prev == null || nextRetryAtMs > prev.first) {
                nextRetryAtMs to detail.ifBlank { prev?.second.orEmpty() }
            } else {
                prev
            }
        }
    }

    val controller = ApiKeyFailoverController().apply {
        attachSharedDailyLock(::lookupSharedDailyLock, ::recordSharedDailyLock)
    }
    val liveController = ApiKeyFailoverController().apply {
        attachSharedDailyLock(::lookupSharedDailyLock, ::recordSharedDailyLock)
    }
    val translateController = ApiKeyFailoverController().apply {
        attachSharedDailyLock(::lookupSharedDailyLock, ::recordSharedDailyLock)
    }
    val status: StateFlow<KeyFailoverStatus> = controller.status
    val liveStatus: StateFlow<KeyFailoverStatus> = liveController.status
    val translateStatus: StateFlow<KeyFailoverStatus> = translateController.status

    fun attachPersistence(
        load: (name: String) -> KeyFailoverStatus?,
        save: (name: String, status: KeyFailoverStatus) -> Unit,
    ) {
        val now = System.currentTimeMillis()
        val chatSaved = load("chat")
        val liveSaved = load("live")
        val trSaved = load("translate")
        for (st in listOfNotNull(chatSaved, liveSaved, trSaved)) {
            if (st.usingBackup && st.dailyExhausted && st.nextRetryAtMs > now && st.primaryKeyFingerprint.isNotBlank()) {
                recordSharedDailyLock(st.primaryKeyFingerprint, st.nextRetryAtMs, st.lastPrimaryError)
            }
        }
        controller.attachPersistence(chatSaved) { save("chat", it) }
        liveController.attachPersistence(liveSaved) { save("live", it) }
        translateController.attachPersistence(trSaved) { save("translate", it) }
    }

    fun syncConfig(config: AssistantConfig) {
        val freeFirst = isFreeFirstConfig(config)
        controller.syncConfig(
            slotId = config.provider.name,
            primaryKey = resolvedPrimaryKey(config),
            backupKey = resolvedBackupKey(config),
            enabled = freeFirst,
        )
        if (!config.autoKeySwitch) {
            sharedDailyLocks.clear()
            liveController.resetToPrimary()
            translateController.resetToPrimary()
        }
    }

    fun retryPrimaryNow(config: AssistantConfig) {
        sharedDailyLocks.clear()
        controller.resetToPrimary(
            slotId = config.provider.name,
            primaryKey = resolvedPrimaryKey(config),
        )
        liveController.resetToPrimary()
        translateController.resetToPrimary()
    }

    fun setManualLock(config: AssistantConfig, mode: String?) {
        controller.setManualLock(
            slotId = config.provider.name,
            primaryKey = resolvedPrimaryKey(config),
            mode = mode,
        )
    }

    fun currentLockMode(config: AssistantConfig): String? {
        val cur = status.value
        val pk = resolvedPrimaryKey(config)
        return if (cur.activeSlot == config.provider.name && cur.primaryKeyFingerprint == keyFingerprint(pk)) {
            cur.manualLock
        } else {
            null
        }
    }

    suspend fun <T> execute(
        config: AssistantConfig,
        call: suspend (apiKey: String) -> T,
    ): T {
        val freeFirst = isFreeFirstConfig(config)
        if (!freeFirst) {
            val fixedKey = if (config.isManualFree) {
                config.freeApiKey.ifBlank { config.backupApiKey }
            } else {
                config.apiKey
            }
            return call(fixedKey)
        }
        return controller.execute(
            slotId = config.provider.name,
            primaryKey = resolvedPrimaryKey(config),
            backupKey = resolvedBackupKey(config),
            enabled = true,
            baseCreditMinutes = config.keyRetryMinutes,
            freeFirst = true,
            call = call,
        )
    }
}

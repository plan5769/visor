package com.macedonga.visor.core.assistant

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiKeyFailoverTest {
    @Test
    fun classifiesCreditAndLimitRefusals() {
        assertEquals(
            FailoverReason.CREDIT,
            failoverReasonFor(ModelRefused(400, "Your prepayment credits are depleted.", null)),
        )
        assertEquals(
            FailoverReason.CREDIT,
            failoverReasonFor(ModelRefused(402, "payment required", Refusal.CREDIT)),
        )
        assertEquals(
            FailoverReason.LIMIT,
            failoverReasonFor(ModelRefused(429, "Too many requests", Refusal.LIMIT)),
        )
        assertNull(failoverReasonFor(ModelRefused(401, "invalid api key", Refusal.KEY)))
    }

    @Test
    fun prefersPrimaryWhenHealthy() = runBlocking {
        val ctrl = ApiKeyFailoverController { 1_000L }
        val used = mutableListOf<String>()
        val result = ctrl.execute("GEMINI", "paid", "free", true, 15) { key ->
            used += key
            "ok:$key"
        }
        assertEquals("ok:paid", result)
        assertEquals(listOf("paid"), used)
        assertFalse(ctrl.status.value.usingBackup)
    }

    @Test
    fun failsOverOnCreditDepletionAndUsesBackupDuringCooldown() = runBlocking {
        var now = 1_000L
        val ctrl = ApiKeyFailoverController { now }
        val used = mutableListOf<String>()
        val first = ctrl.execute("GEMINI", "paid", "free", true, 15) { key ->
            used += key
            if (key == "paid") throw ModelRefused(402, "Your prepayment credits are depleted.", Refusal.CREDIT)
            "ok:$key"
        }
        assertEquals("ok:free", first)
        assertEquals(listOf("paid", "free"), used)
        assertTrue(ctrl.status.value.usingBackup)
        assertEquals(FailoverReason.CREDIT, ctrl.status.value.reason)

        now += 5 * 60_000L
        val second = ctrl.execute("GEMINI", "paid", "free", true, 15) { key ->
            used += key
            "ok:$key"
        }
        assertEquals("ok:free", second)
        assertEquals(listOf("paid", "free", "free"), used)
    }

    @Test
    fun probesPrimaryAfterCooldownAndRestoresPriorityOnSuccess() = runBlocking {
        var now = 0L
        val ctrl = ApiKeyFailoverController { now }
        ctrl.execute("GEMINI", "paid", "free", true, 15) { key ->
            if (key == "paid") throw ModelRefused(402, "depleted", Refusal.CREDIT)
            "backup"
        }
        assertTrue(ctrl.status.value.usingBackup)

        now = 15 * 60_000L
        val used = mutableListOf<String>()
        val recovered = ctrl.execute("GEMINI", "paid", "free", true, 15) { key ->
            used += key
            "ok:$key"
        }
        assertEquals("ok:paid", recovered)
        assertEquals(listOf("paid"), used)
        assertFalse(ctrl.status.value.usingBackup)

        val next = ctrl.execute("GEMINI", "paid", "free", true, 15) { key ->
            used += key
            "ok:$key"
        }
        assertEquals("ok:paid", next)
        assertEquals(listOf("paid", "paid"), used)
    }

    @Test
    fun failedProbeFallsBackAndSchedulesNextRetry() = runBlocking {
        var now = 0L
        val ctrl = ApiKeyFailoverController { now }
        ctrl.execute("GEMINI", "paid", "free", true, 15) { key ->
            if (key == "paid") throw ModelRefused(402, "depleted", Refusal.CREDIT)
            "backup"
        }
        now = 15 * 60_000L
        val used = mutableListOf<String>()
        val res = ctrl.execute("GEMINI", "paid", "free", true, 15) { key ->
            used += key
            if (key == "paid") throw ModelRefused(402, "still depleted", Refusal.CREDIT)
            "backup2"
        }
        assertEquals("backup2", res)
        assertEquals(listOf("paid", "free"), used)
        assertTrue(ctrl.status.value.usingBackup)
        assertEquals(30 * 60_000L, ctrl.status.value.nextRetryAtMs)
    }

    @Test
    fun limitBackoffEscalatesShortIntervals() = runBlocking {
        var now = 0L
        val ctrl = ApiKeyFailoverController { now }
        ctrl.execute("GEMINI", "paid", "free", true, 15) { key ->
            if (key == "paid") throw ModelRefused(429, "rate limit", Refusal.LIMIT)
            "free"
        }
        assertEquals(60_000L, ctrl.status.value.nextRetryAtMs)

        now = 60_000L
        ctrl.execute("GEMINI", "paid", "free", true, 15) { key ->
            if (key == "paid") throw ModelRefused(429, "rate limit", Refusal.LIMIT)
            "free"
        }
        assertEquals(60_000L + 120_000L, ctrl.status.value.nextRetryAtMs)

        now = 180_000L
        ctrl.execute("GEMINI", "paid", "free", true, 15) { key ->
            if (key == "paid") throw ModelRefused(429, "rate limit", Refusal.LIMIT)
            "free"
        }
        assertEquals(180_000L + 300_000L, ctrl.status.value.nextRetryAtMs)
    }

    @Test
    fun invalidKeyDoesNotFailOver() = runBlocking {
        val ctrl = ApiKeyFailoverController { 0L }
        var backupCalled = false
        var threw = false
        try {
            ctrl.execute("GEMINI", "paid", "free", true, 15) { key ->
                if (key == "free") backupCalled = true
                throw ModelRefused(401, "API key not valid", Refusal.KEY)
            }
        } catch (e: ModelRefused) {
            threw = true
            assertEquals(401, e.code)
        }
        assertTrue(threw)
        assertFalse(backupCalled)
        assertFalse(ctrl.status.value.usingBackup)
    }

    @Test
    fun primaryKeyChangeAndManualResetClearCooldown() = runBlocking {
        val ctrl = ApiKeyFailoverController { 0L }
        ctrl.execute("GEMINI", "paid1", "free", true, 15) { key ->
            if (key == "paid1") throw ModelRefused(402, "depleted", Refusal.CREDIT)
            "free"
        }
        assertTrue(ctrl.status.value.usingBackup)

        ctrl.syncConfig("GEMINI", "paid2", "free", true)
        assertFalse(ctrl.status.value.usingBackup)

        ctrl.execute("GEMINI", "paid2", "free", true, 15) { key ->
            if (key == "paid2") throw ModelRefused(402, "depleted", Refusal.CREDIT)
            "free"
        }
        assertTrue(ctrl.status.value.usingBackup)
        ctrl.resetToPrimary("GEMINI", "paid2")
        assertFalse(ctrl.status.value.usingBackup)
    }

    @Test
    fun identicalKeysDisableFailoverAndSingleProbeGuardWorks() = runBlocking {
        var now = 0L
        val ctrl = ApiKeyFailoverController { now }
        var threw = false
        try {
            ctrl.execute("GEMINI", "same", "same", true, 15) {
                throw ModelRefused(402, "depleted", Refusal.CREDIT)
            }
        } catch (e: ModelRefused) {
            threw = true
        }
        assertTrue(threw)

        ctrl.onPrimaryFailoverRefusal("GEMINI", "paid", FailoverReason.CREDIT, 15, "depleted")
        now = 15 * 60_000L
        val first = ctrl.chooseAttempt("GEMINI", "paid", "free", true)
        val second = ctrl.chooseAttempt("GEMINI", "paid", "free", true)
        assertEquals(KeyAttemptKind.PRIMARY_PROBE, first.kind)
        assertEquals(KeyAttemptKind.BACKUP, second.kind)
    }

    @Test
    fun freeFirstDailyQuotaWaitsUntilPacificMidnightAndMinuteUsesShortBackoff() = runBlocking {
        var now = 1_766_600_000_000L
        val ctrl = ApiKeyFailoverController { now }
        val used = mutableListOf<String>()
        val res = ctrl.execute("GEMINI", "free", "paid", true, 15, true) { key ->
            used += key
            if (key == "free") throw ModelRefused(429, "Quota exceeded for GenerateRequestsPerDayPerProjectPerModel", Refusal.LIMIT)
            "ok:$key"
        }
        assertEquals("ok:paid", res)
        assertEquals(listOf("free", "paid"), used)
        assertTrue(ctrl.status.value.usingBackup)
        assertTrue(ctrl.status.value.dailyExhausted)
        assertEquals(nextPacificMidnightEpochMs(now), ctrl.status.value.nextRetryAtMs)

        now = ctrl.status.value.nextRetryAtMs
        val recovered = ctrl.execute("GEMINI", "free", "paid", true, 15, true) { key -> "ok:$key" }
        assertEquals("ok:free", recovered)
        assertFalse(ctrl.status.value.usingBackup)
        assertFalse(ctrl.status.value.dailyExhausted)

        ctrl.execute("GEMINI", "free", "paid", true, 15, true) { key ->
            if (key == "free") throw ModelRefused(429, "Too many requests per minute", Refusal.LIMIT)
            "ok:$key"
        }
        assertTrue(ctrl.status.value.usingBackup)
        assertFalse(ctrl.status.value.dailyExhausted)
        assertEquals(now + 60_000L, ctrl.status.value.nextRetryAtMs)
    }

    @Test
    fun inFlightPrimarySuccessDoesNotClearDailyLock() = runBlocking {
        val now = 1_766_600_000_000L
        val ctrl = ApiKeyFailoverController { now }
        ctrl.onPrimaryFailoverRefusal(
            slotId = "GEMINI",
            primaryKey = "free",
            reason = FailoverReason.LIMIT,
            baseCreditMinutes = 15,
            detail = "GenerateRequestsPerDayPerProjectPerModel",
            freeFirst = true,
        )
        val resetAt = ctrl.status.value.nextRetryAtMs
        ctrl.onPrimarySuccess("GEMINI", "free")
        assertTrue(ctrl.status.value.usingBackup)
        assertTrue(ctrl.status.value.dailyExhausted)
        assertEquals(resetAt, ctrl.status.value.nextRetryAtMs)

        ctrl.onPrimaryFailoverRefusal(
            slotId = "GEMINI",
            primaryKey = "free",
            reason = FailoverReason.LIMIT,
            baseCreditMinutes = 15,
            detail = "Too many requests per minute",
            freeFirst = true,
        )
        assertTrue(ctrl.status.value.dailyExhausted)
        assertEquals(resetAt, ctrl.status.value.nextRetryAtMs)
    }

    @Test
    fun genericCurrentQuotaAndPersistenceHoldPaidUntilReset() = runBlocking {
        var now = 1_766_600_000_000L
        var saved: KeyFailoverStatus? = null
        val ctrl1 = ApiKeyFailoverController { now }
        ctrl1.attachPersistence(null) { saved = it }
        ctrl1.execute("GEMINI", "free", "paid", true, 15, true) { key ->
            if (key == "free") throw ModelRefused(429, "You exceeded your current quota, please check your plan and billing details.", Refusal.LIMIT)
            "ok:$key"
        }
        assertTrue(ctrl1.status.value.dailyExhausted)
        assertEquals(nextPacificMidnightEpochMs(now), ctrl1.status.value.nextRetryAtMs)
        assertTrue(saved?.dailyExhausted == true)

        val ctrl2 = ApiKeyFailoverController { now + 3_600_000L }
        ctrl2.attachPersistence(saved) { saved = it }
        val used = mutableListOf<String>()
        val res = ctrl2.execute("GEMINI", "free", "paid", true, 15, true) { key ->
            used += key
            "ok:$key"
        }
        assertEquals("ok:paid", res)
        assertEquals(listOf("paid"), used)

        val ctrl3 = ApiKeyFailoverController { nextPacificMidnightEpochMs(now) }
        ctrl3.attachPersistence(saved) { saved = it }
        assertFalse(ctrl3.status.value.usingBackup)
        assertNull(saved?.takeIf { it.usingBackup })
    }

    @Test
    fun parsesRetryDelayAndAppliesMinuteDelayWithoutDailyLock() = runBlocking {
        assertEquals(120_000L, parseQuotaRetryDelayMs("""{"error":{"details":[{"retryDelay":"120s"}]}}"""))
        assertEquals(9_015_000L, parseQuotaRetryDelayMs("Please retry in 2h30m15s."))
        val now = 1_766_600_000_000L
        val ctrl = ApiKeyFailoverController { now }
        ctrl.execute("GEMINI", "free", "paid", true, 15, true) { key ->
            if (key == "free") throw ModelRefused(429, "PerMinute limit, \"retryDelay\":\"180s\"", Refusal.LIMIT)
            "ok:$key"
        }
        assertTrue(ctrl.status.value.usingBackup)
        assertFalse(ctrl.status.value.dailyExhausted)
        assertEquals(now + 180_000L, ctrl.status.value.nextRetryAtMs)
    }
}

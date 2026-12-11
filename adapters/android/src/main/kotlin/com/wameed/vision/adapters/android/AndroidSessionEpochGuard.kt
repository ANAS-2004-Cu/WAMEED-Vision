package com.wameed.vision.adapters.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.platform.SessionEpochGuard
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Durable process-epoch guard backed by private [SharedPreferences] (zero PII).
 *
 * Every cold process initialization calls [advanceEpochOnProcessStart], atomically incrementing
 * the persisted epoch and minting a fresh [SessionId]. Any session or buffer handle carried over
 * from a killed process is rejected deterministically without relying on `onDestroy`/`finally` (`P2-INT-016`).
 */
class AndroidSessionEpochGuard(
    context: Context,
    private val idGenerator: IdGenerator = IdGenerator { UUID.randomUUID().toString() },
    prefsName: String = DEFAULT_PREFS_NAME,
) : SessionEpochGuard {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    private val lock = Any()
    private var epoch: Long = prefs.getLong(KEY_EPOCH, 0L)
    private var activeSession: SessionId = SessionId("epoch-$epoch-${idGenerator.nextId()}")
    private val validHandles = ConcurrentHashMap.newKeySet<HandleKey>()

    private data class HandleKey(val sessionId: SessionId, val bufferId: BufferId)

    override fun currentEpoch(): Long = synchronized(lock) { epoch }

    override fun currentSessionId(): SessionId = synchronized(lock) { activeSession }

    // Synchronous commit() is required so the incremented epoch survives immediate OS process death (P2-INT-016).
    @SuppressLint("ApplySharedPref")
    override fun advanceEpochOnProcessStart(): SessionId = synchronized(lock) {
        val nextEpoch = prefs.getLong(KEY_EPOCH, 0L) + 1L
        prefs.edit().putLong(KEY_EPOCH, nextEpoch).commit()
        epoch = nextEpoch
        activeSession = SessionId("epoch-$nextEpoch-${idGenerator.nextId()}")
        validHandles.clear()
        return activeSession
    }

    override fun isSessionValid(sessionId: SessionId): Boolean = synchronized(lock) {
        epoch > 0L && activeSession == sessionId
    }

    override fun isHandleValid(sessionId: SessionId, bufferId: BufferId): Boolean = synchronized(lock) {
        isSessionValid(sessionId) && HandleKey(sessionId, bufferId) in validHandles
    }

    /** Registers a buffer handle minted during the active epoch. */
    internal fun registerHandle(sessionId: SessionId, bufferId: BufferId) {
        synchronized(lock) {
            if (isSessionValid(sessionId)) {
                validHandles.add(HandleKey(sessionId, bufferId))
            }
        }
    }

    /** Revokes a released or expired buffer handle within the active epoch. */
    internal fun unregisterHandle(sessionId: SessionId, bufferId: BufferId) {
        validHandles.remove(HandleKey(sessionId, bufferId))
    }

    companion object {
        const val DEFAULT_PREFS_NAME = "wameed_session_epoch_store"
        private const val KEY_EPOCH = "monotonic_process_epoch"
    }
}

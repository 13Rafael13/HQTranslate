package com.hqtranslate.app.memory

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import com.hqtranslate.app.translation.ContextMemory
import com.hqtranslate.app.translation.LlmEngineStatus
import com.hqtranslate.app.translation.MiniLlmRevisor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class RamTelemetry(
    val totalRamMb: Long,
    val availableRamMb: Long,
    val lowMemory: Boolean,
    val llmStatus: LlmEngineStatus,
    val lastActivityMs: Long
)

/**
 * Ideia 6: Gestão inteligente de RAM para celulares de 4 GB.
 * - Monitors available system RAM.
 * - After N idle minutes (default 2 min), automatically unloads OCR, Translator, and Revisor
 *   from RAM ("em pedaços") so Android's LMK never kills the floating button service.
 * - Responds to Android onTrimMemory() signals immediately.
 */
class RamManager(
    private val context: Context,
    private val revisor: MiniLlmRevisor,
    private val contextMemory: ContextMemory,
    private val onReleaseHeavyModules: () -> Unit = {}
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stateLock = Any()
    private var idleJob: Job? = null
    private var activeScanCount: Int = 0
    private var pendingTrimUnload: Boolean = false

    private val _telemetry = MutableStateFlow(snapshot())
    val telemetry: StateFlow<RamTelemetry> = _telemetry.asStateFlow()

    @Volatile
    private var lastActivityMs: Long = System.currentTimeMillis()

    fun beginActiveScan() {
        synchronized(stateLock) {
            activeScanCount++
            idleJob?.cancel()
            idleJob = null
        }
        lastActivityMs = System.currentTimeMillis()
        refreshTelemetry()
    }

    fun endActiveScan(autoUnloadMinutes: Int) {
        lastActivityMs = System.currentTimeMillis()
        var shouldUnloadNow = false
        synchronized(stateLock) {
            activeScanCount = (activeScanCount - 1).coerceAtLeast(0)
            if (activeScanCount == 0) {
                if (pendingTrimUnload) {
                    pendingTrimUnload = false
                    idleJob?.cancel()
                    idleJob = null
                    shouldUnloadNow = true
                } else {
                    scheduleIdleUnloadLocked(autoUnloadMinutes)
                }
            }
        }
        if (shouldUnloadNow) {
            performUnload(trimCache = true)
        } else {
            refreshTelemetry()
        }
    }

    fun recordActivity(autoUnloadMinutes: Int) {
        lastActivityMs = System.currentTimeMillis()
        synchronized(stateLock) {
            if (activeScanCount == 0) {
                scheduleIdleUnloadLocked(autoUnloadMinutes)
            }
        }
        refreshTelemetry()
    }

    private fun scheduleIdleUnloadLocked(minutes: Int) {
        idleJob?.cancel()
        val delayMs = minutes.coerceIn(1, 15) * 60_000L
        idleJob = scope.launch {
            delay(delayMs)
            val canUnload = synchronized(stateLock) { activeScanCount == 0 }
            if (canUnload) {
                performUnload(trimCache = false)
            }
        }
    }

    fun onTrimMemory(level: Int) {
        if (!shouldTrimForLevel(level)) return
        val defer = synchronized(stateLock) {
            if (activeScanCount > 0) {
                pendingTrimUnload = true
                true
            } else {
                idleJob?.cancel()
                idleJob = null
                false
            }
        }
        if (!defer) {
            performUnload(trimCache = true)
        }
    }

    fun forceUnloadNow() {
        val defer = synchronized(stateLock) {
            idleJob?.cancel()
            idleJob = null
            if (activeScanCount > 0) {
                pendingTrimUnload = true
                true
            } else {
                pendingTrimUnload = false
                false
            }
        }
        if (!defer) {
            performUnload(trimCache = true)
        }
    }

    private fun performUnload(trimCache: Boolean) {
        revisor.unloadModel()
        onReleaseHeavyModules()
        if (trimCache) {
            contextMemory.trimCacheForLowMemory()
        }
        refreshTelemetry()
    }

    fun refreshTelemetry() {
        _telemetry.value = snapshot()
    }

    private fun snapshot(): RamTelemetry {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return RamTelemetry(
            totalRamMb = info.totalMem / (1024L * 1024L),
            availableRamMb = info.availMem / (1024L * 1024L),
            lowMemory = info.lowMemory,
            llmStatus = revisor.status,
            lastActivityMs = lastActivityMs
        )
    }

    companion object {
        @Suppress("DEPRECATION")
        internal fun shouldTrimForLevel(level: Int): Boolean {
            return level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN &&
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        }
    }
}

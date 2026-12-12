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
    private var idleJob: Job? = null

    private val _telemetry = MutableStateFlow(snapshot())
    val telemetry: StateFlow<RamTelemetry> = _telemetry.asStateFlow()

    private var lastActivityMs: Long = System.currentTimeMillis()

    fun recordActivity(autoUnloadMinutes: Int) {
        lastActivityMs = System.currentTimeMillis()
        refreshTelemetry()
        scheduleIdleUnload(autoUnloadMinutes)
    }

    private fun scheduleIdleUnload(minutes: Int) {
        idleJob?.cancel()
        val delayMs = minutes.coerceIn(1, 15) * 60_000L
        idleJob = scope.launch {
            delay(delayMs)
            revisor.unloadModel()
            onReleaseHeavyModules()
            refreshTelemetry()
        }
    }

    @Suppress("DEPRECATION")
    fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            revisor.unloadModel()
            onReleaseHeavyModules()
            contextMemory.trimCacheForLowMemory()
            refreshTelemetry()
        }
    }

    fun forceUnloadNow() {
        idleJob?.cancel()
        revisor.unloadModel()
        onReleaseHeavyModules()
        contextMemory.trimCacheForLowMemory()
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
}

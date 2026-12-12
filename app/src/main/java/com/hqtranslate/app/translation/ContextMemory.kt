package com.hqtranslate.app.translation

import com.hqtranslate.app.core.DetectedComicMode
import com.hqtranslate.app.core.ImageAnalysis
import com.hqtranslate.app.core.ScreenTranslationResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class BubbleHistoryItem(
    val originalEn: String,
    val draftPt: String,
    val finalPt: String,
    val revisedByLlm: Boolean,
    val comicMode: DetectedComicMode,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Holds:
 * 1) Sliding context memory of recent bubbles (EN original + PT translation) for Stage 2 coherence checking
 * 2) Lightweight screen-result cache keyed by 64-bit dHash so re-tapping the side button on the same
 *    screen restores the previous translation instantaneously without re-running OCR/AI.
 */
class ContextMemory(
    private val maxHistoryItems: Int = 12,
    private val maxCachedScreens: Int = 6
) {
    private val _history = MutableStateFlow<List<BubbleHistoryItem>>(emptyList())
    val history: StateFlow<List<BubbleHistoryItem>> = _history.asStateFlow()

    private val screenCache = ArrayDeque<ScreenTranslationResult>()

    @Synchronized
    fun findCachedScreen(
        screenHash: Long,
        scanZone: com.hqtranslate.app.core.ScanZone = com.hqtranslate.app.core.ScanZone.FULL,
        maxDistance: Int = 5
    ): ScreenTranslationResult? {
        return screenCache.lastOrNull { cached ->
            cached.scanZone == scanZone &&
                ImageAnalysis.areScreensSame(cached.screenHash, screenHash, maxDistance)
        }
    }

    @Synchronized
    fun putCachedScreen(result: ScreenTranslationResult) {
        // Replace existing similar screen entry if present
        val existingIndex = screenCache.indexOfFirst {
            it.scanZone == result.scanZone &&
                ImageAnalysis.areScreensSame(it.screenHash, result.screenHash, maxDistance = 4)
        }
        if (existingIndex >= 0) {
            screenCache.removeAt(existingIndex)
        }
        screenCache.addLast(result)
        while (screenCache.size > maxCachedScreens) {
            screenCache.removeFirst()
        }
    }

    @Synchronized
    fun recordBubbles(items: List<BubbleHistoryItem>) {
        if (items.isEmpty()) return
        val combined = (_history.value + items).takeLast(maxHistoryItems)
        _history.value = combined
    }

    @Synchronized
    fun recentContextForPrompt(limit: Int = 6): List<BubbleHistoryItem> {
        return _history.value.takeLast(limit)
    }

    @Synchronized
    fun clearContext() {
        _history.value = emptyList()
    }

    @Synchronized
    fun trimCacheForLowMemory() {
        while (screenCache.size > 1) {
            screenCache.removeFirst()
        }
    }

    @Synchronized
    fun clearAll() {
        _history.value = emptyList()
        screenCache.clear()
    }
}

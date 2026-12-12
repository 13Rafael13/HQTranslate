package com.hqtranslate.app.core

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await
import kotlin.math.max
import kotlin.math.min

/**
 * Combines coarse-to-fine grid scanning ("quadradinhos") with offline ML Kit OCR.
 * - Uses the grid scanner to verify/refine candidate regions and drop empty margins.
 * - Merges tightly stacked OCR blocks that belong to the same speech bubble.
 * - Filters SFX when enabled and sorts bubbles by HQ (LTR) or Mangá (RTL) reading order.
 */
class ComicOcrEngine {

    private var recognizer: TextRecognizer? = null

    private fun getOrCreateRecognizer(): TextRecognizer {
        return recognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also {
            recognizer = it
        }
    }

    data class RawBubble(
        val bounds: Rect,
        val text: String
    )

    suspend fun detectBubbles(
        screenBitmap: Bitmap,
        comicMode: DetectedComicMode,
        filterSfx: Boolean
    ): List<TextBubble> {
        // Step 1: Coarse-to-fine grid scan ("quadradinhos") to identify active text regions
        val candidateRegions = ImageAnalysis.scanCandidateTextRegions(screenBitmap)

        // Step 2: Run offline ML Kit OCR once on the bitmap (fast native pipeline on 4GB RAM)
        val inputImage = InputImage.fromBitmap(screenBitmap, 0)
        val visionText = getOrCreateRecognizer().process(inputImage).await()

        val statusBarCutoff = (screenBitmap.height * 0.045f).toInt()
        val navBarCutoff = (screenBitmap.height * 0.955f).toInt()

        val rawBlocks = visionText.textBlocks.mapNotNull { block ->
            val rect = block.boundingBox ?: return@mapNotNull null
            if (rect.bottom < statusBarCutoff || rect.top > navBarCutoff) return@mapNotNull null
            if (rect.width() < 16 || rect.height() < 12) return@mapNotNull null

            val normalizedText = block.text
                .replace("\n", " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (normalizedText.isBlank()) return@mapNotNull null
            if (filterSfx && SfxFilter.isLikelySfx(normalizedText)) return@mapNotNull null

            // Check intersection with at least one active grid region
            val hitsGrid = candidateRegions.any { Rect.intersects(it, rect) }
            if (!hitsGrid && normalizedText.length < 4) return@mapNotNull null

            RawBubble(bounds = Rect(rect), text = normalizedText)
        }

        // Step 3: Merge closely stacked blocks belonging to the same speech bubble
        val merged = mergeNearbyBubbleBlocks(rawBlocks)

        // Step 4: Sort by reading order (Mangá RTL vs HQ LTR)
        val ordered = ImageAnalysis.sortByReadingOrder(merged, comicMode) { it.bounds }

        // Step 5: Sample bubble background & ink color for seamless mask rendering
        return ordered.mapIndexed { idx, raw ->
            val colors = ImageAnalysis.sampleBubbleColors(screenBitmap, raw.bounds)
            TextBubble(
                id = idx,
                bounds = raw.bounds,
                originalText = raw.text,
                backgroundColor = colors.backgroundColor,
                textColor = colors.textColor,
                isNarrationBox = colors.isNarrationBox,
                readingOrderIndex = idx
            )
        }
    }

    /**
     * Merges OCR blocks that are vertically adjacent and horizontally aligned inside the same bubble.
     */
    private fun mergeNearbyBubbleBlocks(blocks: List<RawBubble>): List<RawBubble> {
        if (blocks.size <= 1) return blocks
        val remaining = blocks.sortedBy { it.bounds.top }.toMutableList()
        val merged = mutableListOf<RawBubble>()

        while (remaining.isNotEmpty()) {
            var current = remaining.removeAt(0)
            var didMerge = true
            while (didMerge) {
                didMerge = false
                val iterator = remaining.iterator()
                while (iterator.hasNext()) {
                    val other = iterator.next()
                    if (shouldMerge(current.bounds, other.bounds)) {
                        val union = Rect(current.bounds)
                        union.union(other.bounds)
                        val combinedText = if (current.bounds.top <= other.bounds.top) {
                            "${current.text} ${other.text}"
                        } else {
                            "${other.text} ${current.text}"
                        }
                        current = RawBubble(union, combinedText)
                        iterator.remove()
                        didMerge = true
                    }
                }
            }
            merged.add(current)
        }
        return merged
    }

    private fun shouldMerge(a: Rect, b: Rect): Boolean {
        val horizontalOverlap = min(a.right, b.right) - max(a.left, b.left)
        val minWidth = min(a.width(), b.width()).coerceAtLeast(1)
        val alignedHorizontally = horizontalOverlap > minWidth * 0.45f

        val verticalGap = max(0, max(b.top - a.bottom, a.top - b.bottom))
        val avgLineHeight = min(a.height(), b.height()).coerceAtLeast(18)
        return alignedHorizontally && verticalGap < (avgLineHeight * 0.55f).toInt()
    }

    fun release() {
        recognizer?.close()
        recognizer = null
    }
}

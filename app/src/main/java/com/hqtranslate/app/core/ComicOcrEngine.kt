package com.hqtranslate.app.core

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Combines coarse-to-fine grid scanning ("quadradinhos") with offline ML Kit OCR.
 * - Supports high-contrast NV21 grayscale buffers (Ideia 4) for sharper OCR and lower memory usage.
 * - Supports Latin, Japanese, and Korean recognizers lazily (Ideia 8), with smart AUTO fallback.
 * - Merges tightly stacked OCR blocks that belong to the same speech bubble.
 * - Filters SFX when enabled and sorts bubbles by HQ (LTR) or Mangá (RTL) reading order.
 */
class ComicOcrEngine {

    private var latinRecognizer: TextRecognizer? = null
    private var japaneseRecognizer: TextRecognizer? = null
    private var koreanRecognizer: TextRecognizer? = null

    private fun getOrCreateLatinRecognizer(): TextRecognizer {
        return latinRecognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also {
            latinRecognizer = it
        }
    }

    private fun getOrCreateJapaneseRecognizer(): TextRecognizer {
        return japaneseRecognizer
            ?: TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()).also {
                japaneseRecognizer = it
            }
    }

    private fun getOrCreateKoreanRecognizer(): TextRecognizer {
        return koreanRecognizer
            ?: TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()).also {
                koreanRecognizer = it
            }
    }

    data class RawBubble(
        val bounds: Rect,
        val text: String
    )

    suspend fun detectBubbles(
        screenBitmap: Bitmap,
        comicMode: DetectedComicMode,
        filterSfx: Boolean,
        sourceLanguageMode: SourceLanguageMode = SourceLanguageMode.AUTO,
        useGrayscaleOcr: Boolean = true
    ): List<TextBubble> {
        // Step 1: Coarse-to-fine grid scan ("quadradinhos") to identify active text regions
        val candidateRegions = ImageAnalysis.scanCandidateTextRegions(screenBitmap)

        // Step 2: Prepare compact high-contrast grayscale NV21 InputImage (Ideia 4) with bitmap fallback
        val grayscaleImage = if (useGrayscaleOcr) buildGrayscaleInputImage(screenBitmap) else null

        val (rawBlocks, detectedLangCode) = when (sourceLanguageMode) {
            SourceLanguageMode.JA -> {
                val text = runRecognizer(getOrCreateJapaneseRecognizer(), screenBitmap, grayscaleImage)
                extractRawBlocks(text, candidateRegions, filterSfx, langCode = "ja") to "ja"
            }

            SourceLanguageMode.KO -> {
                val text = runRecognizer(getOrCreateKoreanRecognizer(), screenBitmap, grayscaleImage)
                extractRawBlocks(text, candidateRegions, filterSfx, langCode = "ko") to "ko"
            }

            SourceLanguageMode.EN -> {
                val text = runRecognizer(getOrCreateLatinRecognizer(), screenBitmap, grayscaleImage)
                extractRawBlocks(text, candidateRegions, filterSfx, langCode = "en") to "en"
            }

            SourceLanguageMode.ES -> {
                val text = runRecognizer(getOrCreateLatinRecognizer(), screenBitmap, grayscaleImage)
                extractRawBlocks(text, candidateRegions, filterSfx, langCode = "es") to "es"
            }

            SourceLanguageMode.AUTO -> {
                val latinText = runRecognizer(getOrCreateLatinRecognizer(), screenBitmap, grayscaleImage)
                val latinBlocks = extractRawBlocks(latinText, candidateRegions, filterSfx, langCode = "en")

                if (comicMode == DetectedComicMode.MANGA_RTL && isMostlyGarbageLatin(latinBlocks)) {
                    val jaText = runRecognizer(getOrCreateJapaneseRecognizer(), screenBitmap, grayscaleImage)
                    val jaBlocks = extractRawBlocks(jaText, candidateRegions, filterSfx, langCode = "ja")
                    if (jaBlocks.isNotEmpty()) {
                        jaBlocks to "ja"
                    } else {
                        val koText = runRecognizer(getOrCreateKoreanRecognizer(), screenBitmap, grayscaleImage)
                        val koBlocks = extractRawBlocks(koText, candidateRegions, filterSfx, langCode = "ko")
                        if (koBlocks.isNotEmpty()) {
                            koBlocks to "ko"
                        } else {
                            latinBlocks to "en"
                        }
                    }
                } else {
                    latinBlocks to "en"
                }
            }
        }

        // Step 3: Merge closely stacked blocks belonging to the same speech bubble
        val merged = mergeNearbyBubbleBlocks(rawBlocks, detectedLangCode)

        // Step 4: Sort by reading order (Mangá RTL vs HQ LTR)
        val ordered = ImageAnalysis.sortByReadingOrder(merged, comicMode) { it.bounds }

        // Step 5: Sample bubble background & ink color (including floating-on-art contrast check)
        return ordered.mapIndexed { idx, raw ->
            val colors = ImageAnalysis.sampleBubbleColors(screenBitmap, raw.bounds)
            TextBubble(
                id = idx,
                bounds = raw.bounds,
                originalText = raw.text,
                backgroundColor = colors.backgroundColor,
                textColor = colors.textColor,
                isNarrationBox = colors.isNarrationBox,
                readingOrderIndex = idx,
                isFloatingOnArt = colors.isFloatingOnArt,
                detectedLanguageCode = detectedLangCode
            )
        }
    }

    private fun buildGrayscaleInputImage(screenBitmap: Bitmap): InputImage? {
        if (screenBitmap.width < 2 || screenBitmap.height < 2) return null
        return try {
            val nv21 = ImageAnalysis.toHighContrastGrayscaleNv21(screenBitmap)
            if (nv21.isEmpty()) {
                null
            } else {
                InputImage.fromByteBuffer(
                    ByteBuffer.wrap(nv21),
                    screenBitmap.width,
                    screenBitmap.height,
                    0,
                    InputImage.IMAGE_FORMAT_NV21
                )
            }
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun runRecognizer(
        recognizer: TextRecognizer,
        screenBitmap: Bitmap,
        grayscaleImage: InputImage?
    ): Text {
        if (grayscaleImage != null) {
            try {
                return recognizer.process(grayscaleImage).await()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Fall back to standard Bitmap input if NV21 fails on a specific device or crop size
            }
        }
        return recognizer.process(InputImage.fromBitmap(screenBitmap, 0)).await()
    }

    private fun extractRawBlocks(
        visionText: Text,
        candidateRegions: List<Rect>,
        filterSfx: Boolean,
        langCode: String
    ): List<RawBubble> {
        val lineJoiner = if (langCode == "ja") "" else " "
        val minNoGridLength = if (langCode == "ja" || langCode == "ko") 2 else 4

        return visionText.textBlocks.mapNotNull { block ->
            val rect = block.boundingBox ?: return@mapNotNull null
            if (rect.width() < 12 || rect.height() < 10) return@mapNotNull null

            val normalizedText = block.text
                .replace("\n", lineJoiner)
                .replace(Regex("\\s+"), " ")
                .trim()
            if (normalizedText.isBlank()) return@mapNotNull null
            if (filterSfx && SfxFilter.isLikelySfx(normalizedText)) return@mapNotNull null

            // Check intersection with at least one active grid region
            val hitsGrid = candidateRegions.any { Rect.intersects(it, rect) }
            if (!hitsGrid && normalizedText.length < minNoGridLength) return@mapNotNull null

            RawBubble(bounds = Rect(rect), text = normalizedText)
        }
    }

    /**
     * Heuristic to decide whether a Latin OCR pass found no real words (e.g., garbled punctuation
     * from attempting to read Japanese/Korean manga with the Latin recognizer).
     */
    internal fun isMostlyGarbageLatin(blocks: List<RawBubble>): Boolean {
        if (blocks.isEmpty()) return true
        var totalNonSpace = 0
        var totalLetters = 0
        var realWordCount = 0

        for (block in blocks) {
            for (ch in block.text) {
                if (!ch.isWhitespace()) {
                    totalNonSpace++
                    if (ch.isLetter()) totalLetters++
                }
            }
            val words = block.text.split(Regex("\\s+"))
            realWordCount += words.count { token -> token.count { it.isLetter() } >= 2 }
        }

        if (totalNonSpace == 0) return true
        val letterRatio = totalLetters.toFloat() / totalNonSpace.toFloat()
        return realWordCount == 0 || letterRatio < 0.45f
    }

    /**
     * Merges OCR blocks that are vertically adjacent and horizontally aligned inside the same bubble.
     */
    private fun mergeNearbyBubbleBlocks(blocks: List<RawBubble>, langCode: String): List<RawBubble> {
        if (blocks.size <= 1) return blocks
        val joiner = if (langCode == "ja") "" else " "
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
                            "${current.text}$joiner${other.text}"
                        } else {
                            "${other.text}$joiner${current.text}"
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
        latinRecognizer?.close()
        latinRecognizer = null
        japaneseRecognizer?.close()
        japaneseRecognizer = null
        koreanRecognizer?.close()
        koreanRecognizer = null
    }
}

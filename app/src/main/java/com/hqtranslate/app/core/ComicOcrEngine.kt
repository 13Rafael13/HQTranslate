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
import kotlin.math.roundToInt

/**
 * Combines coarse-to-fine grid scanning ("quadradinhos") and overlapping tiled cell OCR with offline ML Kit.
 * - Supports high-contrast NV21 grayscale buffers (Ideia 4) for sharper OCR and lower memory usage.
 * - Supports zoom-free 1.5x small-text upscaling for crisp tiny/distant comic lettering.
 * - Cleans mid-word hyphenated line breaks via ImageAnalysis.cleanComicOcrText.
 * - Supports Latin, Japanese, and Korean recognizers lazily (Ideia 8), with smart AUTO fallback.
 * - Merges tightly stacked OCR blocks that belong to the same speech bubble and deduplicates seam overlaps.
 * - Filters SFX when enabled and sorts bubbles by HQ (LTR) or Mangá (RTL) reading order.
 */
class ComicOcrEngine {

    private var latinRecognizer: TextRecognizer? = null
    private var japaneseRecognizer: TextRecognizer? = null
    private var koreanRecognizer: TextRecognizer? = null
    private var activeOcrCalls: Int = 0
    private var pendingRelease: Boolean = false

    @Synchronized
    private fun getOrCreateLatinRecognizer(): TextRecognizer {
        return latinRecognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also {
            latinRecognizer = it
        }
    }

    @Synchronized
    private fun getOrCreateJapaneseRecognizer(): TextRecognizer {
        return japaneseRecognizer
            ?: TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()).also {
                japaneseRecognizer = it
            }
    }

    @Synchronized
    private fun getOrCreateKoreanRecognizer(): TextRecognizer {
        return koreanRecognizer
            ?: TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()).also {
                koreanRecognizer = it
            }
    }

    @Synchronized
    private fun acquireOcrSession() {
        pendingRelease = false
        activeOcrCalls++
    }

    @Synchronized
    private fun releaseOcrSession() {
        activeOcrCalls = (activeOcrCalls - 1).coerceAtLeast(0)
        if (activeOcrCalls == 0 && pendingRelease) {
            pendingRelease = false
            closeRecognizersLocked()
        }
    }

    private fun closeRecognizersLocked() {
        try {
            latinRecognizer?.close()
        } catch (_: Throwable) {
        }
        latinRecognizer = null
        try {
            japaneseRecognizer?.close()
        } catch (_: Throwable) {
        }
        japaneseRecognizer = null
        try {
            koreanRecognizer?.close()
        } catch (_: Throwable) {
        }
        koreanRecognizer = null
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
        useGrayscaleOcr: Boolean = true,
        preferredAutoScript: String? = null
    ): List<TextBubble> {
        val useCoarseGrid =
            screenBitmap.width >= COARSE_GRID_MIN_WIDTH || screenBitmap.height >= SMALL_TEXT_MAX_HEIGHT
        return detectBubblesInternal(
            sourceBitmap = screenBitmap,
            offsetX = 0,
            offsetY = 0,
            comicMode = comicMode,
            filterSfx = filterSfx,
            sourceLanguageMode = sourceLanguageMode,
            useGrayscaleOcr = useGrayscaleOcr,
            useCoarseGrid = useCoarseGrid,
            preferredAutoScript = preferredAutoScript
        )
    }

    /**
     * Runs focused OCR on a single overlapping tile or horizontal strip bitmap with even-dimension
     * 1.5x small-text boost for small crops/strips (skipping already crisp full-width 1080px strips),
     * sampling bubble colors from the original tile and translating bounding boxes into full-crop
     * coordinates via offsetX/offsetY.
     */
    suspend fun detectBubblesInTile(
        tileBitmap: Bitmap,
        offsetX: Int,
        offsetY: Int,
        comicMode: DetectedComicMode,
        filterSfx: Boolean,
        sourceLanguageMode: SourceLanguageMode = SourceLanguageMode.AUTO,
        useGrayscaleOcr: Boolean = true,
        preferredAutoScript: String? = null
    ): List<TextBubble> {
        return detectBubblesInternal(
            sourceBitmap = tileBitmap,
            offsetX = offsetX,
            offsetY = offsetY,
            comicMode = comicMode,
            filterSfx = filterSfx,
            sourceLanguageMode = sourceLanguageMode,
            useGrayscaleOcr = useGrayscaleOcr,
            useCoarseGrid = false,
            preferredAutoScript = preferredAutoScript
        )
    }

    private suspend fun detectBubblesInternal(
        sourceBitmap: Bitmap,
        offsetX: Int,
        offsetY: Int,
        comicMode: DetectedComicMode,
        filterSfx: Boolean,
        sourceLanguageMode: SourceLanguageMode,
        useGrayscaleOcr: Boolean,
        useCoarseGrid: Boolean,
        preferredAutoScript: String?
    ): List<TextBubble> {
        if (sourceBitmap.width < 2 || sourceBitmap.height < 2) return emptyList()

        // Zoom-free small-text boost: upscale small crops/narrow strips (min dim < 720) with even dimensions,
        // skipping already crisp full-width 1080px horizontal strips to save ~55% pixel work.
        val minDim = min(sourceBitmap.width, sourceBitmap.height)
        val shouldUpscale = minDim < SMALL_TEXT_MIN_DIM &&
            sourceBitmap.width < FULL_WIDTH_NO_UPSCALE_PX &&
            sourceBitmap.height < SMALL_TEXT_MAX_HEIGHT
        val scaledWidth = if (shouldUpscale) {
            ((sourceBitmap.width * SMALL_TEXT_UPSCALE_FACTOR).roundToInt() and 1.inv()).coerceAtLeast(2)
        } else {
            sourceBitmap.width
        }
        val scaledHeight = if (shouldUpscale) {
            ((sourceBitmap.height * SMALL_TEXT_UPSCALE_FACTOR).roundToInt() and 1.inv()).coerceAtLeast(2)
        } else {
            sourceBitmap.height
        }

        var upscaledBitmap: Bitmap? = null
        val ocrBitmap = if (shouldUpscale) {
            try {
                Bitmap.createScaledBitmap(sourceBitmap, scaledWidth, scaledHeight, true).also {
                    if (it !== sourceBitmap) {
                        upscaledBitmap = it
                    }
                }
            } catch (_: OutOfMemoryError) {
                sourceBitmap
            }
        } else {
            sourceBitmap
        }

        val scaleX = ocrBitmap.width.toFloat() / sourceBitmap.width.toFloat()
        val scaleY = ocrBitmap.height.toFloat() / sourceBitmap.height.toFloat()

        acquireOcrSession()
        val (rawBlocks, detectedLangCode) = try {
            // Step 1: Coarse-to-fine grid scan ("quadradinhos") only for large full-screen frames
            val candidateRegions = if (useCoarseGrid) {
                ImageAnalysis.scanCandidateTextRegions(sourceBitmap)
            } else {
                null
            }

            // Step 2: Color-aware OCR input — use high-contrast NV21 grayscale only for B&W manga;
            // keep full RGB bitmap for colored comics/webtoons so colored ink on colored bubbles stays crisp.
            val grayscaleImage = if (useGrayscaleOcr && comicMode == DetectedComicMode.MANGA_RTL) {
                buildGrayscaleInputImage(ocrBitmap)
            } else {
                null
            }

            when (sourceLanguageMode) {
                SourceLanguageMode.JA -> {
                    val text = runRecognizer(getOrCreateJapaneseRecognizer(), ocrBitmap, grayscaleImage)
                    extractRawBlocks(
                        visionText = text,
                        candidateRegions = candidateRegions,
                        filterSfx = filterSfx,
                        langCode = "ja",
                        sourceWidth = sourceBitmap.width,
                        sourceHeight = sourceBitmap.height,
                        scaleX = scaleX,
                        scaleY = scaleY
                    ) to "ja"
                }

                SourceLanguageMode.KO -> {
                    val text = runRecognizer(getOrCreateKoreanRecognizer(), ocrBitmap, grayscaleImage)
                    extractRawBlocks(
                        visionText = text,
                        candidateRegions = candidateRegions,
                        filterSfx = filterSfx,
                        langCode = "ko",
                        sourceWidth = sourceBitmap.width,
                        sourceHeight = sourceBitmap.height,
                        scaleX = scaleX,
                        scaleY = scaleY
                    ) to "ko"
                }

                SourceLanguageMode.EN -> {
                    val text = runRecognizer(getOrCreateLatinRecognizer(), ocrBitmap, grayscaleImage)
                    extractRawBlocks(
                        visionText = text,
                        candidateRegions = candidateRegions,
                        filterSfx = filterSfx,
                        langCode = "en",
                        sourceWidth = sourceBitmap.width,
                        sourceHeight = sourceBitmap.height,
                        scaleX = scaleX,
                        scaleY = scaleY
                    ) to "en"
                }

                SourceLanguageMode.ES -> {
                    val text = runRecognizer(getOrCreateLatinRecognizer(), ocrBitmap, grayscaleImage)
                    extractRawBlocks(
                        visionText = text,
                        candidateRegions = candidateRegions,
                        filterSfx = filterSfx,
                        langCode = "es",
                        sourceWidth = sourceBitmap.width,
                        sourceHeight = sourceBitmap.height,
                        scaleX = scaleX,
                        scaleY = scaleY
                    ) to "es"
                }

                SourceLanguageMode.AUTO -> {
                    runAutoLanguageDetection(
                        ocrBitmap = ocrBitmap,
                        grayscaleImage = grayscaleImage,
                        candidateRegions = candidateRegions,
                        filterSfx = filterSfx,
                        sourceWidth = sourceBitmap.width,
                        sourceHeight = sourceBitmap.height,
                        scaleX = scaleX,
                        scaleY = scaleY,
                        preferredAutoScript = preferredAutoScript
                    )
                }
            }
        } finally {
            releaseOcrSession()
            // Immediately release the temporary 1.5x upscaled bitmap once OCR completes
            upscaledBitmap?.let { bmp ->
                if (!bmp.isRecycled) {
                    bmp.recycle()
                }
            }
        }

        // Step 3: Merge closely stacked blocks (and vertical Japanese columns) belonging to the same speech bubble
        val merged = mergeNearbyBubbleBlocks(rawBlocks, detectedLangCode)

        // Step 4: Sort by reading order (Mangá RTL vs HQ LTR)
        val ordered = ImageAnalysis.sortByReadingOrder(merged, comicMode) { it.bounds }

        // Step 5: Sample bubble background & ink color on original sourceBitmap, then offset to full-crop coords
        val usedIds = HashSet<Int>(ordered.size)
        return ordered.mapIndexed { idx, raw ->
            val colors = ImageAnalysis.sampleBubbleColors(sourceBitmap, raw.bounds)
            val fullCropBounds = if (offsetX == 0 && offsetY == 0) {
                raw.bounds
            } else {
                Rect(
                    raw.bounds.left + offsetX,
                    raw.bounds.top + offsetY,
                    raw.bounds.right + offsetX,
                    raw.bounds.bottom + offsetY
                )
            }
            var bubbleId = stableBubbleId(fullCropBounds, raw.text)
            while (!usedIds.add(bubbleId)) {
                bubbleId = if (bubbleId == Int.MAX_VALUE) 1 else bubbleId + 1
            }
            TextBubble(
                id = bubbleId,
                bounds = fullCropBounds,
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

    private suspend fun runAutoLanguageDetection(
        ocrBitmap: Bitmap,
        grayscaleImage: InputImage?,
        candidateRegions: List<Rect>?,
        filterSfx: Boolean,
        sourceWidth: Int,
        sourceHeight: Int,
        scaleX: Float,
        scaleY: Float,
        preferredAutoScript: String?
    ): Pair<List<RawBubble>, String> {
        if (preferredAutoScript == "ja") {
            val jaText = runRecognizer(getOrCreateJapaneseRecognizer(), ocrBitmap, grayscaleImage)
            val jaBlocks = extractRawBlocks(
                visionText = jaText,
                candidateRegions = candidateRegions,
                filterSfx = filterSfx,
                langCode = "ja",
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                scaleX = scaleX,
                scaleY = scaleY
            )
            return jaBlocks to "ja"
        }

        if (preferredAutoScript == "ko") {
            val koText = runRecognizer(getOrCreateKoreanRecognizer(), ocrBitmap, grayscaleImage)
            val koBlocks = extractRawBlocks(
                visionText = koText,
                candidateRegions = candidateRegions,
                filterSfx = filterSfx,
                langCode = "ko",
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                scaleX = scaleX,
                scaleY = scaleY
            )
            return koBlocks to "ko"
        }

        val latinText = runRecognizer(getOrCreateLatinRecognizer(), ocrBitmap, grayscaleImage)
        val latinBlocks = extractRawBlocks(
            visionText = latinText,
            candidateRegions = candidateRegions,
            filterSfx = filterSfx,
            langCode = "en",
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            scaleX = scaleX,
            scaleY = scaleY
        )

        if (latinBlocks.isNotEmpty() && !isMostlyGarbageLatin(latinBlocks)) {
            return latinBlocks to "en"
        }

        // Try Japanese and then Korean regardless of comicMode so colored Korean webtoons work in AUTO
        val jaText = runRecognizer(getOrCreateJapaneseRecognizer(), ocrBitmap, grayscaleImage)
        val jaBlocks = extractRawBlocks(
            visionText = jaText,
            candidateRegions = candidateRegions,
            filterSfx = filterSfx,
            langCode = "ja",
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            scaleX = scaleX,
            scaleY = scaleY
        )
        val jaScriptCount = countJapaneseScriptChars(jaBlocks)
        if (jaBlocks.isNotEmpty() && jaScriptCount >= 3) {
            return jaBlocks to "ja"
        }

        val koText = runRecognizer(getOrCreateKoreanRecognizer(), ocrBitmap, grayscaleImage)
        val koBlocks = extractRawBlocks(
            visionText = koText,
            candidateRegions = candidateRegions,
            filterSfx = filterSfx,
            langCode = "ko",
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            scaleX = scaleX,
            scaleY = scaleY
        )
        val koScriptCount = countKoreanScriptChars(koBlocks)

        return when {
            koBlocks.isNotEmpty() && koScriptCount > jaScriptCount -> koBlocks to "ko"
            jaBlocks.isNotEmpty() && jaScriptCount > 0 -> jaBlocks to "ja"
            koBlocks.isNotEmpty() -> koBlocks to "ko"
            jaBlocks.isNotEmpty() -> jaBlocks to "ja"
            else -> latinBlocks to "en"
        }
    }

    private fun countJapaneseScriptChars(blocks: List<RawBubble>): Int {
        var count = 0
        for (block in blocks) {
            val text = block.text
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val script = Character.UnicodeScript.of(cp)
                if (script == Character.UnicodeScript.HIRAGANA ||
                    script == Character.UnicodeScript.KATAKANA ||
                    script == Character.UnicodeScript.HAN
                ) {
                    count++
                }
                i += Character.charCount(cp)
            }
        }
        return count
    }

    private fun countKoreanScriptChars(blocks: List<RawBubble>): Int {
        var count = 0
        for (block in blocks) {
            val text = block.text
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HANGUL) {
                    count++
                }
                i += Character.charCount(cp)
            }
        }
        return count
    }

    /**
     * Merges incoming tile bubbles into existing bubbles, deduplicating overlapping detections
     * across tile seams by keeping the bubble with the longer/more complete originalText,
     * while preserving stable deterministic positive IDs across progressive updates.
     */
    fun mergeAndDeduplicateBubbles(
        existing: List<TextBubble>,
        incoming: List<TextBubble>
    ): List<TextBubble> = Companion.mergeAndDeduplicateBubbles(existing, incoming)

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
        candidateRegions: List<Rect>?,
        filterSfx: Boolean,
        langCode: String,
        sourceWidth: Int,
        sourceHeight: Int,
        scaleX: Float,
        scaleY: Float
    ): List<RawBubble> {
        val minNoGridLength = if (langCode == "ja" || langCode == "ko") 2 else 4

        return visionText.textBlocks.mapNotNull { block ->
            val rawRect = block.boundingBox ?: return@mapNotNull null
            val mappedRect = if (scaleX == 1f && scaleY == 1f) {
                Rect(rawRect)
            } else {
                val left = (rawRect.left / scaleX).roundToInt().coerceIn(0, (sourceWidth - 1).coerceAtLeast(0))
                val top = (rawRect.top / scaleY).roundToInt().coerceIn(0, (sourceHeight - 1).coerceAtLeast(0))
                val right = (rawRect.right / scaleX).roundToInt().coerceIn(left, sourceWidth)
                val bottom = (rawRect.bottom / scaleY).roundToInt().coerceIn(top, sourceHeight)
                Rect(left, top, right, bottom)
            }

            if (mappedRect.width() < MIN_BLOCK_SIZE_PX || mappedRect.height() < MIN_BLOCK_SIZE_PX) {
                return@mapNotNull null
            }

            val cleaned = ImageAnalysis.cleanComicOcrText(block.text)
            val normalizedText = if (langCode == "ja") {
                cleaned.replace(CJK_INTER_SPACE_REGEX, "")
            } else {
                cleaned
            }
            if (normalizedText.isBlank()) return@mapNotNull null
            if (filterSfx && SfxFilter.isLikelySfx(normalizedText)) return@mapNotNull null

            // Check intersection with at least one active grid region when coarse grid is enabled
            if (candidateRegions != null) {
                val hitsGrid = candidateRegions.any { Rect.intersects(it, mappedRect) }
                if (!hitsGrid && normalizedText.length < minNoGridLength) return@mapNotNull null
            }

            RawBubble(bounds = mappedRect, text = normalizedText)
        }
    }

    /**
     * Heuristic to decide whether a Latin OCR pass found no real words (e.g., stray 2-letter stroke
     * hallucinations like "II", "ll", "Tl", "rn" or garbled punctuation from attempting to read
     * Japanese/Korean comics with the Latin recognizer).
     */
    internal fun isMostlyGarbageLatin(blocks: List<RawBubble>): Boolean {
        if (blocks.isEmpty()) return true
        var nonPunctNonSpace = 0
        var totalLatinLetters = 0
        var strongWordCount = 0
        var validShortWordCount = 0

        for (block in blocks) {
            for (ch in block.text) {
                if (ch.isWhitespace()) continue
                val isLatinLetter = isLatinScriptLetter(ch)
                if (isLatinLetter) {
                    totalLatinLetters++
                    nonPunctNonSpace++
                } else if (ch !in COMIC_SENTENCE_PUNCTUATION) {
                    nonPunctNonSpace++
                }
            }

            val words = block.text.split(WHITESPACE_REGEX)
            for (rawToken in words) {
                if (rawToken.isEmpty()) continue
                var letterCount = 0
                var hasVowel = false
                var firstLetterLower = '\u0000'
                var allSameLetter = true
                val sb = StringBuilder(rawToken.length)
                for (ch in rawToken) {
                    if (isLatinScriptLetter(ch)) {
                        val lower = ch.lowercaseChar()
                        if (letterCount == 0) {
                            firstLetterLower = lower
                        } else if (lower != firstLetterLower) {
                            allSameLetter = false
                        }
                        if (lower in LATIN_VOWELS_LOWER) {
                            hasVowel = true
                        }
                        sb.append(ch.uppercaseChar())
                        letterCount++
                    }
                }
                if (letterCount >= 3 && hasVowel && !allSameLetter) {
                    strongWordCount++
                } else if (letterCount == 2 && sb.toString() in VALID_SHORT_LATIN_WORDS) {
                    validShortWordCount++
                }
            }
        }

        if (nonPunctNonSpace == 0 || totalLatinLetters == 0) return true
        val letterRatio = totalLatinLetters.toFloat() / nonPunctNonSpace.toFloat()
        return (strongWordCount == 0 && validShortWordCount == 0) || letterRatio < 0.55f
    }

    private fun isLatinScriptLetter(ch: Char): Boolean {
        return ch.isLetter() && Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.LATIN
    }

    private data class MergeCluster(
        val bounds: Rect,
        val text: String,
        val isVerticalJa: Boolean,
        val avgColWidth: Float,
        val colCount: Int
    )

    /**
     * Merges OCR blocks that belong to the same speech bubble:
     * - Vertically stacked horizontally-aligned blocks for all languages.
     * - Horizontally adjacent vertical columns (height > width) joined right-to-left for Japanese manga.
     */
    internal fun mergeNearbyBubbleBlocks(blocks: List<RawBubble>, langCode: String): List<RawBubble> {
        if (blocks.size <= 1) return blocks
        val remaining = if (langCode == "ja") {
            blocks.sortedWith(compareByDescending<RawBubble> { it.bounds.right }.thenBy { it.bounds.top })
                .map { b ->
                    val vertical = b.bounds.height() > b.bounds.width()
                    MergeCluster(
                        bounds = Rect(b.bounds),
                        text = b.text,
                        isVerticalJa = vertical,
                        avgColWidth = b.bounds.width().coerceAtLeast(1).toFloat(),
                        colCount = 1
                    )
                }
                .toMutableList()
        } else {
            blocks.sortedBy { it.bounds.top }
                .map { b ->
                    MergeCluster(
                        bounds = Rect(b.bounds),
                        text = b.text,
                        isVerticalJa = false,
                        avgColWidth = b.bounds.width().coerceAtLeast(1).toFloat(),
                        colCount = 1
                    )
                }
                .toMutableList()
        }
        val merged = mutableListOf<RawBubble>()

        while (remaining.isNotEmpty()) {
            var current = remaining.removeAt(0)
            var didMerge = true
            while (didMerge) {
                didMerge = false
                val iterator = remaining.iterator()
                while (iterator.hasNext()) {
                    val other = iterator.next()
                    val verticalStackMatch = shouldMergeVerticallyStacked(current.bounds, other.bounds)
                    val jaColumnMatch = !verticalStackMatch &&
                        langCode == "ja" &&
                        current.isVerticalJa &&
                        other.isVerticalJa &&
                        shouldMergeVerticalJapaneseColumns(
                            a = current.bounds,
                            b = other.bounds,
                            avgColWidth = (current.avgColWidth + other.avgColWidth) * 0.5f
                        )

                    if (verticalStackMatch || jaColumnMatch) {
                        val union = Rect(current.bounds)
                        union.union(other.bounds)
                        val combinedText = when {
                            jaColumnMatch -> {
                                // Vertical Japanese manga columns read strictly right-to-left
                                if (current.bounds.centerX() >= other.bounds.centerX()) {
                                    "${current.text}${other.text}"
                                } else {
                                    "${other.text}${current.text}"
                                }
                            }

                            langCode == "ja" -> {
                                if (current.bounds.top <= other.bounds.top) {
                                    "${current.text}${other.text}"
                                } else {
                                    "${other.text}${current.text}"
                                }
                            }

                            else -> {
                                val stacked = if (current.bounds.top <= other.bounds.top) {
                                    "${current.text}\n${other.text}"
                                } else {
                                    "${other.text}\n${current.text}"
                                }
                                ImageAnalysis.cleanComicOcrText(stacked)
                            }
                        }

                        val newColCount = if (jaColumnMatch) current.colCount + other.colCount else current.colCount
                        val newAvgColWidth = if (jaColumnMatch) {
                            (current.avgColWidth * current.colCount + other.avgColWidth * other.colCount) / newColCount
                        } else {
                            max(current.avgColWidth, other.avgColWidth)
                        }
                        current = MergeCluster(
                            bounds = union,
                            text = combinedText,
                            isVerticalJa = current.isVerticalJa && other.isVerticalJa,
                            avgColWidth = newAvgColWidth,
                            colCount = newColCount
                        )
                        iterator.remove()
                        didMerge = true
                    }
                }
            }
            merged.add(RawBubble(current.bounds, current.text))
        }
        return merged
    }

    private fun shouldMergeVerticallyStacked(a: Rect, b: Rect): Boolean {
        val horizontalOverlap = min(a.right, b.right) - max(a.left, b.left)
        val minWidth = min(a.width(), b.width()).coerceAtLeast(1)
        val alignedHorizontally = horizontalOverlap > minWidth * 0.45f

        val verticalGap = max(0, max(b.top - a.bottom, a.top - b.bottom))
        val avgLineHeight = min(a.height(), b.height()).coerceAtLeast(18)
        return alignedHorizontally && verticalGap < (avgLineHeight * 0.55f).toInt()
    }

    private fun shouldMergeVerticalJapaneseColumns(
        a: Rect,
        b: Rect,
        avgColWidth: Float
    ): Boolean {
        val verticalOverlap = min(a.bottom, b.bottom) - max(a.top, b.top)
        val minHeight = min(a.height(), b.height()).coerceAtLeast(1)
        val strongVerticalOverlap = verticalOverlap > minHeight * 0.45f

        val horizontalGap = max(0, max(b.left - a.right, a.left - b.right))
        val maxGap = (avgColWidth.coerceAtLeast(12f) * 0.85f).toInt()
        return strongVerticalOverlap && horizontalGap < maxGap
    }

    @Synchronized
    fun release() {
        if (activeOcrCalls > 0) {
            pendingRelease = true
            return
        }
        closeRecognizersLocked()
    }

    companion object {
        private const val COARSE_GRID_MIN_WIDTH = 850
        private const val SMALL_TEXT_MIN_DIM = 720
        private const val FULL_WIDTH_NO_UPSCALE_PX = 960
        private const val SMALL_TEXT_MAX_HEIGHT = 1100
        private const val SMALL_TEXT_UPSCALE_FACTOR = 1.5f
        private const val MIN_BLOCK_SIZE_PX = 8
        private val CJK_INTER_SPACE_REGEX = Regex("(?<=[^\\p{ASCII}])\\s+(?=[^\\p{ASCII}])")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private const val LATIN_VOWELS_LOWER = "aeiouyáéíóúüàèìòùâêîôûãõ"
        private const val COMIC_SENTENCE_PUNCTUATION = "!?.,;:'\"¡¿-…()~"
        private val VALID_SHORT_LATIN_WORDS = setOf(
            "NO", "OK", "HI", "GO", "OH", "AH", "EH", "YO", "YA",
            "SI", "SÍ", "ME", "WE", "HE", "MY", "SO", "UP", "HA"
        )

        /**
         * Computes a deterministic positive Int ID from quantized bubble bounds and normalized text
         * so progressive strip updates never shift peekingBubbleId or Quick-Edit targets.
         */
        fun stableBubbleId(bounds: Rect, originalText: String): Int {
            return stableBubbleId(bounds.left, bounds.top, bounds.right, bounds.bottom, originalText)
        }

        /**
         * Pure JVM-testable overload computing a deterministic positive Int bubble ID.
         */
        fun stableBubbleId(
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
            originalText: String
        ): Int {
            val qLeft = left / 16
            val qTop = top / 16
            val qRight = right / 16
            val qBottom = bottom / 16
            val normalized = originalText.trim().lowercase().replace(WHITESPACE_REGEX, " ")
            var hash = 17
            hash = hash * 31 + qLeft
            hash = hash * 31 + qTop
            hash = hash * 31 + qRight
            hash = hash * 31 + qBottom
            hash = hash * 31 + normalized.hashCode()
            val positive = hash and 0x7FFFFFFF
            return if (positive == 0) 1 else positive
        }

        /**
         * Merges incoming tile bubbles into existing bubbles, deduplicating overlapping detections
         * across tile seams by keeping whichever has the longer/more complete originalText,
         * while assigning and preserving stable deterministic positive IDs.
         */
        fun mergeAndDeduplicateBubbles(
            existing: List<TextBubble>,
            incoming: List<TextBubble>
        ): List<TextBubble> {
            if (existing.isEmpty() && incoming.isEmpty()) return emptyList()

            val merged = mutableListOf<TextBubble>()

            fun insertOrDeduplicate(candidate: TextBubble, preserveExistingId: Boolean) {
                val overlappingIndices = mutableListOf<Int>()
                for (i in merged.indices) {
                    val prev = merged[i]
                    if (ImageAnalysis.shouldDeduplicateBoxes(
                            prev.bounds.left,
                            prev.bounds.top,
                            prev.bounds.right,
                            prev.bounds.bottom,
                            candidate.bounds.left,
                            candidate.bounds.top,
                            candidate.bounds.right,
                            candidate.bounds.bottom
                        )
                    ) {
                        overlappingIndices.add(i)
                    }
                }

                if (overlappingIndices.isEmpty()) {
                    val assignedId = if (preserveExistingId && candidate.id > 0) {
                        candidate.id
                    } else {
                        stableBubbleId(candidate.bounds, candidate.originalText)
                    }
                    merged.add(candidate.copy(id = assignedId))
                    return
                }

                val candidateLen = candidate.originalText.trim().length
                val bestExistingLen = overlappingIndices.maxOf { merged[it].originalText.trim().length }
                if (candidateLen > bestExistingLen) {
                    val firstIdx = overlappingIndices.first()
                    val keptId = merged[firstIdx].id.takeIf { it > 0 }
                        ?: stableBubbleId(candidate.bounds, candidate.originalText)
                    merged[firstIdx] = candidate.copy(id = keptId)
                    for (k in overlappingIndices.size - 1 downTo 1) {
                        merged.removeAt(overlappingIndices[k])
                    }
                }
            }

            for (bubble in existing) {
                insertOrDeduplicate(bubble, preserveExistingId = true)
            }
            for (bubble in incoming) {
                insertOrDeduplicate(bubble, preserveExistingId = false)
            }

            val usedIds = HashSet<Int>(merged.size)
            return merged.mapIndexed { idx, bubble ->
                var id = if (bubble.id > 0) {
                    bubble.id
                } else {
                    stableBubbleId(bubble.bounds, bubble.originalText)
                }
                while (!usedIds.add(id)) {
                    id = if (id == Int.MAX_VALUE) 1 else id + 1
                }
                bubble.copy(id = id, readingOrderIndex = idx)
            }
        }
    }
}

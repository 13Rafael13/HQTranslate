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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Combines coarse-to-fine grid scanning ("quadradinhos"), white-bubble connected-components rescue,
 * separable Lanczos-3 + 24px white-margin NV21 upscaling, and ML Kit v2 confidence-guided retries.
 * - Supports high-contrast NV21 grayscale buffers with 3x3 unsharp mask sharpening (Ideia 4) for crisp tiny text.
 * - Supports Virtual Zoom (1.6x on horizontal strips capped at 1728px, 2.0x on small crops/sub-cells),
 *   Pass-1.5 white speech-bubble rescue with Lanczos-3 + autocontrast + 24px white padding (Tecnologias 1 & 2),
 *   Pass-2 zoomed sub-cell rescue for colored/floating regions, and confidence/small-letter guided
 *   Lanczos-3 retry for weak Pass-1 bubbles (Tecnologia 3).
 * - Cleans mid-word hyphenated line breaks and stray leading dots via ImageAnalysis.cleanComicOcrText.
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
        val text: String,
        val confidence: Float = 1f,
        val minLineHeightPx: Float = 24f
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
            preferredAutoScript = preferredAutoScript,
            enableVirtualZoom = !useCoarseGrid
        )
    }

    /**
     * Runs focused OCR on a single overlapping tile or horizontal strip bitmap with Virtual Zoom
     * (1.6x for full-width strips capped at 1728px width, 2.0x for small crops/sub-cells with
     * max dimension < 750px, even dimensions) and NV21 unsharp mask sharpening, sampling bubble
     * colors from the original tile and translating bounding boxes into full-crop coordinates.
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
            preferredAutoScript = preferredAutoScript,
            enableVirtualZoom = true
        )
    }

    /**
     * Ultra-fast single-pass OCR for an individual comic panel or sector:
     * - Runs ONE direct ML Kit OCR pass on RGB InputImage.fromBitmap by default (useGrayscaleOcr = false)
     *   so both text inside white balloons and text floating outside balloons over textured/colored art
     *   stays crisp without Kotlin NV21 conversion overhead.
     * - Upscales gently (1.5x, capped at 1152px max dim) only when the sector is genuinely small
     *   (max dim < 760px) and wraps the sector in a +20px neutral quiet-zone border so glyphs touching
     *   the left, right, top, or bottom edges are never dropped, recycling temp bitmaps in finally.
     * - Runs targeted Lanczos-3 confidence retry only on at most 2 truly weak/tiny bubbles
     *   (confidence < 0.68f or minLineHeightPx < 12f, capped at 960px max dim).
     * - Skips Pass-1.5 white-bubble and Pass-2 sub-cell loops for 5x-8x faster panel streaming.
     */
    suspend fun detectBubblesInSectorFast(
        sectorBitmap: Bitmap,
        offsetX: Int,
        offsetY: Int,
        comicMode: DetectedComicMode,
        filterSfx: Boolean,
        sourceLanguageMode: SourceLanguageMode = SourceLanguageMode.AUTO,
        useGrayscaleOcr: Boolean = false,
        preferredAutoScript: String? = null
    ): List<TextBubble> {
        val srcW = sectorBitmap.width
        val srcH = sectorBitmap.height
        if (srcW < 2 || srcH < 2) return emptyList()

        val zoomDims = computeFastSectorZoomDimensions(srcW, srcH)
        val scaledW = zoomDims[0]
        val scaledH = zoomDims[1]
        val shouldUpscale = scaledW > srcW || scaledH > srcH

        var upscaledBitmap: Bitmap? = null
        val ocrBitmap = if (shouldUpscale) {
            try {
                Bitmap.createScaledBitmap(sectorBitmap, scaledW, scaledH, true).also {
                    if (it !== sectorBitmap) {
                        upscaledBitmap = it
                    }
                }
            } catch (_: OutOfMemoryError) {
                sectorBitmap
            }
        } else {
            sectorBitmap
        }

        val scaleX = ocrBitmap.width.toFloat() / srcW.toFloat()
        val scaleY = ocrBitmap.height.toFloat() / srcH.toFloat()

        var paddedBitmap: Bitmap? = null
        var quietPadPx = 0
        val paddedOcrBitmap = try {
            ImageAnalysis.padBitmapWithNeutralBorder(ocrBitmap, FAST_SECTOR_QUIET_PAD_PX).also {
                if (it !== ocrBitmap) {
                    paddedBitmap = it
                    quietPadPx = FAST_SECTOR_QUIET_PAD_PX
                }
            }
        } catch (_: OutOfMemoryError) {
            ocrBitmap
        }

        acquireOcrSession()
        val (rawBlocks, detectedLangCode) = try {
            val grayscaleImage = if (useGrayscaleOcr && comicMode == DetectedComicMode.MANGA_RTL) {
                buildGrayscaleInputImage(
                    screenBitmap = paddedOcrBitmap,
                    applySharpen = true,
                    sharpenAmountPercent = DEFAULT_SHARPEN_AMOUNT_PERCENT
                )
            } else {
                null
            }

            runLanguageDetectionForInput(
                sourceLanguageMode = sourceLanguageMode,
                fallbackBitmap = paddedOcrBitmap,
                grayscaleImage = grayscaleImage,
                candidateRegions = null,
                filterSfx = filterSfx,
                sourceWidth = srcW,
                sourceHeight = srcH,
                grayscaleScaleX = scaleX,
                grayscaleScaleY = scaleY,
                grayscalePadLeft = quietPadPx,
                grayscalePadTop = quietPadPx,
                fallbackScaleX = scaleX,
                fallbackScaleY = scaleY,
                fallbackPadLeft = quietPadPx,
                fallbackPadTop = quietPadPx,
                preferredAutoScript = preferredAutoScript
            )
        } finally {
            releaseOcrSession()
            paddedBitmap?.let { bmp ->
                if (!bmp.isRecycled) {
                    bmp.recycle()
                }
            }
            upscaledBitmap?.let { bmp ->
                if (!bmp.isRecycled) {
                    bmp.recycle()
                }
            }
        }

        if (rawBlocks.isEmpty()) return emptyList()

        val merged = mergeNearbyBubbleBlocks(rawBlocks, detectedLangCode)
        val refined = if (merged.isNotEmpty()) {
            refineWeakBubblesWithLanczos(
                sourceBitmap = sectorBitmap,
                bubbles = merged,
                detectedLangCode = detectedLangCode,
                filterSfx = filterSfx,
                maxRetries = FAST_SECTOR_MAX_CONFIDENCE_RETRIES,
                weakConfidenceThreshold = FAST_SECTOR_WEAK_CONFIDENCE_THRESHOLD,
                weakLineHeightThresholdPx = FAST_SECTOR_WEAK_LINE_HEIGHT_PX,
                maxOutputDimPx = FAST_SECTOR_RETRY_MAX_OUTPUT_DIM_PX
            )
        } else {
            merged
        }

        return buildTextBubbles(
            rawBubbles = refined,
            sourceBitmap = sectorBitmap,
            offsetX = offsetX,
            offsetY = offsetY,
            comicMode = comicMode,
            detectedLangCode = detectedLangCode
        )
    }

    /**
     * High-accuracy focused OCR for 1-Tap Focused Scan and Additive Lupa, optimized for stylized
     * manhwa fonts, colored lettering, and white-on-dark panels:
     * - Pass A: upscales cropBitmap by 2.0x (capped at 1100px max dim), adds a +24px neutral
     *   quiet-zone border, and runs RGB ML Kit OCR, immediately recycling temp bitmaps in finally.
     * - Pass B: if Pass A returns empty or its average confidence is below 0.70f, checks crop mean
     *   luminance: when dark (meanLuma < 120) runs ImageAnalysis.buildInvertedLanczosNv21 at 2.5x
     *   with +24px padding so white/yellow/colored text on dark panels becomes black-on-white;
     *   otherwise runs ImageAnalysis.buildLanczos3Nv21WithWhitePadding at 2.5x with +24px padding.
     *   Keeps whichever pass yields cleaner, higher-confidence bubbles.
     */
    suspend fun detectBubblesFocusedAtPoint(
        cropBitmap: Bitmap,
        offsetX: Int,
        offsetY: Int,
        comicMode: DetectedComicMode,
        filterSfx: Boolean,
        sourceLanguageMode: SourceLanguageMode = SourceLanguageMode.AUTO,
        preferredAutoScript: String? = null
    ): List<TextBubble> {
        val srcW = cropBitmap.width
        val srcH = cropBitmap.height
        if (srcW < 2 || srcH < 2) return emptyList()

        val maxSrcDim = max(srcW, srcH)
        val maxAllowedScaleA = FOCUSED_PASS_A_MAX_DIM_PX.toFloat() / maxSrcDim.toFloat()
        val effectiveScaleA = min(FOCUSED_PASS_A_SCALE, maxAllowedScaleA)
        val scaledW = if (effectiveScaleA > 1.01f) {
            ((srcW * effectiveScaleA).roundToInt() and 1.inv()).coerceIn(2, FOCUSED_PASS_A_MAX_DIM_PX)
        } else {
            srcW
        }
        val scaledH = if (effectiveScaleA > 1.01f) {
            ((srcH * effectiveScaleA).roundToInt() and 1.inv()).coerceIn(2, FOCUSED_PASS_A_MAX_DIM_PX)
        } else {
            srcH
        }
        val shouldUpscaleA = scaledW > srcW || scaledH > srcH

        var upscaledBitmap: Bitmap? = null
        val ocrBitmapA = if (shouldUpscaleA) {
            try {
                Bitmap.createScaledBitmap(cropBitmap, scaledW, scaledH, true).also {
                    if (it !== cropBitmap) {
                        upscaledBitmap = it
                    }
                }
            } catch (_: OutOfMemoryError) {
                cropBitmap
            }
        } else {
            cropBitmap
        }

        val scaleAX = ocrBitmapA.width.toFloat() / srcW.toFloat()
        val scaleAY = ocrBitmapA.height.toFloat() / srcH.toFloat()

        var paddedBitmapA: Bitmap? = null
        var padPxA = 0
        val paddedOcrBitmapA = try {
            ImageAnalysis.padBitmapWithNeutralBorder(ocrBitmapA, FOCUSED_QUIET_PAD_PX).also {
                if (it !== ocrBitmapA) {
                    paddedBitmapA = it
                    padPxA = FOCUSED_QUIET_PAD_PX
                }
            }
        } catch (_: OutOfMemoryError) {
            ocrBitmapA
        }

        // Pass A: RGB 2.0x + 24px neutral quiet-zone border
        acquireOcrSession()
        val (passARaw, passALang) = try {
            runLanguageDetectionForInput(
                sourceLanguageMode = sourceLanguageMode,
                fallbackBitmap = paddedOcrBitmapA,
                grayscaleImage = null,
                candidateRegions = null,
                filterSfx = filterSfx,
                sourceWidth = srcW,
                sourceHeight = srcH,
                grayscaleScaleX = scaleAX,
                grayscaleScaleY = scaleAY,
                grayscalePadLeft = padPxA,
                grayscalePadTop = padPxA,
                fallbackScaleX = scaleAX,
                fallbackScaleY = scaleAY,
                fallbackPadLeft = padPxA,
                fallbackPadTop = padPxA,
                preferredAutoScript = preferredAutoScript
            )
        } finally {
            releaseOcrSession()
            paddedBitmapA?.let { bmp ->
                if (!bmp.isRecycled) {
                    bmp.recycle()
                }
            }
            upscaledBitmap?.let { bmp ->
                if (!bmp.isRecycled) {
                    bmp.recycle()
                }
            }
        }

        val passAMerged = mergeNearbyBubbleBlocks(passARaw, passALang)
        val passAAvgConf = if (passAMerged.isEmpty()) {
            0f
        } else {
            passAMerged.sumOf { it.confidence.toDouble() }.toFloat() / passAMerged.size.toFloat()
        }

        var chosenBubbles = passAMerged
        var chosenLang = passALang

        // Pass B: Automatic Dark-Invert / Lanczos-3 fallback when Pass A is empty or low-confidence
        if (passAMerged.isEmpty() || passAAvgConf < FOCUSED_PASS_B_CONFIDENCE_THRESHOLD) {
            currentCoroutineContext().ensureActive()
            val meanLuma = ImageAnalysis.computeBitmapMeanLuma(cropBitmap)
            val maxAllowedScaleB = (FOCUSED_PASS_B_MAX_DIM_PX.toFloat() / maxSrcDim.toFloat())
                .coerceAtLeast(1.0f)
            val passBScale = min(FOCUSED_PASS_B_SCALE, maxAllowedScaleB).coerceAtLeast(1.0f)

            val paddedNv21 = try {
                if (meanLuma < FOCUSED_DARK_LUMA_THRESHOLD) {
                    ImageAnalysis.buildInvertedLanczosNv21(
                        bitmap = cropBitmap,
                        scale = passBScale,
                        padPx = FOCUSED_QUIET_PAD_PX,
                        sharpenAmountPercent = SUB_CELL_SHARPEN_AMOUNT_PERCENT
                    )
                } else {
                    ImageAnalysis.buildLanczos3Nv21WithWhitePadding(
                        bitmap = cropBitmap,
                        scale = passBScale,
                        padPx = FOCUSED_QUIET_PAD_PX,
                        sharpenAmountPercent = SUB_CELL_SHARPEN_AMOUNT_PERCENT,
                        applyAutocontrast = true
                    )
                }
            } catch (_: OutOfMemoryError) {
                null
            } catch (_: Throwable) {
                null
            }

            if (paddedNv21 != null &&
                paddedNv21.nv21.isNotEmpty() &&
                paddedNv21.width >= 2 &&
                paddedNv21.height >= 2
            ) {
                val nv21Image = try {
                    InputImage.fromByteBuffer(
                        ByteBuffer.wrap(paddedNv21.nv21),
                        paddedNv21.width,
                        paddedNv21.height,
                        0,
                        InputImage.IMAGE_FORMAT_NV21
                    )
                } catch (_: Throwable) {
                    null
                }

                if (nv21Image != null) {
                    acquireOcrSession()
                    val (passBRaw, passBLang) = try {
                        runLanguageDetectionForInput(
                            sourceLanguageMode = sourceLanguageMode,
                            fallbackBitmap = cropBitmap,
                            grayscaleImage = nv21Image,
                            candidateRegions = null,
                            filterSfx = filterSfx,
                            sourceWidth = srcW,
                            sourceHeight = srcH,
                            grayscaleScaleX = paddedNv21.scaleX,
                            grayscaleScaleY = paddedNv21.scaleY,
                            grayscalePadLeft = paddedNv21.padLeft,
                            grayscalePadTop = paddedNv21.padTop,
                            fallbackScaleX = 1f,
                            fallbackScaleY = 1f,
                            fallbackPadLeft = 0,
                            fallbackPadTop = 0,
                            preferredAutoScript = preferredAutoScript
                        )
                    } finally {
                        releaseOcrSession()
                    }

                    val passBMerged = mergeNearbyBubbleBlocks(passBRaw, passBLang)
                    if (passBMerged.isNotEmpty()) {
                        if (passAMerged.isEmpty()) {
                            chosenBubbles = passBMerged
                            chosenLang = passBLang
                        } else {
                            val passBAvgConf = passBMerged.sumOf { it.confidence.toDouble() }.toFloat() /
                                passBMerged.size.toFloat()
                            val passAChars = passAMerged.sumOf { it.text.trim().length }
                            val passBChars = passBMerged.sumOf { it.text.trim().length }
                            val passBIsBetter = passBAvgConf > passAAvgConf + CONFIDENCE_IMPROVEMENT_MARGIN ||
                                (passBAvgConf >= passAAvgConf - 0.05f && passBChars > passAChars)
                            if (passBIsBetter) {
                                chosenBubbles = passBMerged
                                chosenLang = passBLang
                            }
                        }
                    }
                }
            }
        }

        if (chosenBubbles.isEmpty()) return emptyList()

        return buildTextBubbles(
            rawBubbles = chosenBubbles,
            sourceBitmap = cropBitmap,
            offsetX = offsetX,
            offsetY = offsetY,
            comicMode = comicMode,
            detectedLangCode = chosenLang
        )
    }

    /**
     * Multi-pass Virtual Zoom OCR for a horizontal comic strip:
     * - Pass 1 runs detectBubblesInTile on the full-width strip (1.6x virtual zoom + sharpen +
     *   Tecnologia 3 confidence/small-letter guided Lanczos-3 retry).
     * - Pass 1.5 (Tecnologia 1 + Tecnologia 2) runs ImageAnalysis.findWhiteBubbleRegions on the
     *   strip (< 8ms, ~160 KB transient RAM), finds up to 6 missed white speech bubbles or narration
     *   boxes not already covered by Pass 1, crops each missed bubble (+6px margin), upscales with
     *   separable Lanczos-3 (2.5x..3.0x capped at 1100px) + autocontrast + unsharp 75% + 24px white
     *   margin padding, runs ML Kit OCR, maps boxes back to full-crop coordinates, and merges them.
     * - Pass 2 checks overlapping 2x2 sub-cells (16% overlap) for any remaining non-white, colored,
     *   or floating missed regions, using Lanczos-3 + 24px white padding for compact sub-cells,
     *   immediately recycling every temporary crop bitmap in finally.
     */
    suspend fun detectBubblesInStripWithZoomRescue(
        stripBitmap: Bitmap,
        offsetX: Int,
        offsetY: Int,
        comicMode: DetectedComicMode,
        filterSfx: Boolean,
        sourceLanguageMode: SourceLanguageMode = SourceLanguageMode.AUTO,
        useGrayscaleOcr: Boolean = true,
        preferredAutoScript: String? = null
    ): List<TextBubble> {
        val stripW = stripBitmap.width
        val stripH = stripBitmap.height
        if (stripW < 2 || stripH < 2) return emptyList()

        // Pass 1: full-width strip with Virtual Zoom (1.6x, or 2.0x if already small) + confidence retry
        val pass1Bubbles = detectBubblesInTile(
            tileBitmap = stripBitmap,
            offsetX = offsetX,
            offsetY = offsetY,
            comicMode = comicMode,
            filterSfx = filterSfx,
            sourceLanguageMode = sourceLanguageMode,
            useGrayscaleOcr = useGrayscaleOcr,
            preferredAutoScript = preferredAutoScript
        )

        // If strip is already small, Pass 1 ran at 2.0x zoom; skip quadrant subdivision
        if (stripW < MIN_SUB_ZOOM_STRIP_DIM && stripH < MIN_SUB_ZOOM_STRIP_DIM) {
            return pass1Bubbles
        }

        var effectivePreferredScript = preferredAutoScript
            ?: if (sourceLanguageMode == SourceLanguageMode.AUTO) {
                pass1Bubbles.firstOrNull {
                    it.detectedLanguageCode == "ja" || it.detectedLanguageCode == "ko"
                }?.detectedLanguageCode
            } else {
                null
            }

        var accumulated = pass1Bubbles
        var rescuedAny = false

        // Pass 1.5 (Tecnologia 1 + Tecnologia 2): fast white speech-bubble & narration-box rescue
        val whiteBubbleRegions = ImageAnalysis.findWhiteBubbleRegions(stripBitmap)
        var whiteRescuesAttempted = 0
        for (region in whiteBubbleRegions) {
            if (whiteRescuesAttempted >= MAX_WHITE_BUBBLE_RESCUES_PER_STRIP) break
            currentCoroutineContext().ensureActive()

            val fullLeft = offsetX + region.left
            val fullTop = offsetY + region.top
            val fullRight = offsetX + region.right
            val fullBottom = offsetY + region.bottom
            if (isRegionCoveredByBubbles(fullLeft, fullTop, fullRight, fullBottom, accumulated)) {
                continue
            }

            val cropLeft = (region.left - WHITE_BUBBLE_CROP_MARGIN_PX).coerceIn(0, stripW - 1)
            val cropTop = (region.top - WHITE_BUBBLE_CROP_MARGIN_PX).coerceIn(0, stripH - 1)
            val cropRight = (region.right + WHITE_BUBBLE_CROP_MARGIN_PX).coerceIn(cropLeft + 1, stripW)
            val cropBottom = (region.bottom + WHITE_BUBBLE_CROP_MARGIN_PX).coerceIn(cropTop + 1, stripH)
            val cropW = cropRight - cropLeft
            val cropH = cropBottom - cropTop
            if (cropW < 12 || cropH < 12) continue

            val cropBitmap = try {
                Bitmap.createBitmap(stripBitmap, cropLeft, cropTop, cropW, cropH)
            } catch (_: OutOfMemoryError) {
                continue
            }

            whiteRescuesAttempted++
            try {
                val targetScale = computeWhiteBubbleRescueScale(cropW, cropH)
                val rescued = detectBubblesWithLanczosPadding(
                    cropBitmap = cropBitmap,
                    offsetX = offsetX + cropLeft,
                    offsetY = offsetY + cropTop,
                    comicMode = comicMode,
                    filterSfx = filterSfx,
                    sourceLanguageMode = sourceLanguageMode,
                    preferredAutoScript = effectivePreferredScript,
                    scale = targetScale,
                    padPx = LANCZOS_WHITE_PAD_PX,
                    sharpenAmountPercent = SUB_CELL_SHARPEN_AMOUNT_PERCENT,
                    applyAutocontrast = true
                )
                if (rescued.isNotEmpty()) {
                    accumulated = mergeAndDeduplicateBubbles(
                        existing = accumulated,
                        incoming = rescued
                    )
                    rescuedAny = true
                    if (effectivePreferredScript == null && sourceLanguageMode == SourceLanguageMode.AUTO) {
                        effectivePreferredScript = rescued.firstOrNull {
                            it.detectedLanguageCode == "ja" || it.detectedLanguageCode == "ko"
                        }?.detectedLanguageCode
                    }
                }
            } finally {
                if (cropBitmap !== stripBitmap && !cropBitmap.isRecycled) {
                    cropBitmap.recycle()
                }
            }
        }

        // Pass 2: 2x2 sub-cell rescue for any remaining non-white, colored, or floating missed regions
        val subCells = ImageAnalysis.buildSubZoomCells(
            width = stripW,
            height = stripH,
            cols = 2,
            rows = 2,
            overlapFrac = SUB_CELL_OVERLAP_FRAC
        )

        for (cell in subCells) {
            currentCoroutineContext().ensureActive()
            val cLeft = cell[0]
            val cTop = cell[1]
            val cRight = cell[2]
            val cBottom = cell[3]
            val cellW = cRight - cLeft
            val cellH = cBottom - cTop
            if (cellW < 16 || cellH < 16) continue

            if (!needsSubCellZoomRescue(
                    cellLeft = cLeft,
                    cellTop = cTop,
                    cellRight = cRight,
                    cellBottom = cBottom,
                    offsetX = offsetX,
                    offsetY = offsetY,
                    pass1Bubbles = accumulated
                )
            ) {
                continue
            }

            if (!ImageAnalysis.hasTextActivityInRegion(stripBitmap, cLeft, cTop, cRight, cBottom)) {
                continue
            }

            val subBitmap = try {
                Bitmap.createBitmap(stripBitmap, cLeft, cTop, cellW, cellH)
            } catch (_: OutOfMemoryError) {
                continue
            }

            try {
                val rescued = if (useGrayscaleOcr && max(cellW, cellH) <= SMALL_CROP_MAX_DIM_PX) {
                    val maxAllowedScale = MAX_SUB_CELL_LANCZOS_DIM_PX.toFloat() / max(cellW, cellH).toFloat()
                    val subScale = min(SUB_CELL_RESCUE_ZOOM_FACTOR, maxAllowedScale).coerceAtLeast(1.0f)
                    detectBubblesWithLanczosPadding(
                        cropBitmap = subBitmap,
                        offsetX = offsetX + cLeft,
                        offsetY = offsetY + cTop,
                        comicMode = comicMode,
                        filterSfx = filterSfx,
                        sourceLanguageMode = sourceLanguageMode,
                        preferredAutoScript = effectivePreferredScript,
                        scale = subScale,
                        padPx = LANCZOS_WHITE_PAD_PX,
                        sharpenAmountPercent = SUB_CELL_SHARPEN_AMOUNT_PERCENT,
                        applyAutocontrast = true
                    )
                } else {
                    detectBubblesInternal(
                        sourceBitmap = subBitmap,
                        offsetX = offsetX + cLeft,
                        offsetY = offsetY + cTop,
                        comicMode = comicMode,
                        filterSfx = filterSfx,
                        sourceLanguageMode = sourceLanguageMode,
                        useGrayscaleOcr = useGrayscaleOcr,
                        useCoarseGrid = false,
                        preferredAutoScript = effectivePreferredScript,
                        enableVirtualZoom = true,
                        forceZoomFactor = SUB_CELL_RESCUE_ZOOM_FACTOR,
                        sharpenAmountPercent = SUB_CELL_SHARPEN_AMOUNT_PERCENT,
                        forceSharpenedGrayscale = true,
                        enableConfidenceRetry = false
                    )
                }
                if (rescued.isNotEmpty()) {
                    accumulated = mergeAndDeduplicateBubbles(
                        existing = accumulated,
                        incoming = rescued
                    )
                    rescuedAny = true
                }
            } finally {
                if (subBitmap !== stripBitmap && !subBitmap.isRecycled) {
                    subBitmap.recycle()
                }
            }
        }

        if (!rescuedAny || accumulated.size <= 1) {
            return accumulated
        }

        val sorted = ImageAnalysis.sortByReadingOrder(accumulated, comicMode) { it.bounds }
        return sorted.mapIndexed { idx, bubble ->
            bubble.copy(readingOrderIndex = idx)
        }
    }

    private fun needsSubCellZoomRescue(
        cellLeft: Int,
        cellTop: Int,
        cellRight: Int,
        cellBottom: Int,
        offsetX: Int,
        offsetY: Int,
        pass1Bubbles: List<TextBubble>
    ): Boolean {
        if (pass1Bubbles.isEmpty()) return true
        val cellW = (cellRight - cellLeft).coerceAtLeast(1)
        val cellH = (cellBottom - cellTop).coerceAtLeast(1)
        val padX = cellW / 4
        val padY = cellH / 4
        val coreLeft = offsetX + cellLeft + padX
        val coreTop = offsetY + cellTop + padY
        val coreRight = offsetX + cellRight - padX
        val coreBottom = offsetY + cellBottom - padY

        for (bubble in pass1Bubbles) {
            val b = bubble.bounds
            if (b.height() < MIN_PASS1_STRONG_BUBBLE_HEIGHT_PX) continue
            val overlapsCore = b.left < coreRight && b.right > coreLeft &&
                b.top < coreBottom && b.bottom > coreTop
            if (overlapsCore) return false
        }
        return true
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
        preferredAutoScript: String?,
        enableVirtualZoom: Boolean = true,
        forceZoomFactor: Float? = null,
        sharpenAmountPercent: Int = DEFAULT_SHARPEN_AMOUNT_PERCENT,
        forceSharpenedGrayscale: Boolean = false,
        enableConfidenceRetry: Boolean = true
    ): List<TextBubble> {
        if (sourceBitmap.width < 2 || sourceBitmap.height < 2) return emptyList()

        // Virtual Zoom: upscale strips by 1.6x (capped at 1728px width) and small crops/sub-cells
        // (max dim < 750px) by 2.0x with even dimensions so tiny manga/book text stays crisp.
        val zoomDims = if (enableVirtualZoom) {
            computeVirtualZoomDimensions(
                width = sourceBitmap.width,
                height = sourceBitmap.height,
                forceZoomFactor = forceZoomFactor
            )
        } else {
            intArrayOf(sourceBitmap.width, sourceBitmap.height)
        }
        val scaledWidth = zoomDims[0]
        val scaledHeight = zoomDims[1]
        val shouldUpscale = scaledWidth > sourceBitmap.width || scaledHeight > sourceBitmap.height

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

            // Step 2: Color-aware OCR input — use high-contrast sharpened NV21 grayscale for B&W
            // manga (or Pass-2 zoom rescue); keep RGB bitmap for colored comics/webtoons in Pass 1.
            val grayscaleImage = if (
                useGrayscaleOcr &&
                (comicMode == DetectedComicMode.MANGA_RTL || forceSharpenedGrayscale)
            ) {
                buildGrayscaleInputImage(
                    screenBitmap = ocrBitmap,
                    applySharpen = sharpenAmountPercent > 0,
                    sharpenAmountPercent = sharpenAmountPercent
                )
            } else {
                null
            }

            runLanguageDetectionForInput(
                sourceLanguageMode = sourceLanguageMode,
                fallbackBitmap = ocrBitmap,
                grayscaleImage = grayscaleImage,
                candidateRegions = candidateRegions,
                filterSfx = filterSfx,
                sourceWidth = sourceBitmap.width,
                sourceHeight = sourceBitmap.height,
                grayscaleScaleX = scaleX,
                grayscaleScaleY = scaleY,
                grayscalePadLeft = 0,
                grayscalePadTop = 0,
                fallbackScaleX = scaleX,
                fallbackScaleY = scaleY,
                preferredAutoScript = preferredAutoScript
            )
        } finally {
            releaseOcrSession()
            // Immediately release the temporary upscaled bitmap once Pass-1 OCR completes
            upscaledBitmap?.let { bmp ->
                if (!bmp.isRecycled) {
                    bmp.recycle()
                }
            }
        }

        // Step 3: Merge closely stacked blocks (and vertical Japanese columns) belonging to the same speech bubble
        val merged = mergeNearbyBubbleBlocks(rawBlocks, detectedLangCode)

        // Step 4 (Tecnologia 3): Confidence & small-letter guided Lanczos-3 + 24px white-margin retry
        val refined = if (enableConfidenceRetry && merged.isNotEmpty()) {
            refineWeakBubblesWithLanczos(
                sourceBitmap = sourceBitmap,
                bubbles = merged,
                detectedLangCode = detectedLangCode,
                filterSfx = filterSfx
            )
        } else {
            merged
        }

        return buildTextBubbles(
            rawBubbles = refined,
            sourceBitmap = sourceBitmap,
            offsetX = offsetX,
            offsetY = offsetY,
            comicMode = comicMode,
            detectedLangCode = detectedLangCode
        )
    }

    /**
     * Runs Tecnologia 2 OCR on a compact crop (missed white bubble or small sub-cell) using
     * zero-extra-Bitmap separable Lanczos-3 upscaling + autocontrast + unsharp mask + white quiet-zone
     * padding, mapping recognized bounding boxes back by subtracting padLeft/padTop, dividing by
     * scaleX/scaleY, and translating by (offsetX, offsetY).
     */
    private suspend fun detectBubblesWithLanczosPadding(
        cropBitmap: Bitmap,
        offsetX: Int,
        offsetY: Int,
        comicMode: DetectedComicMode,
        filterSfx: Boolean,
        sourceLanguageMode: SourceLanguageMode,
        preferredAutoScript: String?,
        scale: Float,
        padPx: Int = LANCZOS_WHITE_PAD_PX,
        sharpenAmountPercent: Int = SUB_CELL_SHARPEN_AMOUNT_PERCENT,
        applyAutocontrast: Boolean = true
    ): List<TextBubble> {
        if (cropBitmap.width < 2 || cropBitmap.height < 2) return emptyList()

        val padded = try {
            ImageAnalysis.buildLanczos3Nv21WithWhitePadding(
                bitmap = cropBitmap,
                scale = scale,
                padPx = padPx,
                sharpenAmountPercent = sharpenAmountPercent,
                applyAutocontrast = applyAutocontrast
            )
        } catch (_: OutOfMemoryError) {
            return emptyList()
        } catch (_: Throwable) {
            return emptyList()
        }

        val paddedInputImage = if (padded.nv21.isNotEmpty() && padded.width >= 2 && padded.height >= 2) {
            try {
                InputImage.fromByteBuffer(
                    ByteBuffer.wrap(padded.nv21),
                    padded.width,
                    padded.height,
                    0,
                    InputImage.IMAGE_FORMAT_NV21
                )
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }

        acquireOcrSession()
        val (rawBlocks, detectedLangCode) = try {
            runLanguageDetectionForInput(
                sourceLanguageMode = sourceLanguageMode,
                fallbackBitmap = cropBitmap,
                grayscaleImage = paddedInputImage,
                candidateRegions = null,
                filterSfx = filterSfx,
                sourceWidth = cropBitmap.width,
                sourceHeight = cropBitmap.height,
                grayscaleScaleX = padded.scaleX,
                grayscaleScaleY = padded.scaleY,
                grayscalePadLeft = padded.padLeft,
                grayscalePadTop = padded.padTop,
                fallbackScaleX = 1f,
                fallbackScaleY = 1f,
                preferredAutoScript = preferredAutoScript
            )
        } finally {
            releaseOcrSession()
        }

        if (rawBlocks.isEmpty()) return emptyList()
        val merged = mergeNearbyBubbleBlocks(rawBlocks, detectedLangCode)
        return buildTextBubbles(
            rawBubbles = merged,
            sourceBitmap = cropBitmap,
            offsetX = offsetX,
            offsetY = offsetY,
            comicMode = comicMode,
            detectedLangCode = detectedLangCode
        )
    }

    /**
     * Tecnologia 3: Confidence and small-letter guided Lanczos-3 retry.
     * Identifies up to 4 compact Pass-1 bubbles with low ML Kit v2 confidence (< 0.78f) or tiny
     * line height (< 16px), crops each with +10px context padding, computes the target upscale factor
     * via ImageAnalysis.computeTargetUpscaleForCharHeight, builds a Lanczos-3 + autocontrast +
     * sharpen + 24px white-margin NV21 buffer when targetScale >= 1.4f, re-runs the matching ML Kit
     * recognizer, and keeps the improved text when confidence improves or tiny lettering recovers
     * more clean characters.
     */
    private suspend fun refineWeakBubblesWithLanczos(
        sourceBitmap: Bitmap,
        bubbles: List<RawBubble>,
        detectedLangCode: String,
        filterSfx: Boolean,
        maxRetries: Int = MAX_CONFIDENCE_RETRY_BUBBLES,
        weakConfidenceThreshold: Float = WEAK_CONFIDENCE_THRESHOLD,
        weakLineHeightThresholdPx: Float = WEAK_LINE_HEIGHT_THRESHOLD_PX,
        maxOutputDimPx: Int = WEAK_RETRY_MAX_OUTPUT_DIM_PX
    ): List<RawBubble> {
        if (bubbles.isEmpty() || maxRetries <= 0 || sourceBitmap.width < 2 || sourceBitmap.height < 2) {
            return bubbles
        }

        val candidateIndices = ArrayList<Int>(bubbles.size)
        for (i in bubbles.indices) {
            val raw = bubbles[i]
            val w = raw.bounds.width()
            val h = raw.bounds.height()
            if (w in 2 until WEAK_RETRY_MAX_WIDTH_PX &&
                h in 2 until WEAK_RETRY_MAX_HEIGHT_PX &&
                (raw.confidence < weakConfidenceThreshold ||
                    raw.minLineHeightPx < weakLineHeightThresholdPx)
            ) {
                candidateIndices.add(i)
            }
        }
        if (candidateIndices.isEmpty()) return bubbles

        // Prioritize the weakest confidence and tiniest character height bubbles first
        candidateIndices.sortBy { idx ->
            val raw = bubbles[idx]
            min(raw.confidence, raw.minLineHeightPx / WEAK_RETRY_TARGET_CHAR_HEIGHT_PX)
        }
        val retryLimit = min(candidateIndices.size, maxRetries)

        val result = bubbles.toMutableList()
        acquireOcrSession()
        try {
            val recognizer = when (detectedLangCode) {
                "ja" -> getOrCreateJapaneseRecognizer()
                "ko" -> getOrCreateKoreanRecognizer()
                else -> getOrCreateLatinRecognizer()
            }

            for (k in 0 until retryLimit) {
                currentCoroutineContext().ensureActive()
                val idx = candidateIndices[k]
                val raw = result[idx]

                val cropLeft = (raw.bounds.left - WEAK_RETRY_CONTEXT_PAD_PX)
                    .coerceIn(0, sourceBitmap.width - 1)
                val cropTop = (raw.bounds.top - WEAK_RETRY_CONTEXT_PAD_PX)
                    .coerceIn(0, sourceBitmap.height - 1)
                val cropRight = (raw.bounds.right + WEAK_RETRY_CONTEXT_PAD_PX)
                    .coerceIn(cropLeft + 1, sourceBitmap.width)
                val cropBottom = (raw.bounds.bottom + WEAK_RETRY_CONTEXT_PAD_PX)
                    .coerceIn(cropTop + 1, sourceBitmap.height)
                val cropW = cropRight - cropLeft
                val cropH = cropBottom - cropTop
                if (cropW < 2 || cropH < 2) continue

                val crop = try {
                    Bitmap.createBitmap(sourceBitmap, cropLeft, cropTop, cropW, cropH)
                } catch (_: OutOfMemoryError) {
                    continue
                }

                try {
                    val effectiveCharHeightPx = if (raw.confidence < weakConfidenceThreshold) {
                        min(raw.minLineHeightPx, weakLineHeightThresholdPx - 1f)
                    } else {
                        raw.minLineHeightPx
                    }
                    val targetScale = ImageAnalysis.computeTargetUpscaleForCharHeight(
                        estimatedCharHeightPx = effectiveCharHeightPx,
                        srcW = crop.width,
                        srcH = crop.height,
                        targetCharHeightPx = WEAK_RETRY_TARGET_CHAR_HEIGHT_PX,
                        maxOutputDim = maxOutputDimPx
                    )
                    if (targetScale < WEAK_RETRY_MIN_SCALE) continue

                    val padded = ImageAnalysis.buildLanczos3Nv21WithWhitePadding(
                        bitmap = crop,
                        scale = targetScale,
                        padPx = LANCZOS_WHITE_PAD_PX,
                        sharpenAmountPercent = SUB_CELL_SHARPEN_AMOUNT_PERCENT,
                        applyAutocontrast = true
                    )
                    if (padded.nv21.isEmpty() || padded.width < 2 || padded.height < 2) continue

                    val inputImage = InputImage.fromByteBuffer(
                        ByteBuffer.wrap(padded.nv21),
                        padded.width,
                        padded.height,
                        0,
                        InputImage.IMAGE_FORMAT_NV21
                    )
                    val visionText = recognizer.process(inputImage).await()
                    val blocks = visionText.textBlocks
                    if (blocks.isEmpty()) continue

                    val orderedBlocks = if (detectedLangCode == "ja") {
                        blocks.sortedWith(
                            compareByDescending<Text.TextBlock> { it.boundingBox?.right ?: 0 }
                                .thenBy { it.boundingBox?.top ?: 0 }
                        )
                    } else {
                        blocks.sortedWith(
                            compareBy<Text.TextBlock> { it.boundingBox?.top ?: 0 }
                                .thenBy { it.boundingBox?.left ?: 0 }
                        )
                    }

                    val joined = if (detectedLangCode == "ja") {
                        orderedBlocks.joinToString(separator = "") { it.text }
                    } else {
                        orderedBlocks.joinToString(separator = "\n") { it.text }
                    }
                    val cleaned = ImageAnalysis.cleanComicOcrText(joined)
                    val newText = if (detectedLangCode == "ja") {
                        cleaned.replace(CJK_INTER_SPACE_REGEX, "")
                    } else {
                        cleaned
                    }
                    if (newText.isBlank()) continue
                    if (filterSfx && SfxFilter.isLikelySfx(newText)) continue

                    val newConf = computeVisionTextAverageConfidence(orderedBlocks)
                    if (shouldAcceptConfidenceRetry(
                            oldText = raw.text,
                            oldConfidence = raw.confidence,
                            minLineHeightPx = raw.minLineHeightPx,
                            newText = newText,
                            newConfidence = newConf
                        )
                    ) {
                        result[idx] = raw.copy(
                            text = newText,
                            confidence = newConf
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // Keep original Pass-1 bubble text on transient retry failure
                } finally {
                    if (crop !== sourceBitmap && !crop.isRecycled) {
                        crop.recycle()
                    }
                }
            }
        } finally {
            releaseOcrSession()
        }

        return result
    }

    private fun computeVisionTextAverageConfidence(blocks: List<Text.TextBlock>): Float {
        var confSum = 0f
        var confCount = 0
        for (block in blocks) {
            for (line in block.lines) {
                val c = line.confidence
                if (c.isFinite() && c > 0f && c <= 1f) {
                    confSum += c
                    confCount++
                }
            }
        }
        return if (confCount > 0) confSum / confCount else DEFAULT_FALLBACK_CONFIDENCE
    }

    private fun buildTextBubbles(
        rawBubbles: List<RawBubble>,
        sourceBitmap: Bitmap,
        offsetX: Int,
        offsetY: Int,
        comicMode: DetectedComicMode,
        detectedLangCode: String
    ): List<TextBubble> {
        if (rawBubbles.isEmpty()) return emptyList()

        // Sort by reading order (Mangá RTL vs HQ LTR)
        val ordered = ImageAnalysis.sortByReadingOrder(rawBubbles, comicMode) { it.bounds }

        // Sample bubble background & ink color on original sourceBitmap, then offset to full-crop coords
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

    private suspend fun runLanguageDetectionForInput(
        sourceLanguageMode: SourceLanguageMode,
        fallbackBitmap: Bitmap,
        grayscaleImage: InputImage?,
        candidateRegions: List<Rect>?,
        filterSfx: Boolean,
        sourceWidth: Int,
        sourceHeight: Int,
        grayscaleScaleX: Float,
        grayscaleScaleY: Float,
        grayscalePadLeft: Int,
        grayscalePadTop: Int,
        fallbackScaleX: Float,
        fallbackScaleY: Float,
        fallbackPadLeft: Int = 0,
        fallbackPadTop: Int = 0,
        preferredAutoScript: String?
    ): Pair<List<RawBubble>, String> {
        suspend fun runSingleLang(recognizer: TextRecognizer, langCode: String): List<RawBubble> {
            val (visionText, usedGrayscale) = runRecognizerTrackingInput(
                recognizer = recognizer,
                fallbackBitmap = fallbackBitmap,
                grayscaleImage = grayscaleImage
            )
            return extractRawBlocks(
                visionText = visionText,
                candidateRegions = candidateRegions,
                filterSfx = filterSfx,
                langCode = langCode,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                scaleX = if (usedGrayscale) grayscaleScaleX else fallbackScaleX,
                scaleY = if (usedGrayscale) grayscaleScaleY else fallbackScaleY,
                padLeft = if (usedGrayscale) grayscalePadLeft else fallbackPadLeft,
                padTop = if (usedGrayscale) grayscalePadTop else fallbackPadTop
            )
        }

        return when (sourceLanguageMode) {
            SourceLanguageMode.JA -> runSingleLang(getOrCreateJapaneseRecognizer(), "ja") to "ja"
            SourceLanguageMode.KO -> runSingleLang(getOrCreateKoreanRecognizer(), "ko") to "ko"
            SourceLanguageMode.EN -> runSingleLang(getOrCreateLatinRecognizer(), "en") to "en"
            SourceLanguageMode.ES -> runSingleLang(getOrCreateLatinRecognizer(), "es") to "es"
            SourceLanguageMode.AUTO -> runAutoLanguageDetection(
                fallbackBitmap = fallbackBitmap,
                grayscaleImage = grayscaleImage,
                candidateRegions = candidateRegions,
                filterSfx = filterSfx,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                grayscaleScaleX = grayscaleScaleX,
                grayscaleScaleY = grayscaleScaleY,
                grayscalePadLeft = grayscalePadLeft,
                grayscalePadTop = grayscalePadTop,
                fallbackScaleX = fallbackScaleX,
                fallbackScaleY = fallbackScaleY,
                fallbackPadLeft = fallbackPadLeft,
                fallbackPadTop = fallbackPadTop,
                preferredAutoScript = preferredAutoScript
            )
        }
    }

    private suspend fun runAutoLanguageDetection(
        fallbackBitmap: Bitmap,
        grayscaleImage: InputImage?,
        candidateRegions: List<Rect>?,
        filterSfx: Boolean,
        sourceWidth: Int,
        sourceHeight: Int,
        grayscaleScaleX: Float,
        grayscaleScaleY: Float,
        grayscalePadLeft: Int,
        grayscalePadTop: Int,
        fallbackScaleX: Float,
        fallbackScaleY: Float,
        fallbackPadLeft: Int = 0,
        fallbackPadTop: Int = 0,
        preferredAutoScript: String?
    ): Pair<List<RawBubble>, String> {
        suspend fun recognize(recognizer: TextRecognizer, langCode: String): List<RawBubble> {
            val (visionText, usedGrayscale) = runRecognizerTrackingInput(
                recognizer = recognizer,
                fallbackBitmap = fallbackBitmap,
                grayscaleImage = grayscaleImage
            )
            return extractRawBlocks(
                visionText = visionText,
                candidateRegions = candidateRegions,
                filterSfx = filterSfx,
                langCode = langCode,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                scaleX = if (usedGrayscale) grayscaleScaleX else fallbackScaleX,
                scaleY = if (usedGrayscale) grayscaleScaleY else fallbackScaleY,
                padLeft = if (usedGrayscale) grayscalePadLeft else fallbackPadLeft,
                padTop = if (usedGrayscale) grayscalePadTop else fallbackPadTop
            )
        }

        if (preferredAutoScript == "ja") {
            return recognize(getOrCreateJapaneseRecognizer(), "ja") to "ja"
        }

        if (preferredAutoScript == "ko") {
            return recognize(getOrCreateKoreanRecognizer(), "ko") to "ko"
        }

        val latinBlocks = recognize(getOrCreateLatinRecognizer(), "en")
        if (latinBlocks.isNotEmpty() && !isMostlyGarbageLatin(latinBlocks)) {
            return latinBlocks to "en"
        }

        // Try Japanese and then Korean regardless of comicMode so colored Korean webtoons work in AUTO
        val jaBlocks = recognize(getOrCreateJapaneseRecognizer(), "ja")
        val jaScriptCount = countJapaneseScriptChars(jaBlocks)
        if (jaBlocks.isNotEmpty() && jaScriptCount >= 3) {
            return jaBlocks to "ja"
        }

        val koBlocks = recognize(getOrCreateKoreanRecognizer(), "ko")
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

    private fun buildGrayscaleInputImage(
        screenBitmap: Bitmap,
        applySharpen: Boolean = true,
        sharpenAmountPercent: Int = DEFAULT_SHARPEN_AMOUNT_PERCENT
    ): InputImage? {
        if (screenBitmap.width < 2 || screenBitmap.height < 2) return null
        return try {
            val nv21 = ImageAnalysis.toHighContrastGrayscaleNv21(screenBitmap)
            if (nv21.isEmpty()) {
                null
            } else {
                if (applySharpen && sharpenAmountPercent > 0) {
                    ImageAnalysis.sharpenNv21YPlane(
                        nv21 = nv21,
                        width = screenBitmap.width,
                        height = screenBitmap.height,
                        amountPercent = sharpenAmountPercent
                    )
                }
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

    private suspend fun runRecognizerTrackingInput(
        recognizer: TextRecognizer,
        fallbackBitmap: Bitmap,
        grayscaleImage: InputImage?
    ): Pair<Text, Boolean> {
        if (grayscaleImage != null) {
            try {
                return recognizer.process(grayscaleImage).await() to true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Fall back to standard Bitmap input if NV21 fails on a specific device or crop size
            }
        }
        return recognizer.process(InputImage.fromBitmap(fallbackBitmap, 0)).await() to false
    }

    private fun extractRawBlocks(
        visionText: Text,
        candidateRegions: List<Rect>?,
        filterSfx: Boolean,
        langCode: String,
        sourceWidth: Int,
        sourceHeight: Int,
        scaleX: Float,
        scaleY: Float,
        padLeft: Int = 0,
        padTop: Int = 0
    ): List<RawBubble> {
        val minNoGridLength = if (langCode == "ja" || langCode == "ko") 2 else 4
        val safeScaleX = scaleX.coerceAtLeast(0.01f)
        val safeScaleY = scaleY.coerceAtLeast(0.01f)

        return visionText.textBlocks.mapNotNull { block ->
            val rawRect = block.boundingBox ?: return@mapNotNull null
            val mappedRect = if (safeScaleX == 1f && safeScaleY == 1f && padLeft == 0 && padTop == 0) {
                Rect(rawRect)
            } else {
                val left = ((rawRect.left - padLeft) / safeScaleX)
                    .roundToInt()
                    .coerceIn(0, (sourceWidth - 1).coerceAtLeast(0))
                val top = ((rawRect.top - padTop) / safeScaleY)
                    .roundToInt()
                    .coerceIn(0, (sourceHeight - 1).coerceAtLeast(0))
                val right = ((rawRect.right - padLeft) / safeScaleX)
                    .roundToInt()
                    .coerceIn(left, sourceWidth)
                val bottom = ((rawRect.bottom - padTop) / safeScaleY)
                    .roundToInt()
                    .coerceIn(top, sourceHeight)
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

            var confSum = 0f
            var confCount = 0
            var minLineH = Float.MAX_VALUE
            for (line in block.lines) {
                val lineConf = line.confidence
                if (lineConf.isFinite() && lineConf > 0f && lineConf <= 1f) {
                    confSum += lineConf
                    confCount++
                }
                val lineRect = line.boundingBox
                if (lineRect != null && lineRect.height() > 0) {
                    val srcLineH = lineRect.height().toFloat() / safeScaleY
                    if (srcLineH < minLineH) {
                        minLineH = srcLineH
                    }
                }
            }
            val avgConfidence = if (confCount > 0) confSum / confCount else DEFAULT_FALLBACK_CONFIDENCE
            val minLineHeightPx = if (minLineH < Float.MAX_VALUE) {
                minLineH
            } else {
                mappedRect.height().toFloat()
            }

            RawBubble(
                bounds = mappedRect,
                text = normalizedText,
                confidence = avgConfidence,
                minLineHeightPx = minLineHeightPx
            )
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
        val colCount: Int,
        val confidence: Float,
        val minLineHeightPx: Float
    )

    /**
     * Merges OCR blocks that belong to the same speech bubble:
     * - Vertically stacked horizontally-aligned blocks for all languages.
     * - Horizontally adjacent vertical columns (height > width) joined right-to-left for Japanese manga.
     * Preserves the minimum ML Kit confidence and minimum line height across merged blocks so
     * Tecnologia 3 still catches weak or tiny sub-lines inside multi-block bubbles.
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
                        colCount = 1,
                        confidence = b.confidence,
                        minLineHeightPx = b.minLineHeightPx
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
                        colCount = 1,
                        confidence = b.confidence,
                        minLineHeightPx = b.minLineHeightPx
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
                    val verticalStackMatch = shouldMergeVerticallyStacked(
                        current.bounds,
                        other.bounds,
                        langCode
                    )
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
                            colCount = newColCount,
                            confidence = min(current.confidence, other.confidence),
                            minLineHeightPx = min(current.minLineHeightPx, other.minLineHeightPx)
                        )
                        iterator.remove()
                        didMerge = true
                    }
                }
            }
            merged.add(
                RawBubble(
                    bounds = current.bounds,
                    text = current.text,
                    confidence = current.confidence,
                    minLineHeightPx = current.minLineHeightPx
                )
            )
        }
        return merged
    }

    private fun shouldMergeVerticallyStacked(a: Rect, b: Rect, langCode: String): Boolean {
        return shouldMergeStackedRects(
            aLeft = a.left,
            aTop = a.top,
            aRight = a.right,
            aBottom = a.bottom,
            bLeft = b.left,
            bTop = b.top,
            bRight = b.right,
            bBottom = b.bottom,
            langCode = langCode
        )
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
        private const val SMALL_TEXT_MAX_HEIGHT = 1100
        private const val SMALL_CROP_MAX_DIM_PX = 750
        private const val VIRTUAL_ZOOM_STRIP_FACTOR = 1.6f
        private const val VIRTUAL_ZOOM_SMALL_FACTOR = 2.0f
        private const val SUB_CELL_RESCUE_ZOOM_FACTOR = 2.0f
        private const val MAX_VIRTUAL_ZOOM_WIDTH_PX = 1728
        private const val MAX_VIRTUAL_ZOOM_HEIGHT_PX = 1920
        private const val MIN_SUB_ZOOM_STRIP_DIM = 320
        private const val SUB_CELL_OVERLAP_FRAC = 0.16f
        private const val MIN_PASS1_STRONG_BUBBLE_HEIGHT_PX = 22
        private const val DEFAULT_SHARPEN_AMOUNT_PERCENT = 65
        private const val SUB_CELL_SHARPEN_AMOUNT_PERCENT = 75
        private const val MIN_BLOCK_SIZE_PX = 5
        private const val DEFAULT_FALLBACK_CONFIDENCE = 0.85f
        private const val WEAK_CONFIDENCE_THRESHOLD = 0.78f
        private const val WEAK_LINE_HEIGHT_THRESHOLD_PX = 16f
        private const val TINY_LINE_HEIGHT_RECOVERY_PX = 13f
        private const val CONFIDENCE_IMPROVEMENT_MARGIN = 0.03f
        private const val WEAK_RETRY_MAX_WIDTH_PX = 750
        private const val WEAK_RETRY_MAX_HEIGHT_PX = 450
        private const val WEAK_RETRY_CONTEXT_PAD_PX = 10
        private const val WEAK_RETRY_TARGET_CHAR_HEIGHT_PX = 22f
        private const val WEAK_RETRY_MAX_OUTPUT_DIM_PX = 1200
        private const val WEAK_RETRY_MIN_SCALE = 1.4f
        private const val MAX_CONFIDENCE_RETRY_BUBBLES = 4
        private const val LANCZOS_WHITE_PAD_PX = 24
        private const val MAX_WHITE_BUBBLE_RESCUES_PER_STRIP = 6
        private const val WHITE_BUBBLE_CROP_MARGIN_PX = 6
        private const val WHITE_BUBBLE_MAX_OUTPUT_DIM_PX = 1100
        private const val WHITE_BUBBLE_SMALL_DIM_PX = 220
        private const val WHITE_BUBBLE_SMALL_SCALE = 3.0f
        private const val WHITE_BUBBLE_DEFAULT_SCALE = 2.5f
        private const val MAX_SUB_CELL_LANCZOS_DIM_PX = 1280
        private const val FAST_SECTOR_UPSCALE_TRIGGER_DIM_PX = 760
        private const val FAST_SECTOR_UPSCALE_FACTOR = 1.5f
        private const val FAST_SECTOR_MAX_DIM_PX = 1152
        private const val FAST_SECTOR_MAX_CONFIDENCE_RETRIES = 2
        private const val FAST_SECTOR_WEAK_CONFIDENCE_THRESHOLD = 0.68f
        private const val FAST_SECTOR_WEAK_LINE_HEIGHT_PX = 12f
        private const val FAST_SECTOR_RETRY_MAX_OUTPUT_DIM_PX = 960
        private const val FAST_SECTOR_QUIET_PAD_PX = 20
        private const val FOCUSED_QUIET_PAD_PX = 24
        private const val FOCUSED_PASS_A_SCALE = 2.0f
        private const val FOCUSED_PASS_A_MAX_DIM_PX = 1100
        private const val FOCUSED_PASS_B_SCALE = 2.5f
        private const val FOCUSED_PASS_B_MAX_DIM_PX = 1600
        private const val FOCUSED_PASS_B_CONFIDENCE_THRESHOLD = 0.70f
        private const val FOCUSED_DARK_LUMA_THRESHOLD = 120
        internal const val BUBBLE_DEDUP_OVERLAP_THRESHOLD = 0.28f
        private val CJK_INTER_SPACE_REGEX = Regex("(?<=[^\\p{ASCII}])\\s+(?=[^\\p{ASCII}])")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private const val LATIN_VOWELS_LOWER = "aeiouyáéíóúüàèìòùâêîôûãõ"
        private const val COMIC_SENTENCE_PUNCTUATION = "!?.,;:'\"¡¿-…()~"
        private val VALID_SHORT_LATIN_WORDS = setOf(
            "NO", "OK", "HI", "GO", "OH", "AH", "EH", "YO", "YA",
            "SI", "SÍ", "ME", "WE", "HE", "MY", "SO", "UP", "HA"
        )

        /**
         * Pure JVM-testable stacked-line merge predicate for speech bubbles.
         * For non-vertical Latin, Korean, English, and Spanish bubbles, merges lines sharing
         * horizontal overlap (> 26% of minWidth) or centered alignment (centerX delta < 35% of
         * maxWidth) within verticalGap < 95% of avgLineHeight so single speech bubbles do not split
         * into two stacked masks. Keeps vertical Japanese manga columns strict so column merging
         * handles right-to-left columns cleanly.
         */
        internal fun shouldMergeStackedRects(
            aLeft: Int,
            aTop: Int,
            aRight: Int,
            aBottom: Int,
            bLeft: Int,
            bTop: Int,
            bRight: Int,
            bBottom: Int,
            langCode: String
        ): Boolean {
            val aW = (aRight - aLeft).coerceAtLeast(1)
            val aH = (aBottom - aTop).coerceAtLeast(1)
            val bW = (bRight - bLeft).coerceAtLeast(1)
            val bH = (bBottom - bTop).coerceAtLeast(1)
            val horizontalOverlap = min(aRight, bRight) - max(aLeft, bLeft)
            val minWidth = min(aW, bW).coerceAtLeast(1)
            val maxWidth = max(aW, bW).coerceAtLeast(1)
            val isVerticalJa = langCode == "ja" && aH > aW && bH > bW
            val aCenterX = (aLeft + aRight) / 2
            val bCenterX = (bLeft + bRight) / 2
            val alignedHorizontally = if (isVerticalJa) {
                horizontalOverlap > minWidth * 0.45f
            } else {
                horizontalOverlap > minWidth * 0.26f ||
                    abs(aCenterX - bCenterX) < maxWidth * 0.35f
            }
            val verticalGap = max(0, max(bTop - aBottom, aTop - bBottom))
            val avgLineHeight = min(aH, bH).coerceAtLeast(18)
            val maxGapFactor = if (isVerticalJa) 0.55f else 0.95f
            return alignedHorizontally && verticalGap < (avgLineHeight * maxGapFactor).toInt()
        }

        /**
         * Pure JVM-testable overlap check used by mergeAndDeduplicateBubbles (threshold 0.28f)
         * so overlapping detections across comic sectors merge into a single bubble instead of
         * stacking two masks on top of each other.
         */
        internal fun shouldDeduplicateBubbleBoxes(
            aLeft: Int,
            aTop: Int,
            aRight: Int,
            aBottom: Int,
            bLeft: Int,
            bTop: Int,
            bRight: Int,
            bBottom: Int
        ): Boolean {
            return ImageAnalysis.boxOverlapRatio(
                aLeft, aTop, aRight, aBottom,
                bLeft, bTop, bRight, bBottom
            ) >= BUBBLE_DEDUP_OVERLAP_THRESHOLD
        }

        /**
         * Pure JVM-testable coordinate-only mirror of mergeAndDeduplicateBubbles (zero Android Rect
         * stubs), deduplicating pairs with overlap ratio >= 0.28f by keeping the longer text.
         */
        internal fun mergeAndDeduplicateBubbleCoords(
            existing: List<Pair<IntArray, String>>,
            incoming: List<Pair<IntArray, String>>
        ): List<Pair<IntArray, String>> {
            if (existing.isEmpty() && incoming.isEmpty()) return emptyList()
            val merged = mutableListOf<Pair<IntArray, String>>()

            fun insertOrDeduplicate(candidate: Pair<IntArray, String>) {
                val cBox = candidate.first
                val overlappingIndices = mutableListOf<Int>()
                for (i in merged.indices) {
                    val pBox = merged[i].first
                    if (shouldDeduplicateBubbleBoxes(
                            pBox[0], pBox[1], pBox[2], pBox[3],
                            cBox[0], cBox[1], cBox[2], cBox[3]
                        )
                    ) {
                        overlappingIndices.add(i)
                    }
                }
                if (overlappingIndices.isEmpty()) {
                    merged.add(candidate)
                    return
                }
                val candidateLen = candidate.second.trim().length
                val bestExistingLen = overlappingIndices.maxOf { merged[it].second.trim().length }
                if (candidateLen > bestExistingLen) {
                    val firstIdx = overlappingIndices.first()
                    merged[firstIdx] = candidate
                    for (k in overlappingIndices.size - 1 downTo 1) {
                        merged.removeAt(overlappingIndices[k])
                    }
                }
            }

            for (item in existing) insertOrDeduplicate(item)
            for (item in incoming) insertOrDeduplicate(item)
            return merged
        }

        /**
         * Pure JVM-testable gentle upscale calculator for detectBubblesInSectorFast:
         * upscales genuinely small sectors (max dim < 760px) by 1.5x (capped at 1152px max dim,
         * even output dimensions) and leaves larger sectors at native 1.0x resolution.
         */
        internal fun computeFastSectorZoomDimensions(width: Int, height: Int): IntArray {
            if (width < 2 || height < 2) {
                return intArrayOf(width.coerceAtLeast(1), height.coerceAtLeast(1))
            }
            val maxDim = max(width, height)
            if (maxDim >= FAST_SECTOR_UPSCALE_TRIGGER_DIM_PX) {
                return intArrayOf(width, height)
            }
            val maxAllowedScale = FAST_SECTOR_MAX_DIM_PX.toFloat() / maxDim.toFloat()
            val effectiveScale = min(FAST_SECTOR_UPSCALE_FACTOR, maxAllowedScale)
            if (effectiveScale <= 1.01f) {
                return intArrayOf(width, height)
            }
            val scaledW = ((width * effectiveScale).roundToInt() and 1.inv())
                .coerceIn(2, FAST_SECTOR_MAX_DIM_PX)
            val scaledH = ((height * effectiveScale).roundToInt() and 1.inv())
                .coerceIn(2, FAST_SECTOR_MAX_DIM_PX)
            return if (scaledW > width && scaledH > height) {
                intArrayOf(scaledW, scaledH)
            } else {
                intArrayOf(width, height)
            }
        }

        /**
         * Pure JVM-testable Tecnologia 3 acceptance rule deciding whether a Lanczos-3 retry text
         * should replace the Pass-1 bubble text. Accepts when tiny lettering (< 13px) recovers more
         * clean text or when ML Kit confidence improves by more than 0.03f without truncating the
         * bubble text.
         */
        internal fun shouldAcceptConfidenceRetry(
            oldText: String,
            oldConfidence: Float,
            minLineHeightPx: Float,
            newText: String,
            newConfidence: Float
        ): Boolean {
            val trimmedNew = newText.trim()
            if (trimmedNew.isEmpty()) return false
            val trimmedOld = oldText.trim()
            if (minLineHeightPx < TINY_LINE_HEIGHT_RECOVERY_PX && trimmedNew.length > trimmedOld.length) {
                return true
            }
            if (newConfidence > oldConfidence + CONFIDENCE_IMPROVEMENT_MARGIN) {
                if (trimmedOld.length <= 4) return true
                return trimmedNew.length >= (trimmedOld.length * 0.6f).toInt()
            }
            return false
        }

        /**
         * Pure JVM-testable coverage check for Pass-1.5 white-bubble rescue: returns true if a
         * detected white bubble region (already offset to full-crop coordinates) is covered by any
         * existing bubble via center containment or box overlap deduplication.
         */
        internal fun isRegionCoveredByBubbles(
            regionLeft: Int,
            regionTop: Int,
            regionRight: Int,
            regionBottom: Int,
            bubbles: List<TextBubble>
        ): Boolean {
            if (bubbles.isEmpty()) return false
            val centerX = (regionLeft + regionRight) / 2
            val centerY = (regionTop + regionBottom) / 2
            for (bubble in bubbles) {
                val b = bubble.bounds
                if (centerX in b.left..b.right && centerY in b.top..b.bottom) {
                    return true
                }
                if (ImageAnalysis.shouldDeduplicateBoxes(
                        b.left,
                        b.top,
                        b.right,
                        b.bottom,
                        regionLeft,
                        regionTop,
                        regionRight,
                        regionBottom
                    )
                ) {
                    return true
                }
            }
            return false
        }

        /**
         * Pure JVM-testable Lanczos-3 upscale factor for Pass-1.5 missed white speech bubbles:
         * uses 3.0x for tiny bubbles (max dim <= 220px) and 2.5x otherwise, capped at 1100px max
         * output dimension so peak transient NV21 memory remains tiny.
         */
        internal fun computeWhiteBubbleRescueScale(cropW: Int, cropH: Int): Float {
            val maxDim = max(cropW, cropH)
            if (maxDim <= 0) return 1.0f
            val desired = if (maxDim <= WHITE_BUBBLE_SMALL_DIM_PX) {
                WHITE_BUBBLE_SMALL_SCALE
            } else {
                WHITE_BUBBLE_DEFAULT_SCALE
            }
            val maxAllowed = WHITE_BUBBLE_MAX_OUTPUT_DIM_PX.toFloat() / maxDim.toFloat()
            return min(desired, maxAllowed).coerceAtLeast(1.0f)
        }

        /**
         * Pure JVM-testable Virtual Zoom dimension calculator for strips, Lupa crops, and sub-cells.
         * Upscales small crops (max dim < 750px) by 2.0x and wider horizontal strips by 1.6x,
         * preserving aspect ratio while capping output width at 1728px (and height at 1920px) with
         * even dimensions (and 1.inv()) for fast NV21/ML Kit compatibility on 4 GB RAM devices.
         */
        internal fun computeVirtualZoomDimensions(
            width: Int,
            height: Int,
            forceZoomFactor: Float? = null
        ): IntArray {
            if (width < 2 || height < 2) return intArrayOf(width.coerceAtLeast(1), height.coerceAtLeast(1))
            val desiredFactor = forceZoomFactor ?: if (max(width, height) < SMALL_CROP_MAX_DIM_PX) {
                VIRTUAL_ZOOM_SMALL_FACTOR
            } else {
                VIRTUAL_ZOOM_STRIP_FACTOR
            }
            val maxScaleW = MAX_VIRTUAL_ZOOM_WIDTH_PX.toFloat() / width.toFloat()
            val maxScaleH = MAX_VIRTUAL_ZOOM_HEIGHT_PX.toFloat() / height.toFloat()
            val effectiveFactor = min(desiredFactor, min(maxScaleW, maxScaleH))
            if (effectiveFactor <= 1.01f) {
                return intArrayOf(width, height)
            }
            val scaledW = ((width * effectiveFactor).roundToInt() and 1.inv())
                .coerceIn(2, MAX_VIRTUAL_ZOOM_WIDTH_PX)
            val scaledH = ((height * effectiveFactor).roundToInt() and 1.inv())
                .coerceIn(2, MAX_VIRTUAL_ZOOM_HEIGHT_PX)
            return if (scaledW > width && scaledH > height) {
                intArrayOf(scaledW, scaledH)
            } else {
                intArrayOf(width, height)
            }
        }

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
         * Merges incoming tile or sector bubbles into existing bubbles, deduplicating overlapping
         * detections (boxOverlapRatio >= 0.28f) by keeping whichever has the longer/more complete
         * originalText, while assigning and preserving stable deterministic positive IDs.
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
                    if (shouldDeduplicateBubbleBoxes(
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

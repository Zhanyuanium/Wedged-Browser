package app.doubao.wedged.pwa

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.PI

/** 108dp adaptive icon canvas at xxxhdpi (4 px/dp); 66dp safe circle = diameter 264px (radius 132px). */
internal const val ADAPTIVE_ICON_PX = 432
internal const val ADAPTIVE_SAFE_RADIUS_DP = 33.0
internal const val ADAPTIVE_SAFE_RADIUS_PX = ADAPTIVE_ICON_PX * ADAPTIVE_SAFE_RADIUS_DP / 108.0 // 132.0

internal fun composeAdaptivePwaBitmap(source: Bitmap, themeColor: String?): Bitmap {
    val w = source.width.coerceAtLeast(1)
    val h = source.height.coerceAtLeast(1)
    val argb = IntArray(w * h)
    source.getPixels(argb, 0, w, 0, 0, w, h)
    val out = composeAdaptiveIconPixels(w, h, argb, themeColor, ADAPTIVE_ICON_PX)
    return Bitmap.createBitmap(out, ADAPTIVE_ICON_PX, ADAPTIVE_ICON_PX, Bitmap.Config.ARGB_8888)
}

/**
 * Pure pixel pipeline producing an opaque 108dp full-bleed adaptive icon (`alpha == 255` everywhere)
 * while keeping core icon artwork inside the 66dp launcher safe circle.
 */
internal fun composeAdaptiveIconPixels(
    srcWidth: Int,
    srcHeight: Int,
    srcPixels: IntArray,
    themeColor: String? = null,
    outSize: Int = ADAPTIVE_ICON_PX,
): IntArray {
    require(srcWidth > 0 && srcHeight > 0 && srcPixels.size >= srcWidth * srcHeight && outSize >= 108)
    val out = IntArray(outSize * outSize)
    val parsedTheme = parseCssColorOpaque(themeColor)

    // 1. Tight ink bounding box (strips transparent margins & non-square letterbox padding).
    var minX = srcWidth
    var minY = srcHeight
    var maxX = -1
    var maxY = -1
    for (y in 0 until srcHeight) {
        val row = y * srcWidth
        for (x in 0 until srcWidth) {
            if ((srcPixels[row + x] ushr 24) >= 20) {
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
    }

    if (maxX < minX || maxY < minY) {
        val fallback = parsedTheme?.let(::softenPureWhite) ?: 0xFF284B78.toInt()
        fillVerticalGradient(out, outSize, brighten(fallback, 0.05f), brighten(fallback, -0.05f))
        return out
    }

    val cropW = maxX - minX + 1
    val cropH = maxY - minY + 1
    val crop = IntArray(cropW * cropH)
    for (y in 0 until cropH) {
        System.arraycopy(srcPixels, (minY + y) * srcWidth + minX, crop, y * cropW, cropW)
    }

    val aspect = min(cropW, cropH).toFloat() / max(cropW, cropH).toFloat()
    val plate = if (aspect >= 0.85f && min(cropW, cropH) >= 16) analyzePlateIcon(crop, cropW, cropH) else null

    if (plate != null) {
        if (plate.uniformOrVerticalGradient) {
            // Branch A1: Solid or vertical-gradient plate / rounded-rect icon (includes Rust monogram & touch icons).
            fillVerticalGradient(out, outSize, plate.topColor, plate.bottomColor)
            val maxSafeLogoPx = outSize * (30.5f / 108f)
            val defaultSpanPx = outSize * (64f / 108f)
            val maxCropDim = max(cropW, cropH).toFloat()
            val logoBoundScale = if (plate.logoRadiusPx > 1f) {
                maxSafeLogoPx / plate.logoRadiusPx
            } else {
                defaultSpanPx / maxCropDim
            }
            val scale = min(defaultSpanPx / maxCropDim, logoBoundScale)
            val dstW = (cropW * scale).roundToInt().coerceIn(1, outSize)
            val dstH = (cropH * scale).roundToInt().coerceIn(1, outSize)
            compositeResampled(
                src = crop, srcW = cropW, srcH = cropH,
                dst = out, dstSize = outSize,
                dstLeft = (outSize - dstW) / 2, dstTop = (outSize - dstH) / 2,
                dstW = dstW, dstH = dstH,
                edgeFeatherFraction = if (plate.sharpCorners) 0.06f else 0f,
            )
            return out
        } else {
            // Branch A2: Full-bleed photographic / multi-color illustration square icon.
            renderBlurredCoverBackdrop(crop, cropW, cropH, out, outSize)
            val spanPx = (outSize * (76f / 108f)).roundToInt().coerceAtLeast(1)
            val scale = spanPx.toFloat() / max(cropW, cropH).toFloat()
            val dstW = (cropW * scale).roundToInt().coerceIn(1, outSize)
            val dstH = (cropH * scale).roundToInt().coerceIn(1, outSize)
            compositeResampled(
                src = crop, srcW = cropW, srcH = cropH,
                dst = out, dstSize = outSize,
                dstLeft = (outSize - dstW) / 2, dstTop = (outSize - dstH) / 2,
                dstW = dstW, dstH = dstH,
                edgeFeatherFraction = 0.08f,
            )
            return out
        }
    }

    // Check for a solid circular disc badge (e.g. round brand icons with uniform rim).
    val disc = if (aspect >= 0.88f && min(cropW, cropH) >= 20) analyzeDiscIcon(crop, cropW, cropH) else null
    if (disc != null) {
        fillVerticalGradient(out, outSize, disc.topColor, disc.bottomColor)
        val maxSafeLogoPx = outSize * (30.5f / 108f)
        val defaultSpanPx = outSize * (62f / 108f)
        val maxCropDim = max(cropW, cropH).toFloat()
        val scale = if (disc.logoRadiusPx > 1f) {
            min(defaultSpanPx / maxCropDim, maxSafeLogoPx / disc.logoRadiusPx)
        } else {
            defaultSpanPx / maxCropDim
        }
        val dstW = (cropW * scale).roundToInt().coerceIn(1, outSize)
        val dstH = (cropH * scale).roundToInt().coerceIn(1, outSize)
        compositeResampled(
            src = crop, srcW = cropW, srcH = cropH,
            dst = out, dstSize = outSize,
            dstLeft = (outSize - dstW) / 2, dstTop = (outSize - dstH) / 2,
            dstW = dstW, dstH = dstH,
            edgeFeatherFraction = 0f,
        )
        return out
    }

    // Branch B: Transparent cutout logo, ring emblem, or non-square wordmark.
    val cx = cropW / 2.0
    val cy = cropH / 2.0
    var maxInkRadius = 1.0
    var lumSum = 0.0
    var weightSum = 0.0
    var chromaR = 0.0
    var chromaG = 0.0
    var chromaB = 0.0
    var chromaWeight = 0.0

    for (y in 0 until cropH) {
        val row = y * cropW
        for (x in 0 until cropW) {
            val c = crop[row + x]
            val a = c ushr 24
            if (a < 20) continue
            val d = hypot(x + 0.5 - cx, y + 0.5 - cy)
            if (d > maxInkRadius) maxInkRadius = d
            val w = a / 255.0
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            lumSum += relativeLuminance(r, g, b) * w
            weightSum += w
            val sat = (maxOf(r, g, b) - minOf(r, g, b)) / 255.0
            val cw = w * (0.15 + sat)
            chromaR += r * cw
            chromaG += g * cw
            chromaB += b * cw
            chromaWeight += cw
        }
    }

    val fgLuminance = if (weightSum > 0.0) lumSum / weightSum else 0.5
    val brandColor = if (chromaWeight > 0.0) {
        packOpaque(
            (chromaR / chromaWeight).roundToInt(),
            (chromaG / chromaWeight).roundToInt(),
            (chromaB / chromaWeight).roundToInt(),
        )
    } else {
        0xFF3B5B8C.toInt()
    }

    val backdrop = chooseTonalBackdrop(parsedTheme, fgLuminance, brandColor)
    fillVerticalGradient(out, outSize, brighten(backdrop, 0.035f), brighten(backdrop, -0.035f))

    val targetRadiusPx = outSize * (27.5 / 108.0) // 27.5dp <= 33dp safe circle radius
    val maxBoxSpanPx = outSize * (60.0 / 108.0)
    val scale = min(
        targetRadiusPx / maxInkRadius,
        maxBoxSpanPx / max(cropW, cropH).toDouble(),
    ).toFloat()
    val dstW = (cropW * scale).roundToInt().coerceIn(1, outSize)
    val dstH = (cropH * scale).roundToInt().coerceIn(1, outSize)
    compositeResampled(
        src = crop, srcW = cropW, srcH = cropH,
        dst = out, dstSize = outSize,
        dstLeft = (outSize - dstW) / 2, dstTop = (outSize - dstH) / 2,
        dstW = dstW, dstH = dstH,
        edgeFeatherFraction = 0f,
    )
    return out
}

private data class PlateAnalysis(
    val uniformOrVerticalGradient: Boolean,
    val topColor: Int,
    val bottomColor: Int,
    val sharpCorners: Boolean,
    val logoRadiusPx: Float,
)

private fun analyzePlateIcon(crop: IntArray, w: Int, h: Int): PlateAnalysis? {
    val insetX = max(2, w / 36)
    val insetY = max(2, h / 36)
    val xStart = (w * 0.24f).roundToInt().coerceIn(0, w - 1)
    val xEnd = (w * 0.76f).roundToInt().coerceIn(xStart, w - 1)
    val yStart = (h * 0.24f).roundToInt().coerceIn(0, h - 1)
    val yEnd = (h * 0.76f).roundToInt().coerceIn(yStart, h - 1)

    val topSamples = ArrayList<Int>(xEnd - xStart + 1)
    val bottomSamples = ArrayList<Int>(xEnd - xStart + 1)
    var midEdgeTotal = 0
    var midEdgeOpaque = 0

    for (x in xStart..xEnd) {
        midEdgeTotal += 2
        val ct = crop[insetY.coerceAtMost(h - 1) * w + x]
        val cb = crop[(h - 1 - insetY).coerceAtLeast(0) * w + x]
        if ((ct ushr 24) >= 230) {
            midEdgeOpaque++
            topSamples.add(ct or -0x1000000)
        }
        if ((cb ushr 24) >= 230) {
            midEdgeOpaque++
            bottomSamples.add(cb or -0x1000000)
        }
    }
    for (y in yStart..yEnd) {
        midEdgeTotal += 2
        val cl = crop[y * w + insetX.coerceAtMost(w - 1)]
        val cr = crop[y * w + (w - 1 - insetX).coerceAtLeast(0)]
        if ((cl ushr 24) >= 230) midEdgeOpaque++
        if ((cr ushr 24) >= 230) midEdgeOpaque++
    }

    if (midEdgeTotal == 0 || midEdgeOpaque.toFloat() / midEdgeTotal < 0.88f) return null
    if (topSamples.isEmpty() || bottomSamples.isEmpty()) return null

    var totalOpaque = 0
    for (c in crop) if ((c ushr 24) >= 220) totalOpaque++
    if (totalOpaque.toFloat() / (w * h) < 0.74f) return null

    val topColor = medianColor(topSamples)
    val bottomColor = medianColor(bottomSamples)

    // Measure how closely all four mid-edges follow the top->bottom vertical gradient.
    val deltas = ArrayList<Float>(midEdgeOpaque)
    for (x in xStart..xEnd) {
        val ct = crop[insetY * w + x]
        if ((ct ushr 24) >= 230) deltas.add(colorDistance(ct, topColor))
        val cb = crop[(h - 1 - insetY) * w + x]
        if ((cb ushr 24) >= 230) deltas.add(colorDistance(cb, bottomColor))
    }
    for (y in yStart..yEnd) {
        val expected = lerpRgb(topColor, bottomColor, y.toFloat() / max(1, h - 1))
        val cl = crop[y * w + insetX]
        if ((cl ushr 24) >= 230) deltas.add(colorDistance(cl, expected))
        val cr = crop[y * w + (w - 1 - insetX)]
        if ((cr ushr 24) >= 230) deltas.add(colorDistance(cr, expected))
    }
    deltas.sort()
    val p78 = deltas[(deltas.lastIndex * 0.78f).roundToInt()]
    val uniformOrGradient = p78 <= 42f

    val cornerAlpha = minOf(
        crop[0] ushr 24,
        crop[w - 1] ushr 24,
        crop[(h - 1) * w] ushr 24,
        crop[h * w - 1] ushr 24,
    )
    val sharpCorners = cornerAlpha >= 235

    var logoRadius = 0f
    var logoPixels = 0
    val innerArea = max(1, (w - 2 * max(2, w / 20)) * (h - 2 * max(2, h / 20)))
    if (uniformOrGradient) {
        val cx = w / 2f
        val cy = h / 2f
        val marginX = max(2, w / 20)
        val marginY = max(2, h / 20)
        for (y in marginY until (h - marginY)) {
            val expected = lerpRgb(topColor, bottomColor, y.toFloat() / max(1, h - 1))
            val row = y * w
            for (x in marginX until (w - marginX)) {
                val c = crop[row + x]
                if ((c ushr 24) >= 180 && colorDistance(c, expected) > 30f) {
                    logoPixels++
                    val r = hypot(x + 0.5f - cx, y + 0.5f - cy)
                    if (r > logoRadius) logoRadius = r
                }
            }
        }
        // A featureless monochrome silhouette has no inner contrasting artwork; don't camouflage it into the same background.
        if (logoPixels < max(4, (innerArea * 0.008f).roundToInt())) return null
    }

    return PlateAnalysis(
        uniformOrVerticalGradient = uniformOrGradient,
        topColor = topColor,
        bottomColor = bottomColor,
        sharpCorners = sharpCorners,
        logoRadiusPx = logoRadius,
    )
}

private data class DiscAnalysis(
    val topColor: Int,
    val bottomColor: Int,
    val logoRadiusPx: Float,
)

private fun analyzeDiscIcon(crop: IntArray, w: Int, h: Int): DiscAnalysis? {
    val cx = w / 2f
    val cy = h / 2f
    val radius = min(w, h) / 2f
    var innerTotal = 0
    var innerOpaque = 0
    val topRim = ArrayList<Int>()
    val bottomRim = ArrayList<Int>()

    for (y in 0 until h) {
        val row = y * w
        for (x in 0 until w) {
            val dist = hypot(x + 0.5f - cx, y + 0.5f - cy) / radius
            val c = crop[row + x]
            val a = c ushr 24
            if (dist <= 0.88f) {
                innerTotal++
                if (a >= 225) innerOpaque++
            }
            if (dist in 0.78f..0.90f && a >= 230) {
                if (y < h / 3) topRim.add(c or -0x1000000)
                else if (y > (h * 2) / 3) bottomRim.add(c or -0x1000000)
            }
        }
    }
    if (innerTotal == 0 || innerOpaque.toFloat() / innerTotal < 0.93f) return null
    if (topRim.size < 8 || bottomRim.size < 8) return null

    val topColor = medianColor(topRim)
    val bottomColor = medianColor(bottomRim)
    val rimDeltas = ArrayList<Float>()
    for (y in 0 until h) {
        val expected = lerpRgb(topColor, bottomColor, y.toFloat() / max(1, h - 1))
        val row = y * w
        for (x in 0 until w) {
            val dist = hypot(x + 0.5f - cx, y + 0.5f - cy) / radius
            if (dist in 0.80f..0.90f) {
                val c = crop[row + x]
                if ((c ushr 24) >= 230) rimDeltas.add(colorDistance(c, expected))
            }
        }
    }
    if (rimDeltas.isEmpty()) return null
    rimDeltas.sort()
    if (rimDeltas[(rimDeltas.lastIndex * 0.78f).roundToInt()] > 36f) return null

    var logoRadius = 0f
    var logoPixels = 0
    for (y in 0 until h) {
        val expected = lerpRgb(topColor, bottomColor, y.toFloat() / max(1, h - 1))
        val row = y * w
        for (x in 0 until w) {
            val rPx = hypot(x + 0.5f - cx, y + 0.5f - cy)
            if (rPx <= radius * 0.84f) {
                val c = crop[row + x]
                if ((c ushr 24) >= 180 && colorDistance(c, expected) > 30f) {
                    logoPixels++
                    if (rPx > logoRadius) logoRadius = rPx
                }
            }
        }
    }
    if (logoPixels < max(4, (innerTotal * 0.01f).roundToInt())) return null
    return DiscAnalysis(topColor, bottomColor, logoRadius)
}

private fun chooseTonalBackdrop(parsedTheme: Int?, fgLuminance: Double, brandColor: Int): Int {
    if (parsedTheme != null) {
        val candidate = softenPureWhite(parsedTheme, brandColor)
        val bgLum = relativeLuminance((candidate shr 16) and 0xFF, (candidate shr 8) and 0xFF, candidate and 0xFF)
        val contrast = (max(bgLum, fgLuminance) + 0.05) / (min(bgLum, fgLuminance) + 0.05)
        if (contrast >= 2.25) return candidate
    }
    return if (fgLuminance > 0.56) {
        lerpRgb(0xFF171C26.toInt(), brandColor, 0.22f)
    } else {
        lerpRgb(0xFFE2E9F5.toInt(), brandColor, 0.16f)
    }
}

private fun softenPureWhite(color: Int, tint: Int = 0xFF4A6899.toInt()): Int {
    val r = (color shr 16) and 0xFF
    val g = (color shr 8) and 0xFF
    val b = color and 0xFF
    return if (r >= 246 && g >= 246 && b >= 246) {
        lerpRgb(0xFFE8EEF8.toInt(), tint, 0.12f)
    } else {
        color or -0x1000000
    }
}

internal fun parseCssColorOpaque(raw: String?): Int? {
    val s = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    if (s.startsWith("#")) {
        val hex = s.drop(1)
        return when (hex.length) {
            3 -> {
                val r = hex[0].digitToIntOrNull(16) ?: return null
                val g = hex[1].digitToIntOrNull(16) ?: return null
                val b = hex[2].digitToIntOrNull(16) ?: return null
                packOpaque(r * 17, g * 17, b * 17)
            }
            4 -> {
                val r = hex[0].digitToIntOrNull(16) ?: return null
                val g = hex[1].digitToIntOrNull(16) ?: return null
                val b = hex[2].digitToIntOrNull(16) ?: return null
                val a = hex[3].digitToIntOrNull(16) ?: return null
                if (a * 17 < 128) null else packOpaque(r * 17, g * 17, b * 17)
            }
            6 -> hex.toIntOrNull(16)?.let { 0xFF000000.toInt() or it }
            8 -> {
                val v = hex.toLongOrNull(16) ?: return null
                val a = (v and 0xFF).toInt()
                if (a < 128) null else (0xFF000000.toInt() or ((v ushr 8).toInt() and 0xFFFFFF))
            }
            else -> null
        }
    }
    if (s.startsWith("rgb(") || s.startsWith("rgba(")) {
        val inner = s.substringAfter('(').substringBeforeLast(')', "")
        val parts = inner.split(',', ' ', '/').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size < 3) return null
        val r = parts[0].toIntOrNull()?.coerceIn(0, 255) ?: return null
        val g = parts[1].toIntOrNull()?.coerceIn(0, 255) ?: return null
        val b = parts[2].toIntOrNull()?.coerceIn(0, 255) ?: return null
        if (parts.size >= 4) {
            val aStr = parts[3]
            val alpha = if (aStr.endsWith("%")) {
                (aStr.dropLast(1).toFloatOrNull() ?: return null) / 100f
            } else {
                aStr.toFloatOrNull() ?: return null
            }
            if (alpha < 0.5f) return null
        }
        return packOpaque(r, g, b)
    }
    return null
}

private fun fillVerticalGradient(out: IntArray, size: Int, topColor: Int, bottomColor: Int) {
    val denom = max(1, size - 1).toFloat()
    for (y in 0 until size) {
        val rowColor = lerpRgb(topColor, bottomColor, y / denom)
        val rowStart = y * size
        java.util.Arrays.fill(out, rowStart, rowStart + size, rowColor)
    }
}

private fun renderBlurredCoverBackdrop(src: IntArray, srcW: Int, srcH: Int, dst: IntArray, dstSize: Int) {
    val scale = max(dstSize.toFloat() / srcW, dstSize.toFloat() / srcH)
    val scaledW = dstSize / scale
    val scaledH = dstSize / scale
    val offX = (srcW - scaledW) * 0.5f
    val offY = (srcH - scaledH) * 0.5f

    val temp = IntArray(dstSize * dstSize)
    for (y in 0 until dstSize) {
        val sy = (offY + (y + 0.5f) / scale).coerceIn(0.5f, srcH - 0.5f)
        val row = y * dstSize
        for (x in 0 until dstSize) {
            val sx = (offX + (x + 0.5f) / scale).coerceIn(0.5f, srcW - 0.5f)
            val sampled = sampleBilinearPremul(src, srcW, srcH, sx, sy)
            val a = sampled ushr 24
            temp[row + x] = if (a >= 250) {
                sampled or -0x1000000
            } else {
                blendOverOpaque(0xFF1E2430.toInt(), sampled)
            }
        }
    }
    boxBlurOpaque(temp, dst, dstSize, radius = max(12, dstSize / 18))
    boxBlurOpaque(dst, temp, dstSize, radius = max(12, dstSize / 18))
    System.arraycopy(temp, 0, dst, 0, dst.size)
}

private fun boxBlurOpaque(src: IntArray, dst: IntArray, size: Int, radius: Int) {
    val horiz = IntArray(size * size)
    val window = radius * 2 + 1
    for (y in 0 until size) {
        val row = y * size
        var rSum = 0
        var gSum = 0
        var bSum = 0
        for (k in -radius..radius) {
            val c = src[row + k.coerceIn(0, size - 1)]
            rSum += (c shr 16) and 0xFF
            gSum += (c shr 8) and 0xFF
            bSum += c and 0xFF
        }
        for (x in 0 until size) {
            horiz[row + x] = packOpaque(rSum / window, gSum / window, bSum / window)
            val outC = src[row + (x - radius).coerceIn(0, size - 1)]
            val inC = src[row + (x + radius + 1).coerceIn(0, size - 1)]
            rSum += ((inC shr 16) and 0xFF) - ((outC shr 16) and 0xFF)
            gSum += ((inC shr 8) and 0xFF) - ((outC shr 8) and 0xFF)
            bSum += (inC and 0xFF) - (outC and 0xFF)
        }
    }
    for (x in 0 until size) {
        var rSum = 0
        var gSum = 0
        var bSum = 0
        for (k in -radius..radius) {
            val c = horiz[k.coerceIn(0, size - 1) * size + x]
            rSum += (c shr 16) and 0xFF
            gSum += (c shr 8) and 0xFF
            bSum += c and 0xFF
        }
        for (y in 0 until size) {
            dst[y * size + x] = packOpaque(rSum / window, gSum / window, bSum / window)
            val outC = horiz[(y - radius).coerceIn(0, size - 1) * size + x]
            val inC = horiz[(y + radius + 1).coerceIn(0, size - 1) * size + x]
            rSum += ((inC shr 16) and 0xFF) - ((outC shr 16) and 0xFF)
            gSum += ((inC shr 8) and 0xFF) - ((outC shr 8) and 0xFF)
            bSum += (inC and 0xFF) - (outC and 0xFF)
        }
    }
}

private fun compositeResampled(
    src: IntArray, srcW: Int, srcH: Int,
    dst: IntArray, dstSize: Int,
    dstLeft: Int, dstTop: Int,
    dstW: Int, dstH: Int,
    edgeFeatherFraction: Float,
) {
    val scaleX = srcW.toFloat() / dstW
    val scaleY = srcH.toFloat() / dstH
    val downsampling = scaleX > 1.15f || scaleY > 1.15f

    for (dy in 0 until dstH) {
        val outY = dstTop + dy
        if (outY !in 0 until dstSize) continue
        val featherY = edgeFeatherWeight(dy, dstH, edgeFeatherFraction)
        val sy0 = dy * scaleY
        val sy1 = (dy + 1) * scaleY
        val rowOffset = outY * dstSize
        for (dx in 0 until dstW) {
            val outX = dstLeft + dx
            if (outX !in 0 until dstSize) continue
            val feather = featherY * edgeFeatherWeight(dx, dstW, edgeFeatherFraction)
            if (feather <= 0.001f) continue
            val sx0 = dx * scaleX
            val sx1 = (dx + 1) * scaleX
            val sampled = if (downsampling) {
                sampleAreaPremul(src, srcW, srcH, sx0, sy0, sx1, sy1)
            } else {
                sampleBilinearPremul(src, srcW, srcH, (sx0 + sx1) * 0.5f, (sy0 + sy1) * 0.5f)
            }
            val sa = ((sampled ushr 24) * feather).roundToInt().coerceIn(0, 255)
            if (sa <= 0) continue
            val tinted = (sa shl 24) or (sampled and 0x00FFFFFF)
            dst[rowOffset + outX] = blendOverOpaque(dst[rowOffset + outX], tinted)
        }
    }
}

private fun edgeFeatherWeight(index: Int, span: Int, fraction: Float): Float {
    if (fraction <= 0f || span < 8) return 1f
    val band = (span * fraction).coerceAtLeast(1f)
    val distFromEdge = min(index + 0.5f, span - (index + 0.5f))
    if (distFromEdge >= band) return 1f
    val t = (distFromEdge / band).coerceIn(0f, 1f)
    return (0.5 * (1.0 - cos(PI * t))).toFloat()
}

private fun sampleAreaPremul(
    src: IntArray, srcW: Int, srcH: Int,
    x0: Float, y0: Float, x1: Float, y1: Float,
): Int {
    val ix0 = x0.toInt().coerceIn(0, srcW - 1)
    val iy0 = y0.toInt().coerceIn(0, srcH - 1)
    val ix1 = min(srcW - 1, x1.toInt())
    val iy1 = min(srcH - 1, y1.toInt())
    var aAcc = 0f
    var prAcc = 0f
    var pgAcc = 0f
    var pbAcc = 0f
    var wAcc = 0f

    for (y in iy0..iy1) {
        val wy = (min(y + 1f, y1) - max(y.toFloat(), y0)).coerceAtLeast(0f)
        if (wy <= 0f) continue
        val row = y * srcW
        for (x in ix0..ix1) {
            val wx = (min(x + 1f, x1) - max(x.toFloat(), x0)).coerceAtLeast(0f)
            if (wx <= 0f) continue
            val w = wx * wy
            val c = src[row + x]
            val a = (c ushr 24) / 255f
            aAcc += a * w
            prAcc += ((c shr 16) and 0xFF) * a * w
            pgAcc += ((c shr 8) and 0xFF) * a * w
            pbAcc += (c and 0xFF) * a * w
            wAcc += w
        }
    }
    if (wAcc <= 0f || aAcc <= 0.0001f) return 0
    val outA = ((aAcc / wAcc) * 255f).roundToInt().coerceIn(0, 255)
    if (outA == 0) return 0
    val r = (prAcc / aAcc).roundToInt().coerceIn(0, 255)
    val g = (pgAcc / aAcc).roundToInt().coerceIn(0, 255)
    val b = (pbAcc / aAcc).roundToInt().coerceIn(0, 255)
    return (outA shl 24) or (r shl 16) or (g shl 8) or b
}

private fun sampleBilinearPremul(src: IntArray, srcW: Int, srcH: Int, sx: Float, sy: Float): Int {
    val fx = (sx - 0.5f).coerceIn(0f, (srcW - 1).toFloat())
    val fy = (sy - 0.5f).coerceIn(0f, (srcH - 1).toFloat())
    val x0 = fx.toInt()
    val y0 = fy.toInt()
    val x1 = min(x0 + 1, srcW - 1)
    val y1 = min(y0 + 1, srcH - 1)
    val tx = fx - x0
    val ty = fy - y0

    val w00 = (1f - tx) * (1f - ty)
    val w10 = tx * (1f - ty)
    val w01 = (1f - tx) * ty
    val w11 = tx * ty

    val c00 = src[y0 * srcW + x0]
    val c10 = src[y0 * srcW + x1]
    val c01 = src[y1 * srcW + x0]
    val c11 = src[y1 * srcW + x1]

    val a00 = (c00 ushr 24) / 255f * w00
    val a10 = (c10 ushr 24) / 255f * w10
    val a01 = (c01 ushr 24) / 255f * w01
    val a11 = (c11 ushr 24) / 255f * w11
    val aSum = a00 + a10 + a01 + a11
    val outA = (aSum * 255f).roundToInt().coerceIn(0, 255)
    if (outA == 0 || aSum <= 0.0001f) return 0

    val r = ((((c00 shr 16) and 0xFF) * a00 + ((c10 shr 16) and 0xFF) * a10 +
        ((c01 shr 16) and 0xFF) * a01 + ((c11 shr 16) and 0xFF) * a11) / aSum).roundToInt().coerceIn(0, 255)
    val g = ((((c00 shr 8) and 0xFF) * a00 + ((c10 shr 8) and 0xFF) * a10 +
        ((c01 shr 8) and 0xFF) * a01 + ((c11 shr 8) and 0xFF) * a11) / aSum).roundToInt().coerceIn(0, 255)
    val b = (((c00 and 0xFF) * a00 + (c10 and 0xFF) * a10 +
        (c01 and 0xFF) * a01 + (c11 and 0xFF) * a11) / aSum).roundToInt().coerceIn(0, 255)
    return (outA shl 24) or (r shl 16) or (g shl 8) or b
}

private fun blendOverOpaque(dstOpaque: Int, srcArgb: Int): Int {
    val sa = srcArgb ushr 24
    if (sa >= 255) return srcArgb or -0x1000000
    if (sa <= 0) return dstOpaque or -0x1000000
    val inv = 255 - sa
    val r = (((srcArgb shr 16) and 0xFF) * sa + ((dstOpaque shr 16) and 0xFF) * inv + 127) / 255
    val g = (((srcArgb shr 8) and 0xFF) * sa + ((dstOpaque shr 8) and 0xFF) * inv + 127) / 255
    val b = ((srcArgb and 0xFF) * sa + (dstOpaque and 0xFF) * inv + 127) / 255
    return packOpaque(r, g, b)
}

private fun medianColor(samples: List<Int>): Int {
    val rs = IntArray(samples.size) { (samples[it] shr 16) and 0xFF }.apply { sort() }
    val gs = IntArray(samples.size) { (samples[it] shr 8) and 0xFF }.apply { sort() }
    val bs = IntArray(samples.size) { samples[it] and 0xFF }.apply { sort() }
    val mid = samples.size / 2
    return packOpaque(rs[mid], gs[mid], bs[mid])
}

private fun colorDistance(a: Int, b: Int): Float {
    val dr = ((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)
    val dg = ((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)
    val db = (a and 0xFF) - (b and 0xFF)
    return kotlin.math.sqrt((dr * dr * 0.30f) + (dg * dg * 0.59f) + (db * db * 0.11f))
}

private fun lerpRgb(a: Int, b: Int, t: Float): Int {
    val f = t.coerceIn(0f, 1f)
    val inv = 1f - f
    val r = (((a shr 16) and 0xFF) * inv + ((b shr 16) and 0xFF) * f).roundToInt()
    val g = (((a shr 8) and 0xFF) * inv + ((b shr 8) and 0xFF) * f).roundToInt()
    val bl = ((a and 0xFF) * inv + (b and 0xFF) * f).roundToInt()
    return packOpaque(r, g, bl)
}

private fun brighten(color: Int, delta: Float): Int =
    if (delta >= 0f) lerpRgb(color, 0xFFFFFFFF.toInt(), delta) else lerpRgb(color, 0xFF000000.toInt(), -delta)

private fun packOpaque(r: Int, g: Int, b: Int): Int =
    (-0x1000000) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

private fun relativeLuminance(r: Int, g: Int, b: Int): Double {
    fun lin(channel: Int): Double {
        val v = channel / 255.0
        return if (v <= 0.03928) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }
    return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
}

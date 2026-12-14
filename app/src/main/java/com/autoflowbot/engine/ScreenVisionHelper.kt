package com.autoflowbot.engine

import android.graphics.Bitmap
import android.graphics.Rect
import com.autoflowbot.service.FloatingLogOverlayManager
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Nhận diện hình ảnh/màu sắc trực tiếp trên Bitmap màn hình (không cần thư viện OpenCV nặng):
 * - Nút Play xanh dương có tam giác trắng (Roblox game details)
 * - Logo nổi Arceus X NEO (con ngựa trắng trên nền vuông đen bo góc, viền xanh dương 4 cạnh)
 * - Nút Play tam giác viền xanh lá (trình chạy script NEO)
 * - Nút đóng X đỏ ở góc trên phải thanh công cụ NEO
 */
object ScreenVisionHelper {

    /**
     * Tìm nút hình chữ nhật màu xanh dương có tam giác trắng ở giữa (trang chi tiết game Roblox).
     * Quét cả khu vực trên (dưới tên game/Gomu) lẫn thanh Play xanh dương ở phía dưới màn hình (15%..98%).
     */
    fun findBluePlayButton(bitmap: Bitmap, preferBottom: Boolean = false): Rect? {
        val w = bitmap.width
        val h = bitmap.height
        val overlay = FloatingLogOverlayManager.currentOverlayRectOnScreen()
        val step = 4
        val minButtonWidth = (w * 0.18f).toInt().coerceAtLeast(80)
        val maxWhiteGapPx = (w * 0.18f).toInt().coerceAtLeast(45)

        var bestTopRect: Rect? = null
        var bestTopScore = 0
        var bestBottomRect: Rect? = null
        var bestBottomScore = 0

        val splitY = (h * 0.65f).toInt()
        var y = (h * 0.15f).toInt()
        val yEnd = (h * 0.98f).toInt()
        while (y < yEnd) {
            var runStart = -1
            var lastBlueX = -1
            var x = 0
            while (x < w) {
                val px = bitmap.getPixel(x, y)
                val isBlue = isRobloxPlayBlue(px)
                if (isBlue) {
                    if (runStart == -1) runStart = x
                    lastBlueX = x
                } else if (runStart != -1) {
                    val isBridgeable = isAchromaticWhite(px) && (x - lastBlueX) <= maxWhiteGapPx
                    if (!isBridgeable) {
                        val runWidth = lastBlueX - runStart
                        if (runWidth >= minButtonWidth) {
                            val expanded = expandBlueBox(bitmap, runStart, lastBlueX, y)
                            if (expanded != null && (overlay == null || !overlay.contains(expanded.centerX(), expanded.centerY()))) {
                                val whiteScore = countCenterWhitePixels(bitmap, expanded)
                                if (whiteScore >= 4) {
                                    if (expanded.centerY() >= splitY) {
                                        if (whiteScore > bestBottomScore) {
                                            bestBottomScore = whiteScore
                                            bestBottomRect = expanded
                                        }
                                    } else if (whiteScore > bestTopScore) {
                                        bestTopScore = whiteScore
                                        bestTopRect = expanded
                                    }
                                }
                            }
                        }
                        runStart = -1
                        lastBlueX = -1
                    }
                }
                x += step
            }
            if (runStart != -1 && (lastBlueX - runStart) >= minButtonWidth) {
                val expanded = expandBlueBox(bitmap, runStart, lastBlueX, y)
                if (expanded != null && (overlay == null || !overlay.contains(expanded.centerX(), expanded.centerY()))) {
                    val whiteScore = countCenterWhitePixels(bitmap, expanded)
                    if (whiteScore >= 4) {
                        if (expanded.centerY() >= splitY) {
                            if (whiteScore > bestBottomScore) {
                                bestBottomScore = whiteScore
                                bestBottomRect = expanded
                            }
                        } else if (whiteScore > bestTopScore) {
                            bestTopScore = whiteScore
                            bestTopRect = expanded
                        }
                    }
                }
            }
            y += step * 2
        }
        return if (preferBottom) {
            bestBottomRect ?: bestTopRect
        } else {
            bestTopRect ?: bestBottomRect
        }
    }

    /**
     * Quét toàn màn hình tìm logo nổi Arceus X NEO:
     * - Hình vuông bo góc (tỷ lệ ~1:1, cạnh từ 4.5%..14% chiều ngắn màn hình)
     * - Có viền xanh dương sáng bao quanh cả 4 cạnh (trên, dưới, trái, phải)
     * - Bên trong nền tối đen/xanh đen (chiếm 35%..78%)
     * - Ở giữa có hình con ngựa màu trắng/xám sáng không bão hòa màu (chiếm 8%..48%)
     * - Loại trừ vùng PiP và vùng các nút chữ OCR của lobby game (Units/Store/Items/Play/Trade/Summon/Dungeon/Servers)
     */
    fun findArceusFloatingIcon(bitmap: Bitmap, ocrLines: List<OcrLineBox>): Rect? {
        val w = bitmap.width
        val h = bitmap.height
        val minDim = min(w, h)
        val minSize = (minDim * 0.055f).toInt().coerceAtLeast(36)
        val maxSize = (minDim * 0.20f).toInt().coerceAtMost(210)

        val overlay = FloatingLogOverlayManager.currentOverlayRectOnScreen()

        // Tạo vùng loại trừ xung quanh chữ của menu game để tránh nhầm với nút Play/Servers/Items...
        val lobbyMenuLabels = setOf("units", "store", "items", "play", "trade", "summon", "dungeon", "servers")
        val maxExpandUp = (h * 0.14f).toInt()
        val excludedRects = mutableListOf<Rect>()
        overlay?.let { excludedRects.add(it) }
        for (line in ocrLines) {
            if (lobbyMenuLabels.any { line.normalized == it || line.normalized.contains(it) }) {
                val b = line.bounds
                val expandUp = (b.height() * 4).coerceAtMost(maxExpandUp)
                excludedRects.add(
                    Rect(
                        (b.left - 36).coerceAtLeast(0),
                        (b.top - expandUp).coerceAtLeast(0),
                        (b.right + 36).coerceAtMost(w),
                        (b.bottom + 24).coerceAtMost(h)
                    )
                )
            }
        }

        // Quét theo lưới tìm các vùng có màu tối đặc trưng bên trong icon Arceus, rồi dò ra 4 cạnh viền xanh dương
        val gridStep = (minSize / 4).coerceAtLeast(10)
        val visitedCenters = mutableListOf<Rect>()
        var bestCandidate: Rect? = null
        var bestScore = 0.0

        var cy = minSize / 2
        while (cy < h - minSize / 2) {
            var cx = minSize / 2
            while (cx < w - minSize / 2) {
                val px = bitmap.getPixel(cx, cy)
                if (isArceusDarkInterior(px) || isAchromaticWhite(px)) {
                    if (visitedCenters.none { it.contains(cx, cy) }) {
                        val box = detectBlueBorderedSquareAround(bitmap, cx, cy, minSize, maxSize)
                        if (box != null) {
                            visitedCenters.add(box)
                            if (excludedRects.none { Rect.intersects(it, box) }) {
                                val score = scoreArceusIconCandidate(bitmap, box)
                                if (score > bestScore) {
                                    bestScore = score
                                    bestCandidate = box
                                }
                            }
                        }
                    }
                }
                cx += gridStep
            }
            cy += gridStep
        }

        return if (bestScore >= 0.65) bestCandidate else null
    }

    /**
     * Tìm nút tam giác viền xanh lá bên trong đen (nút Execute trong trình chạy script NEO).
     * Tách riêng từng cụm pixel xanh lá theo chiều ngang để KHÔNG gộp nhầm với icon Clipboard có tam giác xanh nhỏ ở bên trái.
     */
    fun findGreenPlayTriangle(bitmap: Bitmap): Rect? {
        val w = bitmap.width
        val h = bitmap.height
        val overlay = FloatingLogOverlayManager.currentOverlayRectOnScreen()

        // Nút tam giác xanh lá nằm ở góc dưới phải khung editor NEO (~55.8%w, 67%h), tránh icon Files (857, 610) và UI game
        val xStart = (w * 0.48f).toInt()
        val xEnd = (w * 0.64f).toInt()
        val yStart = (h * 0.54f).toInt()
        val yEnd = (h * 0.78f).toInt()
        val colStep = 2
        val numCols = ((xEnd - xStart) / colStep) + 1
        val colCounts = IntArray(numCols)
        val colMinY = IntArray(numCols) { Int.MAX_VALUE }
        val colMaxY = IntArray(numCols) { Int.MIN_VALUE }

        var y = yStart
        while (y < yEnd) {
            var x = xStart
            while (x < xEnd) {
                if (overlay == null || !overlay.contains(x, y)) {
                    if (isNeoEmeraldGreen(bitmap.getPixel(x, y))) {
                        val idx = (x - xStart) / colStep
                        colCounts[idx]++
                        if (y < colMinY[idx]) colMinY[idx] = y
                        if (y > colMaxY[idx]) colMaxY[idx] = y
                    }
                }
                x += colStep
            }
            y += 2
        }

        val maxGapCols = ((w * 0.014f) / colStep).toInt().coerceAtLeast(6)
        var bestRect: Rect? = null
        var bestPixels = 0

        var i = 0
        while (i < numCols) {
            if (colCounts[i] == 0) {
                i++
                continue
            }
            val cStart = i
            var cEnd = i
            var gap = 0
            var totalPx = 0
            var minY = Int.MAX_VALUE
            var maxY = Int.MIN_VALUE

            while (i < numCols) {
                if (colCounts[i] > 0) {
                    gap = 0
                    cEnd = i
                    totalPx += colCounts[i]
                    if (colMinY[i] < minY) minY = colMinY[i]
                    if (colMaxY[i] > maxY) maxY = colMaxY[i]
                } else {
                    gap++
                    if (gap > maxGapCols) break
                }
                i++
            }

            if (totalPx >= 8) {
                val rect = Rect(
                    xStart + cStart * colStep,
                    minY,
                    xStart + cEnd * colStep,
                    maxY
                )
                val maxBtnDim = (h * 0.12f).toInt().coerceAtLeast(45)
                val aspect = rect.width().toFloat() / rect.height().coerceAtLeast(1).toFloat()
                if (rect.width() in 10..maxBtnDim && rect.height() in 10..maxBtnDim && aspect in 0.55f..1.80f) {
                    // Chọn cụm có nhiều pixel xanh nhất (tam giác lớn), nếu xấp xỉ nhau ưu tiên cụm bên phải
                    if (totalPx > bestPixels || (totalPx >= bestPixels * 0.85 && bestRect != null && rect.centerX() > bestRect.centerX())) {
                        bestPixels = totalPx
                        bestRect = rect
                    }
                }
            }
        }
        return bestRect
    }

    /**
     * Tìm nút dấu X màu đỏ/hồng ở góc trên bên phải thanh công cụ NEO.
     */
    fun findRedCloseButton(bitmap: Bitmap): Rect? {
        val w = bitmap.width
        val h = bitmap.height
        val xStart = (w * 0.86f).toInt()
        val yEnd = (h * 0.20f).toInt()

        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var maxY = Int.MIN_VALUE
        var count = 0

        var y = 0
        while (y < yEnd) {
            var x = xStart
            while (x < w) {
                if (isNeoCloseRed(bitmap.getPixel(x, y))) {
                    if (x < minX) minX = x
                    if (y < minY) minY = y
                    if (x > maxX) maxX = x
                    if (y > maxY) maxY = y
                    count++
                }
                x += 2
            }
            y += 2
        }

        if (count < 10) return null
        val rect = Rect(minX, minY, maxX, maxY)
        if (rect.width() < 8 || rect.height() < 8 || rect.width() > w * 0.12f) return null
        return rect
    }

    /**
     * Tìm nút dấu X đỏ trên cùng hàng ngang với tiêu đề NEO (hỗ trợ cả cửa sổ NEO nổi ở giữa màn hình
     * lẫn toàn màn hình, chọn cụm đỏ ĐẦU TIÊN bên phải chữ NEO để tránh bấm nhầm dấu X popup game).
     */
    fun findRedCloseButtonNearRow(bitmap: Bitmap, rowY: Int, minX: Int): Rect? {
        val w = bitmap.width
        val h = bitmap.height
        val yStart = (rowY - 32).coerceAtLeast(0)
        val yEnd = (rowY + 32).coerceAtMost(h - 1)
        val xStart = minX.coerceIn(0, (w - 1).coerceAtLeast(0))
        if (xStart >= w - 1 || yStart > yEnd) return null

        val colStep = 2
        val numCols = ((w - xStart) / colStep) + 1
        val colCounts = IntArray(numCols)
        val colMinY = IntArray(numCols) { Int.MAX_VALUE }
        val colMaxY = IntArray(numCols) { Int.MIN_VALUE }

        var y = yStart
        while (y <= yEnd) {
            var x = xStart
            while (x < w) {
                if (isNeoCloseRed(bitmap.getPixel(x, y))) {
                    val idx = (x - xStart) / colStep
                    if (idx in 0 until numCols) {
                        colCounts[idx]++
                        if (y < colMinY[idx]) colMinY[idx] = y
                        if (y > colMaxY[idx]) colMaxY[idx] = y
                    }
                }
                x += colStep
            }
            y += 2
        }

        val maxGapCols = 16 / colStep
        var i = 0
        while (i < numCols) {
            if (colCounts[i] == 0) {
                i++
                continue
            }
            val cStart = i
            var cEnd = i
            var gap = 0
            var totalPx = 0
            var cMinY = Int.MAX_VALUE
            var cMaxY = Int.MIN_VALUE

            while (i < numCols) {
                if (colCounts[i] > 0) {
                    gap = 0
                    cEnd = i
                    totalPx += colCounts[i]
                    if (colMinY[i] < cMinY) cMinY = colMinY[i]
                    if (colMaxY[i] > cMaxY) cMaxY = colMaxY[i]
                } else {
                    gap++
                    if (gap > maxGapCols) break
                }
                i++
            }

            if (totalPx >= 8) {
                val rect = Rect(
                    xStart + cStart * colStep,
                    cMinY,
                    xStart + cEnd * colStep,
                    cMaxY
                )
                if (rect.width() in 6..(w * 0.08f).toInt() && rect.height() >= 6) {
                    return rect
                }
            }
        }
        return null
    }

    private fun detectBlueBorderedSquareAround(
        bitmap: Bitmap,
        cx: Int,
        cy: Int,
        minSize: Int,
        maxSize: Int
    ): Rect? {
        val w = bitmap.width
        val h = bitmap.height
        val maxHalf = (maxSize * 0.7f).toInt()

        var left = -1
        for (dx in 6..maxHalf) {
            val x = cx - dx
            if (x < 0) break
            if (isArceusBorderBlue(bitmap.getPixel(x, cy))) {
                left = x
                break
            }
        }
        if (left == -1) return null

        var right = -1
        for (dx in 6..maxHalf) {
            val x = cx + dx
            if (x >= w) break
            if (isArceusBorderBlue(bitmap.getPixel(x, cy))) {
                right = x
                break
            }
        }
        if (right == -1) return null

        var top = -1
        for (dy in 6..maxHalf) {
            val y = cy - dy
            if (y < 0) break
            if (isArceusBorderBlue(bitmap.getPixel(cx, y))) {
                top = y
                break
            }
        }
        if (top == -1) return null

        var bottom = -1
        for (dy in 6..maxHalf) {
            val y = cy + dy
            if (y >= h) break
            if (isArceusBorderBlue(bitmap.getPixel(cx, y))) {
                bottom = y
                break
            }
        }
        if (bottom == -1) return null

        val bw = right - left
        val bh = bottom - top
        if (bw < minSize || bw > maxSize || bh < minSize || bh > maxSize) return null
        val aspect = bw.toFloat() / bh.toFloat()
        if (aspect < 0.80f || aspect > 1.25f) return null

        return Rect(left, top, right, bottom)
    }

    private fun scoreArceusIconCandidate(bitmap: Bitmap, box: Rect): Double {
        val bw = box.width()
        val bh = box.height()
        if (bw <= 12 || bh <= 12) return 0.0

        // 1. Kiểm tra tỷ lệ viền xanh dương trên cả 4 cạnh (bỏ 20% góc bo tròn)
        val x1 = box.left + (bw * 0.22f).toInt()
        val x2 = box.right - (bw * 0.22f).toInt()
        val y1 = box.top + (bh * 0.22f).toInt()
        val y2 = box.bottom - (bh * 0.22f).toInt()

        val topBlue = edgeBlueRatio(bitmap, x1, x2, box.top, horizontal = true)
        val bottomBlue = edgeBlueRatio(bitmap, x1, x2, box.bottom, horizontal = true)
        val leftBlue = edgeBlueRatio(bitmap, y1, y2, box.left, horizontal = false)
        val rightBlue = edgeBlueRatio(bitmap, y1, y2, box.right, horizontal = false)

        if (topBlue < 0.45 || bottomBlue < 0.45 || leftBlue < 0.45 || rightBlue < 0.45) {
            return 0.0
        }

        // 2. Kiểm tra phần bên trong: phải có nền tối (32%..80%) + hình con ngựa trắng không bão hòa màu (8%..48%)
        val ix1 = box.left + (bw * 0.16f).toInt()
        val ix2 = box.right - (bw * 0.16f).toInt()
        val iy1 = box.top + (bh * 0.16f).toInt()
        val iy2 = box.bottom - (bh * 0.16f).toInt()

        var total = 0
        var darkCount = 0
        var whiteCount = 0
        var colorfulCount = 0

        var y = iy1
        while (y <= iy2) {
            var x = ix1
            while (x <= ix2) {
                val px = bitmap.getPixel(x, y)
                total++
                when {
                    isArceusDarkInterior(px) -> darkCount++
                    isAchromaticWhite(px) -> whiteCount++
                    isSaturatedColor(px) -> colorfulCount++
                }
                x += 2
            }
            y += 2
        }
        if (total < 25) return 0.0

        val darkRatio = darkCount.toDouble() / total
        val whiteRatio = whiteCount.toDouble() / total
        val colorfulRatio = colorfulCount.toDouble() / total

        if (darkRatio !in 0.32..0.88) return 0.0
        if (whiteRatio !in 0.06..0.50) return 0.0
        // Bên trong icon Arceus chỉ có trắng/xám + nền đen, KHÔNG nhiều màu sắc sặc sỡ như icon Play/Items/Dungeon
        if (colorfulRatio > 0.12) return 0.0

        val borderAvg = (topBlue + bottomBlue + leftBlue + rightBlue) / 4.0
        val squareness = 1.0 - abs(1.0 - (bw.toDouble() / bh.toDouble()))
        return (borderAvg * 0.5) + (squareness * 0.25) + (min(darkRatio, 0.65) * 0.25)
    }

    private fun edgeBlueRatio(
        bitmap: Bitmap,
        start: Int,
        end: Int,
        fixedCoord: Int,
        horizontal: Boolean
    ): Double {
        if (end <= start) return 0.0
        var hits = 0
        var total = 0
        val w = bitmap.width
        val h = bitmap.height

        var pos = start
        while (pos <= end) {
            total++
            var foundNear = false
            for (delta in -3..3) {
                val x = if (horizontal) pos else (fixedCoord + delta)
                val y = if (horizontal) (fixedCoord + delta) else pos
                if (x in 0 until w && y in 0 until h && isArceusBorderBlue(bitmap.getPixel(x, y))) {
                    foundNear = true
                    break
                }
            }
            if (foundNear) hits++
            pos += 2
        }
        return if (total == 0) 0.0 else hits.toDouble() / total
    }

    private fun expandBlueBox(bitmap: Bitmap, xStart: Int, xEnd: Int, seedY: Int): Rect? {
        val h = bitmap.height
        // Dò chiều cao tại cột xanh đặc ở 15% bên trái và 85% bên phải để KHÔNG bị chặn bởi tam giác trắng ở giữa
        val probeX1 = (xStart + ((xEnd - xStart) * 0.15f).toInt()).coerceIn(xStart, xEnd)
        val probeX2 = (xStart + ((xEnd - xStart) * 0.85f).toInt()).coerceIn(xStart, xEnd)

        var top1 = seedY
        while (top1 > 0 && isRobloxPlayBlue(bitmap.getPixel(probeX1, top1 - 1))) top1--
        var bottom1 = seedY
        while (bottom1 < h - 1 && isRobloxPlayBlue(bitmap.getPixel(probeX1, bottom1 + 1))) bottom1++

        var top2 = seedY
        while (top2 > 0 && isRobloxPlayBlue(bitmap.getPixel(probeX2, top2 - 1))) top2--
        var bottom2 = seedY
        while (bottom2 < h - 1 && isRobloxPlayBlue(bitmap.getPixel(probeX2, bottom2 + 1))) bottom2++

        val top = min(top1, top2)
        val bottom = max(bottom1, bottom2)
        val height = bottom - top
        if (height < 28 || height > (h * 0.16f).toInt()) return null
        return Rect(xStart, top, xEnd, bottom)
    }

    private fun countCenterWhitePixels(bitmap: Bitmap, box: Rect): Int {
        val cx = box.centerX()
        val cy = box.centerY()
        val rx = (box.width() * 0.18f).toInt().coerceAtLeast(8)
        val ry = (box.height() * 0.35f).toInt().coerceAtLeast(6)
        var white = 0
        var y = (cy - ry).coerceAtLeast(box.top)
        val yEnd = (cy + ry).coerceAtMost(box.bottom)
        while (y <= yEnd) {
            var x = (cx - rx).coerceAtLeast(box.left)
            val xEnd = (cx + rx).coerceAtMost(box.right)
            while (x <= xEnd) {
                if (isAchromaticWhite(bitmap.getPixel(x, y))) white++
                x += 3
            }
            y += 3
        }
        return white
    }

    internal fun isRobloxPlayBlue(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return b >= 170 && r <= 120 && g in 55..170 && (b - r) >= 85
    }

    internal fun isArceusBorderBlue(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return b >= 155 && g in 85..245 && r <= 145 && (b - r) >= 45
    }

    internal fun isArceusDarkInterior(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return r <= 68 && g <= 80 && b <= 105 && (b - r) <= 50
    }

    internal fun isAchromaticWhite(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        return minC >= 145 && (maxC - minC) <= 42
    }

    internal fun isSaturatedColor(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        return maxC >= 110 && (maxC - minC) >= 55
    }

    internal fun isNeoEmeraldGreen(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return g >= 165 && r <= 95 && b in 85..185 && (g - r) >= 85
    }

    internal fun isNeoCloseRed(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return r >= 195 && g <= 115 && b <= 135 && (r - g) >= 85
    }
}

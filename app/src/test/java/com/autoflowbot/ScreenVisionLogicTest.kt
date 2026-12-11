package com.autoflowbot

import com.autoflowbot.engine.ScreenVisionHelper
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenVisionLogicTest {

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    @Test
    fun colorDetectors_matchExpectedUiColorsAndRejectLobbyNoise() {
        // Nút Play xanh dương của Roblox
        assertTrue(ScreenVisionHelper.isRobloxPlayBlue(rgb(45, 100, 245)))
        assertFalse(ScreenVisionHelper.isRobloxPlayBlue(rgb(255, 255, 255)))

        // Viền xanh dương (kể cả viền mảnh pha nền sàn xanh sáng) + nền tối + hình con ngựa trắng của Arceus X NEO
        assertTrue(ScreenVisionHelper.isArceusBorderBlue(rgb(25, 150, 245)))
        assertTrue(ScreenVisionHelper.isArceusBorderBlue(rgb(64, 187, 247)))
        assertTrue(ScreenVisionHelper.isArceusBorderBlue(rgb(112, 218, 244)))
        assertTrue(ScreenVisionHelper.isArceusDarkInterior(rgb(22, 34, 52)))
        assertTrue(ScreenVisionHelper.isArceusDarkInterior(rgb(55, 72, 98)))
        assertFalse(ScreenVisionHelper.isArceusDarkInterior(rgb(20, 140, 240)))
        assertTrue(ScreenVisionHelper.isAchromaticWhite(rgb(220, 224, 228)))

        // Nút Play trong lobby Anime Adventures (tay cầm màu cyan bão hòa) không được nhận nhầm là trắng
        assertFalse(ScreenVisionHelper.isAchromaticWhite(rgb(40, 240, 235)))
        assertTrue(ScreenVisionHelper.isSaturatedColor(rgb(40, 240, 235)))

        // Nút tam giác xanh lá NEO
        assertTrue(ScreenVisionHelper.isNeoEmeraldGreen(rgb(28, 210, 145)))
        assertFalse(ScreenVisionHelper.isNeoEmeraldGreen(rgb(25, 150, 245)))

        // Nút đóng X đỏ/hồng NEO
        assertTrue(ScreenVisionHelper.isNeoCloseRed(rgb(235, 75, 100)))
        assertFalse(ScreenVisionHelper.isNeoCloseRed(rgb(22, 34, 52)))
    }
}

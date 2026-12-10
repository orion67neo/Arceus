package com.autoflowbot

import com.autoflowbot.engine.ScreenOcrHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenOcrLogicTest {

    @Test
    fun normalizeText_removesVietnameseDiacriticsAndNormalizesCase() {
        assertEquals("dang nhap nhanh", ScreenOcrHelper.normalizeText("Đăng Nhập Nhanh"))
        assertEquals("tuy chon 2", ScreenOcrHelper.normalizeText("Tùy Chọn 2"))
        assertEquals("tiep tuc trong trinh duyet", ScreenOcrHelper.normalizeText("Tiếp tục trong trình duyệt"))
    }

    @Test
    fun repairBoldOcrCode_repairsSplitWAndMPreservesExactSixChars() {
        assertEquals("CXX7WY", ScreenOcrHelper.repairBoldOcrCode("CXX7WVY"))
        assertEquals("G4YMWM", ScreenOcrHelper.repairBoldOcrCode("G4YMWM"))
        assertEquals("A1W234", ScreenOcrHelper.repairBoldOcrCode("A1VV234"))
        assertEquals("AB12M9", ScreenOcrHelper.repairBoldOcrCode("AB12RN9"))
        assertEquals("A1VV23", ScreenOcrHelper.repairBoldOcrCode("A1VV23"))
    }

    @Test
    fun isUrlLine_filtersChromeAddressBarUrls() {
        assertTrue(ScreenOcrHelper.isUrlLine("roblox.com/crossdevicelogin/confirmcode"))
        assertTrue(ScreenOcrHelper.isUrlLine("https://www.roblox.com/vi"))
        assertFalse(ScreenOcrHelper.isUrlLine("confirm"))
        assertFalse(ScreenOcrHelper.isUrlLine("dang nhap nhanh"))
    }

    @Test
    fun matchesOption_enforcesWholeWordForShortTokensLikeOk() {
        assertTrue(ScreenOcrHelper.matchesOption("ok", "ok"))
        assertTrue(ScreenOcrHelper.matchesOption("bam ok de tiep tuc", "ok"))
        assertFalse(ScreenOcrHelper.matchesOption("facebook", "ok"))
        assertFalse(ScreenOcrHelper.matchesOption("token", "ok"))
        assertTrue(ScreenOcrHelper.matchesOption("xac nhan dang nhap", "xac nhan"))
    }
}

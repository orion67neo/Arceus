package com.autoflowbot

import com.autoflowbot.data.AccountSyncClient
import com.autoflowbot.model.SavedAccount
import org.junit.Assert.assertEquals
import org.junit.Test

class AccountSyncParserTest {

    @Test
    fun encodeAndDecode_wrappedAccountsObject_roundTrips() {
        val list = listOf(
            SavedAccount("player1", "pass123"),
            SavedAccount("player2", "secret456")
        )
        val encoded = AccountSyncClient.encodePayload(list)
        val decoded = AccountSyncClient.decodeAccounts(encoded)
        assertEquals(list, decoded)
    }

    @Test
    fun decode_bareJsonArray_succeeds() {
        val raw = """[{"username":"userA","password":"pwA"},{"username":"userB","password":"pwB"}]"""
        val decoded = AccountSyncClient.decodeAccounts(raw)
        assertEquals(2, decoded.size)
        assertEquals("userA", decoded[0].username)
        assertEquals("pwB", decoded[1].password)
    }
}

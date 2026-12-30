package io.github.gcbond.openhc.core.dmsdp

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DmsdpMessageTest {

    private fun message(vararg headers: Pair<String, String>) =
        DmsdpMessage("SET_PARAMETER * DMSDP/1.0", headers.toList(), ByteArray(0))

    @Test
    fun cseqAcceptsOneToNineAsciiDigitsAndRejectsOthers() {
        assertNull(dmsdpValidCSeq(message()), "缺少 CSeq")
        for (valid in listOf("0", "1", "000000001", "123456789")) {
            assertEquals(valid, dmsdpValidCSeq(message("CSeq" to valid)), valid)
        }
        assertEquals("7", dmsdpValidCSeq(message("cseq" to "7")), "头部名不区分大小写")
        for (invalid in listOf("", "1234567890", "12a", "+1", "-1", " 1", "1 ", "1 2", "１２３")) {
            assertNull(dmsdpValidCSeq(message("CSeq" to invalid)), "'$invalid' 不应被接受")
        }
    }

    @Test
    fun sessionIdAcceptsSignedUpToNineteenDigitsAndRejects20() {
        assertNull(dmsdpValidSessionId(message()), "缺少 DataSessionID")
        for (valid in listOf(
            "0",
            "42",
            "-0",
            "123456789012345678",
            "1234567890123456789",
            "-1234567890123456789",
        )) {
            assertEquals(valid, dmsdpValidSessionId(message("DataSessionID" to valid)), valid)
        }
        assertEquals("-42", dmsdpValidSessionId(message("datasessionid" to "-42")), "头部名不区分大小写")
        for (invalid in listOf(
            "",
            "12345678901234567890",
            "-12345678901234567890",
            "+1",
            "--1",
            "abc",
            "1a",
            " 1",
            "1 ",
            "1 2",
            "１２",
        )) {
            assertNull(dmsdpValidSessionId(message("DataSessionID" to invalid)), "'$invalid' 不应被接受")
        }
    }

    @Test
    fun okReplyMatchesExactWireBytes() {
        val expected = "DMSDP/1.0 200 OK\r\nServiceID: speaker1\r\nServiceType: 3\r\n" +
            "DataSessionID: -7\r\nCSeq: 123\r\n\r\n"
        assertContentEquals(
            expected.toByteArray(Charsets.US_ASCII),
            dmsdpOkReply("speaker1", "3", "-7", "123"),
        )
        assertEquals(4, DmsdpMessage.parse(dmsdpOkReply("speaker1", "3", "-7", "123")).headers.size)
    }
}

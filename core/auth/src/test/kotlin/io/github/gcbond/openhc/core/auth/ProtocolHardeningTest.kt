package io.github.gcbond.openhc.core.auth

import io.github.gcbond.openhc.core.auth.crypto.Ed25519Keys
import io.github.gcbond.openhc.core.auth.hichain.HcFailure
import io.github.gcbond.openhc.core.auth.hichain.HiChainParse
import io.github.gcbond.openhc.core.auth.hichain.KeyAgreementVersion
import io.github.gcbond.openhc.core.auth.hichain.PakeEndRequest
import io.github.gcbond.openhc.core.auth.hichain.PakeServer
import io.github.gcbond.openhc.core.auth.hichain.PakeStartRequest
import io.github.gcbond.openhc.core.auth.hichain.ProtocolBase
import io.github.gcbond.openhc.core.auth.hichain.ProtocolState
import io.github.gcbond.openhc.core.auth.hichain.StsEndRequest
import io.github.gcbond.openhc.core.auth.hichain.StsServer
import io.github.gcbond.openhc.core.auth.hichain.StsStartRequest
import io.github.gcbond.openhc.core.auth.hichain.objectValue
import io.github.gcbond.openhc.core.auth.hichain.parseJsonObject
import io.github.gcbond.openhc.core.common.toHex
import kotlinx.serialization.json.JsonObject
import java.lang.reflect.Field
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 子协议状态、缓存应答与密钥清零。 */
class ProtocolHardeningTest {

    private fun field(target: Any, name: String): Any? {
        val f: Field = target.javaClass.getDeclaredField(name)
        f.isAccessible = true
        return f.get(target)
    }

    private fun bytesField(target: Any, name: String): ByteArray = field(target, name) as ByteArray

    private fun assertAllZero(bytes: ByteArray, name: String) {
        assertTrue(bytes.all { it.toInt() == 0 }, "$name 应全为 0，实际 ${bytes.toHex()}")
    }

    private fun assertNotAllZero(bytes: ByteArray, name: String) {
        assertTrue(bytes.any { it.toInt() != 0 }, "$name 应非全 0")
    }

    private fun payloadOf(message: String): JsonObject =
        parseJsonObject(message, "测试消息").objectValue("payload") ?: error("缺少 payload")

    private fun pakeStartRequest() =
        PakeStartRequest(KeyAgreementVersion.CURRENT, KeyAgreementVersion.CURRENT, HcOperation.BIND)

    private fun newPakeServer(random: SequenceRandom, pin: String = Synthetic.PIN) = PakeServer(
        pin.toByteArray(Charsets.US_ASCII),
        16,
        Synthetic.CAR_ID.toByteArray(Charsets.US_ASCII),
        random,
    )

    private fun pakeEndRequest(pin: String, startResponse: String): PakeEndRequest {
        val phone = TestPhone(
            Synthetic.SERVICE,
            Synthetic.PHONE_ID,
            Synthetic.CAR_ID,
            pin,
            SequenceRandom("phone-pake-end"),
        )
        val message = phone.onMessage(startResponse) ?: error("手机未生成 PAKE 结束请求")
        return HiChainParse.pakeClientConfirm(payloadOf(message))
    }

    @Test
    fun protocolBaseTerminalStatesRejectTransitionsAndQueries() {
        val base = ProtocolBase()
        assertEquals(ProtocolState.INIT, base.state)
        assertFalse(base.isTerminal)
        assertTrue(base.canSendStartResponse())
        assertFalse(base.canSendEndResponse())
        base.setState(ProtocolState.START_RESPONSE)
        assertEquals(ProtocolState.START_RESPONSE, base.state)
        assertEquals(ProtocolState.INIT, base.lastState)
        assertTrue(base.canSendStartResponse())
        assertTrue(base.canSendEndResponse())

        for (terminal in listOf(ProtocolState.ERROR, ProtocolState.TIMEOUT, ProtocolState.FINISH)) {
            val b = ProtocolBase()
            b.setState(ProtocolState.START_RESPONSE)
            b.setState(terminal)
            assertEquals(terminal, b.state)
            assertTrue(b.isTerminal, terminal.name)
            assertFalse(b.canSendStartResponse(), terminal.name)
            assertFalse(b.canSendEndResponse(), terminal.name)
            val stateBefore = b.state
            val lastBefore = b.lastState
            for (next in ProtocolState.values()) {
                b.setState(next)
                assertEquals(stateBefore, b.state, "$terminal 收到 $next 后状态应保持不变")
                assertEquals(lastBefore, b.lastState, "$terminal 收到 $next 后 lastState 应保持不变")
            }
        }

        val init = ProtocolBase()
        assertTrue(init.canSendStartResponse())
        assertFalse(init.canSendEndResponse())
    }

    @Test
    fun pakeRepeatedStartReturnsCachedResponseWithoutDrawingMoreRandom() {
        val random = SequenceRandom("pake-repeat-start")
        val server = newPakeServer(random)
        val request = pakeStartRequest()
        assertEquals(0, random.drawn)
        val first = server.startResponse(request)
        assertEquals(64, random.drawn, "salt 16 + 挑战 16 + 私有指数 32")
        val second = server.startResponse(request)
        assertSame(first, second, "重发开始请求应返回同一个缓存应答")
        assertEquals(64, random.drawn, "重发不应再消耗随机数")
    }

    @Test
    fun pakeRepeatedStartWithFreshParsedRequestIsIdempotent() {
        val random = SequenceRandom("pake-fresh-start")
        val server = newPakeServer(random)
        val first = server.startResponse(pakeStartRequest())
        val drawn = random.drawn
        val retry = PakeStartRequest(
            KeyAgreementVersion.parse("1.0.0"),
            KeyAgreementVersion.parse("1.0.0"),
            HcOperation.BIND,
        )
        assertSame(first, server.startResponse(retry), "相同内容的新请求对象重发应返回缓存应答")
        assertEquals(drawn, random.drawn)
    }

    @Test
    fun pakeChangedCachedStartAndEndRequestsAreRejected() {
        val random = SequenceRandom("pake-changed")
        val server = newPakeServer(random)
        val start = pakeStartRequest()
        val startResponse = server.startResponse(start)
        val drawnAfterStart = random.drawn
        val changedStart = PakeStartRequest(start.current, start.minimum, HcOperation.AUTH_KEY_AGREEMENT)
        assertEquals(
            HcError.PROTOCOL_STATE_ERROR,
            assertFailsWith<HcFailure> { server.startResponse(changedStart) }.error,
        )
        assertSame(startResponse, server.startResponse(start))
        assertEquals(drawnAfterStart, random.drawn)

        val endRequest = pakeEndRequest(Synthetic.PIN, startResponse)
        val endResponse = server.endResponse(endRequest)
        val drawnAfterEnd = random.drawn
        fun mutate(bytes: ByteArray) = bytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
        val variants = listOf(
            PakeEndRequest(mutate(endRequest.challenge), endRequest.epk, endRequest.kcf),
            PakeEndRequest(endRequest.challenge, mutate(endRequest.epk), endRequest.kcf),
            PakeEndRequest(endRequest.challenge, endRequest.epk, mutate(endRequest.kcf)),
        )
        for (bad in variants) {
            assertEquals(
                HcError.PROTOCOL_STATE_ERROR,
                assertFailsWith<HcFailure> { server.endResponse(bad) }.error,
            )
        }
        assertSame(endResponse, server.endResponse(endRequest))
        assertEquals(drawnAfterEnd, random.drawn)
    }

    @Test
    fun pakeRepeatedEndReturnsCachedResponseWithoutRecomputing() {
        val random = SequenceRandom("pake-repeat-end")
        val server = newPakeServer(random)
        val startResponse = server.startResponse(pakeStartRequest())
        val endRequest = pakeEndRequest(Synthetic.PIN, startResponse)
        val first = server.endResponse(endRequest)
        val drawnAfterFirst = random.drawn
        assertNotAllZero(server.sessionKey, "sessionKey")
        assertNotAllZero(server.serviceKey, "serviceKey")
        val second = server.endResponse(endRequest)
        assertSame(first, second, "重发结束请求应返回同一个缓存应答")
        assertEquals(drawnAfterFirst, random.drawn)
    }

    @Test
    fun pakeFailedEndDoesNotCacheAndRejectsRetry() {
        val server = newPakeServer(SequenceRandom("pake-failed-end"))
        val startResponse = server.startResponse(pakeStartRequest())
        val valid = pakeEndRequest(Synthetic.PIN, startResponse)
        val bad = PakeEndRequest(valid.challenge, byteArrayOf(1), valid.kcf)
        val failed = assertFailsWith<HcFailure> { server.endResponse(bad) }
        assertEquals(HcError.GENERATE_SESSION_KEY_FAILED, failed.error)
        val retry = assertFailsWith<HcFailure> { server.endResponse(valid) }
        assertEquals(HcError.PROTOCOL_STATE_ERROR, retry.error)
    }

    @Test
    fun pakeWipeZerosKeysAndClearsCache() {
        val server = newPakeServer(SequenceRandom("pake-wipe"))
        val startRequest = pakeStartRequest()
        val startResponse = server.startResponse(startRequest)
        val endRequest = pakeEndRequest(Synthetic.PIN, startResponse)
        val endResponse = server.endResponse(endRequest)

        assertEquals(startResponse, field(server, "cachedStartResponse"))
        assertEquals(endResponse, field(server, "cachedEndResponse"))
        assertNotNull(field(server, "cachedStartRequest"))
        assertNotNull(field(server, "cachedEndRequest"))
        assertNotAllZero(server.selfChallenge, "selfChallenge")
        assertNotAllZero(server.peerChallenge, "peerChallenge")
        assertNotAllZero(server.sessionKey, "sessionKey")
        assertNotAllZero(server.serviceKey, "serviceKey")
        val privateFields = listOf("pin", "salt", "esk", "hmacKey")
        val refs = privateFields.associateWith { bytesField(server, it) }
        for ((name, bytes) in refs) assertNotAllZero(bytes, "PakeServer.$name")

        server.wipe()

        assertAllZero(server.selfChallenge, "selfChallenge")
        assertAllZero(server.peerChallenge, "peerChallenge")
        assertAllZero(server.sessionKey, "sessionKey")
        assertAllZero(server.serviceKey, "serviceKey")
        for ((name, bytes) in refs) assertAllZero(bytes, "PakeServer.$name")
        assertNull(field(server, "cachedStartResponse"))
        assertNull(field(server, "cachedEndResponse"))
        assertNull(field(server, "cachedStartRequest"))
        assertNull(field(server, "cachedEndRequest"))
        assertEquals(
            HcError.PROTOCOL_STATE_ERROR,
            assertFailsWith<HcFailure> { server.startResponse(startRequest) }.error,
        )
        assertEquals(
            HcError.PROTOCOL_STATE_ERROR,
            assertFailsWith<HcFailure> { server.endResponse(endRequest) }.error,
        )
    }

    private class StsFixture(
        val server: StsServer,
        val startRequest: StsStartRequest,
        val endRequest: StsEndRequest,
        val startResponse: String,
        val endResponse: String,
    )

    private fun stsFixture(seed: String = "sts-fixture"): StsFixture {
        val serviceId = ServiceId.of(Synthetic.SERVICE)
        val carIdentity = LocalIdentity(
            serviceId,
            Synthetic.CAR_ID.toByteArray(Charsets.US_ASCII),
            ByteArray(32) { ((it * 3 + 1) and 0xFF).toByte() },
        )
        val phoneStore = TestPhone.Store()
        val phone = TestPhone(
            Synthetic.SERVICE,
            Synthetic.PHONE_ID,
            Synthetic.CAR_ID,
            null,
            SequenceRandom("sts-phone"),
            phoneStore,
        )
        phoneStore.carPublicKey = carIdentity.publicKey
        val server = StsServer(
            selfId = Synthetic.CAR_ID.toByteArray(Charsets.US_ASCII),
            peerId = Synthetic.PHONE_ID.toByteArray(Charsets.US_ASCII),
            keyLength = 16,
            identity = carIdentity,
            random = SequenceRandom(seed),
            peerPublicKey = { Ed25519Keys.publicKey(phoneStore.seed!!) },
        )
        val startRequest = HiChainParse.authStartRequest(payloadOf(phone.startSts()))
        val startResponse = server.startResponse(startRequest)
        val endMessage = phone.onMessage(startResponse) ?: error("手机未生成 STS 结束请求")
        val endRequest = HiChainParse.authAckRequest(payloadOf(endMessage))
        val endResponse = server.endResponse(endRequest)
        return StsFixture(server, startRequest, endRequest, startResponse, endResponse)
    }

    @Test
    fun stsRepeatedRequestsReturnCachedResponses() {
        val fixture = stsFixture("sts-cache")
        assertSame(fixture.startResponse, fixture.server.startResponse(fixture.startRequest))
        assertSame(fixture.endResponse, fixture.server.endResponse(fixture.endRequest))
    }

    @Test
    fun stsRepeatedStartWithFreshParsedRequestIsIdempotent() {
        val fixture = stsFixture("sts-fresh-start")
        val start = fixture.startRequest
        val retry = StsStartRequest(
            KeyAgreementVersion.parse("1.0.0"),
            KeyAgreementVersion.parse("1.0.0"),
            start.operationCode,
            start.challenge.copyOf(),
            start.epk.copyOf(),
        )
        assertSame(fixture.startResponse, fixture.server.startResponse(retry), "相同内容的新请求对象重发应返回缓存应答")
    }

    @Test
    fun stsChangedCachedRequestsAreRejected() {
        val fixture = stsFixture("sts-changed")
        val start = fixture.startRequest
        fun mutate(bytes: ByteArray) = bytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
        val alteredStarts = listOf(
            StsStartRequest(KeyAgreementVersion.parse("1.0.1"), start.minimum, start.operationCode, start.challenge, start.epk),
            StsStartRequest(start.current, KeyAgreementVersion.parse("0.9.9"), start.operationCode, start.challenge, start.epk),
            StsStartRequest(start.current, start.minimum, start.operationCode + 1, start.challenge, start.epk),
            StsStartRequest(start.current, start.minimum, start.operationCode, mutate(start.challenge), start.epk),
            StsStartRequest(start.current, start.minimum, start.operationCode, start.challenge, mutate(start.epk)),
        )
        for (bad in alteredStarts) {
            assertEquals(
                HcError.PROTOCOL_STATE_ERROR,
                assertFailsWith<HcFailure> { fixture.server.startResponse(bad) }.error,
            )
        }
        assertSame(fixture.startResponse, fixture.server.startResponse(start))
        val changedEnd = StsEndRequest(mutate(fixture.endRequest.authData))
        assertEquals(
            HcError.PROTOCOL_STATE_ERROR,
            assertFailsWith<HcFailure> { fixture.server.endResponse(changedEnd) }.error,
        )
        assertSame(fixture.endResponse, fixture.server.endResponse(fixture.endRequest))
    }

    @Test
    fun stsWipeZerosKeysAndClearsCache() {
        val fixture = stsFixture("sts-wipe")
        val server = fixture.server
        assertNotNull(field(server, "cachedStartResponse"))
        assertNotNull(field(server, "cachedEndResponse"))
        assertNotNull(field(server, "cachedStartRequest"))
        assertNotNull(field(server, "cachedEndRequest"))
        assertNotAllZero(server.serviceKey, "serviceKey")
        val privateFields = listOf(
            "selfEphemeralPrivate",
            "selfEphemeralPublic",
            "peerEphemeralPublic",
            "peerChallenge",
            "myChallenge",
            "salt",
            "sessionKey",
        )
        val refs = privateFields.associateWith { bytesField(server, it) }
        for ((name, bytes) in refs) assertNotAllZero(bytes, "StsServer.$name")

        server.wipe()

        assertAllZero(server.serviceKey, "serviceKey")
        for ((name, bytes) in refs) assertAllZero(bytes, "StsServer.$name")
        assertNull(field(server, "cachedStartResponse"))
        assertNull(field(server, "cachedEndResponse"))
        assertNull(field(server, "cachedStartRequest"))
        assertNull(field(server, "cachedEndRequest"))
        assertEquals(
            HcError.PROTOCOL_STATE_ERROR,
            assertFailsWith<HcFailure> { server.startResponse(fixture.startRequest) }.error,
        )
        assertEquals(
            HcError.PROTOCOL_STATE_ERROR,
            assertFailsWith<HcFailure> { server.endResponse(fixture.endRequest) }.error,
        )
    }
}

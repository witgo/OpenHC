package io.github.gcbond.openhc.core.auth

import io.github.gcbond.openhc.core.auth.crypto.Ed25519Keys
import io.github.gcbond.openhc.core.auth.hichain.HiChainBuild
import io.github.gcbond.openhc.core.auth.hichain.PakeServer
import io.github.gcbond.openhc.core.auth.hichain.StsServer
import io.github.gcbond.openhc.core.auth.hichain.parseJsonObject
import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.common.toHex
import java.lang.reflect.Field
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 认证器状态检查、缓存结束应答与结束清理。 */
class AuthenticatorHardeningTest {

    private fun field(target: Any, name: String): Any? {
        val f: Field = target.javaClass.getDeclaredField(name)
        f.isAccessible = true
        return f.get(target)
    }

    private fun snapshot(actions: List<AccessoryAction>): List<String> = actions.map {
        when (it) {
            is AccessoryAction.Send -> "Send:${it.message}"
            is AccessoryAction.Progress -> "Progress:${it.result}"
            is AccessoryAction.Succeeded -> "Succeeded:${it.sessionKey.toHex()}"
            is AccessoryAction.Failed -> "Failed:${it.failure}"
        }
    }

    @Test
    fun exchangeRequestInInitReturnsStateError() {
        val car = KotlinAccessoryAuthenticator(carConfig(Synthetic.PIN), InMemoryTrustStore(), SequenceRandom("exchange-init"))
        val actions = car.onMessage("{\"message\":3,\"payload\":{\"exAuthInfo\":\"00\"}}")
        assertEquals(listOf(HiChainBuild.inform(HcError.STATE_ERROR.code)), actions.sent())
        assertEquals(HcError.STATE_ERROR, assertIsLocalFailure(actions))
        assertTrue(car.isFinished)
    }

    @Test
    fun finishedAuthenticatorRejectsPakeAndStsRequests() {
        val car = KotlinAccessoryAuthenticator(carConfig(Synthetic.PIN), InMemoryTrustStore(), SequenceRandom("finished-pake-sts"))
        assertFailsWith<MalformedMessageException> { car.onMessage("not json") }
        assertTrue(car.isFinished)
        assertEquals(emptyList(), car.onMessage(Vectors.phoneMessages("pair").first()))
        assertEquals(emptyList(), car.onMessage(Vectors.phoneMessages("sts").first()))
    }

    @Test
    fun repeatedPakeEndAfterBindReturnsCachedResponseWithoutRecompute() {
        val carRandom = SequenceRandom("car-repeat-end")
        val car = KotlinAccessoryAuthenticator(carConfig(Synthetic.PIN), InMemoryTrustStore(), carRandom)
        val phone = TestPhone(Synthetic.SERVICE, Synthetic.PHONE_ID, Synthetic.CAR_ID, Synthetic.PIN, SequenceRandom("phone-repeat-end"))
        val startActions = car.onMessage(phone.startPake())
        assertEquals(listOf(HcResult.KEY_AGREEMENT_PROCESSING), startActions.resultCodes())
        val endMessage = phone.onMessage(startActions.sent().single())
            ?: error("手机未生成 PAKE 结束请求")
        val first = car.onMessage(endMessage)
        assertEquals(listOf(HcResult.KEY_AGREEMENT_END), first.resultCodes())
        assertFalse(car.isFinished)
        assertEquals("OPERATION", field(car, "state")?.toString())
        val drawnAfterFirst = carRandom.drawn
        val firstReply = first.sent().single()

        val second = car.onMessage(endMessage)
        val secondReply = second.sent().single()
        assertSame(firstReply, secondReply, "重复 PAKE 结束请求应返回缓存应答且不重新计算")
        assertEquals(first.resultCodes(), second.resultCodes())
        assertEquals(drawnAfterFirst, carRandom.drawn)

        // 重复结束不应破坏后续身份交换。
        val exchange = phone.onMessage(firstReply) ?: error("手机未生成身份交换请求")
        val exchangeActions = car.onMessage(exchange)
        assertEquals(listOf(HcResult.END_SUCCESS), exchangeActions.resultCodes())
        assertTrue(car.isFinished)
    }

    @Test
    fun onParsedMessageBehavesLikeOnMessage() {
        val messages = listOf(
            Vectors.phoneMessages("pair").first(),
            "{\"message\":3,\"payload\":{\"exAuthInfo\":\"00\"}}",
        )
        for (message in messages) {
            val random1 = SequenceRandom("parsed-same")
            val a1 = KotlinAccessoryAuthenticator(carConfig(Synthetic.PIN), InMemoryTrustStore(), random1)
            val actions1 = a1.onMessage(message)
            val random2 = SequenceRandom("parsed-same")
            val a2 = KotlinAccessoryAuthenticator(carConfig(Synthetic.PIN), InMemoryTrustStore(), random2)
            val actions2 = a2.onParsedMessage(parseJsonObject(message, "测试消息"))
            assertEquals(snapshot(actions1), snapshot(actions2), message)
            assertEquals(a1.isFinished, a2.isFinished, message)
            assertEquals(random1.drawn, random2.drawn, message)
        }

        val missingMessage = "{\"payload\":{}}"
        val a3 = KotlinAccessoryAuthenticator(carConfig(Synthetic.PIN), InMemoryTrustStore(), SequenceRandom("missing-1"))
        assertFailsWith<MalformedMessageException> { a3.onMessage(missingMessage) }
        val a4 = KotlinAccessoryAuthenticator(carConfig(Synthetic.PIN), InMemoryTrustStore(), SequenceRandom("missing-2"))
        assertFailsWith<MalformedMessageException> {
            a4.onParsedMessage(parseJsonObject(missingMessage, "测试消息"))
        }
        assertTrue(a3.isFinished && a4.isFinished)
    }

    @Test
    fun finishZerosPinArray() {
        val car = KotlinAccessoryAuthenticator(carConfig(Synthetic.PIN), InMemoryTrustStore(), SequenceRandom("pin-wipe"))
        val pinField = field(car, "pin") as ByteArray
        assertContentEquals(Synthetic.PIN.toByteArray(Charsets.US_ASCII), pinField)
        assertFailsWith<MalformedMessageException> { car.onMessage("not json") }
        assertTrue(car.isFinished)
        assertTrue(pinField.all { it.toInt() == 0 }, "finish 应把 pin 数组清零")
    }

    @Test
    fun finishZerosSessionKeyAndSubprotocolSecrets() {
        val car = KotlinAccessoryAuthenticator(carConfig(Synthetic.PIN), InMemoryTrustStore(), SequenceRandom("session-wipe"))
        val phone = TestPhone(Synthetic.SERVICE, Synthetic.PHONE_ID, Synthetic.CAR_ID, Synthetic.PIN, SequenceRandom("session-wipe-phone"))
        val startActions = car.onMessage(phone.startPake())
        val endMessage = phone.onMessage(startActions.sent().single())
            ?: error("手机未生成 PAKE 结束请求")
        car.onMessage(endMessage)
        assertFalse(car.isFinished)

        val pake = field(car, "pake") as PakeServer
        val sessionKey = field(car, "sessionKey") as ByteArray
        val pin = field(car, "pin") as ByteArray
        assertTrue(sessionKey.any { it.toInt() != 0 }, "sessionKey 应为非全 0")
        assertTrue(pake.serviceKey.any { it.toInt() != 0 }, "serviceKey 应为非全 0")
        assertTrue(pin.any { it.toInt() != 0 }, "pin 应为非全 0")

        val inform = HiChainBuild.inform(1)
        val failActions = car.onMessage(inform)
        assertTrue(car.isFinished)
        assertEquals(1, failActions.resultCodes().single())

        assertTrue(sessionKey.all { it.toInt() == 0 }, "finish 应把 sessionKey 数组清零")
        assertNull(field(car, "sessionKey"))
        assertTrue(pin.all { it.toInt() == 0 }, "finish 应把 pin 数组清零")
        assertTrue(pake.serviceKey.all { it.toInt() == 0 }, "pake.wipe 应清零 serviceKey")
        assertTrue(pake.sessionKey.all { it.toInt() == 0 }, "pake.wipe 应清零 sessionKey")
        assertTrue(pake.selfChallenge.all { it.toInt() == 0 }, "pake.wipe 应清零 selfChallenge")
        assertTrue(pake.peerChallenge.all { it.toInt() == 0 }, "pake.wipe 应清零 peerChallenge")
    }

    private fun trustedStore(): InMemoryTrustStore {
        val serviceId = ServiceId.of(Synthetic.SERVICE)
        val identity = LocalIdentity(serviceId, Synthetic.CAR_ID.toByteArray(Charsets.US_ASCII), ByteArray(32) { 1 })
        val peer = TrustedPeer(serviceId, Synthetic.PHONE_ID.toByteArray(Charsets.US_ASCII), ByteArray(32) { 2 })
        return InMemoryTrustStore(TrustStoreSnapshot(listOf(identity), listOf(peer)))
    }

    @Test
    fun closeIsIdempotentAndClearsPakeObject() {
        val car = KotlinAccessoryAuthenticator(carConfig(Synthetic.PIN), InMemoryTrustStore(), SequenceRandom("close-pake"))
        assertFalse(car.isFinished)
        val pinField = field(car, "pin") as ByteArray
        assertTrue(pinField.any { it.toInt() != 0 }, "close 前 pin 应为非全 0")
        val phone = TestPhone(Synthetic.SERVICE, Synthetic.PHONE_ID, Synthetic.CAR_ID, Synthetic.PIN, SequenceRandom("close-pake-phone"))
        assertEquals(listOf(HcResult.KEY_AGREEMENT_PROCESSING), car.onMessage(phone.startPake()).resultCodes())
        val pake = field(car, "pake") as PakeServer
        assertTrue(pake.selfChallenge.any { it.toInt() != 0 }, "PAKE 建立后 selfChallenge 应为非全 0")

        car.close()
        assertTrue(car.isFinished)
        assertNull(field(car, "pake"))
        assertNull(field(car, "sts"))
        assertEquals(false, field(car, "pakeClientBuilt"))
        assertTrue(pinField.all { it.toInt() == 0 }, "close 应清零 pin")
        assertTrue(pake.selfChallenge.all { it.toInt() == 0 }, "close 应清零 pake.selfChallenge")
        assertTrue((field(pake, "salt") as ByteArray).all { it.toInt() == 0 }, "close 应清零 pake.salt")

        // 幂等：再次 close 不抛异常、状态保持终态，后续消息被忽略。
        car.close()
        assertTrue(car.isFinished)
        assertNull(field(car, "pake"))
        assertNull(field(car, "sts"))
        assertEquals(emptyList(), car.onMessage(phone.startPake()))
    }

    @Test
    fun closeClearsAndWipesStsObject() {
        val car = KotlinAccessoryAuthenticator(carConfig(pin = null), trustedStore(), SequenceRandom("close-sts"))
        assertTrue(car.peerTrusted)
        val phone = TestPhone(Synthetic.SERVICE, Synthetic.PHONE_ID, Synthetic.CAR_ID, null, SequenceRandom("close-sts-phone"))
        assertEquals(listOf(HcResult.KEY_AGREEMENT_PROCESSING), car.onMessage(phone.startSts()).resultCodes())
        val sts = field(car, "sts") as StsServer
        assertTrue((field(sts, "selfEphemeralPrivate") as ByteArray).any { it.toInt() != 0 }, "STS 建立后私钥应为非全 0")

        car.close()
        assertTrue(car.isFinished)
        assertNull(field(car, "sts"))
        assertTrue((field(sts, "selfEphemeralPrivate") as ByteArray).all { it.toInt() == 0 }, "close 应清零 sts.selfEphemeralPrivate")
        assertTrue((field(sts, "sessionKey") as ByteArray).all { it.toInt() == 0 }, "close 应清零 sts.sessionKey")
        assertEquals(emptyList(), car.onMessage(phone.startSts()))
    }

    @Test
    fun findPeerIsQueriedOnceAndStsReusesCachedKey() {
        val serviceId = ServiceId.of(Synthetic.SERVICE)
        val identity = LocalIdentity(serviceId, Synthetic.CAR_ID.toByteArray(Charsets.US_ASCII), ByteArray(32) { 1 })
        val phoneStore = TestPhone.Store()
        val phone = TestPhone(
            Synthetic.SERVICE,
            Synthetic.PHONE_ID,
            Synthetic.CAR_ID,
            null,
            SequenceRandom("once-phone"),
            phoneStore,
        )
        val peer = TrustedPeer(
            serviceId,
            Synthetic.PHONE_ID.toByteArray(Charsets.US_ASCII),
            Ed25519Keys.publicKey(phoneStore.seed!!),
        )
        val backing = InMemoryTrustStore(TrustStoreSnapshot(listOf(identity), listOf(peer)))
        phoneStore.carPublicKey = identity.publicKey
        var findPeerCalls = 0
        val store = object : TrustStore {
            override fun findLocalIdentity(id: ServiceId, authId: ByteArray) = backing.findLocalIdentity(id, authId)
            override fun findPeer(id: ServiceId, authId: ByteArray): TrustedPeer? {
                findPeerCalls++
                if (findPeerCalls > 1) throw IllegalStateException("不应再次查询信任库")
                return backing.findPeer(id, authId)
            }
            override fun commitPairing(identity: LocalIdentity, peer: TrustedPeer) = backing.commitPairing(identity, peer)
        }
        val car = KotlinAccessoryAuthenticator(carConfig(pin = null), store, SequenceRandom("once-car"))
        assertTrue(car.peerTrusted)
        assertEquals(1, findPeerCalls, "构造时只查一次信任库")

        val startActions = car.onMessage(phone.startSts())
        assertEquals(listOf(HcResult.KEY_AGREEMENT_PROCESSING), startActions.resultCodes())
        val endMessage = phone.onMessage(startActions.sent().single()) ?: error("手机未生成 STS 结束请求")
        val actions = car.onMessage(endMessage)

        val succeeded = actions.filterIsInstance<AccessoryAction.Succeeded>().single()
        assertEquals(16, succeeded.sessionKey.size)
        assertEquals(listOf(0), actions.resultCodes())
        assertTrue(car.isFinished)
        assertEquals(1, findPeerCalls, "STS 结束时复用构造时缓存的公钥，不再查询信任库")
        phone.onMessage(actions.sent().single())
        assertTrue(phone.succeeded)
        assertContentEquals(succeeded.sessionKey, phone.sessionKey)
    }

    @Test
    fun untrustedPeerIsQueriedOnceAndStsRejected() {
        val backing = InMemoryTrustStore()
        var findPeerCalls = 0
        val store = object : TrustStore {
            override fun findLocalIdentity(id: ServiceId, authId: ByteArray) = backing.findLocalIdentity(id, authId)
            override fun findPeer(id: ServiceId, authId: ByteArray): TrustedPeer? {
                findPeerCalls++
                return backing.findPeer(id, authId)
            }
            override fun commitPairing(identity: LocalIdentity, peer: TrustedPeer) = backing.commitPairing(identity, peer)
        }
        val car = KotlinAccessoryAuthenticator(carConfig(pin = null), store, SequenceRandom("untrusted-car"))
        assertFalse(car.peerTrusted)
        assertEquals(1, findPeerCalls)
        val phone = TestPhone(Synthetic.SERVICE, Synthetic.PHONE_ID, Synthetic.CAR_ID, null, SequenceRandom("untrusted-phone"))
        val actions = car.onMessage(phone.startSts())

        assertEquals(HcError.SERVICE_CONFIRM_ERROR, assertIsLocalFailure(actions))
        assertEquals(listOf(HiChainBuild.inform(HcError.SERVICE_CONFIRM_ERROR.code)), actions.sent())
        assertTrue(car.isFinished)
        assertEquals(1, findPeerCalls, "未信任被拒时也只查询一次信任库")
    }

    private fun assertIsLocalFailure(actions: List<AccessoryAction>): HcError =
        (actions.filterIsInstance<AccessoryAction.Failed>().single().failure as AuthFailure.Local).error
}

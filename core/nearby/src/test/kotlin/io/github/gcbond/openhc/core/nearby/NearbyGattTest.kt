package io.github.gcbond.openhc.core.nearby

import io.github.gcbond.openhc.core.nearby.NearbyGattResponder.Companion.STATUS_INSUFFICIENT_RESOURCES
import io.github.gcbond.openhc.core.nearby.NearbyGattResponder.Companion.STATUS_INVALID_ATTRIBUTE_LENGTH
import io.github.gcbond.openhc.core.nearby.NearbyGattResponder.Companion.STATUS_INVALID_OFFSET
import io.github.gcbond.openhc.core.nearby.NearbyGattResponder.Companion.STATUS_PREPARE_QUEUE_FULL
import io.github.gcbond.openhc.core.nearby.NearbyGattResponder.Companion.STATUS_READ_NOT_PERMITTED
import io.github.gcbond.openhc.core.nearby.NearbyGattResponder.Companion.STATUS_SUCCESS
import io.github.gcbond.openhc.core.nearby.NearbyGattResponder.Companion.STATUS_WRITE_NOT_PERMITTED
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** GATT 布局和回应规则。客户端地址是合成值。 */
class NearbyGattTest {

    private val phone = "02:00:00:00:00:01"
    private val other = "02:00:00:00:00:02"

    @Test
    fun layoutHasTwoServicesInAddOrder() {
        val services = NearbyGatt.SERVICES
        assertEquals(listOf("FE35", "046A"), services.map { NearbyGatt.short(it.uuid) })
        assertEquals(listOf("2A00", "2A01", "2A02", "2A03"), services[0].characteristics.map { NearbyGatt.short(it.uuid) })
        assertEquals(listOf("046C"), services[1].characteristics.map { NearbyGatt.short(it.uuid) })
        assertEquals(NearbySession.BLUETOOTH_SERVICE_UUID, NearbyGatt.SERVICE)
    }

    @Test
    fun characteristicPropertiesAndClientConfig() {
        val exchange = NearbyGatt.characteristic(NearbyGatt.EXCHANGE)!!
        assertEquals(0x0A, exchange.properties)
        assertTrue(exchange.readable && exchange.writable)
        assertFalse(exchange.hasClientConfig)

        val notification = NearbyGatt.characteristic(NearbyGatt.NOTIFICATION)!!
        assertEquals(0x30, notification.properties)
        assertContentEquals(byteArrayOf(1, 0), notification.clientConfig)

        val synergyReceive = NearbyGatt.characteristic(NearbyGatt.SYNERGY_RECEIVE)!!
        assertEquals(0x08, synergyReceive.properties)
        assertFalse(synergyReceive.readable)
        assertTrue(synergyReceive.writable)

        val synergyNotify = NearbyGatt.characteristic(NearbyGatt.SYNERGY_NOTIFY)!!
        assertEquals(0x30, synergyNotify.properties)
        assertContentEquals(byteArrayOf(0, 0), synergyNotify.clientConfig)

        val legacy = NearbyGatt.characteristic(NearbyGatt.LEGACY_EXCHANGE)!!
        assertEquals(0x0A, legacy.properties)
        assertNull(NearbyGatt.characteristic(NearbyGatt.CLIENT_CONFIG))
    }

    @Test
    fun sixteenBitUuidsExpandOnTheBluetoothBase() {
        assertEquals(UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb"), NearbyGatt.EXCHANGE)
        assertEquals(UUID.fromString("0000046c-0000-1000-8000-00805f9b34fb"), NearbyGatt.LEGACY_EXCHANGE)
        assertEquals("2902", NearbyGatt.short(NearbyGatt.CLIENT_CONFIG))
        val custom = UUID.fromString("12345678-0000-1000-8000-00805f9b34fb")
        assertEquals(custom.toString(), NearbyGatt.short(custom))
    }

    @Test
    fun legacyExchangeReadAnswersBusyWithLongReads() {
        val r = NearbyGattResponder()
        r.connected(phone)
        val first = r.readCharacteristic(phone, NearbyGatt.LEGACY_EXCHANGE, 0)
        assertEquals(STATUS_SUCCESS, first.status)
        assertEquals("busy", String(first.value!!, Charsets.US_ASCII))
        assertEquals("sy", String(r.readCharacteristic(phone, NearbyGatt.LEGACY_EXCHANGE, 2).value!!, Charsets.US_ASCII))
        assertEquals(0, r.readCharacteristic(phone, NearbyGatt.LEGACY_EXCHANGE, 4).value!!.size)
        assertEquals(STATUS_INVALID_OFFSET, r.readCharacteristic(phone, NearbyGatt.LEGACY_EXCHANGE, 5).status)
    }

    @Test
    fun otherReadsAreNotPermitted() {
        val r = NearbyGattResponder()
        for (uuid in listOf(NearbyGatt.EXCHANGE, NearbyGatt.NOTIFICATION, NearbyGatt.SYNERGY_NOTIFY)) {
            val reply = r.readCharacteristic(phone, uuid, 0)
            assertEquals(STATUS_READ_NOT_PERMITTED, reply.status)
            assertNull(reply.value)
        }
    }

    @Test
    fun plainWriteSucceedsAndIsHandedOver() {
        val r = NearbyGattResponder()
        val frame = byteArrayOf(0x7F, 0x00, 0x01, 0x02)
        val w = r.writeCharacteristic(phone, NearbyGatt.EXCHANGE, prepared = false, offset = 0, value = frame)
        assertEquals(STATUS_SUCCESS, w.reply.status)
        assertContentEquals(frame, w.reply.value)
        assertContentEquals(frame, w.received)
        assertEquals(NearbyGatt.EXCHANGE, w.characteristic)
        assertEquals(STATUS_INVALID_OFFSET, r.writeCharacteristic(phone, NearbyGatt.EXCHANGE, false, 1, frame).reply.status)
        val unknown = UUID.fromString("00001234-0000-1000-8000-00805f9b34fb")
        assertEquals(STATUS_WRITE_NOT_PERMITTED, r.writeCharacteristic(phone, unknown, false, 0, frame).reply.status)
    }

    @Test
    fun preparedWritesAreJoinedOnExecute() {
        val r = NearbyGattResponder()
        r.connected(phone)
        val a = r.writeCharacteristic(phone, NearbyGatt.EXCHANGE, prepared = true, offset = 0, value = byteArrayOf(1, 2, 3))
        assertEquals(STATUS_SUCCESS, a.reply.status)
        assertNull(a.received, "分段写执行前不算收到")
        r.writeCharacteristic(phone, NearbyGatt.EXCHANGE, prepared = true, offset = 3, value = byteArrayOf(4, 5))
        // 偏移对不上（不是接着写）回「偏移无效」，已攒的不受影响。
        assertEquals(STATUS_INVALID_OFFSET, r.writeCharacteristic(phone, NearbyGatt.EXCHANGE, true, 9, byteArrayOf(6)).reply.status)
        val done = r.executeWrite(phone, execute = true)
        assertEquals(STATUS_SUCCESS, done.reply.status)
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5), done.received)
        assertEquals(NearbyGatt.EXCHANGE, done.characteristic)
        // 执行过就清空。
        assertNull(r.executeWrite(phone, execute = true).received)
    }

    @Test
    fun cancelledOrOversizedPreparedWritesAreDropped() {
        val r = NearbyGattResponder(maxPreparedBytes = 4)
        assertEquals(0, r.rejectedPreparedWriteCount())
        assertEquals(0, r.rejectedConnectionCount())
        r.writeCharacteristic(phone, NearbyGatt.EXCHANGE, true, 0, byteArrayOf(1, 2))
        assertNull(r.executeWrite(phone, execute = false).received)
        r.writeCharacteristic(phone, NearbyGatt.EXCHANGE, true, 0, byteArrayOf(1, 2, 3))
        assertEquals(STATUS_PREPARE_QUEUE_FULL, r.writeCharacteristic(phone, NearbyGatt.EXCHANGE, true, 3, byteArrayOf(4, 5)).reply.status)
        assertEquals(1, r.rejectedPreparedWriteCount(), "分段写缓存超限拒绝要计数")
        assertEquals(0, r.rejectedConnectionCount(), "分段写拒绝不计入连接拒绝")
        assertNull(r.executeWrite(phone, execute = true).received, "超限后攒的丢掉")
    }

    @Test
    fun invalidPreparedWriteForAnotherCharacteristicKeepsPreviousState() {
        // 特征 B 以非 0 偏移请求：拒绝且不破坏特征 A 已准备的数据。
        val r1 = NearbyGattResponder(maxPreparedBytes = 4)
        assertEquals(STATUS_SUCCESS, r1.writeCharacteristic(phone, NearbyGatt.EXCHANGE, true, 0, byteArrayOf(1, 2, 3)).reply.status)
        val badOffset = r1.writeCharacteristic(phone, NearbyGatt.SYNERGY_RECEIVE, true, 5, byteArrayOf(9))
        assertEquals(STATUS_INVALID_OFFSET, badOffset.reply.status)
        assertNull(badOffset.received)
        assertEquals(0, r1.rejectedPreparedWriteCount(), "偏移无效不属于分段写拒绝计数")
        val done1 = r1.executeWrite(phone, execute = true)
        assertEquals(STATUS_SUCCESS, done1.reply.status)
        assertEquals(NearbyGatt.EXCHANGE, done1.characteristic)
        assertContentEquals(byteArrayOf(1, 2, 3), done1.received)
        assertNull(r1.executeWrite(phone, execute = true).received, "执行后已清空")

        // 特征 B 数据超过上限：拒绝且仍保留特征 A 的准备数据。
        val r2 = NearbyGattResponder(maxPreparedBytes = 4)
        assertEquals(STATUS_SUCCESS, r2.writeCharacteristic(phone, NearbyGatt.EXCHANGE, true, 0, byteArrayOf(4, 5)).reply.status)
        val tooLarge = r2.writeCharacteristic(phone, NearbyGatt.SYNERGY_RECEIVE, true, 0, byteArrayOf(1, 2, 3, 4, 5))
        assertEquals(STATUS_PREPARE_QUEUE_FULL, tooLarge.reply.status)
        assertEquals(1, r2.rejectedPreparedWriteCount(), "换特征且超限拒绝要计数")
        assertNull(tooLarge.received)
        val done2 = r2.executeWrite(phone, execute = true)
        assertEquals(NearbyGatt.EXCHANGE, done2.characteristic)
        assertContentEquals(byteArrayOf(4, 5), done2.received)

        // 特征 B 偏移 0 且不超限：替换掉特征 A 的旧状态。
        val r3 = NearbyGattResponder(maxPreparedBytes = 4)
        assertEquals(STATUS_SUCCESS, r3.writeCharacteristic(phone, NearbyGatt.EXCHANGE, true, 0, byteArrayOf(1, 2)).reply.status)
        val replace = r3.writeCharacteristic(phone, NearbyGatt.SYNERGY_RECEIVE, true, 0, byteArrayOf(7, 8, 9))
        assertEquals(STATUS_SUCCESS, replace.reply.status)
        assertEquals(0, r3.rejectedPreparedWriteCount(), "成功替换不计入分段写拒绝")
        assertContentEquals(byteArrayOf(7, 8, 9), replace.reply.value)
        assertNull(replace.received)
        val done3 = r3.executeWrite(phone, execute = true)
        assertEquals(NearbyGatt.SYNERGY_RECEIVE, done3.characteristic)
        assertContentEquals(byteArrayOf(7, 8, 9), done3.received)
    }

    @Test
    fun clientConfigIsPerClientWithLayoutDefaults() {
        val r = NearbyGattResponder()
        r.connected(phone)
        r.connected(other)
        assertTrue(r.notificationsEnabled(phone, NearbyGatt.NOTIFICATION), "2A01 默认开")
        assertFalse(r.notificationsEnabled(phone, NearbyGatt.SYNERGY_NOTIFY), "2A03 默认关")
        assertContentEquals(byteArrayOf(1, 0), r.readDescriptor(phone, NearbyGatt.NOTIFICATION, NearbyGatt.CLIENT_CONFIG, 0).value)

        assertEquals(STATUS_SUCCESS, r.writeDescriptor(phone, NearbyGatt.SYNERGY_NOTIFY, NearbyGatt.CLIENT_CONFIG, 0, byteArrayOf(1, 0)).status)
        assertTrue(r.notificationsEnabled(phone, NearbyGatt.SYNERGY_NOTIFY))
        assertFalse(r.notificationsEnabled(other, NearbyGatt.SYNERGY_NOTIFY), "另一个客户端不受影响")

        assertEquals(STATUS_INVALID_ATTRIBUTE_LENGTH, r.writeDescriptor(phone, NearbyGatt.NOTIFICATION, NearbyGatt.CLIENT_CONFIG, 0, byteArrayOf(1)).status)
        assertEquals(STATUS_INVALID_OFFSET, r.writeDescriptor(phone, NearbyGatt.NOTIFICATION, NearbyGatt.CLIENT_CONFIG, 1, byteArrayOf(0, 0)).status)
        assertEquals(STATUS_WRITE_NOT_PERMITTED, r.writeDescriptor(phone, NearbyGatt.EXCHANGE, NearbyGatt.CLIENT_CONFIG, 0, byteArrayOf(1, 0)).status)

        r.disconnected(phone)
        assertFalse(r.notificationsEnabled(phone, NearbyGatt.SYNERGY_NOTIFY), "断开后回到初值")
        assertEquals(1, r.connectedCount)
    }

    @Test
    fun describeTellsLengthAndWhetherItLooksLikeAFrame() {
        assertEquals("0 字节", NearbyGattResponder.describe(ByteArray(0)))
        assertTrue(NearbyGattResponder.describe(byteArrayOf(0x7F, 1, 2)).startsWith("3 字节，首字节 7F（像"))
        assertEquals("2 字节，首字节 01", NearbyGattResponder.describe(byteArrayOf(1, 2)))
    }

    @Test
    fun connectedReturnsBooleanAndEnforcesMaxClients() {
        val r = NearbyGattResponder(maxClients = 2)
        assertEquals(0, r.rejectedConnectionCount())
        assertEquals(0, r.rejectedPreparedWriteCount())
        assertTrue(r.connected(phone))
        assertTrue(r.connected(phone), "同一地址重连不占新名额")
        assertEquals(1, r.connectedCount)
        assertTrue(r.connected(other))
        val third = "02:00:00:00:00:03"
        assertFalse(r.connected(third), "满额后新地址被拒绝")
        assertEquals(2, r.connectedCount)
        assertEquals(1, r.rejectedConnectionCount(), "满额拒绝新地址要计数")
        assertFalse(r.connected(third), "再次尝试仍被拒绝")
        assertEquals(2, r.connectedCount)
        assertEquals(2, r.rejectedConnectionCount(), "同一新地址重复尝试仍计入拒绝")
        assertTrue(r.connected(phone), "已记录的地址重连仍成功")
        assertEquals(2, r.connectedCount)
        assertEquals(2, r.rejectedConnectionCount(), "已记录地址重连不增加拒绝计数")
        r.disconnected(phone)
        assertTrue(r.connected(third), "腾出名额后可接入")
        assertEquals(2, r.connectedCount)
        assertEquals(2, r.rejectedConnectionCount(), "断开后接入新地址不改变累计拒绝数")
        assertEquals(0, r.rejectedPreparedWriteCount())
    }

    @Test
    fun reconnectResetsPreparedAndClientConfigState() {
        val r = NearbyGattResponder()
        assertTrue(r.connected(phone))
        assertEquals(
            STATUS_SUCCESS,
            r.writeDescriptor(phone, NearbyGatt.SYNERGY_NOTIFY, NearbyGatt.CLIENT_CONFIG, 0, byteArrayOf(1, 0)).status,
        )
        assertTrue(r.notificationsEnabled(phone, NearbyGatt.SYNERGY_NOTIFY))
        assertEquals(STATUS_SUCCESS, r.writeCharacteristic(phone, NearbyGatt.EXCHANGE, true, 0, byteArrayOf(1, 2)).reply.status)

        assertTrue(r.connected(phone), "同一地址重连")
        assertEquals(1, r.connectedCount)
        assertFalse(r.notificationsEnabled(phone, NearbyGatt.SYNERGY_NOTIFY), "CCCD 应重置为初值")
        assertContentEquals(byteArrayOf(0, 0), r.readDescriptor(phone, NearbyGatt.SYNERGY_NOTIFY, NearbyGatt.CLIENT_CONFIG, 0).value)
        assertNull(r.executeWrite(phone, true).received, "分段写状态应重置")
    }

    /**
     * 拒绝计数是累计值：断开、重连、腾出名额后都不清零，正常成功的请求也不增加计数。
     */
    @Test
    fun rejectedCountsSurviveDisconnectAndReconnect() {
        val r = NearbyGattResponder(maxClients = 1, maxPreparedBytes = 4)
        assertTrue(r.connected(phone))
        assertFalse(r.connected(other))
        assertEquals(1, r.rejectedConnectionCount())
        assertEquals(0, r.rejectedPreparedWriteCount())

        // 同一地址重连重置状态，但不清累计拒绝计数。
        assertTrue(r.connected(phone))
        assertEquals(1, r.rejectedConnectionCount(), "重连不清理累计拒绝计数")
        assertEquals(STATUS_SUCCESS, r.writeCharacteristic(phone, NearbyGatt.EXCHANGE, true, 0, byteArrayOf(1, 2, 3)).reply.status)
        assertEquals(0, r.rejectedPreparedWriteCount())
        assertEquals(
            STATUS_PREPARE_QUEUE_FULL,
            r.writeCharacteristic(phone, NearbyGatt.EXCHANGE, true, 3, byteArrayOf(4, 5)).reply.status,
        )
        assertEquals(1, r.rejectedPreparedWriteCount())
        assertNull(r.executeWrite(phone, true).received, "超限后准备数据被清空")

        // 断开释放名额后新客户端可接入，两个累计计数都保留。
        r.disconnected(phone)
        assertTrue(r.connected(other), "断开后腾出名额")
        assertEquals(1, r.rejectedConnectionCount(), "断开不清理累计连接拒绝计数")
        assertEquals(1, r.rejectedPreparedWriteCount(), "断开不清理累计分段写拒绝计数")
        assertEquals(STATUS_SUCCESS, r.writeCharacteristic(other, NearbyGatt.SYNERGY_RECEIVE, true, 0, byteArrayOf(7)).reply.status)
        assertContentEquals(byteArrayOf(7), r.executeWrite(other, true).received)
        assertEquals(1, r.rejectedPreparedWriteCount(), "成功的分段写不增加拒绝计数")
    }

    @Test
    fun readsDoNotCreateClientState() {
        val r = NearbyGattResponder()
        assertEquals(STATUS_SUCCESS, r.readCharacteristic(phone, NearbyGatt.LEGACY_EXCHANGE, 0).status)
        assertEquals(STATUS_SUCCESS, r.readDescriptor(phone, NearbyGatt.NOTIFICATION, NearbyGatt.CLIENT_CONFIG, 0).status)
        assertEquals(0, r.connectedCount)
    }

    @Test
    fun fullClientTableRejectsNewPreparedAndDescriptorWrites() {
        val r = NearbyGattResponder(maxClients = 1)
        assertTrue(r.connected(phone))
        assertEquals(0, r.rejectedPreparedWriteCount())
        val prepared = r.writeCharacteristic(other, NearbyGatt.EXCHANGE, true, 0, byteArrayOf(1))
        assertEquals(STATUS_PREPARE_QUEUE_FULL, prepared.reply.status)
        assertEquals(1, r.rejectedPreparedWriteCount(), "客户端状态已满时分段写被拒绝要计数")
        assertNull(prepared.received)
        val descriptor = r.writeDescriptor(other, NearbyGatt.SYNERGY_NOTIFY, NearbyGatt.CLIENT_CONFIG, 0, byteArrayOf(1, 0))
        assertEquals(STATUS_INSUFFICIENT_RESOURCES, descriptor.status)
        assertEquals(1, r.rejectedPreparedWriteCount(), "描述符写被拒绝不属于分段写拒绝计数")
        assertEquals(0, r.rejectedConnectionCount(), "只有 connected 拒绝才计入连接拒绝")
        assertEquals(1, r.connectedCount)
        assertFalse(r.notificationsEnabled(other, NearbyGatt.SYNERGY_NOTIFY))
        assertNull(r.executeWrite(other, true).received)
        assertEquals(STATUS_SUCCESS, r.readCharacteristic(other, NearbyGatt.LEGACY_EXCHANGE, 0).status)
        assertEquals(1, r.connectedCount)

        // 已记录的客户端不受满额影响。
        assertEquals(STATUS_SUCCESS, r.writeCharacteristic(phone, NearbyGatt.EXCHANGE, true, 0, byteArrayOf(3)).reply.status)
        assertEquals(
            STATUS_SUCCESS,
            r.writeDescriptor(phone, NearbyGatt.SYNERGY_NOTIFY, NearbyGatt.CLIENT_CONFIG, 0, byteArrayOf(1, 0)).status,
        )
        assertTrue(r.notificationsEnabled(phone, NearbyGatt.SYNERGY_NOTIFY))
        assertEquals(1, r.connectedCount)
    }

    @Test
    fun constructorRejectsInvalidLimitsAndDefaultIsEight() {
        assertFailsWith<IllegalArgumentException> { NearbyGattResponder(maxClients = 0) }
        assertFailsWith<IllegalArgumentException> { NearbyGattResponder(maxClients = -1) }
        assertFailsWith<IllegalArgumentException> { NearbyGattResponder(maxPreparedBytes = -1) }
        assertEquals(8, NearbyGattResponder.DEFAULT_MAX_CLIENTS)
        assertEquals(0x11, NearbyGattResponder.STATUS_INSUFFICIENT_RESOURCES)

        val r = NearbyGattResponder()
        for (i in 0 until NearbyGattResponder.DEFAULT_MAX_CLIENTS) {
            assertTrue(r.connected("02:00:00:00:01:" + i.toString().padStart(2, '0')), "第 $i 个客户端")
        }
        assertEquals(NearbyGattResponder.DEFAULT_MAX_CLIENTS, r.connectedCount)
        assertFalse(r.connected("02:00:00:00:01:08"))
        assertEquals(NearbyGattResponder.DEFAULT_MAX_CLIENTS, r.connectedCount)
    }
}

package io.github.gcbond.openhc.wireless

import io.github.gcbond.openhc.connection.Phase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame

/** 无线状态流的持有者：控制器还没创建时界面也能读到空闲状态，控制器写入同一份状态。 */
class WirelessStateHolderTest {

    @Test
    fun startsIdleWithNoDecoderAndNoTouchResets() {
        val holder = WirelessStateHolder()
        assertEquals(WirelessUiState(), holder.state.value)
        assertEquals(WirelessPhase.IDLE, holder.state.value.phase)
        assertEquals(Phase.IDLE, holder.state.value.projection.phase)
        assertFalse(holder.state.value.active)
        assertNull(holder.state.value.qrCode)
        assertNull(holder.decoder.value)
        assertEquals(0, holder.touchResets.value)
    }

    @Test
    fun writesToTheSharedFlowsAreVisibleThroughThePublicState() {
        val holder = WirelessStateHolder()
        val next = WirelessReducer.reduce(WirelessUiState(), WirelessSignal.AttemptStarted(2))
        holder.mutableState.value = next
        assertSame(next, holder.state.value)
        assertEquals(WirelessPhase.PREPARING, holder.state.value.phase)
        assertEquals(2, holder.state.value.attempt)
        holder.mutableTouchResets.value = 3
        assertEquals(3, holder.touchResets.value)
        holder.mutableTouchResets.value = 4
        assertEquals(4, holder.touchResets.value, "触摸重置计数每次加一，界面能观察到")
    }

    @Test
    fun eachHolderKeepsItsOwnState() {
        val first = WirelessStateHolder()
        val second = WirelessStateHolder()
        first.mutableState.value = WirelessReducer.reduce(first.mutableState.value, WirelessSignal.Blocked(WirelessNotice.BluetoothOff))
        first.mutableTouchResets.value = 1
        assertEquals(WirelessNotice.BluetoothOff, first.state.value.notice)
        assertEquals(1, first.touchResets.value)
        assertEquals(WirelessUiState(), second.state.value, "另一个持有者仍是空闲状态")
        assertEquals(0, second.touchResets.value, "另一个持有者的触摸重置计数不受影响")
        assertNull(second.decoder.value)
    }
}

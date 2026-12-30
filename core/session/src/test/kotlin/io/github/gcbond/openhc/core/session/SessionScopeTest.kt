package io.github.gcbond.openhc.core.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 会话资源注册表：按 id 登记/查找、重复 id 拒绝、按 id 关闭（硬关与 gracefulClose 两种）、
 * 移除与全部移除、全部关闭按逆序、关闭后拒绝登记。
 */
class SessionScopeTest {

    /** 记录 close / gracefulClose 的调用顺序与方式。 */
    private class FakeResource(
        override val id: Int,
        private val calls: MutableList<String>,
    ) : SessionResource {
        override var isClosed = false
            private set

        override fun close() {
            isClosed = true
            calls += "close:$id"
        }

        override fun gracefulClose() {
            isClosed = true
            calls += "graceful:$id"
        }
    }

    private fun scopeWith(ids: List<Int>, calls: MutableList<String>): Pair<SessionScope, List<FakeResource>> {
        val scope = SessionScope()
        val resources = ids.map { FakeResource(it, calls) }
        resources.forEach { assertSame(it, scope.register(it)) }
        return scope to resources
    }

    @Test
    fun registerStoresResourceThatCanBeFoundByIdAndCounted() {
        val calls = ArrayList<String>()
        val scope = SessionScope()
        assertEquals(0, scope.activeCount)

        val resource = FakeResource(7, calls)
        assertSame(resource, scope.register(resource))
        assertEquals(1, scope.activeCount)
        assertSame(resource, scope.find(7))
        assertNull(scope.find(8))
        assertTrue(calls.isEmpty(), "登记本身不触发任何关闭")
    }

    @Test
    fun registerRejectsDuplicateIdAndKeepsTheFirstResource() {
        val calls = ArrayList<String>()
        val scope = SessionScope()
        val first = FakeResource(3, calls)
        assertSame(first, scope.register(first))
        val duplicate = FakeResource(3, calls)

        assertNull(scope.register(duplicate))
        assertEquals(1, scope.activeCount)
        assertSame(first, scope.find(3))
        assertTrue(calls.isEmpty(), "被拒绝的登记不关闭任何资源")
    }

    @Test
    fun closeRemovesResourceAndCallsCloseOrGracefulClose() {
        val calls = ArrayList<String>()
        val (scope, resources) = scopeWith(listOf(1, 2), calls)
        val first = resources[0]
        val second = resources[1]

        scope.close(1, graceful = false)
        assertEquals(listOf("close:1"), calls)
        assertTrue(first.isClosed)
        assertNull(scope.find(1))
        assertEquals(1, scope.activeCount)
        assertFalse(second.isClosed, "只关闭指定 id 的资源")

        scope.close(2, graceful = true)
        assertEquals(listOf("close:1", "graceful:2"), calls)
        assertTrue(second.isClosed)
        assertNull(scope.find(2))
        assertEquals(0, scope.activeCount)

        scope.close(99, graceful = false)
        assertEquals(listOf("close:1", "graceful:2"), calls, "关闭不存在的 id 无任何动作")
    }

    @Test
    fun removeReturnsResourceWithoutClosingIt() {
        val calls = ArrayList<String>()
        val (scope, resources) = scopeWith(listOf(4, 5), calls)
        val first = resources[0]

        assertSame(first, scope.remove(4))
        assertTrue(calls.isEmpty(), "移除不调用关闭")
        assertFalse(first.isClosed)
        assertNull(scope.find(4))
        assertEquals(1, scope.activeCount)
        assertSame(resources[1], scope.find(5))

        assertNull(scope.remove(4), "已移除的 id 再移除返回 null")
        assertNull(scope.remove(99))
        assertEquals(1, scope.activeCount)
    }

    @Test
    fun removeAllEmptiesTheScopeWithoutClosing() {
        val calls = ArrayList<String>()
        val (scope, resources) = scopeWith(listOf(1, 2, 3), calls)

        assertEquals(resources, scope.removeAll())
        assertTrue(calls.isEmpty(), "removeAll 不调用关闭")
        assertTrue(resources.none { it.isClosed })
        assertEquals(0, scope.activeCount)
        resources.forEach { assertNull(scope.find(it.id)) }
    }

    @Test
    fun closeAllGracefullyClosesInReverseRegistrationOrder() {
        val calls = ArrayList<String>()
        val (scope, resources) = scopeWith(listOf(1, 2, 3), calls)

        scope.closeAll(graceful = true)

        assertEquals(listOf("graceful:3", "graceful:2", "graceful:1"), calls)
        assertTrue(resources.all { it.isClosed })
        assertEquals(0, scope.activeCount)
        resources.forEach { assertNull(scope.find(it.id)) }
    }

    @Test
    fun closeAllHardClosesInReverseRegistrationOrder() {
        val calls = ArrayList<String>()
        val (scope, resources) = scopeWith(listOf(10, 20, 30), calls)

        scope.closeAll(graceful = false)

        assertEquals(listOf("close:30", "close:20", "close:10"), calls)
        assertTrue(resources.all { it.isClosed })
        assertEquals(0, scope.activeCount)
    }

    @Test
    fun registerIsRejectedAfterCloseAll() {
        val calls = ArrayList<String>()
        val scope = SessionScope()
        val existing = FakeResource(1, calls)
        assertSame(existing, scope.register(existing))

        scope.closeAll(graceful = false)
        assertEquals(listOf("close:1"), calls)

        val newResource = FakeResource(2, calls)
        assertNull(scope.register(newResource))
        assertNull(scope.register(FakeResource(1, calls)), "已关闭的 id 同样拒绝")
        assertEquals(0, scope.activeCount)
        assertNull(scope.find(2))
        assertFalse(newResource.isClosed)

        scope.closeAll(graceful = false)
        assertEquals(listOf("close:1"), calls, "重复 closeAll 不再调用任何关闭")
    }
}

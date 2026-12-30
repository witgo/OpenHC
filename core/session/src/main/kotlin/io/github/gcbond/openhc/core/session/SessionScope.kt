package io.github.gcbond.openhc.core.session

/**
 * 会话资源注册表：所有随会话创建的资源登记到这里，按 id 查找/关闭，收尾时统一关闭并移除。
 * 线程安全；关闭后不再接受新资源登记。
 */
class SessionScope : SessionResourceScope {
    private val lock = Any()
    private val resources = LinkedHashMap<Int, SessionResource>()
    private var closed = false

    override val activeCount: Int
        get() = synchronized(lock) { resources.size }

    override fun <T : SessionResource> register(resource: T): T? {
        synchronized(lock) {
            if (closed || resources.containsKey(resource.id)) return null
            resources[resource.id] = resource
        }
        return resource
    }

    override fun find(id: Int): SessionResource? = synchronized(lock) { resources[id] }

    /** 移除并返回资源，不调用它的关闭方法；找不到或已被另一个线程移除时返回 null。 */
    fun remove(id: Int): SessionResource? = synchronized(lock) { resources.remove(id) }

    override fun close(id: Int, graceful: Boolean) {
        val resource = synchronized(lock) { resources.remove(id) } ?: return
        if (graceful) resource.gracefulClose() else resource.close()
    }

    /** 取出全部资源并清空表；由调用方决定关闭方式（例如先硬关活跃资源、稍后关排空中的连接）。 */
    fun removeAll(): List<SessionResource> = synchronized(lock) {
        val all = resources.values.toList()
        resources.clear()
        all
    }

    override fun closeAll(graceful: Boolean) {
        val all = synchronized(lock) {
            closed = true
            resources.values.toList().also { resources.clear() }
        }
        for (resource in all.asReversed()) {
            if (graceful) resource.gracefulClose() else resource.close()
        }
    }
}

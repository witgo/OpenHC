package io.github.gcbond.openhc.wifi

import android.content.Context
import io.github.gcbond.openhc.AdbRuntimeConfig
import io.github.gcbond.openhc.adb.LocalAdb
import io.github.gcbond.openhc.adb.LocalAdbResult
import io.github.gcbond.openhc.core.common.adb.AdbClient
import io.github.gcbond.openhc.platform.log.Log
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 经车机本机的网络 ADB（127.0.0.1:5555，只连本机）以 shell 身份跑 [helper] 这个小程序。钥匙、认证和授权轮询
 * 由 [LocalAdb] 统一处理；这里只负责把 [AdbHelper] 的命令和结果接上。
 *
 * 请求授权（[run] 的 ask 为真）：先连一次、把公钥发过去让车机弹框，这条连接留着；然后按配置的轮询间隔另开一条连接、
 * 只用签名试，通过了就在新连接上跑。有的车机点了允许之后原来那条连接一直不放行，要重新连才认（2026-11 实车）；
 * 后台使用本来就要钥匙已经存下（一律允许），所以只看新连接认不认就够了。
 */
internal class LocalAdbRunner(
    context: Context,
    private val helper: AdbHelper,
    private val tag: String,
    private val tuning: AdbRuntimeConfig = AdbRuntimeConfig(),
) : AdbHelperRunner {
    private val app = context.applicationContext
    private val adb = LocalAdb(app, tuning, tag)

    override fun run(command: String, ask: Boolean): AdbSwitchResult {
        val shell: (AdbClient) -> AdbSwitchResult = { client ->
            helper.parse(client.shell(helper.line(app.applicationInfo.sourceDir, command)))
        }
        val result = if (ask) {
            adb.ask(shell, onPrompt = { Log.i(tag, "已请求车机授权，等车主点「允许」") }, promptWaitMs = tuning.offerWaitMs)
        } else {
            adb.once(shell)
        }
        return when (result) {
            is LocalAdbResult.Ready -> result.value
            LocalAdbResult.AdbOff -> AdbSwitchResult.ADB_OFF
            LocalAdbResult.NotApproved -> AdbSwitchResult.NOT_APPROVED
            LocalAdbResult.TlsOnly -> AdbSwitchResult.TLS_ONLY
            is LocalAdbResult.Failed -> AdbSwitchResult.FAILED
        }
    }
}

/** 单个后台线程（守护线程）。 */
internal class ExecutorWorker(private val name: String) : AdbWorker {
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, name).apply {
            isDaemon = true
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { t, e ->
                Log.e(name, "后台线程 ${t.name} 意外退出", e)
            }
        }
    }

    override fun execute(task: () -> Unit) {
        executor.execute(guard(task))
    }

    override fun schedule(delayMillis: Long, task: () -> Unit): () -> Unit {
        val future = executor.schedule(guard(task), delayMillis, TimeUnit.MILLISECONDS)
        return { future.cancel(false) }
    }

    private fun guard(task: () -> Unit) = Runnable {
        try {
            task()
        } catch (e: RuntimeException) {
            Log.e(name, "车机 ADB 后台任务出错", e)
        }
    }
}

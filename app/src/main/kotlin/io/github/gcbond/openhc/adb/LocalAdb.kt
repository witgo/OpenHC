package io.github.gcbond.openhc.adb

import android.content.Context
import io.github.gcbond.openhc.AdbRuntimeConfig
import io.github.gcbond.openhc.core.common.adb.AdbAuth
import io.github.gcbond.openhc.core.common.adb.AdbClient
import io.github.gcbond.openhc.platform.log.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/** 本机网络 ADB 一次操作的结果；[Ready] 带着已经跑完的命令结果。 */
internal sealed interface LocalAdbResult<out T> {
    data class Ready<T>(val value: T) : LocalAdbResult<T>
    data class Failed(val detail: String? = null) : LocalAdbResult<Nothing>
    data object AdbOff : LocalAdbResult<Nothing>
    data object NotApproved : LocalAdbResult<Nothing>
    data object TlsOnly : LocalAdbResult<Nothing>
}

/** 本应用几个 ADB 功能共用的一把钥匙，存在不参与备份的应用私有目录。 */
internal object AdbKeys {
    private const val KEY_DIR = "adb"
    const val KEY_COMMENT = "OpenHC"
    private val lock = Any()

    /** 没有就生成一把；几个功能的后台线程可能同时来读，加锁免得各生成一把。 */
    fun load(app: Context): KeyPair = synchronized(lock) {
        val dir = File(app.noBackupFilesDir, KEY_DIR)
        val private = File(dir, "key")
        val public = File(dir, "key.pub")
        val factory = KeyFactory.getInstance("RSA")
        if (private.isFile && public.isFile) {
            return KeyPair(
                factory.generatePublic(X509EncodedKeySpec(public.readBytes())),
                factory.generatePrivate(PKCS8EncodedKeySpec(private.readBytes())),
            )
        }
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("建不了钥匙目录")
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(AdbAuth.KEY_BITS) }.generateKeyPair()
        private.writeBytes(pair.private.encoded)
        public.writeBytes(pair.public.encoded)
        Log.i("OpenHC-Adb", "生成了本应用的 ADB 钥匙")
        pair
    }
}

/**
 * 经车机本机网络 ADB（127.0.0.1:5555，只连本机）跑命令。连接、认证、请求授权和等车主点「允许」的流程都在这里，
 * 随速音量和 Wi-Fi 辅助开关共用，免得两处各改一套超时或授权轮询。
 */
internal class LocalAdb(
    context: Context,
    private val tuning: AdbRuntimeConfig,
    private val tag: String,
) {
    private val app = context.applicationContext ?: context

    /** 不请求授权：开一条连接跑一次 [command]。 */
    fun <T> once(command: (AdbClient) -> T): LocalAdbResult<T> {
        val keys = loadKeys() ?: return LocalAdbResult.Failed("ADB 钥匙不可用")
        return once(keys, command)
    }

    /**
     * 请求授权：先在这条连接上发公钥让车机弹框（[promptWaitMs] 内没直接放行就算未授权），
     * 再按 [AdbRuntimeConfig.approvalPollMs] 另开连接轮询，直到放行或 [AdbRuntimeConfig.approvalTimeoutMs]。
     * 原来的请求连接留到结束再关；[onPrompt] 只在确实进入等待时调一次。
     */
    fun <T> ask(
        command: (AdbClient) -> T,
        onPrompt: () -> Unit,
        promptWaitMs: Int = tuning.handshakeTimeoutMs,
    ): LocalAdbResult<T> {
        val keys = loadKeys() ?: return LocalAdbResult.Failed("ADB 钥匙不可用")
        val prompt = open() ?: return LocalAdbResult.AdbOff
        try {
            val first = runOn(prompt, keys, mayAsk = true, handshakeMillis = promptWaitMs, command)
            if (first !is LocalAdbResult.NotApproved) return first
            onPrompt()
            val deadline = System.currentTimeMillis() + tuning.approvalTimeoutMs
            while (System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(tuning.approvalPollMs)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return LocalAdbResult.Failed("等待授权被中断")
                }
                val result = once(keys, command)
                if (result !is LocalAdbResult.NotApproved) return result
            }
            return LocalAdbResult.NotApproved
        } finally {
            prompt.close()
        }
    }

    private fun <T> once(keys: KeyPair, command: (AdbClient) -> T): LocalAdbResult<T> {
        val socket = open() ?: return LocalAdbResult.AdbOff
        return socket.use { runOn(it, keys, mayAsk = false, handshakeMillis = tuning.handshakeTimeoutMs, command) }
    }

    private fun open(): Socket? {
        val socket = Socket()
        return try {
            socket.connect(
                InetSocketAddress(InetAddress.getByName(tuning.host), tuning.port),
                tuning.connectTimeoutMs,
            )
            socket
        } catch (e: IOException) {
            socket.close()
            null
        } catch (e: RuntimeException) {
            socket.close()
            null
        }
    }

    /** 在连好的 [socket] 上握手认证、跑 [command]；不关 [socket]。 */
    private fun <T> runOn(
        socket: Socket,
        keys: KeyPair,
        mayAsk: Boolean,
        handshakeMillis: Int,
        command: (AdbClient) -> T,
    ): LocalAdbResult<T> = try {
        socket.tcpNoDelay = true
        socket.soTimeout = handshakeMillis
        val client = AdbClient(BufferedInputStream(socket.getInputStream()), socket.getOutputStream(), keys, AdbKeys.KEY_COMMENT)
        when (client.connect(mayAsk)) {
            AdbClient.Access.READY -> {
                socket.soTimeout = tuning.commandTimeoutMs
                LocalAdbResult.Ready(command(client))
            }
            AdbClient.Access.NOT_APPROVED -> LocalAdbResult.NotApproved
            AdbClient.Access.TLS_ONLY -> LocalAdbResult.TlsOnly
            AdbClient.Access.FAILED -> LocalAdbResult.Failed()
        }
    } catch (e: IOException) {
        Log.w(tag, "车机 ADB 跑命令出错：${e.javaClass.simpleName}")
        LocalAdbResult.Failed(e.javaClass.simpleName)
    } catch (e: RuntimeException) {
        Log.w(tag, "车机 ADB 跑命令出错：${e.javaClass.simpleName}")
        LocalAdbResult.Failed(e.javaClass.simpleName)
    }

    private fun loadKeys(): KeyPair? = try {
        AdbKeys.load(app)
    } catch (e: GeneralSecurityException) {
        Log.w(tag, "ADB 钥匙读不了：${e.javaClass.simpleName}")
        null
    } catch (e: IOException) {
        Log.w(tag, "ADB 钥匙读不了：${e.javaClass.simpleName}")
        null
    } catch (e: RuntimeException) {
        Log.w(tag, "ADB 钥匙读不了：${e.javaClass.simpleName}")
        null
    }
}

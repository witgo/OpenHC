package io.github.gcbond.openhc.diagnostics

import android.content.Context
import android.os.Build
import android.os.Process
import io.github.gcbond.openhc.platform.log.Log
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.ArrayList
import java.util.Date
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 把本应用自己的日志一直记进私有目录（「导出诊断日志」用）。车机的日志缓冲常常只有 256 KB、全车共用，
 * 事后再读早就被冲掉了，所以要边跑边记。
 *
 * - OpenHC 自己的日志（走 [Log]）在打的时候就交过来，由写文件线程直接写进 [CURRENT]，不经过 `logcat`：
 *   有的车机系统不让应用读到自己的日志，有的读一阵就断。打日志的线程只把行放进队列，不碰文件；
 *   队列满了（写文件跟不上）就丢，丢了多少行会记一笔。
 * - 另起一个 `logcat` 子进程，补记系统在本进程里打的日志（蓝牙套接字、崩溃堆栈、权限拒绝等）：
 *   普通应用本来就只读得到自己的日志，安卓 7.0 起再按本进程号过滤一遍；OpenHC 自己的标签已经直接记了，跳过
 *   （[DiagnosticsReport.writtenDirectly]）。`logcat` 子进程意外退出时隔几秒重启，最多 [MAX_RESTARTS] 次。
 * - 文件满 [MAX_FILE_BYTES] 就换成 [PREVIOUS]（旧的删掉），最多两份。
 * - 启动时把系统崩溃缓冲里本应用的记录（上次崩溃的堆栈）存进 [CRASH]。
 *
 * 线程：两个后台线程（写文件、读 `logcat`）；[flush] 和读文件的方法可在任意线程调。目录和文件由后台线程首次写入时创建，
 * 不在主线程做 I/O；`logcat` 读到的系统日志排在独立配额的系统队列，应用自己的日志和错误级日志各有队列，
 * 由写文件线程统一按批写、每批 flush 一次；系统日志刷屏不会把应用自己的日志挤掉。
 * 锁的顺序：先 [fileLock] 再 [queueLock]；打日志的线程只拿 [queueLock]。所有排队的行（含诊断记录自己的标记行）
 * 都在持有 [fileLock] 时整批取出写掉。
 */
internal object LogRecorder {
    private const val TAG = "OpenHC-Diag"
    const val DIR = "diagnostics"
    const val CURRENT = "log.txt"
    const val PREVIOUS = "log.1.txt"
    const val CRASH = "crash.txt"
    const val MAX_FILE_BYTES = 2L * 1024 * 1024
    private const val MAX_CRASH_BYTES = 256 * 1024
    private const val MAX_RESTARTS = 20
    private const val RESTART_DELAY_MS = 5_000L

    /** 还没写进文件的自己的日志最多攒这么多行。 */
    private const val MAX_OWN_QUEUED_LINES = 2_000

    /** 系统 logcat 单独配额，避免刷屏挤掉应用自己的日志。 */
    private const val MAX_SYSTEM_QUEUED_LINES = 1_000

    /** 错误级日志单独配额，普通队列满时仍尽量保留关键错误。 */
    private const val MAX_CRITICAL_QUEUED_LINES = 200

    private const val PRIORITY_ERROR = 6

    private val fileLock = Any()
    private val queueLock = ReentrantLock()
    private val queueNotEmpty = queueLock.newCondition()

    @Volatile
    private var dir: File? = null

    // 以下由 fileLock 保护。
    private var writer: BufferedWriter? = null
    private var written = 0L

    // 以下由 queueLock 保护。
    private var queuedOwn = ArrayList<String>()
    private var queuedSystem = ArrayList<String>()
    private var queuedCritical = ArrayList<String>()
    private var droppedOwn = 0
    private var droppedSystem = 0
    private var droppedCritical = 0

    /** 写盘/刷盘/滚动失败的累计次数，供导出摘要显示日志可能不完整。 */
    private val writeFailures = java.util.concurrent.atomic.AtomicLong()

    /** 队列满/来不及写而丢弃的总行数（不区分来源，供导出摘要显示）。 */
    private val droppedLines = java.util.concurrent.atomic.AtomicLong()

    private val pid = Process.myPid()

    /** 开始记（应用启动时调一次；再调不做什么）。目录建和开文件放到写文件线程，不在主线程做 I/O。 */
    fun start(context: Context) {
        synchronized(fileLock) {
            if (dir != null) return
            dir = File(context.filesDir, DIR)
        }
        // 先接上自己的日志，之后打的每一行都不再依赖 logcat。
        Log.sink = Log.Sink { priority, tag, message, error -> enqueue(priority, tag, message, error) }
        mark("进程 $pid 开始记录")
        Thread({ writerLoop() }, "OpenHC-LogWriter").apply {
            isDaemon = true
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { t, e ->
                Log.e(TAG, "后台线程 ${t.name} 意外退出", e)
            }
        }.start()
        Thread({ logcatLoop() }, "OpenHC-LogRecorder").apply {
            isDaemon = true
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { t, e ->
                Log.e(TAG, "后台线程 ${t.name} 意外退出", e)
            }
        }.start()
    }

    /** 现有的日志文件，旧的在前。 */
    fun logFiles(): List<File> {
        val d = dir ?: return emptyList()
        return listOf(File(d, PREVIOUS), File(d, CURRENT)).filter { it.isFile }
    }

    /** 上次启动时读到的崩溃记录文件（没有就 null）。 */
    fun crashFile(): File? = dir?.let { File(it, CRASH) }?.takeIf { it.isFile && it.length() > 0 }

    /** 把队列里和缓冲里还没写进文件的行写进去（导出前调）。 */
    fun flush() {
        synchronized(fileLock) {
            ensureOpen()
            writeQueued()
            flushQuietly()
        }
    }

    /** 在打日志的线程上调：只排队，不碰文件。 */
    private fun enqueue(priority: Int, tag: String, message: String, error: Throwable?) {
        val stack = error?.stackTraceToString()
        val lines = DiagnosticsReport.ownLines(now(), pid, Process.myTid(), priority, tag, message, stack)
        enqueueOwn(lines, critical = priority >= PRIORITY_ERROR)
    }

    private fun enqueueOwn(lines: List<String>, critical: Boolean = false) {
        queueLock.withLock {
            if (critical) {
                if (queuedCritical.size + lines.size > MAX_CRITICAL_QUEUED_LINES) {
                    droppedCritical += lines.size
                    droppedLines.addAndGet(lines.size.toLong())
                } else {
                    queuedCritical.addAll(lines)
                }
            } else if (queuedOwn.size + lines.size > MAX_OWN_QUEUED_LINES) {
                droppedOwn += lines.size
                droppedLines.addAndGet(lines.size.toLong())
            } else {
                queuedOwn.addAll(lines)
            }
            queueNotEmpty.signal()
        }
    }

    /** 读 logcat 的线程把系统日志排进独立配额的队列，由写文件线程统一写、按批 flush。 */
    private fun enqueueRaw(line: String) {
        queueLock.withLock {
            if (queuedSystem.size + 1 > MAX_SYSTEM_QUEUED_LINES) {
                droppedSystem++
                droppedLines.incrementAndGet()
            } else {
                queuedSystem.add(line)
            }
            queueNotEmpty.signal()
        }
    }

    /** 已经发生的日志写盘/刷盘/滚动失败次数（导出摘要用）。 */
    fun writeFailures(): Long = writeFailures.get()

    /** 队列满/来不及写而丢弃的总行数（导出摘要用）。 */
    fun droppedLines(): Long = droppedLines.get()

    /** 写文件线程：首次先开目录和文件（不在主线程做 I/O），之后有新行就写，写完一批 flush 一次。 */
    private fun writerLoop() {
        synchronized(fileLock) { ensureOpen() }
        while (true) {
            try {
                queueLock.withLock {
                    while (queuesEmptyLocked() && droppedTotalLocked() == 0) queueNotEmpty.await()
                }
            } catch (e: InterruptedException) {
                return
            }
            try {
                synchronized(fileLock) {
                    ensureOpen()
                    writeQueued()
                    flushQuietly()
                }
            } catch (e: RuntimeException) {
                // 写文件线程不能因为意外异常静默退出，否则之后所有日志都写不进诊断文件。
                writeFailures.incrementAndGet()
                try {
                    Thread.sleep(100)
                } catch (ie: InterruptedException) {
                    return
                }
            }
        }
    }

    private fun queuesEmptyLocked(): Boolean =
        queuedOwn.isEmpty() && queuedSystem.isEmpty() && queuedCritical.isEmpty()

    private fun droppedTotalLocked(): Int = droppedOwn + droppedSystem + droppedCritical

    /** 调用时持有 [fileLock]：把各队列的行整批取出来写掉，关键错误优先。 */
    private fun writeQueued() {
        val own: List<String>
        val system: List<String>
        val critical: List<String>
        val lostOwn: Int
        val lostSystem: Int
        val lostCritical: Int
        queueLock.withLock {
            own = queuedOwn
            queuedOwn = ArrayList()
            system = queuedSystem
            queuedSystem = ArrayList()
            critical = queuedCritical
            queuedCritical = ArrayList()
            lostOwn = droppedOwn
            droppedOwn = 0
            lostSystem = droppedSystem
            droppedSystem = 0
            lostCritical = droppedCritical
            droppedCritical = 0
        }
        if (lostOwn > 0 || lostSystem > 0 || lostCritical > 0) {
            writeLine(markLine("写文件跟不上，丢了自己的 $lostOwn 行、系统日志 $lostSystem 行，其中关键错误 $lostCritical 行"))
        }
        for (line in critical) writeLine(line)
        for (line in own) writeLine(line)
        for (line in system) writeLine(line)
    }

    private fun logcatLoop() {
        synchronized(fileLock) { ensureOpen() }
        saveCrashBuffer()
        var restarts = 0
        while (true) {
            val why = try {
                pump(tailOnly = restarts > 0)
            } catch (e: RuntimeException) {
                "处理出错：${e.javaClass.simpleName}"
            }
            if (restarts >= MAX_RESTARTS) {
                mark("读系统日志的 logcat 退出了（$why），已经重启 $MAX_RESTARTS 次，不再读（OpenHC 自己的日志照记）")
                return
            }
            restarts++
            mark("读系统日志的 logcat 退出了（$why），${RESTART_DELAY_MS / 1000} 秒后重启（OpenHC 自己的日志照记）")
            try {
                Thread.sleep(RESTART_DELAY_MS)
            } catch (e: InterruptedException) {
                return
            }
        }
    }

    /** 跑一个 `logcat` 直到它退出，返回退出原因。[tailOnly]：重启时只接着记新日志，不把缓冲里的旧行再记一遍。 */
    private fun pump(tailOnly: Boolean): String {
        val command = mutableListOf("logcat", "-v", "threadtime")
        if (tailOnly) command += listOf("-T", "1")
        val ownPid = pid.toString()
        // 安卓 7.0 起 logcat 自己按进程号过滤；更早的系统逐行看进程号（[DiagnosticsReport.fromProcess]）。
        val filterLines = Build.VERSION.SDK_INT < Build.VERSION_CODES.N
        if (!filterLines) command += "--pid=$ownPid"
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (e: IOException) {
            Log.w(TAG, "起不来 logcat，系统日志不记：${e.message}")
            return "起不来：${e.message}"
        }
        try {
            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (filterLines && !DiagnosticsReport.fromProcess(line, ownPid)) continue
                    if (DiagnosticsReport.writtenDirectly(line)) continue
                    // 交给统一的写文件线程：不在 logcat 线程里逐行拿文件锁并 flush。
                    enqueueRaw(line)
                }
            }
        } catch (e: IOException) {
            return "读失败：${e.message}"
        } catch (e: RuntimeException) {
            return "处理出错：${e.javaClass.simpleName}"
        } finally {
            process.destroy()
        }
        return "输出结束"
    }

    /** 诊断记录自己的标记行，和自己的日志一起排队。 */
    private fun mark(text: String) = enqueueOwn(listOf(markLine(text)))

    private fun markLine(text: String): String = "===== ${now()} OpenHC 诊断记录：$text ====="

    /** 每条日志都要格式化时间：按线程复用格式化器和日期对象，不每行新建。 */
    private val timeFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }
    private val timeDate = object : ThreadLocal<Date>() {
        override fun initialValue(): Date = Date()
    }

    private fun now(): String {
        val date = timeDate.get()!!
        date.time = System.currentTimeMillis()
        return timeFormat.get()!!.format(date)
    }

    /** 调用时持有 [fileLock]。 */
    private fun flushQuietly() {
        try {
            writer?.flush()
        } catch (e: IOException) {
            writeFailures.incrementAndGet()
        }
    }

    /** 调用时持有 [fileLock]。不逐行 flush：由调用方按批 flush（写文件线程每批一次，导出前一次）。 */
    private fun writeLine(line: String) {
        val w = writer ?: return
        try {
            w.write(line)
            w.write("\n")
            written += DiagnosticsReport.utf8Length(line) + 1L
            if (written >= MAX_FILE_BYTES) rotate()
        } catch (e: IOException) {
            writeFailures.incrementAndGet()
            // 文件可能已经坏掉：丢掉 writer，下一批重新打开，不让后面所有日志都写不进去。
            try {
                w.close()
            } catch (_: IOException) {
                // 关不掉也没关系。
            }
            if (writer === w) writer = null
        }
    }

    /** 调用时持有 [fileLock]：后台线程首次用目录和文件时创建（不在主线程做 I/O）。 */
    private fun ensureOpen() {
        val d = dir ?: return
        if (!d.isDirectory) d.mkdirs()
        if (writer == null) openWriter()
    }

    /** 调用时持有 [fileLock]。 */
    private fun openWriter() {
        val d = dir ?: return
        val file = File(d, CURRENT)
        written = if (file.isFile) file.length() else 0L
        if (written >= MAX_FILE_BYTES) return rotate()
        writer = try {
            BufferedWriter(OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8))
        } catch (e: IOException) {
            Log.w(TAG, "打不开诊断日志文件：${e.message}")
            null
        }
    }

    /** 调用时持有 [fileLock]。滚动失败时保留当前日志继续追加，绝不截断丢失。 */
    private fun rotate() {
        val d = dir ?: return
        try {
            writer?.close()
        } catch (e: IOException) {
            writeFailures.incrementAndGet()
        }
        writer = null
        val previous = File(d, PREVIOUS)
        val current = File(d, CURRENT)
        val removed = try {
            !previous.exists() || previous.delete()
        } catch (e: SecurityException) {
            false
        }
        val renamed = removed && try {
            current.renameTo(previous)
        } catch (e: SecurityException) {
            false
        }
        if (!renamed) {
            writeFailures.incrementAndGet()
            // 旧文件删不掉或改名失败：继续追加当前文件，再攒满一个上限再试，不截断已有日志。
            writer = try {
                BufferedWriter(OutputStreamWriter(FileOutputStream(current, true), Charsets.UTF_8))
            } catch (e: IOException) {
                writeFailures.incrementAndGet()
                null
            }
            written = 0L
            return
        }
        written = 0L
        writer = try {
            BufferedWriter(OutputStreamWriter(FileOutputStream(current, false), Charsets.UTF_8))
        } catch (e: IOException) {
            writeFailures.incrementAndGet()
            null
        }
    }

    /** 系统崩溃缓冲里本应用的记录（普通应用只读得到自己的）存进 [CRASH]，按 UTF-8 字节数限制上限。 */
    private fun saveCrashBuffer() {
        val d = dir ?: return
        val out = StringBuilder()
        try {
            val process = ProcessBuilder("logcat", "-d", "-b", "crash", "-v", "threadtime").redirectErrorStream(true).start()
            try {
                BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                    var bytes = 0
                    while (bytes < MAX_CRASH_BYTES) {
                        val line = reader.readLine() ?: break
                        val add = DiagnosticsReport.utf8Length(line) + 1
                        if (bytes + add > MAX_CRASH_BYTES) break
                        out.append(line).append('\n')
                        bytes += add
                    }
                }
            } finally {
                process.destroy()
            }
        } catch (e: IOException) {
            return
        } catch (e: RuntimeException) {
            return
        }
        val text = out.toString().trim()
        val file = File(d, CRASH)
        if (text.isEmpty() || text.startsWith("logcat:")) {
            file.delete()
            return
        }
        try {
            val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            file.writeText("（$time 应用启动时读到的系统崩溃记录）\n$text\n", Charsets.UTF_8)
        } catch (e: IOException) {
            // 存不下就算了。
        }
    }
}

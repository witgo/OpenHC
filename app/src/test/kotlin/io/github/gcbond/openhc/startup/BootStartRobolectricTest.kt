package io.github.gcbond.openhc.startup

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 开机广播接线的 Robolectric 验证：开机记录的同步落盘、重复开机广播的单飞保护与看门狗结束后的复位。
 * 应用用普通 Application，避免拉起 OpenHcApp 的后台线程/服务副作用。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BootStartRobolectricTest {

    private lateinit var context: Application

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        activeFlag().set(false)
    }

    @After
    fun tearDown() {
        shadowOf(Looper.getMainLooper()).idle()
        activeFlag().set(false)
        context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun saveRecordCommitsSynchronously() {
        val recording = RecordingContext(context)
        val record = BootRecord(
            atMillis = 1_700_000_000_000L,
            sinceBootMillis = 1_234L,
            outcome = BootOutcome.PENDING,
            installStamp = 1_600_000_000_000L,
        )

        BootStart.saveRecord(recording, record)

        assertEquals(1, recording.commitCalls, "saveRecord 必须调用 commit 同步落盘")
        assertEquals(0, recording.applyCalls, "不能用 apply 异步写")
        assertEquals(record, BootStart.lastRecord(context), "换一个实例马上能读到已落盘的记录")
        assertEquals(
            record.encode(),
            context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE).getString(KEY_LAST_BOOT, null),
        )
    }

    @Test
    fun repeatedBootBroadcastIsIgnoredUntilWatchFinishes() {
        val receiver = BootStartReceiver()
        val boot = Intent(BootStartPolicy.ACTION_BOOT_COMPLETED)

        receiver.onReceive(context, boot)
        val firstLaunch = shadowOf(context).nextStartedActivity
        assertNotNull(firstLaunch, "第一次开机广播应打开界面")
        assertEquals(BootStartPolicy.ACTION_BOOT_LAUNCH, firstLaunch.action)
        assertTrue(activeFlag().get(), "看门狗运行期间单飞标记应为 true")

        receiver.onReceive(context, boot)
        assertNull(shadowOf(context).nextStartedActivity, "看门狗未结束时重复广播应被忽略，不再打开界面")
        assertTrue(activeFlag().get())

        // 跑完两轮检查（首轮补开一次 + 第二轮得出结论），看门狗结束后复位标记。
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BootStartPolicy.CHECK_DELAY_MS * 2 + 100))
        assertFalse(activeFlag().get(), "看门狗结束后应复位单飞标记")
        assertNotNull(shadowOf(context).nextStartedActivity, "第一次检查会补开一次界面")
        assertNull(shadowOf(context).nextStartedActivity)
        val record = BootStart.lastRecord(context)
        assertNotNull(record)
        assertTrue(record.outcome != BootOutcome.PENDING, "看门狗结束后应记下最终结论：${record.outcome}")

        // 复位后新的开机广播照常处理。
        receiver.onReceive(context, boot)
        assertNotNull(shadowOf(context).nextStartedActivity, "复位后可以再次处理开机广播")
        assertTrue(activeFlag().get())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BootStartPolicy.CHECK_DELAY_MS * 2 + 100))
        assertFalse(activeFlag().get())
    }

    @Test
    fun nonBootBroadcastIsIgnoredAndDoesNotClaimSingleFlight() {
        val receiver = BootStartReceiver()

        receiver.onReceive(context, Intent("android.intent.action.MY_PACKAGE_REPLACED"))

        assertNull(shadowOf(context).nextStartedActivity)
        assertFalse(activeFlag().get(), "非开机广播不应占用单飞标记")
        assertNull(BootStart.lastRecord(context), "非开机广播不应写开机记录")
    }

    private fun activeFlag(): AtomicBoolean =
        BootStartReceiver::class.java.getDeclaredField("active").apply { isAccessible = true }.get(null) as AtomicBoolean

    /** 包一层 Context，记录 SharedPreferences.Editor 调的是 commit 还是 apply。 */
    private class RecordingContext(base: Context) : ContextWrapper(base) {
        var commitCalls = 0
        var applyCalls = 0

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val real = super.getSharedPreferences(name, mode)
            return object : SharedPreferences by real {
                override fun edit(): SharedPreferences.Editor {
                    val editor = real.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun commit(): Boolean {
                            commitCalls++
                            return editor.commit()
                        }

                        override fun apply() {
                            applyCalls++
                            editor.apply()
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val PREFS_FILE = "openhc-boot"
        const val KEY_LAST_BOOT = "last_boot"
    }
}

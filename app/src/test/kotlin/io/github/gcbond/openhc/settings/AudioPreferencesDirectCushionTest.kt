package io.github.gcbond.openhc.settings

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** 5 GHz 直连的声音缓冲：默认 300ms，可调 100/200/300；其它无线方式仍是 300ms。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AudioPreferencesDirectCushionTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("openhc-audio", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun defaultsToThreeHundredAndKeepsTheChoices() {
        val prefs = AudioPreferences(context)
        assertEquals(300, prefs.directCushionMillis)
        assertEquals(300, prefs.wirelessCushionMillis(directLink = true))
        assertEquals(300, prefs.wirelessCushionMillis(directLink = false), "车机热点等其它无线方式保持 300ms")
        assertEquals(listOf(100, 200, 300), AudioPreferences.DIRECT_CUSHION_CHOICES)
    }

    @Test
    fun acceptsOnlyTheListedChoices() {
        val prefs = AudioPreferences(context)
        prefs.directCushionMillis = 300
        assertEquals(300, prefs.directCushionMillis)
        prefs.directCushionMillis = 200
        assertEquals(200, AudioPreferences(context).directCushionMillis, "换一个新实例仍读到保存的值")
        prefs.directCushionMillis = 50
        assertEquals(300, prefs.directCushionMillis, "不在档位里的值回到默认 300")
    }

    @Test
    fun anInvalidStoredValueFallsBackToTheDefault() {
        context.getSharedPreferences("openhc-audio", Context.MODE_PRIVATE)
            .edit().putInt("direct_cushion_millis", 999).commit()
        assertEquals(300, AudioPreferences(context).directCushionMillis)
    }
}

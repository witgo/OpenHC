package io.github.gcbond.openhc

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Android 仪器化界面场景：真实拉起 [MainActivity]（完整 Application、Compose 树与连接控制器），
 * 验证首页两种连接方式可见，点「设置」能进入设置页并返回首页。
 * 需要模拟器/真机运行（connectedDebugAndroidTest）；本机无模拟器时只验证 assembleDebugAndroidTest 能编译。
 */
@RunWith(AndroidJUnit4::class)
class MainActivityInstrumentedTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun homeShowsConnectWaysAndOpensSettingsThenReturns() {
        val activity = composeRule.activity
        val settings = activity.getString(R.string.action_settings)
        val back = activity.getString(R.string.action_back)
        val scanTitle = activity.getString(R.string.home_way_scan_title)
        val cableTitle = activity.getString(R.string.home_way_cable_title)
        val settingsTitle = activity.getString(R.string.settings_title)

        // 首页：顶栏「设置」、两种连法卡片都在界面上。
        composeRule.onNodeWithText(settings).assertIsDisplayed()
        composeRule.onNodeWithText(scanTitle).assertIsDisplayed()
        composeRule.onNodeWithText(cableTitle).assertIsDisplayed()

        // 点设置：进入设置页，出现「返回」和「设置」标题。
        composeRule.onNodeWithText(settings).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(back).assertIsDisplayed()
        composeRule.onAllNodesWithText(settingsTitle).onFirst().assertIsDisplayed()

        // 点返回：回到首页，两种连法重新可见。
        composeRule.onNodeWithText(back).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(scanTitle).assertIsDisplayed()
        composeRule.onNodeWithText(cableTitle).assertIsDisplayed()
    }
}

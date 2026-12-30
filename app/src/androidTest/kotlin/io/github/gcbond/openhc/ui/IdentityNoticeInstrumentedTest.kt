package io.github.gcbond.openhc.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 无身份参数提示：直接组合 [IdentityHomeNotice] 的缺失/损坏两种结果，断言提示标题与可操作说明真实显示。
 */
@RunWith(AndroidJUnit4::class)
class IdentityNoticeInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun missingIdentityShowsInstallNotice() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        composeRule.setContent {
            OpenHcTheme { IdentityHomeNotice(IdentityLoader.Result.Missing) }
        }
        composeRule.onNodeWithText(context.getString(R.string.home_identity_title)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.home_identity_missing)).assertIsDisplayed()
    }

    @Test
    fun invalidIdentityShowsReason() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val reason = "字段不合法"
        composeRule.setContent {
            OpenHcTheme { IdentityHomeNotice(IdentityLoader.Result.Invalid(reason)) }
        }
        composeRule.onNodeWithText(context.getString(R.string.home_identity_title)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.home_identity_invalid, reason)).assertIsDisplayed()
    }
}

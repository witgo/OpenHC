package io.github.gcbond.openhc

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 安装包内身份参数的进程内缓存（[IdentityLoader.load]）：成功结果和失败原因都只读一次 assets 后复用；
 * 缓存命中后不再访问 assets（用一个访问 assets 就报错的 Context 验证）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class IdentityLoaderTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        setCached(null)
    }

    @After
    fun tearDown() {
        setCached(null)
    }

    @Test
    fun loadCachesLoadedResultAndDoesNotReadAssetsAgain() {
        val first = IdentityLoader.load(context)
        assertIs<IdentityLoader.Result.Loaded>(first, "安装包内合成身份参数应能加载")
        assertSame(first, IdentityLoader.load(context), "重复调用返回同一结果对象")
        assertSame(first, cachedResult(), "结果写入进程内缓存")

        val noAssets = object : ContextWrapper(context) {
            override fun getAssets(): AssetManager = throw AssertionError("缓存命中后不应再读 assets")
        }
        assertSame(first, IdentityLoader.load(noAssets), "缓存命中后不重新读 assets 和解析 JSON")
    }

    @Test
    fun failureResultIsCachedToo() {
        val invalid = IdentityLoader.Result.Invalid("合成：格式不认识")
        setCached(invalid)
        val noAssets = object : ContextWrapper(context) {
            override fun getAssets(): AssetManager = throw AssertionError("失败原因已缓存，不应再读 assets")
        }

        val loaded = IdentityLoader.load(noAssets)
        assertSame(invalid, loaded, "失败结果也复用缓存对象")
        val reason = (IdentityLoader.load(context) as IdentityLoader.Result.Invalid).reason
        assertTrue("格式不认识" in reason, reason)
    }

    private fun cachedResult(): IdentityLoader.Result? =
        IdentityLoader::class.java.getDeclaredField("cached")
            .apply { isAccessible = true }
            .get(IdentityLoader) as IdentityLoader.Result?

    private fun setCached(value: IdentityLoader.Result?) {
        IdentityLoader::class.java.getDeclaredField("cached")
            .apply { isAccessible = true }
            .set(IdentityLoader, value)
    }
}

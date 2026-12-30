package io.github.gcbond.openhc.diagnostics

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 导出诊断日志（[DiagnosticsExport]，安卓 10 起走媒体库存到「下载/OpenHC」）：
 * 文件名带毫秒（yyyyMMdd-HHmmss-SSS）；写入或收尾失败都要删除 pending 记录，update 返回 <=0 也按失败处理。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DiagnosticsExportTest {

    private lateinit var context: Context
    private lateinit var provider: FakeMediaProvider
    private lateinit var outputFile: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        outputFile = File.createTempFile("openhc-diagnostics-", ".txt", context.cacheDir)
        provider = Robolectric.setupContentProvider(FakeMediaProvider::class.java, "media")
        provider.file = outputFile
    }

    @After
    fun tearDown() {
        outputFile.delete()
    }

    @Test
    fun exportNamesFileWithMillisAndMarksPendingDone() {
        val result = DiagnosticsExport.export(context)

        val saved = assertIs<DiagnosticsExport.Result.Saved>(result)
        val values = provider.insertValues
        val name = values!!.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)!!
        assertTrue(Regex("openhc-diagnostics-\\d{8}-\\d{6}-\\d{3}\\.txt").matches(name), "文件名要带毫秒：$name")
        assertEquals("下载/${DiagnosticsReport.FOLDER}/$name", saved.location)
        assertEquals("text/plain", values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertEquals("Download/${DiagnosticsReport.FOLDER}", values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
        assertEquals(1, values.getAsInteger(MediaStore.MediaColumns.IS_PENDING), "插入时先标记为 pending")
        assertEquals(0, provider.updateValues!!.getAsInteger(MediaStore.MediaColumns.IS_PENDING), "成功后清除 pending")
        assertEquals(0, provider.deleteCount, "成功导出不删除记录")
        assertTrue(outputFile.length() > 0, "报告内容应写入文件")
    }

    @Test
    fun exportedReportSummaryContainsDiagnosticHealthFacts() {
        val result = DiagnosticsExport.export(context)

        assertIs<DiagnosticsExport.Result.Saved>(result)
        val text = outputFile.readText(Charsets.UTF_8)
        for (name in listOf("日志写盘失败", "日志丢弃行数", "设置加载错误")) {
            val line = text.lineSequence().firstOrNull { it.startsWith("$name：") }
                ?: throw AssertionError("导出摘要应包含「$name」一项：$text")
            val value = line.substringAfter("$name：").trim()
            assertTrue(value.isNotEmpty(), "「$name」的值不能为空：$line")
        }
        assertTrue("设置加载错误：无" in text, "未加载设置错误时应显示「无」：$text")
    }

    @Test
    fun updateReturningZeroIsTreatedAsFailureAndDeletesPending() {
        provider.updateResult = 0
        val result = DiagnosticsExport.export(context)

        val failed = assertIs<DiagnosticsExport.Result.Failed>(result)
        assertTrue("导出完成但未能把文件标记为可用" in failed.reason, failed.reason)
        assertEquals(1, provider.deleteCount, "update 返回 0 要删除 pending 记录")
    }

    @Test
    fun updateThrowingRuntimeExceptionStillDeletesPending() {
        provider.updateError = RuntimeException("合成：update 失败")
        val result = DiagnosticsExport.export(context)

        val failed = assertIs<DiagnosticsExport.Result.Failed>(result)
        assertEquals("合成：update 失败", failed.reason)
        assertEquals(1, provider.deleteCount, "update 抛异常也要删除 pending 记录并保留原始错误")
    }

    @Test
    fun openOutputStreamRuntimeExceptionDeletesPending() {
        provider.openError = RuntimeException("合成：打不开输出")
        val result = DiagnosticsExport.export(context)

        val failed = assertIs<DiagnosticsExport.Result.Failed>(result)
        assertEquals("合成：打不开输出", failed.reason)
        assertEquals(1, provider.deleteCount, "写入阶段抛 RuntimeException 也要删除 pending 记录")
    }

    /** 模拟媒体库 Provider，记录插入/更新/删除行为；默认按成功走。 */
    class FakeMediaProvider : ContentProvider() {
        var updateResult: Int = 1
        var updateError: RuntimeException? = null
        var openError: RuntimeException? = null
        var file: File? = null
        var insertValues: ContentValues? = null
        var updateValues: ContentValues? = null
        var deleteCount: Int = 0

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): android.database.Cursor? = null

        override fun insert(uri: Uri, values: ContentValues?): Uri? {
            insertValues = values?.let { ContentValues(it) }
            return Uri.parse("content://media/external/downloads/1")
        }

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int {
            updateValues = values?.let { ContentValues(it) }
            updateError?.let { throw it }
            return updateResult
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            deleteCount++
            return 1
        }

        override fun getType(uri: Uri): String? = "text/plain"

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            openError?.let { throw it }
            val target = file ?: throw FileNotFoundException("合成：没有临时文件")
            return ParcelFileDescriptor.open(
                target,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE,
            )
        }
    }
}

package io.github.gcbond.openhc.core.common.crypto

import io.github.gcbond.openhc.core.common.hexToBytes
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class AesCfbTest {

    // NIST SP 800-38A F.3.13 / F.3.14（CFB128-AES128）。
    private val key = "2b7e151628aed2a6abf7158809cf4f3c".hexToBytes()
    private val iv = "000102030405060708090a0b0c0d0e0f".hexToBytes()
    private val plain = (
        "6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e51" +
            "30c81c46a35ce411e5fbc1191a0a52eff69f2445df4f9b17ad2b417be66c3710"
        ).hexToBytes()
    private val cipher = (
        "3b3fd92eb72dad20333449f8e83cfb4ac8a64537a0b3a93fcde3cdad9f1ce58b" +
            "26751f67a3cbb140b1808cf187a4f4dfc04b05357c5d1c0eeac4c66f9ff7f2e6"
        ).hexToBytes()

    /** F.3.13 加密。 */
    @Test
    fun nistEncrypt() {
        assertContentEquals(cipher, AesCfb.encrypt(key, iv, plain))
    }

    /** F.3.14 解密。 */
    @Test
    fun nistDecrypt() {
        assertContentEquals(plain, AesCfb.decrypt(key, iv, cipher))
    }

    /** 按流处理：截掉一部分，结果就是完整结果的前缀，不补齐。 */
    @Test
    fun partialLengthsArePrefixes() {
        for (n in intArrayOf(1, 15, 16, 17, 20, 63)) {
            assertContentEquals(cipher.copyOf(n), AesCfb.encrypt(key, iv, plain.copyOf(n)), "加密 $n 字节")
            assertContentEquals(plain.copyOf(n), AesCfb.decrypt(key, iv, cipher.copyOf(n)), "解密 $n 字节")
        }
        assertEquals(0, AesCfb.encrypt(key, iv, ByteArray(0)).size)
        assertEquals(0, AesCfb.decrypt(key, iv, ByteArray(0)).size)
    }

    @Test
    fun inputIsNotModified() {
        val input = plain.copyOf()
        AesCfb.encrypt(key, iv, input)
        assertContentEquals(plain, input)
        assertFalse(cipher.contentEquals(plain))
    }

    @Test
    fun rejectsBadKeyOrIv() {
        assertFailsWith<IllegalArgumentException> { AesCfb.encrypt(ByteArray(15), iv, plain) }
        assertFailsWith<IllegalArgumentException> { AesCfb.encrypt(ByteArray(32), iv, plain) }
        assertFailsWith<IllegalArgumentException> { AesCfb.decrypt(key, ByteArray(8), plain) }
        assertFailsWith<IllegalArgumentException> { AesCfb.decrypt(key, ByteArray(17), ByteArray(0)) }
    }

    @Test
    fun repeatedCallsDoNotShareKeyOrIvState() {
        val key2 = ByteArray(16) { (it * 7 + 3).toByte() }
        val iv2 = ByteArray(16) { (it * 5 + 1).toByte() }
        val plain2 = ByteArray(37) { (it * 11 + 9).toByte() }
        val expected1 = AesCfb.encrypt(key, iv, plain)
        val expected2 = AesCfb.encrypt(key2, iv2, plain2)
        assertFalse(expected1.contentEquals(expected2))
        repeat(5) {
            assertContentEquals(expected1, AesCfb.encrypt(key, iv, plain), "第 ${it + 1} 轮第一组")
            assertContentEquals(expected2, AesCfb.encrypt(key2, iv2, plain2), "第 ${it + 1} 轮第二组")
            assertContentEquals(plain, AesCfb.decrypt(key, iv, expected1), "第 ${it + 1} 轮解密第一组")
            assertContentEquals(plain2, AesCfb.decrypt(key2, iv2, expected2), "第 ${it + 1} 轮解密第二组")
            assertEquals(0, AesCfb.encrypt(key, iv, ByteArray(0)).size)
        }
    }

    @Test
    fun concurrentEncryptDecryptMatchesSingleThread() {
        val workers = 8
        val rounds = 40
        class Case(val key: ByteArray, val iv: ByteArray, val plain: ByteArray, val cipher: ByteArray)
        val cases = (0 until workers).map { worker ->
            (0 until rounds).map { round ->
                val k = ByteArray(16) { i -> ((worker * 17 + round * 13 + i) and 0xFF).toByte() }
                val ivBytes = ByteArray(16) { i -> ((worker * 31 + round * 7 + i + 1) and 0xFF).toByte() }
                val p = ByteArray((round * 7 + worker) % 65) { i -> ((i * 13 + worker + round) and 0xFF).toByte() }
                Case(k, ivBytes, p, AesCfb.encrypt(k, ivBytes, p))
            }
        }
        val pool = Executors.newFixedThreadPool(workers)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until workers).map { worker ->
                pool.submit {
                    start.await()
                    for ((round, case) in cases[worker].withIndex()) {
                        val encrypted = AesCfb.encrypt(case.key, case.iv, case.plain)
                        assertContentEquals(case.cipher, encrypted, "线程 $worker 第 $round 轮加密")
                        assertContentEquals(case.plain, AesCfb.decrypt(case.key, case.iv, encrypted), "线程 $worker 第 $round 轮解密")
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }
}

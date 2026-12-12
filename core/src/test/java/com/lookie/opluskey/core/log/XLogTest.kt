package com.lookie.opluskey.core.log

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * `XLog` 的同内容合并 —— 高频判据行被压成一条，但**边界不能错**。
 *
 *  这些边界在真机上只能靠"按很多下、导日志出来数行数"才发现，而且合并错的表现恰好是
 *  "日志看起来正常、其实少了一次"—— 最不该留给人眼。所以钉在单测里：
 *
 *   · 同一句连着来 ⇒ 只剩一条，次数写在末尾；
 *   · 中间插了别的行 ⇒ 不跨那一条合并（时间线不能被改写）；
 *   · 隔了很久再来 ⇒ 另起一笔（不把两次按压说成一次）；
 *   · 带 `Throwable` 的 ⇒ 一律不合并（异常现场每条都要留）。
 *
 *  单测跑在本机 JVM 上（`core` 的 `unitTests.isReturnDefaultValues = true`），`android.util.Log`
 *  是空壳，但 `write` 的所有 `runCatching` 都是"失败即丢"语义 —— 缓冲那一路仍然完整跑完。
 */
class XLogTest {
    @Before
    fun setUp() {
        XLog.clearForTest()
        XLog.nowMs = { android.os.SystemClock.uptimeMillis() }
    }

    @After
    fun tearDown() {
        XLog.clearForTest()
        XLog.nowMs = { android.os.SystemClock.uptimeMillis() }
    }

    @Test
    fun `同一句连着来只留一条并记次数`() {
        repeat(5) { XLog.w("按键：DOWN keyCode=735") }
        val lines = XLog.lines()
        assertEquals("五条同内容只该留一条", 1, lines.size)
        assertTrue("次数要写在末尾：" + lines[0], lines[0].contains("同内容共 5 次"))
    }

    @Test
    fun `中间插了别的行就不跨过去合并`() {
        XLog.w("A")
        XLog.w("A")
        XLog.w("B")
        XLog.w("A")
        val lines = XLog.lines()
        assertEquals("一条 A 合并、B 是新的、再来一条 A 也是新的", 3, lines.size)
        assertTrue(lines[0].contains("同内容共 2 次"))
        assertTrue(lines[1].endsWith("B"))
        // 第三条 A 是**新的一笔**，不能再带次数说明（它是第一次，不是合并来的）
        assertEquals(false, lines[2].contains("同内容共"))
    }

    @Test
    fun `带异常的行一律不合并`() {
        val boom = IllegalStateException("boom")
        repeat(3) { XLog.w("失败", boom) }
        assertEquals("异常现场每条都要留", 3, XLog.lines().size)
    }

    @Test
    fun `不同优先级不算同一句`() {
        XLog.w("同一句")
        XLog.e("同一句")
        assertEquals(2, XLog.lines().size)
    }

    @Test
    fun `合并不能把缓冲挤空`() {
        // 超过上限很多倍的同内容 —— 合并之后缓冲里只该剩一条，而不是被环形裁剪吃掉
        repeat(XLog.BUFFER_MAX_FOR_TEST * 2) { XLog.w("刷屏") }
        assertEquals("合并之后只留一条", 1, XLog.lines().size)
    }

    @Test
    fun `时间窗过了就另起一笔`() {
        // 单测里 `SystemClock` 是空壳（恒 0），所以时钟走可覆盖的那一格
        var clock = 10_000L
        XLog.nowMs = { clock }
        XLog.w("同一句")
        XLog.w("同一句")
        // 越窗：模拟「上一次按压」到「下一次按压」之间过了一秒以上
        clock += 2_000L
        XLog.w("同一句")
        val lines = XLog.lines()
        assertEquals("跨了时间窗不该合并成一条", 2, lines.size)
        assertTrue(lines[0].contains("同内容共 2 次"))
        assertEquals(false, lines[1].contains("同内容共"))
    }

    @Test
    fun `info 级常驻不受 VERBOSE_LOG 门控`() {
        //  `d` 在 release 里被编译期消除，`i` 不能跟着一起没：它回答的是「走到哪一步了」。
        //  缓冲行首就是级别字母，所以这一条同时钉住了「导出日志里看得见 i」。
        XLog.i("手势接收器挂上了")
        val lines = XLog.lines()
        assertEquals(1, lines.size)
        assertTrue("行首应该是 I：" + lines[0], lines[0].startsWith("I "))
    }

    @Test
    fun `info 与 warn 各算一档不互相合并`() {
        XLog.w("同一句")
        XLog.i("同一句")
        XLog.w("同一句")
        assertEquals("三档各成一条，w 与 i 不合并", 3, XLog.lines().size)
    }
}

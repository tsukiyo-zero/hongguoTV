// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.relay

import com.hongguotv.core.Mp4SampleTable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class SessionTest {
    @get:Rule
    val temp = TemporaryFolder()

    // 假 ffmpeg 脚本是 POSIX 方案（.sh + 进程执行），Windows CI 无法运行——状态机逻辑平台无关，
    // Windows 侧由 CI 的真实 MSI 安装冒烟覆盖，本类跳过。
    @Before
    fun skipOnWindows() {
        Assume.assumeFalse(
            System.getProperty("os.name").orEmpty().contains("Windows", true),
        )
    }

    /** 10 样本 × 28 字节（2 个长度前缀 NALU），dts 5fps 步进 200ms；宽高可注入以覆盖几何矩阵。 */
    private fun fakeTable(width: Int = 720, height: Int = 1280) =
        Mp4SampleTable.Table(
            "bvc2", width, height, 10_000,
            (0 until 10).map { Mp4SampleTable.Sample(it * 28L, 28, it * 200_000L, it * 200_000L) },
            listOf(0, 5),
        )

    private class FakeSource(private val bytes: Long) : VideoSource {
        override val total = bytes
        override fun prepare() {}
        override fun readHeader() = read(0, bytes.toInt())
        override fun read(start: Long, length: Int): ByteArray {
            val n = minOf(length.toLong(), bytes - start).toInt().coerceAtLeast(0)
            return ByteArray(n) { ((start + it) % 251).toByte() }
        }
        override fun close() {}
    }

    /** 文件下载取消测试源：第二个分块读取后阻塞，close 与测试放行均可解除等待。 */
    private class BlockingDownloadSource(
        override val total: Long = 2L * (1 shl 20),
        private val blockAt: Long = 1L shl 20,
    ) : VideoSource {
        private val blocked = java.util.concurrent.CountDownLatch(1)
        private val allowRead = java.util.concurrent.CountDownLatch(1)
        private val closes = AtomicInteger()

        override fun prepare() {}
        override fun readHeader() = ByteArray(0)
        override fun read(start: Long, length: Int): ByteArray {
            if (start >= blockAt) {
                blocked.countDown()
                if (!allowRead.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw java.io.IOException("测试等待取消放行超时")
                }
            }
            val n = minOf(length.toLong(), total - start).toInt().coerceAtLeast(0)
            return ByteArray(n)
        }

        override fun close() {
            closes.incrementAndGet()
            allowRead.countDown()
        }

        fun awaitBlocked(): Boolean =
            blocked.await(5, java.util.concurrent.TimeUnit.SECONDS)

        fun releaseRead() = allowRead.countDown()
        fun closeCount(): Int = closes.get()
    }

    /** 假 ffmpeg：记录调用参数、写出假 index.m3u8+分段、吃掉 stdin；slow 变体多睡 30s 维持 RUNNING。 */
    private fun fakeFfmpeg(slow: Boolean): File {
        val log = File(temp.root, "args-${if (slow) "slow" else "fast"}.log")
        return File(temp.root, "fake-ffmpeg-${if (slow) "slow" else "fast"}.sh").apply {
            writeText(
                """
                #!/bin/sh
                echo "$$" >> ${log.absolutePath}
                echo "$@" >> ${log.absolutePath}
                for last; do :; done
                dir=${'$'}(dirname "${'$'}last")
                echo "#EXTM3U" > "${'$'}last"
                echo fake > "${'$'}dir/seg00000.ts"
                """.trimIndent() + if (slow) "\nsleep 30\ncat > /dev/null\n" else "\ncat > /dev/null\n",
            )
            setExecutable(true)
        }
    }

    private fun session(
        script: File,
        dir: File,
        table: Mp4SampleTable.Table = fakeTable(),
        onStarting: () -> Unit = {},
        onTerminal: (Session.State) -> Unit = {},
        initialOffsetSec: Double = 0.0,
    ) = Session(
        "t1", FakeSource(280), FakeSource(280), table, emptyList(), dir.toPath(),
        "http://127.0.0.1:9/a/t1/audio.mp4", script.absolutePath, "libx264",
        onStarting = onStarting, onTerminal = onTerminal,
        initialOffsetSec = initialOffsetSec,
    )

    /** 文件模式会话：bytevc1 标签 + 2MB 假源（ensureInput 落盘 input.mp4）。 */
    private fun fileSession(
        script: File,
        dir: File,
        table: Mp4SampleTable.Table = fakeTable(),
        total: Long = 2L * (1 shl 20),
        limit: Long = Session.MAX_INPUT_BYTES,
        source: VideoSource = FakeSource(total),
        cancelled: () -> Boolean = { false },
        onProgress: (read: Long, total: Long) -> Unit = { _, _ -> },
        onStarting: () -> Unit = {},
        onTerminal: (Session.State) -> Unit = {},
        initialOffsetSec: Double = 0.0,
    ) = Session(
        "t1", source, source, table, emptyList(), dir.toPath(),
        "http://127.0.0.1:9/a/t1/audio.mp4", script.absolutePath, "libx264", "bytevc1", limit,
        cancelled, onProgress, onStarting, onTerminal,
        initialOffsetSec = initialOffsetSec,
    )

    /** 多会话测试管理器统一登记，用例结束后关闭工作/清理线程，避免守护线程竞态影响后续用例。 */
    private val managers = mutableListOf<SessionManager>()

    private fun manager(
        activeLimit: Int = 2,
        queueLimit: Int = 4,
        cleanup: (SessionEntry) -> Unit = {},
        clock: () -> Long = System::currentTimeMillis,
        start: (SessionEntry) -> SessionBackend = { TestEntrySession(it) },
    ): SessionManager = SessionManager(
        temp.root.toPath(), activeLimit, queueLimit, cleanup, start,
    ).also {
        it.clock = clock
        managers += it
    }

    @After
    fun closeManagers() {
        managers.forEach { it.shutdown() }
        managers.clear()
    }

    private fun eventually(timeoutMs: Long = 8_000, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (runCatching(check).getOrDefault(false)) return
            Thread.sleep(50)
        }
        error("等待超时")
    }

    @Test
    fun `喂帧完毕后转码完成并记录调用参数`() {
        val dir = temp.newFolder("done")
        val target = session(fakeFfmpeg(slow = false), dir)
        eventually { target.state == Session.State.COMPLETED }
        val args = File(temp.root, "args-fast.log").readText()
        assertTrue(args.contains("-f vvc"))
        assertTrue(args.contains("libx264"))
        assertTrue(args.contains("pipe:0"))
        assertTrue(args.contains("-c:a aac"))
        assertTrue(args.contains("-ac 2"))
        assertTrue(args.contains("-ar 48000"))
        assertTrue(args.contains("-profile:a aac_low"))
        assertTrue(args.contains("-aac_pns 0"))
        assertFalse(args.contains("-c:a copy"))
        assertEquals(1, File(temp.root, "args-fast.log").readLines().size / 2) // pid+args 成对
    }

    @Test
    fun `pipe 模式 1080P 源输出钳制 720x1280 且码率归位 5M`() {
        val dir = temp.newFolder("pipe-1080")
        val target = session(fakeFfmpeg(slow = false), dir, table = fakeTable(1080, 1920))
        eventually { target.state == Session.State.COMPLETED }
        val args = File(temp.root, "args-fast.log").readText()
        assertTrue(args.contains("-vf scale=720:1280"))
        assertTrue(args.contains("-b:v 5M"))
        assertFalse(args.contains("8M"))
    }

    @Test
    fun `文件模式 1080P 源显式钳制输出几何`() {
        val dir = temp.newFolder("file-1080")
        val target = fileSession(fakeFfmpeg(slow = false), dir, table = fakeTable(1080, 1920))
        // 文件模式不喂 stdin，假 ffmpeg 的 cat 要等 stdin EOF 才退出：等命令日志而非 COMPLETED。
        eventually { File(temp.root, "args-fast.log").readLines().size >= 2 }
        val args = File(temp.root, "args-fast.log").readText()
        assertTrue(args.contains("-vf scale=720:1280"))
        assertTrue(args.contains("-b:v 5M"))
        assertTrue(args.contains("-c:a aac"))
        assertTrue(args.contains("-ac 2"))
        assertTrue(args.contains("-ar 48000"))
        assertTrue(args.contains("-profile:a aac_low"))
        assertTrue(args.contains("-aac_pns 0"))
        assertFalse(args.contains("-c:a copy"))
        assertFalse(args.contains("8M"))
        target.stop()
    }

    @Test
    fun `源尺寸未知回退自适应表达式`() {
        val dir = temp.newFolder("pipe-unknown")
        val target = session(fakeFfmpeg(slow = false), dir, table = fakeTable(0, 0))
        eventually { target.state == Session.State.COMPLETED }
        val args = File(temp.root, "args-fast.log").readText()
        assertTrue(args.contains("-vf scale=-16:min(ih\\,1280)"))
    }

    @Test
    fun `正常完成仅通知一次终态且启动回调只触发一次`() {
        val dir = temp.newFolder("terminal-once")
        val starting = AtomicInteger()
        val terminals = java.util.Collections.synchronizedList(mutableListOf<Session.State>())
        val target = session(
            fakeFfmpeg(slow = false), dir,
            onStarting = { starting.incrementAndGet() },
            onTerminal = { terminals += it },
        )
        eventually { target.state == Session.State.COMPLETED }
        eventually { terminals.size == 1 }
        Thread.sleep(300) // 给 watch/feed 竞争留出窗口，重复通知会在这里暴露。
        assertEquals(listOf(Session.State.COMPLETED), terminals.toList())
        assertEquals(1, starting.get())
        target.stop()
        assertEquals(1, terminals.size)
    }

    @Test
    fun `seek 重启与主动 stop 不触发会话终态`() {
        val dir = temp.newFolder("seek-terminal")
        val starting = AtomicInteger()
        val terminals = java.util.Collections.synchronizedList(mutableListOf<Session.State>())
        val target = session(
            fakeFfmpeg(slow = true), dir,
            onStarting = { starting.incrementAndGet() },
            onTerminal = { terminals += it },
        )
        eventually { File(temp.root, "args-slow.log").readLines().size >= 2 }
        assertTrue(target.seek(1.0))
        eventually { File(temp.root, "args-slow.log").readLines().size >= 4 }
        target.stop()
        assertEquals(Session.State.STOPPED, target.state)
        Thread.sleep(300) // 旧 watch 退出和新进程停止都不能误报 COMPLETED/FAILED。
        assertTrue(terminals.isEmpty())
        assertEquals(2, starting.get())
    }

    @Test
    fun `seek 重启转码进程并定位目标样本`() {
        val dir = temp.newFolder("seek")
        val target = session(fakeFfmpeg(slow = true), dir)
        eventually { File(temp.root, "args-slow.log").readLines().size >= 2 } // pid+args 一次调用两行
        assertTrue(target.seek(1.0))
        eventually { File(temp.root, "args-slow.log").readLines().size >= 4 }
        // 目标 1.0s：首个 dts≥1s 是 idx5，恰为同步样本 → 起喂样本 5
        assertEquals(5, target.startIdx)
        assertEquals(1.0, target.status().startOffsetSec, 1e-9)
        target.stop()
        assertEquals(Session.State.STOPPED, target.state)
    }

    @Test
    fun `stop 清理会话目录`() {
        val dir = temp.newFolder("stop")
        val target = session(fakeFfmpeg(slow = true), dir)
        eventually { File(dir, "index.m3u8").isFile }
        target.stop()
        assertEquals(Session.State.STOPPED, target.state)
        assertFalse(dir.exists())
    }

    @Test
    fun `两个会话活跃第三个排队删除队首后启动下一个`() {
        val manager = manager(activeLimit = 2, queueLimit = 4)
        val a = manager.createAsync("a".padEnd(8, '0'), "same")
        val b = manager.createAsync("b".padEnd(8, '0'), "same")
        val c = manager.createAsync("c".padEnd(8, '0'), "same")
        eventually { a.phase == SessionPhase.RUNNING && b.phase == SessionPhase.RUNNING }
        assertEquals(SessionPhase.QUEUED, c.phase)
        assertEquals(1, manager.queuePosition(c.id))
        manager.stop(a.id)
        eventually { c.phase == SessionPhase.RUNNING }
        manager.stop(b.id)
        manager.stop(c.id)
        eventually { manager.healthCounts() == 0 to 0 }
    }

    @Test
    fun `队列超限与重复内容冲突返回明确异常`() {
        val manager = manager(activeLimit = 1, queueLimit = 0)
        val a = manager.createAsync("a".padEnd(8, '0'), "one")
        try {
            manager.createAsync("b".padEnd(8, '0'), "two")
            fail("容量应已满")
        } catch (expected: SessionManager.CapacityException) {
        }
        assertNull(manager.entry("b".padEnd(8, '0')))
        try {
            manager.createAsync(a.id, "other")
            fail("同 ID 不同内容应拒绝")
        } catch (expected: SessionManager.IdConflictException) {
        }
        assertSame(a, manager.entry(a.id))
        manager.stop(a.id)
    }

    @Test
    fun `DELETE 先到留下墓碑且迟到创建不能复活`() {
        val manager = manager()
        val id = "late".padEnd(8, '0')
        manager.stop(id)
        try {
            manager.createAsync(id, "url")
            fail("墓碑 ID 必须拒绝")
        } catch (expected: SessionManager.GoneException) {
        }
        assertNull(manager.entry(id))
    }

    @Test
    fun `同 ID 同指纹重复创建幂等且只启动一次`() {
        val starts = AtomicInteger()
        val manager = manager(start = { entry ->
            starts.incrementAndGet()
            TestEntrySession(entry)
        })
        val id = "same0001"
        val first = manager.createAsync(id, "fingerprint")
        val second = manager.createAsync(id, "fingerprint")
        assertSame(first, second)
        eventually { first.phase == SessionPhase.RUNNING }
        assertEquals(1, starts.get())
        assertEquals(1, manager.healthCounts().first)
        manager.stop(id)
    }

    @Test
    fun `并发同 ID 创建只登记并启动一个条目`() {
        val starts = AtomicInteger()
        val manager = manager(start = { entry ->
            starts.incrementAndGet()
            TestEntrySession(entry)
        })
        val id = "race0001"
        val results = java.util.Collections.synchronizedList(mutableListOf<SessionEntry>())
        val threads = (0 until 8).map {
            Thread {
                runCatching { manager.createAsync(id, "same") }.getOrNull()?.let(results::add)
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(2_000) }
        assertEquals(8, results.size)
        assertEquals(1, results.map { it.id }.toSet().size)
        assertEquals(1, results.toSet().size)
        eventually { results.first().phase == SessionPhase.RUNNING }
        assertEquals(1, starts.get())
        manager.stop(id)
    }

    @Test
    fun `取消排队项不释放活跃名额且后续 FIFO 位置正确`() {
        val manager = manager(activeLimit = 1, queueLimit = 3)
        val a = manager.createAsync("a".padEnd(8, '0'), "same")
        val b = manager.createAsync("b".padEnd(8, '0'), "same")
        val c = manager.createAsync("c".padEnd(8, '0'), "same")
        val d = manager.createAsync("d".padEnd(8, '0'), "same")
        eventually { a.phase == SessionPhase.RUNNING }
        assertEquals(listOf(1, 2, 3), listOf(b, c, d).map { manager.queuePosition(it.id) })

        manager.stop(b.id)
        assertEquals(1, manager.activeCount())
        assertEquals(2, manager.queuedCount())
        assertEquals(1, manager.queuePosition(c.id))
        assertEquals(2, manager.queuePosition(d.id))

        // 对未占名额的排队条目重复调用终态回调，也不能递减 active。
        manager.onSessionTerminal(c)
        assertEquals(1, manager.activeCount())
        assertEquals(2, manager.queuedCount())

        manager.stop(a.id)
        eventually { c.phase == SessionPhase.RUNNING }
        assertEquals(1, manager.queuePosition(d.id).let { if (d.phase == SessionPhase.QUEUED) it else 0 })
        manager.stop(c.id)
        eventually { d.phase == SessionPhase.RUNNING }
        manager.stop(d.id)
    }

    @Test
    fun `终态回调重复执行只释放一次名额并按 FIFO 启动下一个`() {
        val manager = manager(activeLimit = 1, queueLimit = 2)
        val a = manager.createAsync("a".padEnd(8, '0'), "same")
        val b = manager.createAsync("b".padEnd(8, '0'), "same")
        eventually { a.phase == SessionPhase.RUNNING }

        manager.onSessionTerminal(a)
        manager.onSessionTerminal(a)
        manager.onSessionTerminal(a)
        eventually { b.phase == SessionPhase.RUNNING }
        assertEquals(1, manager.activeCount())
        assertEquals(0, manager.queuedCount())
        manager.stop(b.id)
    }

    @Test
    fun `终态阶段不能被启动线程迟到的 RUNNING 覆盖`() {
        listOf(SessionPhase.COMPLETED, SessionPhase.FAILED).forEach { terminal ->
            val entry = SessionEntry("phase-${terminal.name}", "fp", temp.root.toPath())
            entry.updatePhase(SessionPhase.PREPARING)
            entry.updatePhase(terminal, if (terminal == SessionPhase.FAILED) "ffmpeg 失败" else null)
            // 模拟构造返回后 Manager 的 RUNNING 更新与 onTerminal 竞争。
            entry.updatePhase(SessionPhase.RUNNING)
            assertEquals(terminal, entry.phase)
            entry.updatePhase(SessionPhase.STOPPED)
            assertEquals(SessionPhase.STOPPED, entry.phase)
        }
    }

    @Test
    fun `创建中取消立即执行多个关闭动作且迟到启动被停止`() {
        val closed = AtomicInteger()
        val started = AtomicInteger()
        val manager = manager(start = { entry ->
            started.incrementAndGet()
            // 模拟阻塞准备：取消动作必须能在 start 返回前关闭下载源。
            Thread.sleep(150)
            TestEntrySession(entry)
        })
        val entry = manager.createAsync("cancel01", "same")
        // 先确认工作线程已进入 start（内部 sleep 模拟阻塞准备），否则线程调度较慢时
        // 取消可能先于启动发生，导致“迟到启动被停止”路径没有执行而偶发超时。
        eventually { started.get() == 1 }
        entry.attachCancel { closed.incrementAndGet() }
        entry.attachCancel { closed.incrementAndGet() }
        manager.stop(entry.id)
        eventually { closed.get() == 2 }
        Thread.sleep(250)
        assertEquals(SessionPhase.STOPPED, entry.phase)
        assertNull(manager.entry(entry.id))
        assertEquals(0, manager.activeCount())
        assertEquals(0, manager.queuedCount())
    }

    @Test
    fun `停止等待和目录清理不阻塞其他会话查询与创建`() {
        val stopEntered = java.util.concurrent.CountDownLatch(1)
        val allowStop = java.util.concurrent.CountDownLatch(1)
        val manager = manager(activeLimit = 2, queueLimit = 2, start = { entry ->
            object : SessionBackend by TestEntrySession(entry) {
                override fun stop() {
                    stopEntered.countDown()
                    allowStop.await(2, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
        })
        val a = manager.createAsync("a".padEnd(8, '0'), "same")
        eventually { a.phase == SessionPhase.RUNNING }
        manager.stop(a.id)
        assertTrue(stopEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))

        val b = manager.createAsync("b".padEnd(8, '0'), "same")
        assertNotNull(b)
        eventually { b.phase == SessionPhase.RUNNING }
        assertSame(b, manager.entry(b.id))
        assertEquals(1, manager.activeCount())
        manager.stop(b.id)
        allowStop.countDown()
    }

    @Test
    fun `未知 ID 的 DELETE 与创建竞争后不会留下复活条目`() {
        val manager = manager()
        val id = "race-delete"
        manager.stop(id)
        try {
            manager.createAsync(id, "same")
            fail("DELETE 先写墓碑后，创建必须失败")
        } catch (_: SessionManager.GoneException) {
        }
        assertNull(manager.entry(id))

        // 墓碑过期后允许重建；随后立即 DELETE 必须摘除同一个注册项。
        var now = System.currentTimeMillis()
        val expiring = manager(clock = { now })
        expiring.stop(id)
        now += SessionManager.TOMBSTONE_TTL_MS
        val created = expiring.createAsync(id, "same")
        assertNotNull(expiring.entry(id))
        expiring.stop(id)
        assertNull(expiring.entry(id))
        assertEquals(SessionPhase.STOPPED, created.phase)
        assertEquals(0, expiring.activeCount())
    }

    @Test
    fun `墓碑五分钟后过期且数量上限淘汰最旧记录`() {
        var now = 1_000L
        val manager = manager(clock = { now })
        val first = "gone0001"
        manager.stop(first)
        assertTrue(manager.isGone(first))
        now += SessionManager.TOMBSTONE_TTL_MS - 1
        assertTrue(manager.isGone(first))
        now += 1
        assertFalse(manager.isGone(first))
        // 过期后同 ID 可以重新创建。
        manager.createAsync(first, "new")
        manager.stop(first)

        val limited = manager(clock = { now })
        repeat(SessionManager.MAX_TOMBSTONES + 8) { index ->
            val id = "gone${index.toString().padStart(4, '0')}"
            limited.stop(id)
            now += 1
        }
        // 最旧的一批已因容量上限被淘汰；最新 ID 仍在墓碑中。
        assertFalse(limited.isGone("gone0000"))
        assertTrue(limited.isGone("gone1031"))
    }

    @Test
    fun `逐会话空闲回收只停止超时条目且访问可续期`() {
        var now = 10_000L
        val manager = manager(activeLimit = 2, clock = { now })
        val a = manager.createAsync("idle0001", "same")
        val b = manager.createAsync("idle0002", "same")
        eventually { a.phase == SessionPhase.RUNNING && b.phase == SessionPhase.RUNNING }

        a.touch(now)
        b.touch(now)
        now += 61_000
        a.touch(now)
        manager.sweepIdle(now, 60_000)
        assertNotNull(manager.entry(a.id))
        assertNull(manager.entry(b.id))
        assertEquals(SessionPhase.STOPPED, b.phase)
        assertEquals(1, manager.activeCount())
        manager.stop(a.id)
    }

    @Test
    fun `旧同步 create 适配仍可查找停止并在闲置后接管`() {
        var now = 50_000L
        val manager = SessionManager(
            temp.root.toPath(),
            activeLimit = 1,
            cleanup = {},
        ).also {
            it.clock = { now }
            managers += it
        }
        val first = manager.create("legacy-a") { dir ->
            Session(
                "legacy-a", FakeSource(280), FakeSource(280), fakeTable(), emptyList(), dir,
                "http://x/a.mp4", fakeFfmpeg(slow = true).absolutePath, "libx264",
            )
        }
        first.lastAccessMs = now
        assertSame(first, manager.find("legacy-a"))
        assertSame(first, manager.currentOrNull())
        try {
            manager.create("legacy-b") { dir ->
                Session(
                    "legacy-b", FakeSource(280), FakeSource(280), fakeTable(), emptyList(), dir,
                    "http://x/b.mp4", fakeFfmpeg(slow = true).absolutePath, "libx264",
                )
            }
            fail("活跃且未闲置的旧会话仍应返回 BusyException")
        } catch (expected: SessionManager.BusyException) {
        }
        now += SessionManager.STALE_MS + 1
        val second = manager.create("legacy-b") { dir ->
            Session(
                "legacy-b", FakeSource(280), FakeSource(280), fakeTable(), emptyList(), dir,
                "http://x/b.mp4", fakeFfmpeg(slow = false).absolutePath, "libx264",
            )
        }
        assertEquals("legacy-b", second.id)
        assertNull(manager.find("legacy-a"))
        assertTrue(manager.stop("legacy-b"))
        eventually { second.state == Session.State.STOPPED }
    }

    @Test
    fun `文件模式走整文件输入且 seek 复用缓存`() {
        val dir = temp.newFolder("filemode")
        val progress = java.util.Collections.synchronizedList(mutableListOf<Pair<Long, Long>>())
        val target = fileSession(
            fakeFfmpeg(slow = true), dir,
            onProgress = { read, total -> progress += read to total },
        )
        eventually { File(dir, "input.mp4").isFile }
        assertEquals((2L * (1 shl 20)), File(dir, "input.mp4").length())
        eventually { progress.lastOrNull()?.first == 2L * (1 shl 20) }
        assertEquals(2L * (1 shl 20), progress.last().second)
        eventually { File(temp.root, "args-slow.log").readLines().size >= 2 }
        val firstArgs = File(temp.root, "args-slow.log").readLines().last()
        assertTrue(firstArgs.contains("-i ${dir.absolutePath}/input.mp4"))
        assertTrue(firstArgs.contains("-ss 0.0"))
        assertFalse(firstArgs.contains("-f vvc"))
        assertFalse(firstArgs.contains("pipe:0"))
        // 已安全几何（720×1280）不缩放：命令不含 -vf。
        assertFalse(firstArgs.contains("-vf"))
        // seek：缓存文件保留、命令换成吸附后的 -ss（假表 sync=[0,5]、5fps → 1.5s 吸附到 1.0s
        // 关键帧），不重新下载（长度不变即复用）。
        assertTrue(target.seek(1.5))
        eventually { File(temp.root, "args-slow.log").readLines().size >= 4 }
        assertTrue(File(dir, "input.mp4").isFile)
        assertEquals(1.0, Regex("-ss ([0-9.]+)").find(File(temp.root, "args-slow.log").readLines().last())?.groupValues?.get(1)?.toDoubleOrNull() ?: -1.0, 1e-9)
        target.stop()
        assertEquals(Session.State.STOPPED, target.state)
        assertFalse(dir.exists()) // stop 连缓存文件一并清理
    }

    /** 多会话测试后端：只模拟阶段、访问时间和取消，不启动 ffmpeg。 */
    private class TestEntrySession(val entry: SessionEntry) : SessionBackend {
        override val id: String get() = entry.id
        override val alive: Boolean get() = entry.phase != SessionPhase.STOPPED
        override val workDir: java.nio.file.Path get() = entry.workDir
        override val lastAccessMs: Long get() = entry.lastAccessMs
        override fun touch() = entry.touch()
        override fun stop() = entry.cancel()
        override fun seek(offsetSec: Double) = true
        override fun status() = SessionBackendStatus()
    }

    @Test
    fun `文件下载中取消会关闭取流删除残缺文件且不启动 ffmpeg`() {
        val dir = temp.newFolder("cancel-download")
        val entry = SessionEntry("cancel01", "fp", dir.toPath())
        val source = BlockingDownloadSource()
        val script = fakeFfmpeg(slow = true)
        val created = java.util.concurrent.atomic.AtomicReference<Session>()
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val terminated = java.util.Collections.synchronizedList(mutableListOf<Session.State>())
        val starting = AtomicInteger()
        val finished = java.util.concurrent.CountDownLatch(1)
        val worker = Thread {
            try {
                created.set(
                    fileSession(
                        script, dir, source = source,
                        cancelled = entry::isCancelled,
                        onProgress = { read, total ->
                            entry.preparedBytes = read
                            entry.totalBytes = total
                        },
                        onStarting = {
                            starting.incrementAndGet()
                            entry.updatePhase(SessionPhase.STARTING)
                        },
                        onTerminal = { state ->
                            terminated += state
                            entry.updatePhase(
                                if (state == Session.State.COMPLETED) SessionPhase.COMPLETED
                                else SessionPhase.FAILED,
                            )
                        },
                    ),
                )
            } catch (problem: Throwable) {
                failure.set(problem)
            } finally {
                finished.countDown()
            }
        }
        worker.start()
        try {
            assertTrue("第二个下载分块应进入阻塞", source.awaitBlocked())
            eventually { entry.preparedBytes == 1L shl 20 }
            // Task 4 会在真实取流创建后立即注册同一关闭动作；此处验证该接入方式。
            entry.attachCancel { source.close() }
            entry.cancel()
            // 模拟 close 解除阻塞后读取线程才返回；分块后的取消检查必须阻止落盘和启动。
            source.releaseRead()
            assertTrue("Session 构造线程应及时结束", finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(failure.get() is SessionCancelledException)
            assertNull(created.get())
            assertEquals(SessionPhase.STOPPED, entry.phase)
            assertEquals(1, source.closeCount())
            assertEquals(0, starting.get())
            assertEquals(0, terminated.size)
            worker.join(2_000)
            assertFalse(worker.isAlive)
            assertFalse(File(dir, Session.INPUT_FILE).exists())
            assertFalse(File(temp.root, "args-slow.log").exists())
        } finally {
            source.releaseRead()
            entry.cancel()
            finished.await(5, java.util.concurrent.TimeUnit.SECONDS)
            created.get()?.stop()
        }
    }

    @Test
    fun `文件模式超限源按失败处理不起转码`() {
        val dir = temp.newFolder("toobig")
        // 2MB 假源 + 1MB 阈值：ensureInput 首个 1MB 块后即超限中止，不起 ffmpeg。
        val terminals = java.util.Collections.synchronizedList(mutableListOf<Session.State>())
        val target = fileSession(
            fakeFfmpeg(slow = true), dir, limit = 1 shl 20,
            onTerminal = { terminals += it },
        )
        eventually { target.state == Session.State.FAILED }
        assertEquals(listOf(Session.State.FAILED), terminals.toList())
        assertTrue(target.failReason.orEmpty().contains("源体积超限"))
        assertFalse(File(dir, "input.mp4").exists())
        assertFalse(File(temp.root, "args-slow.log").exists()) // ffmpeg 从未启动
    }

    @Test
    fun `pipe 模式初始偏移从对应 RAP 开始并上报基准偏移`() {
        val dir = temp.newFolder("pipe-offset")
        val target = session(fakeFfmpeg(slow = true), dir, initialOffsetSec = 1.0)
        eventually { File(temp.root, "args-slow.log").readLines().size >= 2 }
        assertEquals(5, target.startIdx)
        assertEquals(1.0, target.status().startOffsetSec, 1e-9)
        target.stop()
    }

    @Test
    fun `文件模式初始偏移吸附关键帧并上报基准偏移`() {
        val dir = temp.newFolder("file-offset")
        val target = fileSession(fakeFfmpeg(slow = true), dir, initialOffsetSec = 1.5)
        eventually { File(temp.root, "args-slow.log").readLines().size >= 2 }
        val args = File(temp.root, "args-slow.log").readLines().last()
        assertTrue(args.contains("-ss 1.0"))
        assertEquals(1.0, target.status().startOffsetSec, 1e-9)
        target.stop()
    }

    @Test
    fun `超长初始偏移钳制在片长内`() {
        val dir = temp.newFolder("offset-clamp")
        val target = session(fakeFfmpeg(slow = true), dir, initialOffsetSec = 99.0)
        eventually { File(temp.root, "args-slow.log").readLines().size >= 2 }
        val base = target.status().startOffsetSec
        assertTrue("基准偏移应小于片长：$base", base in 0.0..2.0)
        assertEquals(5, target.startIdx)
        target.stop()
    }
}

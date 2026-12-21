package avianfire

import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.time.Duration
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Очередь передач ([TransferEngine]) на встроенном SSH-сервере: файловая система сервера та же, что у теста, поэтому «сервер» это обычная папка. */
class TransferEngineTest {
    private val user = "tester"
    private val pw = "secret"
    private lateinit var sshd: SshServer
    private lateinit var secrets: SecretStore
    private lateinit var conn: SshConnection
    private lateinit var work: File
    private lateinit var remoteDir: File
    private lateinit var localDir: File

    private class KeychainStub(var value: String? = null) : KeychainAccess {
        override fun read() = value
        override fun write(value: String) { this.value = value }
    }

    @BeforeTest fun setUp() {
        I18n.init("ru")
        val dir = Files.createTempDirectory("xfer")
        work = dir.toFile()
        remoteDir = File(work, "remote").also { it.mkdirs() }
        localDir = File(work, "local").also { it.mkdirs() }
        Servers.useFile(dir.resolve("servers.json"))
        secrets = SecretStore(dir.resolve("secrets.json"), KeychainStub()) { null }
        Tunnels.heartbeat = Duration.ofSeconds(5)
        Tunnels.ui = object : TunnelUi {
            override fun confirmHost(host: String, port: Int, type: String, fingerprint: String, previous: String?) = true
            override fun askSecret(what: String): String? = null
        }
        sshd = SshServer.setUpDefaultServer().also { s ->
            s.host = "127.0.0.1"; s.port = 0
            s.keyPairProvider = KeyPairProvider.wrap(KeyPairGenerator.getInstance("RSA").also { it.initialize(2048) }.generateKeyPair())
            s.passwordAuthenticator = PasswordAuthenticator { u, p, _ -> u == user && p == pw }
            s.publickeyAuthenticator = PublickeyAuthenticator { _, _, _ -> false }
            s.subsystemFactories = listOf(SftpSubsystemFactory.Builder().build())
            s.start()
        }
        val login = Credential(user = user).also { secrets.put(it.secretKey, pw) }
        val srv = Server(name = "local", host = "127.0.0.1", sshPort = sshd.port, login = login)
        val req = TunnelRequest("ssh:${srv.id}", Servers.routeOf(srv), "", srv.name, probeOnly = true, secrets = { secrets.get(it) })
        conn = SshConnection.open(srv, req)
    }

    @AfterTest fun tearDown() {
        runCatching { conn.close() }
        Tunnels.closeAll()
        runCatching { sshd.stop(true) }
        Servers.useFile(null)
        work.deleteRecursively()
    }

    private fun engine(
        open: () -> org.apache.sshd.sftp.client.SftpClient = { conn.newSftp() },
        questions: MutableList<ConflictQuestion> = java.util.Collections.synchronizedList(ArrayList()),
        parallel: Int = 1,
        answer: (ConflictQuestion) -> ConflictAnswer = { ConflictAnswer(Resolution.CANCEL) },
    ) = TransferEngine(open, { q -> questions += q; answer(q) }, retryDelayMs = 10, parallel = parallel)

    private fun wait(vararg jobs: TransferJob) {
        val end = System.currentTimeMillis() + 30_000
        while (jobs.any { !it.state.finished } && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue(jobs.all { it.state.finished }, "не закончились: " + jobs.map { it.state })
    }

    private fun data(n: Int) = Random(7).nextBytes(n)

    @Test fun uploadsAndDownloadsWholeFiles() {
        val bytes = data(3_000_000)
        File(localDir, "a.bin").writeBytes(bytes)
        val e = engine()
        val up = e.uploadAll(listOf(File(localDir, "a.bin")), remoteDir.path).single()
        wait(up)
        assertEquals(TransferState.DONE, up.state, up.error)
        assertContentEquals(bytes, File(remoteDir, "a.bin").readBytes())
        assertFalse(File(remoteDir, "a.bin.part").exists())
        assertEquals(bytes.size.toLong(), up.doneBytes)

        val target = File(work, "dl").also { it.mkdirs() }
        val down = e.downloadAll(listOf(FsEntry("a.bin", File(remoteDir, "a.bin").path, false, bytes.size.toLong(), 0)), target.path).single()
        wait(down)
        assertEquals(TransferState.DONE, down.state, down.error)
        assertContentEquals(bytes, File(target, "a.bin").readBytes())
        assertFalse(File(target, "a.bin.part").exists())
    }

    @Test fun resumesUploadFromPartFile() {
        val bytes = data(2_500_000)
        File(localDir, "big.7z").writeBytes(bytes)
        File(remoteDir, "big.7z.part").writeBytes(bytes.copyOf(1_000_000))
        val asked = ArrayList<ConflictQuestion>()
        val e = engine(questions = asked) { ConflictAnswer(Resolution.RESUME) }
        val job = e.uploadAll(listOf(File(localDir, "big.7z")), remoteDir.path).single()
        wait(job)
        assertEquals(TransferState.DONE, job.state, job.error)
        assertEquals(listOf(ConflictKind.PARTIAL), asked.map { it.kind })
        assertEquals(1_000_000L, asked.single().existingSize)
        assertContentEquals(bytes, File(remoteDir, "big.7z").readBytes())
        assertFalse(File(remoteDir, "big.7z.part").exists())
    }

    @Test fun resumesDownloadFromPartFile() {
        val bytes = data(2_500_000)
        File(remoteDir, "big.7z").writeBytes(bytes)
        File(localDir, "big.7z.part").writeBytes(bytes.copyOf(777_777))
        val asked = ArrayList<ConflictQuestion>()
        val e = engine(questions = asked) { ConflictAnswer(Resolution.RESUME) }
        val job = e.downloadAll(listOf(FsEntry("big.7z", File(remoteDir, "big.7z").path, false, bytes.size.toLong(), 0)), localDir.path).single()
        wait(job)
        assertEquals(TransferState.DONE, job.state, job.error)
        assertEquals(listOf(ConflictKind.PARTIAL), asked.map { it.kind })
        assertContentEquals(bytes, File(localDir, "big.7z").readBytes())
        assertFalse(File(localDir, "big.7z.part").exists())
    }

    @Test fun restartIgnoresPartFile() {
        val bytes = data(500_000)
        File(remoteDir, "f.bin").writeBytes(bytes)
        File(localDir, "f.bin.part").writeBytes(ByteArray(100_000) { 1 })
        val e = engine { ConflictAnswer(Resolution.RESTART) }
        val job = e.downloadAll(listOf(FsEntry("f.bin", File(remoteDir, "f.bin").path, false, bytes.size.toLong(), 0)), localDir.path).single()
        wait(job)
        assertContentEquals(bytes, File(localDir, "f.bin").readBytes())
    }

    @Test fun existingFileCanBeSkippedOrReplaced() {
        File(localDir, "a.txt").writeText("новое содержимое")
        File(remoteDir, "a.txt").writeText("старое")
        val asked = ArrayList<ConflictQuestion>()
        var resolution = Resolution.SKIP
        val e = engine(questions = asked) { ConflictAnswer(resolution) }
        val skipped = e.uploadAll(listOf(File(localDir, "a.txt")), remoteDir.path).single()
        wait(skipped)
        assertEquals(TransferState.SKIPPED, skipped.state)
        assertEquals("старое", File(remoteDir, "a.txt").readText())
        assertEquals(ConflictKind.EXISTS, asked.single().kind)

        resolution = Resolution.REPLACE
        val replaced = e.uploadAll(listOf(File(localDir, "a.txt")), remoteDir.path).single()
        wait(replaced)
        assertEquals(TransferState.DONE, replaced.state, replaced.error)
        assertEquals("новое содержимое", File(remoteDir, "a.txt").readText())
        assertFalse(File(remoteDir, "a.txt.part").exists())
    }

    @Test fun answerForAllIsAskedOnce() {
        for (n in 1..3) { File(localDir, "f$n.txt").writeText("new$n"); File(remoteDir, "f$n.txt").writeText("old") }
        val asked = ArrayList<ConflictQuestion>()
        val e = engine(questions = asked) { ConflictAnswer(Resolution.REPLACE, applyToAll = true) }
        val jobs = e.uploadAll((1..3).map { File(localDir, "f$it.txt") }, remoteDir.path)
        wait(*jobs.toTypedArray())
        assertEquals(1, asked.size)
        for (n in 1..3) assertEquals("new$n", File(remoteDir, "f$n.txt").readText())
    }

    @Test fun cancelInDialogStopsOnlyThisJob() {
        File(localDir, "a.txt").writeText("x"); File(localDir, "b.txt").writeText("y")
        File(remoteDir, "a.txt").writeText("old")
        val e = engine { ConflictAnswer(Resolution.CANCEL) }
        val jobs = e.uploadAll(listOf(File(localDir, "a.txt"), File(localDir, "b.txt")), remoteDir.path)
        wait(*jobs.toTypedArray())
        assertEquals(TransferState.PAUSED, jobs[0].state)
        assertEquals(TransferState.DONE, jobs[1].state)
        assertEquals("old", File(remoteDir, "a.txt").readText())
    }

    @Test fun folderUploadCountsFilesAndContinuesAfterFileError() {
        val tree = File(localDir, "tree").also { File(it, "sub/deep").mkdirs() }
        File(tree, "one.txt").writeText("1")
        File(tree, "sub/two.txt").writeBytes(data(70_000))
        File(tree, "sub/deep/three.txt").writeBytes(data(5))
        val locked = File(tree, "sub/locked.txt").also { it.writeText("secret"); it.setReadable(false) }
        val unreadable = !locked.canRead()
        val e = engine()
        val job = e.uploadAll(listOf(tree), remoteDir.path).single()
        wait(job)
        assertEquals(4, job.totalFiles)
        assertEquals(if (unreadable) 3 else 4, job.doneFiles)
        assertEquals(if (unreadable) TransferState.FAILED else TransferState.DONE, job.state)
        if (unreadable) assertEquals(1, job.failedFiles)
        assertEquals("1", File(remoteDir, "tree/one.txt").readText())
        assertContentEquals(File(tree, "sub/two.txt").readBytes(), File(remoteDir, "tree/sub/two.txt").readBytes())
        assertEquals(5, File(remoteDir, "tree/sub/deep/three.txt").length())
        locked.setReadable(true)
    }

    @Test fun folderDownloadRecreatesTree() {
        val tree = File(remoteDir, "tree").also { File(it, "a/b").mkdirs() }
        File(tree, "x.txt").writeText("x")
        File(tree, "a/b/y.txt").writeBytes(data(40_000))
        val e = engine()
        val job = e.downloadAll(listOf(FsEntry("tree", tree.path, true, 0, 0)), localDir.path).single()
        wait(job)
        assertEquals(TransferState.DONE, job.state, job.error)
        assertEquals(2, job.totalFiles)
        assertEquals(40_001L, job.totalBytes)
        assertContentEquals(File(tree, "a/b/y.txt").readBytes(), File(localDir, "tree/a/b/y.txt").readBytes())
    }

    @Test fun reconnectsAfterConnectionDrop() {
        val bytes = data(300_000)
        File(localDir, "r.bin").writeBytes(bytes)
        var failures = 1
        val e = engine(open = { if (failures-- > 0) throw java.io.IOException("обрыв") else conn.newSftp() })
        val job = e.uploadAll(listOf(File(localDir, "r.bin")), remoteDir.path).single()
        wait(job)
        assertEquals(TransferState.DONE, job.state, job.error)
        assertContentEquals(bytes, File(remoteDir, "r.bin").readBytes())
    }

    @Test fun givesUpAfterRepeatedDrops() {
        File(localDir, "r.bin").writeText("z")
        val e = engine(open = { throw java.io.IOException("нет связи") })
        val job = e.uploadAll(listOf(File(localDir, "r.bin")), remoteDir.path).single()
        wait(job)
        assertEquals(TransferState.FAILED, job.state)
        assertEquals("нет связи", job.error)
    }

    @Test fun cancelQueuedJobRemovesItFromQueue() {
        for (n in 1..2) File(localDir, "q$n.bin").writeBytes(data(1_000_000))
        val gate = java.util.concurrent.CountDownLatch(1)
        // первая задача ждёт ответа на вопрос, пока вторая стоит в очереди
        File(remoteDir, "q1.bin").writeText("old")
        val e = engine { gate.await(); ConflictAnswer(Resolution.REPLACE) }
        val jobs = e.uploadAll(listOf(File(localDir, "q1.bin"), File(localDir, "q2.bin")), remoteDir.path)
        Thread.sleep(300)
        assertEquals(TransferState.QUEUED, jobs[1].state)
        e.cancel(jobs[1])
        assertEquals(TransferState.PAUSED, jobs[1].state)
        gate.countDown()
        wait(*jobs.toTypedArray())
        assertEquals(TransferState.DONE, jobs[0].state, jobs[0].error)
        assertFalse(File(remoteDir, "q2.bin").exists())
    }

    @Test fun failedJobCanBeResumedInTheSameRow() {
        val bytes = data(2_000_000)
        File(localDir, "big.7z").writeBytes(bytes)
        File(remoteDir, "big.7z.part").writeBytes(bytes.copyOf(800_000))
        var online = false
        val asked = ArrayList<ConflictQuestion>()
        val e = engine(open = { if (online) conn.newSftp() else throw java.io.IOException("нет связи") }, questions = asked)
        val job = e.uploadAll(listOf(File(localDir, "big.7z")), remoteDir.path).single()
        wait(job)
        assertEquals(TransferState.FAILED, job.state)
        assertTrue(job.interrupted)
        assertTrue(e.hasRetryable())
        assertEquals(1, e.jobs.size)

        online = true
        e.retry(job)
        wait(job)
        assertEquals(TransferState.DONE, job.state, job.error)
        assertTrue(asked.isEmpty(), "докачка по кнопке не должна спрашивать: $asked")
        assertContentEquals(bytes, File(remoteDir, "big.7z").readBytes())
        assertEquals(1, e.jobs.size, "строка осталась одна")
        assertEquals(bytes.size.toLong(), job.doneBytes)
    }

    @Test fun retryOfFolderSkipsFinishedFilesAndRedoesFailedOnes() {
        val tree = File(localDir, "tree").also { File(it, "sub").mkdirs() }
        File(tree, "one.txt").writeText("1")
        val locked = File(tree, "sub/locked.txt").also { it.writeText("secret"); it.setReadable(false) }
        if (locked.canRead()) return // права не действуют (например, суперпользователь)
        val e = engine()
        val job = e.uploadAll(listOf(tree), remoteDir.path).single()
        wait(job)
        assertEquals(TransferState.FAILED, job.state)
        assertFalse(job.interrupted)
        assertEquals(1, job.failedFiles)
        locked.setReadable(true)
        e.retry(job)
        wait(job)
        assertEquals(TransferState.DONE, job.state, job.error)
        assertEquals("secret", File(remoteDir, "tree/sub/locked.txt").readText())
        assertEquals(2, job.doneFiles)
        assertEquals(job.totalBytes, job.doneBytes)
    }

    @Test fun cancelledJobKeepsPartAndResumes() {
        val bytes = data(4_000_000)
        File(localDir, "c.bin").writeBytes(bytes)
        val e = engine()
        val job = e.uploadAll(listOf(File(localDir, "c.bin")), remoteDir.path).single()
        // отмена, как только пошёл прогресс
        val end = System.currentTimeMillis() + 10_000
        while (job.doneBytes == 0L && !job.state.finished && System.currentTimeMillis() < end) Thread.sleep(1)
        e.cancel(job)
        wait(job)
        if (job.state == TransferState.DONE) return // успела закончиться до отмены
        assertEquals(TransferState.PAUSED, job.state)
        assertTrue(job.interrupted)
        e.retry(job)
        wait(job)
        assertEquals(TransferState.DONE, job.state, job.error)
        assertContentEquals(bytes, File(remoteDir, "c.bin").readBytes())
    }

    @Test fun sameTransferStartedAgainReplacesFailedRow() {
        File(localDir, "z.txt").writeText("z")
        var online = false
        val e = engine(open = { if (online) conn.newSftp() else throw java.io.IOException("нет связи") })
        val first = e.uploadAll(listOf(File(localDir, "z.txt")), remoteDir.path).single()
        wait(first)
        assertEquals(TransferState.FAILED, first.state)
        online = true
        val second = e.uploadAll(listOf(File(localDir, "z.txt")), remoteDir.path).single()
        wait(second)
        assertEquals(TransferState.DONE, second.state, second.error)
        assertEquals(listOf(second), e.jobs)
    }

    @Test fun parallelTransfersRunAtTheSameTimeAndAskOnce() {
        val names = (1..4).map { "p$it.bin" }
        for (n in names) { File(localDir, n).writeBytes(data(1_500_000)); File(remoteDir, n).writeText("old") }
        val asked = ArrayList<ConflictQuestion>()
        val e = engine(questions = asked, parallel = 2) { Thread.sleep(300); ConflictAnswer(Resolution.REPLACE, applyToAll = true) }
        val jobs = e.uploadAll(names.map { File(localDir, it) }, remoteDir.path)
        var maxRunning = 0
        val end = System.currentTimeMillis() + 30_000
        while (jobs.any { !it.state.finished } && System.currentTimeMillis() < end) {
            maxRunning = maxOf(maxRunning, jobs.count { it.state == TransferState.RUNNING })
            Thread.sleep(5)
        }
        wait(*jobs.toTypedArray())
        assertTrue(jobs.all { it.state == TransferState.DONE }, jobs.joinToString { it.state.toString() + it.error })
        assertEquals(1, asked.size, "ответ «ко всем» снимает остальные вопросы")
        assertEquals(2, maxRunning, "ровно две передачи одновременно")
        for (n in names) assertContentEquals(File(localDir, n).readBytes(), File(remoteDir, n).readBytes())
    }

    @Test fun parallelCountCanBeChangedLive() {
        val e = engine(parallel = 1)
        e.setParallel(3)
        e.setParallel(1)
        File(localDir, "a.txt").writeText("a")
        val job = e.uploadAll(listOf(File(localDir, "a.txt")), remoteDir.path).single()
        wait(job)
        assertEquals(TransferState.DONE, job.state, job.error)
    }

    @Test fun cancellingRunningJobClosesItsChannelAndShowsNote() {
        File(localDir, "slow.bin").writeBytes(data(2_000_000))
        val e = engine(open = { conn.newSftp() })
        val job = e.uploadAll(listOf(File(localDir, "slow.bin")), remoteDir.path).single()
        val end = System.currentTimeMillis() + 10_000
        while (job.client == null && !job.state.finished && System.currentTimeMillis() < end) Thread.sleep(1)
        e.cancel(job)
        if (job.state.finished && job.state == TransferState.DONE) return
        assertTrue(job.note.isNotEmpty() || job.state.finished, "сразу после отмены есть пометка")
        wait(job)
        assertEquals(TransferState.PAUSED, job.state, job.error)
        assertTrue(job.interrupted)
    }

    @Test fun reconnectNoteShowsReasonAndAttempt() {
        File(localDir, "n.txt").writeText("n")
        val notes = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
        lateinit var job: TransferJob
        val e = TransferEngine({ Thread.sleep(300); throw java.io.IOException("Timed out after 20000 msec") }, { ConflictAnswer(Resolution.CANCEL) }, retryDelayMs = 600)
        job = e.uploadAll(listOf(File(localDir, "n.txt")), remoteDir.path).single()
        val end = System.currentTimeMillis() + 15_000
        while (!job.state.finished && System.currentTimeMillis() < end) { job.note.takeIf { it.isNotEmpty() }?.let { notes += it }; Thread.sleep(20) }
        assertEquals(TransferState.FAILED, job.state)
        assertTrue(notes.any { "Timed out after 20000 msec" in it && "1 из 3" in it }, notes.toString())
        assertTrue(notes.any { "Переподключение, попытка 2 из 3" in it }, notes.toString())
    }
}

package avianfire

import com.jediterm.core.util.TermSize
import com.jediterm.terminal.TtyConnector
import org.apache.sshd.client.channel.ChannelShell
import org.apache.sshd.client.channel.ClientChannelEvent
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.sftp.client.SftpClient
import org.apache.sshd.sftp.client.SftpClientFactory
import java.io.InputStreamReader
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/*
 * Сессия сервера SSH для терминала и файлов (SFTP). Цепочка звеньев, вход, отпечатки хостов и восстановление после обрыва те же, что у
 * туннелей до Firebird (`Tunnels`, ключ `ssh:<id>`): терминалы и файлы одного сервера делят одну цепочку, а каждому терминалу и SFTP
 * достаётся свой канал на последнем звене.
 */

/** Соединение с сервером SSH: ссылка на цепочку, пока открыта панель сервера. Не создавать в потоке интерфейса ([open] ждёт сеть и диалоги). */
class SshConnection private constructor(val server: Server, private val lease: TunnelLease) : AutoCloseable {
    private val tunnel get() = lease.tunnel
    @Volatile private var sftp: SftpClient? = null

    /** Слушатели обрыва цепочки (вызываются из потока SSH). */
    val onBroken get() = tunnel.onBroken

    /** Причина обрыва; `null`, пока цепочка жива. */
    val brokenReason: String? get() = tunnel.broken

    val alive: Boolean get() = tunnel.alive()

    /** Сессия последнего звена; оборванную цепочку чинит (не из потока интерфейса). */
    fun session(): ClientSession {
        tunnel.ensure()
        return tunnel.lastSession() ?: throw TunnelException(t("ssh.notConnected", server.name))
    }

    /** Новый терминал: канал с псевдотерминалом размером [size]. */
    fun openShell(size: TermSize): SshTtyConnector = SshTtyConnector(this, server.name, size)

    /** Общий клиент SFTP сервера (один канал на все операции; при обрыве канала открывается заново). Вызовы только не из потока интерфейса. */
    @Synchronized
    fun files(): SftpClient {
        val cur = sftp
        if (cur != null && cur.isOpen && alive) return cur
        runCatching { cur?.close() }
        return SftpClientFactory.instance().createSftpClient(session()).also { sftp = it }
    }

    /** Новый отдельный канал SFTP (для передачи файлов: у каждой передачи свой, закрывает её владелец). Не из потока интерфейса. */
    fun newSftp(): SftpClient = SftpClientFactory.instance().createSftpClient(session())

    /** Забывает общий канал SFTP (после ошибки, чтобы следующая операция открыла новый). */
    @Synchronized
    fun resetFiles() {
        runCatching { sftp?.close() }
        sftp = null
    }

    override fun close() {
        resetFiles()
        lease.close()
    }

    companion object {
        /** Поднимает цепочку до [server] (может ждать диалоги доверия и пароля). */
        fun open(server: Server, request: TunnelRequest = Servers.requestOf(server)): SshConnection = SshConnection(server, Tunnels.acquire(request))
    }
}

/** Терминал JediTerm поверх канала shell сервера SSH. */
class SshTtyConnector internal constructor(private val conn: SshConnection, private val title: String, size: TermSize) : TtyConnector {
    private val channel: ChannelShell = conn.session().createShellChannel().also { ch ->
        ch.setupSensibleDefaultPty()
        ch.ptyType = "xterm-256color"
        ch.ptyColumns = size.columns
        ch.ptyLines = size.rows
        ch.setEnv("LANG", "en_US.UTF-8")
        ch.open().verify(ConnectGuard.seconds.toLong(), TimeUnit.SECONDS)
    }
    private val out = channel.invertedIn
    private val reader = InputStreamReader(channel.invertedOut, Charsets.UTF_8)

    init {
        // у псевдотерминала ошибки идут в общий поток; если сервер всё же шлёт их отдельно, их надо вычитывать, иначе окно канала встанет
        val err = channel.invertedErr
        Thread({ runCatching { val b = ByteArray(4096); while (err.read(b) >= 0) { } } }, "ssh-shell-err").apply { isDaemon = true }.start()
    }

    override fun read(buf: CharArray, offset: Int, length: Int): Int = reader.read(buf, offset, length)
    override fun write(bytes: ByteArray) { out.write(bytes); out.flush() }
    override fun write(string: String) = write(string.toByteArray(Charsets.UTF_8))
    override fun isConnected(): Boolean = channel.isOpen
    override fun ready(): Boolean = reader.ready()
    override fun getName(): String = title

    override fun resize(termSize: TermSize) {
        runCatching { channel.sendWindowChange(termSize.columns, termSize.rows) }
    }

    override fun waitFor(): Int {
        channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 0)
        return channel.exitStatus ?: 0
    }

    override fun close() {
        runCatching { channel.close(false) }
    }
}

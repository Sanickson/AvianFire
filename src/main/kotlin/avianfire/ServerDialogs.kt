package avianfire

import java.awt.Color
import java.awt.Window
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JTextField
import javax.swing.JCheckBox

/*
 * Окна правки сервера, сервера БД, записи связки ключей и собственного SSH-маршрута базы (docs/ssh/servers-tunnels.md).
 * Каждое возвращает изменённый или новый объект (уже записанный в [Servers]) или `null` по «Отмена».
 */
object ServerDialogs {
    /** Звенья цепочки до [via] (внешние сначала), с прокси только у первого. */
    private fun hopsOf(via: Server?): List<HopSpec> =
        via?.let { Servers.chain(it).mapIndexed { i, s -> HopSpec(s.host, s.sshPort, s.login, if (i == 0) Servers.accessSpec(s.proxyId, s.vpnId) else null) } }.orEmpty()

    // ------------------------------------------------------------------------------------------ сервер

    fun editServer(parent: Window?, existing: Server?, template: Server? = null): Server? {
        val src = existing ?: template
        val name = JTextField((src?.name.orEmpty().let { if (existing == null && template != null) "$it (${t("db.copySuffix")})" else it }), 24)
        val host = JTextField(src?.host.orEmpty())
        val port = JTextField((src?.sshPort ?: 22).toString()).apply { columns = 6 }
        lateinit var applyVia: () -> Unit
        val via = PickField(
            ServerTiles.servers.withRows { Servers.servers.filter { existing == null || (it.id != existing.id && Servers.canVia(existing, it)) }.sortedBy { it.name.lowercase() } },
            { parent }, optional = true, noneText = t("srv.via.none"), initial = src?.viaId?.takeIf { it.isNotEmpty() }?.let { Servers.server(it) },
        ) { applyVia() }
        // цвет метки сервера в верхней строке окна
        var color: String? = src?.color
        val colorButton = JButton()
        fun showColor() {
            colorButton.text = color ?: t("db.color.none")
            colorButton.background = color?.let { runCatching { java.awt.Color.decode(it) }.getOrNull() }
        }
        showColor()
        colorButton.addActionListener {
            val chosen = ColorPicker.choose(parent, t("db.color"), color?.let { runCatching { java.awt.Color.decode(it) }.getOrNull() })
            if (chosen != null) { color = String.format("#%02X%02X%02X", chosen.red, chosen.green, chosen.blue); showColor() }
        }
        val colorPanel = javax.swing.JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)).apply {
            add(colorButton); add(javax.swing.Box.createHorizontalStrut(6)); add(JButton(t("db.color.clear")).apply { addActionListener { color = null; showColor() } })
        }
        val g = FormGrid()
        g.row(t("db.name"), name, 0)
        g.row(t("db.color"), colorPanel)
        g.row(t("srv.host"), g.pair(host, t("srv.sshPort"), port))
        g.row(t("srv.via"), via.panel)
        g.heading(t("srv.sshLogin"))
        val login = CredentialPanel(false, true, false, g) { parent }
        src?.let { login.load(it.login, clone = existing == null) }
        val sudo = Ui.passwordField(18, src?.sudoSecretId?.takeIf { it.isNotEmpty() }?.let { SecretStore.app.get(it) }.orEmpty())
        g.row(t("srv.sudo"), sudo)
        g.note(t("srv.sudo.note"))
        val route = RouteChoice(src?.proxyId.orEmpty(), src?.vpnId.orEmpty(), g) { parent }
        applyVia = { route.block(if (via.value != null) t("srv.route.viaBlocked") else null) }
        applyVia()

        val check = JButton(t("srv.check"))
        val dialog = ServerFormDialog(parent, t(if (existing == null) "srv.title.addServer" else "srv.title.editServer"), g.panel, check)
        check.addActionListener {
            val p = login.problem() ?: portProblem(port.text)
            if (host.text.isBlank()) return@addActionListener dialog.error(t("srv.err.host"))
            if (p != null) return@addActionListener dialog.error(p)
            route.problem()?.let { return@addActionListener dialog.error(it) }
            val sshPort = port.text.trim().toInt()
            val viaServer = via.value
            val (cred, credLookup) = login.draft()
            val px = Servers.accessSpec(route.proxyId, route.vpnId)
            runCheck(dialog, check) {
                val hops = hopsOf(viaServer) + HopSpec(host.text.trim(), sshPort, cred, if (viaServer == null) px else null)
                // цель: сам SSH-порт этого сервера (проверка, что вход выполнен и канал открывается)
                val route = RouteSpec(hops.toMutableList(), DbServer.AUTO_PORT, "", sshPort)
                // только вход по цепочке: от самого сервера не требуется пересылка портов (она нужна серверам, через которые идут дальше)
                val req = TunnelRequest("check:${UUID.randomUUID()}", route, "127.0.0.1", host.text.trim(), {}, credLookup, probeOnly = true)
                Tunnels.acquire(req).use { lease ->
                    if (!lease.tunnel.check()) error(lease.tunnel.checkFailure ?: t("tunnel.notAlive"))
                    t("srv.check.server.ok", host.text.trim(), hops.size)
                }
            }
        }
        val accepted = dialog.show {
            when {
                name.text.isBlank() -> t("srv.err.name")
                host.text.isBlank() -> t("srv.err.host")
                else -> portProblem(port.text) ?: login.problem() ?: route.problem()
            }
        }
        if (!accepted) return null
        val s = existing ?: Server()
        s.name = name.text.trim(); s.host = host.text.trim(); s.sshPort = port.text.trim().toInt()
        s.viaId = via.value?.id.orEmpty()
        s.color = color
        if (!login.apply(s.login)) warnSecret(parent)
        val sudoText = String(sudo.password)
        if (sudoText.isEmpty()) {
            s.sudoSecretId.takeIf { it.isNotEmpty() }?.let { SecretStore.app.remove(it) }
            s.sudoSecretId = ""
        } else {
            // у копии сервера (шаблон) свой секрет: общий id удалил бы пароль у исходного сервера
            if (s.sudoSecretId.isEmpty() || s.sudoSecretId == src?.sudoSecretId && existing == null) s.sudoSecretId = UUID.randomUUID().toString()
            if (!SecretStore.app.put(s.sudoSecretId, sudoText)) warnSecret(parent)
        }
        // за другим сервером SSH ни прокси, ни VPN не действуют; прежний прокси запоминается
        if (s.viaId.isEmpty()) { s.proxyId = route.proxyId; s.vpnId = route.vpnId } else s.vpnId = ""
        if (existing == null) Servers.book().servers += s
        Servers.save()
        return s
    }

    // ------------------------------------------------------------------------------------------ проброс

    fun editForward(parent: Window?, existing: PortForward?, template: PortForward? = null): PortForward? {
        if (Servers.servers.isEmpty() && Servers.vpns.isEmpty()) {
            JOptionPane.showMessageDialog(parent, t("srv.err.noServers.forward"), t("srv.title.addForward"), JOptionPane.INFORMATION_MESSAGE)
            return null
        }
        val src = existing ?: template
        val name = JTextField((src?.name.orEmpty().let { if (existing == null && template != null) "$it (${t("db.copySuffix")})" else it }), 24)
        val server = PickField(
            ServerTiles.servers, { parent }, noneText = t("srv.pick.server"),
            // у нового туннеля по умолчанию последний добавленный сервер SSH (новые записи дописываются в конец списка)
            initial = src?.serverId?.let { Servers.server(it) } ?: Servers.servers.lastOrNull(),
        )
        val vpn = PickField(ServerTiles.vpns, { parent }, noneText = t("vpn.pick"), initial = Servers.vpn(src?.vpnId.orEmpty()))
        // через что идёт проброс
        val kind = JComboBox(arrayOf(t("srv.server"), t("vpn.title")))
        kind.selectedIndex = if (src?.vpnId?.isNotEmpty() == true || Servers.servers.isEmpty()) 1 else 0
        val via = javax.swing.JPanel(java.awt.CardLayout()).apply { isOpaque = false; add(server.panel, "0"); add(vpn.panel, "1") }
        fun viaVpn() = kind.selectedIndex == 1
        // локальный порт всегда конкретный; у нового туннеля поле пустое, порт подставляется кнопкой
        val local = JTextField(existing?.localPort?.takeUnless { it.equals(AUTO_PORT, true) }.orEmpty(), 8)
        val findPort = JButton(t("srv.forward.local.find")).apply {
            toolTipText = t("srv.forward.local.find.tip")
            addActionListener { runCatching { Servers.nextTunnelPort(Servers.forwards.filter { it.id != existing?.id }) }.onSuccess { local.text = it.toString() } }
        }
        val localRow = javax.swing.JPanel(java.awt.GridBagLayout()).apply {
            isOpaque = false
            add(local, java.awt.GridBagConstraints().apply { gridx = 0 })
            add(findPort, java.awt.GridBagConstraints().apply { gridx = 1; insets = java.awt.Insets(0, 6, 0, 0) })
            add(javax.swing.Box.createHorizontalGlue(), java.awt.GridBagConstraints().apply { gridx = 2; weightx = 1.0 })
        }
        val remoteHost = JTextField(src?.remoteHost.orEmpty())
        val remotePort = JTextField((src?.remotePort ?: 3050).toString()).apply { columns = 6 }
        val g = FormGrid()
        g.row(t("db.name"), name, 0)
        // под названием: слева тип, справа выбор самого сервера или VPN
        g.row(t("srv.forward.server"), javax.swing.JPanel(java.awt.BorderLayout(8, 0)).apply { isOpaque = false; add(kind, java.awt.BorderLayout.WEST); add(via) })
        g.row(t("srv.forward.local"), localRow)
        g.note(t("srv.forward.local.note"))
        g.row(t("srv.forward.remote"), g.pair(remoteHost, t("db.port"), remotePort))
        val remoteNote = FormGrid.noteLabel("")
        g.alone(remoteNote, 2)
        fun showKind() {
            (via.layout as java.awt.CardLayout).show(via, kind.selectedIndex.toString())
            // две строки в обоих случаях: высота окна при переключении не меняется
            remoteNote.text = "<html><body style='width:330px'>${t(if (viaVpn()) "srv.forward.remote.vpnNote" else "srv.forward.remote.note")}</body></html>"
        }
        kind.addActionListener { showKind() }
        showKind()
        val check = JButton(t("srv.check"))
        val dialog = ServerFormDialog(parent, t(if (existing == null) "srv.title.addForward" else "srv.title.editForward"), g.panel, check)
        fun problem(): String? = when {
            name.text.isBlank() -> t("srv.err.name")
            !viaVpn() && server.value == null -> t("srv.err.server")
            viaVpn() && vpn.value == null -> t("srv.route.err.vpn")
            viaVpn() && remoteHost.text.isBlank() -> t("srv.err.host")
            tunnelProblem(local.text) != null -> tunnelProblem(local.text)
            Servers.forwards.firstOrNull { it.id != existing?.id && it.fixedPort == local.text.trim().toInt() } != null ->
                t("srv.err.tunnelPortUsed", Servers.forwards.first { it.id != existing?.id && it.fixedPort == local.text.trim().toInt() }.name)
            Servers.vpns.any { it.port == local.text.trim().toInt() } -> t("vpn.err.portUsed")
            else -> portProblem(remotePort.text)
        }
        fun draft() = PortForward(
            id = existing?.id ?: "draft", name = name.text.trim(), serverId = if (viaVpn()) "" else server.value!!.id, vpnId = if (viaVpn()) vpn.value!!.id else "",
            localPort = local.text.trim(), remoteHost = remoteHost.text.trim(), remotePort = remotePort.text.trim().toInt(),
        )
        check.addActionListener {
            problem()?.let { return@addActionListener dialog.error(it) }
            val f = draft()
            runCheck(dialog, check) {
                // проброс уже открыт (вручную или базами): проверяется он сам, иначе занятый порт мешал бы второму подъёму
                val open = existing?.let { Tunnels.find("fwd:${it.id}") }
                if (open != null) {
                    if (!open.check()) error(open.checkFailure ?: t("tunnel.notAlive"))
                    return@runCheck t("srv.check.forward.open", open.port)
                }
                val base = Servers.requestOf(f)
                Tunnels.acquire(TunnelRequest("check:${UUID.randomUUID()}", base.route, "", f.name)).use { lease ->
                    if (!lease.tunnel.check()) error(lease.tunnel.checkFailure ?: t("srv.check.noFirebird", f.remotePort))
                    t("srv.check.forward.ok", lease.port, Servers.targetHost(f), f.remotePort)
                }
            }
        }
        if (!dialog.show { problem() }) return null
        val f = existing ?: PortForward()
        val d = draft()
        f.name = d.name; f.serverId = d.serverId; f.vpnId = d.vpnId; f.localPort = d.localPort; f.remoteHost = d.remoteHost; f.remotePort = d.remotePort
        if (existing == null) Servers.book().forwards += f
        Servers.save()
        return f
    }

    // ------------------------------------------------------------------------------------------ сервер БД

    fun editDbServer(parent: Window?, existing: DbServer?, template: DbServer? = null): DbServer? {
        val src = existing ?: template
        val name = JTextField((src?.name.orEmpty().let { if (existing == null && template != null) "$it (${t("db.copySuffix")})" else it }), 24)
        lateinit var applyVia: () -> Unit
        val via = PickField(
            ServerTiles.forwards, { parent }, optional = true, noneText = t("srv.dbServer.direct"),
            initial = src?.forwardId?.takeIf { it.isNotEmpty() }?.let { id -> Servers.forwards.firstOrNull { it.id == id } },
        ) { applyVia() }
        val host = JTextField(src?.host.orEmpty())
        val port = JTextField((src?.fbPort ?: 3050).toString()).apply { columns = 6 }
        val engines = JComboBox(Engines.all().toTypedArray()).apply { selectedItem = Engines.byId(src?.engine) }
        val g = FormGrid()
        g.row(t("db.name"), name, 0)
        g.row(t("srv.dbServer.via"), via.panel)
        g.row(t("srv.dbServer.address"), g.pair(host, t("db.port"), port))
        val missingDrivers = DriverDownloads.all.filter { !DriverDownloads.installed(it) }
        if (Engines.all().size > 1 || missingDrivers.isNotEmpty()) g.row(t("db.engine"), g.left(engines))
        for (d in missingDrivers) g.alone(g.left(JButton(t("driver.download", d.title)).apply {
            toolTipText = t("driver.download.note", d.note)
            addActionListener { downloadDriver(d, this, engines) }
        }), 4)
        g.heading(t("srv.defaultLogin"))
        val login = CredentialPanel(true, true, false, g) { parent }
        src?.let { login.load(it.login, clone = existing == null) }
        val route = RouteChoice(src?.proxyId.orEmpty(), src?.vpnId.orEmpty(), g) { parent }
        applyVia = {
            val f = via.value
            host.isEnabled = f == null; port.isEnabled = f == null
            route.block(if (f != null) t("srv.route.forwardBlocked") else null)
            if (f != null) { host.text = Servers.targetHost(f); port.text = f.remotePort.toString() }
        }
        applyVia()

        val check = JButton(t("srv.check"))
        val dialog = ServerFormDialog(parent, t(if (existing == null) "srv.title.addDbServer" else "srv.title.editDbServer"), g.panel, check)
        fun problem(): String? = when {
            name.text.isBlank() -> t("srv.err.name")
            via.value == null && host.text.isBlank() -> t("srv.err.host")
            else -> portProblem(port.text) ?: login.problem() ?: route.problem()
        }
        check.addActionListener {
            problem()?.let { return@addActionListener dialog.error(it) }
            val f = via.value
            val px = Servers.accessSpec(route.proxyId, route.vpnId)
            val h = host.text.trim(); val p = port.text.trim().toInt()
            runCheck(dialog, check) {
                when {
                    f != null -> Tunnels.acquire(Servers.requestOf(f)).use { lease ->
                        if (!lease.tunnel.check()) error(lease.tunnel.checkFailure ?: t("srv.check.noFirebird", f.remotePort))
                        t("srv.check.dbserver.ok", lease.port)
                    }
                    px != null -> {
                        val req = TunnelRequest("check:${UUID.randomUUID()}", RouteSpec(mutableListOf(), AUTO_PORT, "", p, px), h, name.text)
                        Tunnels.acquire(req).use { lease ->
                            if (!lease.tunnel.check()) error(lease.tunnel.checkFailure ?: t("srv.check.noFirebird", p))
                            t("srv.check.proxy.ok", h, p)
                        }
                    }
                    else -> {
                        // прямое подключение без прокси: порт Firebird открыт?
                        Socket().use { it.connect(InetSocketAddress(h, p), ConnectGuard.seconds * 1000) }
                        t("srv.check.direct.ok", h, p)
                    }
                }
            }
        }
        if (!dialog.show { problem() }) return null
        val d = existing ?: DbServer()
        val chosen = via.value
        d.name = name.text.trim(); d.forwardId = chosen?.id.orEmpty()
        if (chosen == null) { d.host = host.text.trim(); d.fbPort = port.text.trim().toInt() } else { d.host = ""; d.fbPort = 3050 }
        d.engine = (engines.selectedItem as? Engine)?.id ?: Engines.DEFAULT_ID
        if (!login.apply(d.login)) warnSecret(parent)
        if (chosen == null) { d.proxyId = route.proxyId; d.vpnId = route.vpnId } else d.vpnId = ""
        if (existing == null) Servers.book().dbServers += d
        Servers.save()
        return d
    }

    // ------------------------------------------------------------------------------------------ прокси

    fun editProxy(parent: Window?, existing: ProxyEntry?, template: ProxyEntry? = null): ProxyEntry? {
        val src = existing ?: template
        val name = JTextField((src?.name.orEmpty().let { if (existing == null && template != null) "$it (${t("db.copySuffix")})" else it }), 24)
        val g = FormGrid()
        g.row(t("db.name"), name, 0)
        val panel = ProxyPanel(g) { parent }.apply { load(src, clone = existing == null) }
        val check = JButton(t("srv.check"))
        val dialog = ServerFormDialog(parent, t(if (existing == null) "srv.title.addProxy" else "srv.title.editProxy"), g.panel, check)
        fun problem(): String? = if (name.text.isBlank()) t("srv.err.name") else panel.problem()
        check.addActionListener {
            problem()?.let { return@addActionListener dialog.error(it) }
            val h = panel.address; val p = panel.portNumber!!
            runCheck(dialog, check) {
                // только достижимость самого прокси: куда он дальше пускает, зависит от того, кто его выберет
                Socket().use { it.connect(InetSocketAddress(h, p), ConnectGuard.seconds * 1000) }
                t("srv.check.proxyOnly.ok", h, p)
            }
        }
        if (!dialog.show { problem() }) return null
        val e = existing ?: ProxyEntry()
        e.name = name.text.trim()
        if (!panel.apply(e)) warnSecret(parent)
        if (existing == null) Servers.book().proxies += e
        Servers.save()
        return e
    }

    // ------------------------------------------------------------------------------------------ VPN

    fun editVpn(parent: Window?, existing: VpnEntry?, template: VpnEntry? = null): VpnEntry? {
        val src = existing ?: template
        val name = JTextField((src?.name.orEmpty().let { if (existing == null && template != null) "$it (${t("db.copySuffix")})" else it }), 24)
        val host = JTextField(src?.host.orEmpty())
        val psk = Ui.passwordField(18, src?.let { SecretStore.app.get(it.pskSecretId) }.orEmpty())
        // у копии порт пустой: два VPN на одном порту не поднимутся
        val port = JTextField(existing?.port?.takeIf { it > 0 }?.toString().orEmpty(), 8)
        val ping = JTextField((src?.ping ?: 60).toString(), 8)
        val findPort = JButton(t("srv.forward.local.find")).apply {
            addActionListener { runCatching { Servers.nextVpnPort() }.onSuccess { port.text = it.toString() } }
        }
        val g = FormGrid()
        g.row(t("db.name"), name, 0)
        g.row(t("vpn.host"), host)
        g.row(t("vpn.psk"), psk)
        g.row(t("vpn.port"), g.left(javax.swing.JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)).apply {
            add(port); add(javax.swing.Box.createHorizontalStrut(6)); add(findPort)
        }))
        g.note(t("vpn.port.note"))
        g.row(t("vpn.ping"), g.left(ping))
        g.note(t("vpn.ping.note"))
        g.heading(t("srv.login"))
        val login = CredentialPanel(true, true, false, g) { parent }
        src?.let { login.load(Credential(keychainId = it.keychainId, user = it.user, secretId = it.secretId), clone = existing == null) }
        val dialog = ServerFormDialog(parent, t(if (existing == null) "vpn.add" else "vpn.edit"), g.panel)
        fun portValue(): Int? = port.text.trim().let { if (it.isEmpty()) 0 else it.toIntOrNull()?.takeIf { p -> p in 1..65535 } }
        fun pingValue(): Int? = ping.text.trim().let { if (it.isEmpty()) 0 else it.toIntOrNull()?.takeIf { s -> s == 0 || s in 5..3600 } }
        val ok = dialog.show {
            when {
                name.text.isBlank() -> t("srv.err.name")
                host.text.isBlank() -> t("vpn.err.host")
                pingValue() == null -> t("vpn.err.ping")
                psk.password.isEmpty() -> t("vpn.err.psk")
                portValue() == null -> t("srv.err.port")
                Servers.vpns.any { it.id != existing?.id && it.port > 0 && it.port == portValue() } -> t("vpn.err.portUsed")
                else -> login.problem() ?: run {
                    val (c, secrets) = login.draft()
                    val secretId = runCatching { Servers.effective(c).secretId }.getOrDefault("")
                    if (secretId.isEmpty() || secrets(secretId).isNullOrEmpty()) t("vpn.err.password") else null
                }
            }
        }
        if (!ok) return null
        // у копии (шаблона) свои секреты: VpnEntry() даёт новые id
        val v = existing ?: VpnEntry()
        v.name = name.text.trim(); v.host = host.text.trim(); v.port = portValue() ?: 0; v.ping = pingValue() ?: 0
        val c = Credential(keychainId = v.keychainId, user = v.user, secretId = v.secretId)
        val saved = login.apply(c)
        v.keychainId = c.keychainId; v.user = c.user; v.secretId = c.secretId
        if (!(SecretStore.app.put(v.pskSecretId, String(psk.password)) && saved)) warnSecret(parent)
        if (existing == null) Servers.book().vpns += v
        Servers.save()
        return v
    }

    // ------------------------------------------------------------------------------------------ связка ключей

    fun editKeychain(parent: Window?, existing: KeychainEntry?, template: KeychainEntry? = null): KeychainEntry? {
        val src = existing ?: template
        val name = JTextField((src?.name.orEmpty().let { if (existing == null && template != null) "$it (${t("db.copySuffix")})" else it }), 24)
        val g = FormGrid()
        g.row(t("db.name"), name, 0)
        g.note(t("srv.keychain.nameNote"))
        g.heading(t("srv.keychain.login"))
        val panel = CredentialPanel(false, false, false, g, keyUserOptional = true) { parent }
        src?.let { panel.load(it.credential, clone = existing == null) }
        val dialog = ServerFormDialog(parent, t(if (existing == null) "srv.title.addKeychain" else "srv.title.editKeychain"), g.panel)
        val ok = dialog.show { if (name.text.isBlank()) t("srv.err.name") else panel.problem() }
        if (!ok) return null
        val e = existing ?: KeychainEntry()
        e.name = name.text.trim()
        if (!panel.apply(e.credential)) warnSecret(parent)
        if (existing == null) Servers.book().keychain += e
        Servers.save()
        return e
    }

    /** Подтверждение удаления записи; если на неё есть ссылки, сказано сколько и что их данные будут скопированы в них как собственные. */
    fun confirmDelete(parent: Window?, name: String, usage: Servers.Usage, key: String = "srv.confirm.deleteUsed"): Boolean {
        val used = listOfNotNull(
            usage.dbs.takeIf { it > 0 }?.let { t("srv.used.dbs", it) }, usage.dbServers.takeIf { it > 0 }?.let { t("srv.used.dbServers", it) },
            usage.servers.takeIf { it > 0 }?.let { t("srv.used.servers", it) }, usage.forwards.takeIf { it > 0 }?.let { t("srv.used.forwards", it) },
            usage.proxies.takeIf { it > 0 }?.let { t("srv.used.proxies", it) },
            usage.vpns.takeIf { it > 0 }?.let { t("srv.used.vpns", it) },
        )
        val text = if (used.isEmpty()) t("srv.confirm.delete", name) else t(key, name, used.joinToString(", "))
        return JOptionPane.showConfirmDialog(parent, text, t("action.delete"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) == JOptionPane.OK_OPTION
    }

    // ------------------------------------------------------------------------------------------ проверки полей

    fun portProblem(text: String): String? = if (text.trim().toIntOrNull()?.let { it in 1..65535 } == true) null else t("srv.err.port")

    /** Локальный порт туннеля: число 1-65535. */
    fun tunnelProblem(text: String): String? {
        val v = text.trim()
        return if (v.toIntOrNull()?.let { it in 1..65535 } == true) null else t("srv.err.tunnelPort")
    }

    private fun warnSecret(parent: Window?) =
        JOptionPane.showMessageDialog(parent, t("secret.saveFailed", SecretStore.app.lastError ?: ""), "AvianFire", JOptionPane.WARNING_MESSAGE)
}

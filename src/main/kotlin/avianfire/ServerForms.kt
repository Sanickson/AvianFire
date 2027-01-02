package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.Window
import java.util.UUID
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.JPasswordField
import javax.swing.JTextField
import javax.swing.SwingWorker

/*
 * Общие части форм серверов, серверов БД, связки ключей и свойств базы (docs/ssh/servers-tunnels.md): вход, прокси, окно с кнопками.
 */

/** Сетка «подпись: поле» для форм (как в свойствах базы: узкий столбец подписей, поля тянутся). */
class FormGrid {
    val panel = JPanel(GridBagLayout())
    private var row = 0

    fun row(label: String, field: Component, top: Int = 8) {
        panel.add(JLabel(label), GridBagConstraints().apply { gridx = 0; gridy = row; anchor = GridBagConstraints.WEST; insets = Insets(top, 0, 0, 12) })
        panel.add(field, GridBagConstraints().apply { gridx = 1; gridy = row; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; anchor = GridBagConstraints.WEST; insets = Insets(top, 0, 0, 0) })
        row++
    }

    /** Строка с готовой подписью-компонентом (её можно скрывать вместе с полем). */
    fun addRow(label: Component, field: Component, top: Int = 8) {
        panel.add(label, GridBagConstraints().apply { gridx = 0; gridy = row; anchor = GridBagConstraints.WEST; insets = Insets(top, 0, 0, 12) })
        panel.add(field, GridBagConstraints().apply { gridx = 1; gridy = row; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; anchor = GridBagConstraints.WEST; insets = Insets(top, 0, 0, 0) })
        row++
    }

    fun alone(component: Component, top: Int = 6) {
        panel.add(component, GridBagConstraints().apply { gridx = 1; gridy = row; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; anchor = GridBagConstraints.WEST; insets = Insets(top, 0, 0, 0) })
        row++
    }

    /** Вложенный блок (вход, прокси) на всю ширину формы: его подписи выровнены с остальными. */
    fun full(component: Component, top: Int = 4) {
        panel.add(component, GridBagConstraints().apply { gridx = 0; gridy = row; gridwidth = 2; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; anchor = GridBagConstraints.WEST; insets = Insets(top, 0, 0, 0) })
        row++
    }

    /** Подпись над всей шириной формы (заголовок группы). */
    fun heading(text: String, top: Int = 14) {
        panel.add(JLabel(text).apply { font = font.deriveFont(java.awt.Font.BOLD) }, GridBagConstraints().apply {
            gridx = 0; gridy = row; gridwidth = 2; anchor = GridBagConstraints.WEST; insets = Insets(top, 0, 0, 0)
        })
        row++
    }

    fun left(c: Component): JPanel = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false; add(c) }

    /** Две части в одной строке: первая тянется, у второй своя подпись. */
    fun pair(first: Component, secondLabel: String, second: Component, secondWeight: Double = 0.0): JPanel = JPanel(GridBagLayout()).apply {
        isOpaque = false
        add(first, GridBagConstraints().apply { gridx = 0; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL })
        add(JLabel(secondLabel), GridBagConstraints().apply { gridx = 1; insets = Insets(0, 14, 0, 8) })
        add(second, GridBagConstraints().apply { gridx = 2; weightx = secondWeight; fill = if (secondWeight > 0) GridBagConstraints.HORIZONTAL else GridBagConstraints.NONE })
    }

    /** Поясняющий текст под полем: серый, с переносом. */
    fun note(text: String, top: Int = 2) = alone(noteLabel(text), top)

    companion object {
        fun noteLabel(text: String) = JLabel("<html><body style='width:330px'>$text</body></html>").apply {
            foreground = Color.GRAY
            font = font.deriveFont(font.size2D - 1f)
        }
    }
}

/**
 * Модальное окно с формой: «Отмена» и «OK» справа, слева необязательная кнопка проверки; [status] стоит над строкой кнопок
 * (результат проверки или ошибка заполнения). Вложенные окна принадлежат родителю-диалогу (см. docs/NUANCES.md: мигание окон на macOS).
 */
class ServerFormDialog(private val parent: Window?, title: String, private val content: JComponent, private val left: JComponent? = null) {
    val status = JLabel(" ")

    fun error(text: String) { status.foreground = Color(0xC62828); status.text = text }
    fun info(text: String, color: Color = Color.GRAY) { status.foreground = color; status.text = text }

    /** Показывает окно; `true` по «OK», если [validate] вернул `null` (иначе текст ошибки остаётся в окне, окно открыто). */
    fun show(validate: () -> String?): Boolean {
        var accepted = false
        val dialog = javax.swing.JDialog(Ui.modalOwner(parent), dialogTitle, java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        val ok = JButton(t("common.ok"))
        ok.addActionListener {
            val problem = validate()
            if (problem == null) { accepted = true; dialog.dispose() } else error(problem)
        }
        val cancel = JButton(t("common.cancel")).apply { addActionListener { dialog.dispose() } }
        val buttons = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(0, 16, 10, 16)
            if (left != null) add(left, BorderLayout.WEST)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { add(cancel); add(ok) }, BorderLayout.EAST)
        }
        val south = JPanel(BorderLayout()).apply {
            add(status.apply { border = BorderFactory.createEmptyBorder(0, 16, 6, 16) }, BorderLayout.NORTH)
            add(buttons, BorderLayout.SOUTH)
        }
        dialog.contentPane.layout = BorderLayout()
        dialog.contentPane.add(JPanel(BorderLayout()).apply { border = BorderFactory.createEmptyBorder(14, 16, 8, 16); add(content, BorderLayout.NORTH) }, BorderLayout.CENTER)
        dialog.contentPane.add(south, BorderLayout.SOUTH)
        dialog.rootPane.defaultButton = ok
        dialog.rootPane.registerKeyboardAction({ dialog.dispose() }, javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_IN_FOCUSED_WINDOW)
        dialog.defaultCloseOperation = javax.swing.WindowConstants.DISPOSE_ON_CLOSE
        dialog.pack()
        dialog.size = java.awt.Dimension(maxOf(dialog.width, 520), dialog.height)
        dialog.setLocationRelativeTo(parent)
        dialog.isVisible = true
        return accepted
    }

    private val dialogTitle = title
}

/** Пароль и passphrase не показываются в открытом виде, но поле заполняется сохранённым значением (как пароль базы). */
private fun passwordField() = Ui.passwordField(18)

/**
 * Вход: запись связки ([allowKeychain], выбирается кнопкой) или собственные данные. Для SSH и записи связки: пользователь, способ (пароль, ключ, агент), секрет и файл ключа;
 * для Firebird ([firebird]): пользователь и пароль (в списке только записи со способом «Пароль»). Секрет пишется в [SecretStore] по [apply]. [owner] нужен для окна выбора файла ключа.
 * Строки добавляются прямо в [grid] формы окна, чтобы подписи стояли в одном столбце с остальными.
 */
class CredentialPanel(
    private val firebird: Boolean, private val allowKeychain: Boolean, private val optional: Boolean = false,
    private val grid: FormGrid = FormGrid(), private val keyUserOptional: Boolean = false, private val owner: () -> Component?,
) {
    val panel: JPanel get() = grid.panel

    private val bar = PickField(ServerTiles.keychain(firebird), owner = { owner() as? Window }, optional = true, noneText = t("srv.login.manual.hint")) { refreshState() }
    private val user = JTextField()
    private val auth = JComboBox(arrayOf(t("srv.auth.password"), t("srv.auth.key"), t("srv.auth.agent")))
    private val secret = passwordField()
    private val secretLabel = JLabel()
    private val keyPath = JTextField()
    private val keyBrowse = JButton(t("action.browse"))
    private val keyRow = JPanel(BorderLayout(6, 0))
    private val keyLabel = JLabel(t("srv.keyFile"))
    private val authLabel = JLabel(t("srv.auth"))
    private val userLabel = JLabel(t("db.user"))

    /** Идентификатор секрета, под которым лежит значение собственного входа (создаётся при первом сохранении). */
    private var secretId = ""

    private val chosen: KeychainEntry? get() = if (allowKeychain) bar.value else null

    /** Выбрана запись связки с ключом или агентом (не для Firebird): пользователя можно задать здесь, он важнее пользователя записи. */
    private val keyOverride: Boolean get() = !firebird && chosen?.credential?.auth.let { it != null && it != Auth.PASSWORD }

    /** Пользователь, заданный здесь поверх записи связки (пусто: берётся из записи). */
    private var overrideUser = ""
    private var inOverride = false

    init {
        keyRow.isOpaque = false
        keyRow.add(keyPath, BorderLayout.CENTER); keyRow.add(keyBrowse, BorderLayout.EAST)
        keyBrowse.addActionListener {
            val chooser = FileChoosers.create("sshkey").apply {
                dialogTitle = t("srv.keyFile")
                currentDirectory = java.io.File(System.getProperty("user.home"), ".ssh").takeIf { it.isDirectory } ?: currentDirectory
            }
            FileChoosers.open(owner(), "sshkey", chooser)?.let { keyPath.text = it.absolutePath }
        }
        fun add(label: Component, field: Component, top: Int = 8) = grid.addRow(label, field, top)
        if (allowKeychain) grid.row(t("srv.login.fromKeychain"), bar.panel, 4)
        add(userLabel, user)
        if (!firebird) add(authLabel, auth)
        add(secretLabel, secret)
        if (!firebird) add(keyLabel, keyRow)
        auth.addActionListener { refreshState() }
        refreshState()
    }

    private fun selectedAuth(): Auth = when (auth.selectedIndex) { 1 -> Auth.KEY; 2 -> Auth.AGENT; else -> Auth.PASSWORD }

    private fun refreshState() {
        val own = chosen == null
        val a = selectedAuth()
        val override = keyOverride
        if (inOverride) overrideUser = user.text.trim()
        user.isEnabled = own || override
        auth.isEnabled = own
        secret.isEnabled = own && a != Auth.AGENT
        keyPath.isEnabled = own
        keyBrowse.isEnabled = own
        secretLabel.text = if (!firebird && a == Auth.KEY) t("srv.passphrase") else t("db.password")
        val isKey = !firebird && a == Auth.KEY
        keyRow.isVisible = isKey
        keyLabel.isVisible = isKey
        // выбранная запись связки показывает свои данные (только для просмотра)
        chosen?.let { show(it.credential, false); if (override) user.text = overrideUser }
        inOverride = override
        val optionalHint = t("field.optional")
        val userMayBeEmpty = optional || a == Auth.AGENT || (keyUserOptional && !firebird && a == Auth.KEY)
        user.putClientProperty(
            "JTextField.placeholderText",
            if (override) chosen?.credential?.let { it.user.ifEmpty { if (it.auth == Auth.AGENT) optionalHint else "" } }?.ifEmpty { null }
            else if (userMayBeEmpty) optionalHint else null,
        )
        secret.putClientProperty("JTextField.placeholderText", if (own && !firebird && a == Auth.KEY) optionalHint else null)
        user.toolTipText = when {
            override -> t("srv.user.override")
            own && keyUserOptional && a != Auth.PASSWORD -> t("srv.user.optional")
            else -> null
        }
        panel.revalidate(); panel.repaint()
        // строки появляются и исчезают (файл ключа): окно подгоняется под новую высоту, ширина не уменьшается
        javax.swing.SwingUtilities.getWindowAncestor(panel)?.takeIf { it.isShowing }?.let { w -> val width = w.width; w.pack(); w.setSize(maxOf(width, w.width), w.height) }
    }

    private fun show(c: Credential, readSecret: Boolean) {
        user.text = c.user
        auth.selectedIndex = when (c.auth) { Auth.PASSWORD -> 0; Auth.KEY -> 1; Auth.AGENT -> 2 }
        keyPath.text = c.keyPath
        secret.text = if (readSecret) c.secretId.takeIf { it.isNotEmpty() }?.let { SecretStore.app.get(it) }.orEmpty() else ""
    }

    /** Заполняет форму из [c]; секрет собственного входа читается из хранилища. */
    fun load(c: Credential, clone: Boolean = false) {
        secretId = ""
        inOverride = false
        overrideUser = c.user
        if (allowKeychain && c.fromKeychain) {
            Servers.keychainEntry(c.keychainId)?.let { bar.set(it); refreshState(); return }
        }
        bar.set(null)
        secretId = if (clone) "" else c.secretId
        show(c, true)
        refreshState()
    }

    val usesKeychain: Boolean get() = chosen != null

    /** Проверка заполнения; `null`, если всё в порядке. */
    fun problem(): String? {
        if (usesKeychain) {
            val e = chosen!!.credential
            return if (keyOverride && e.auth == Auth.KEY && user.text.isBlank() && e.user.isBlank()) t("srv.err.user") else null
        }
        val userMayBeEmpty = optional || selectedAuth() == Auth.AGENT || (keyUserOptional && !firebird && selectedAuth() == Auth.KEY)
        if (user.text.isBlank() && !userMayBeEmpty) return t("srv.err.user")
        if (!firebird && selectedAuth() == Auth.KEY && keyPath.text.isBlank()) return t("srv.err.keyFile")
        return null
    }

    /** Вход из формы без записи в хранилище и поставщик секрета для проверки несохранённых данных (секрет под временным id). */
    fun draft(): Pair<Credential, (String) -> String?> {
        val c = toCredential(save = false)
        val tmp = c.secretId
        val typed = String(secret.password)
        return c to { id -> if (id == tmp && tmp.startsWith("draft:")) typed.ifEmpty { null } else SecretStore.app.get(id) }
    }

    /** Записывает вход в [target] (в том числе секрет в хранилище) и возвращает `false`, если секрет не удалось сохранить (причина в [SecretStore.lastError]). */
    fun apply(target: Credential): Boolean {
        val c = toCredential(save = true)
        target.keychainId = c.keychainId; target.user = c.user; target.auth = c.auth; target.keyPath = c.keyPath; target.secretId = c.secretId
        return saved
    }

    @Volatile private var saved = true

    private fun toCredential(save: Boolean): Credential {
        chosen?.let { return Credential(keychainId = it.id, user = if (keyOverride) user.text.trim() else "") }
        val a = if (!firebird) selectedAuth() else Auth.PASSWORD
        val c = Credential(user = user.text.trim(), auth = a, keyPath = if (a == Auth.KEY) keyPath.text.trim() else "", secretId = secretId)
        val text = String(secret.password)
        if (save) {
            saved = true
            if (a == Auth.AGENT || text.isEmpty()) {
                // пустой секрет: прежний стирается (пароль не хранится), для ключа без passphrase так и надо
                c.secretId.takeIf { it.isNotEmpty() }?.let { SecretStore.app.remove(it) }
                c.secretId = if (a == Auth.AGENT) "" else c.secretId
            } else {
                saved = SecretStore.app.put(c.secretKey, text)
            }
            secretId = c.secretId
        } else {
            c.secretId = "draft:" + UUID.randomUUID()
        }
        return c
    }
}

/** Запись прокси: тип, адрес, порт и вход (из связки или свой; пустой пользователь значит «без входа»). Строки добавляются в [form] окна. */
class ProxyPanel(form: FormGrid, owner: () -> Component?) {
    private val kind = JComboBox(arrayOf("SOCKS5", "HTTP"))
    private val host = JTextField()
    private val port = JTextField("1080").apply { columns = 6 }
    private val login: CredentialPanel

    val address: String get() = host.text.trim()
    val portNumber: Int? get() = port.text.trim().toIntOrNull()?.takeIf { it in 1..65535 }

    init {
        form.row(t("srv.proxy.kind"), form.left(kind))
        form.row(t("srv.proxy.host"), form.pair(host, t("db.port"), port))
        form.heading(t("srv.login"))
        login = CredentialPanel(true, true, true, form, owner = owner)
        kind.addActionListener { if (port.text.trim() in setOf("1080", "3128", "8080")) port.text = if (kind.selectedIndex == 0) "1080" else "3128" }
    }

    fun load(e: ProxyEntry?, clone: Boolean = false) {
        kind.selectedIndex = if (e?.kind == ProxyKind.HTTP) 1 else 0
        host.text = e?.host.orEmpty()
        port.text = (e?.port ?: if (kind.selectedIndex == 0) 1080 else 3128).toString()
        e?.let { login.load(Credential(keychainId = it.keychainId, user = it.user, secretId = it.secretId), clone) }
    }

    fun problem(): String? = when {
        host.text.isBlank() -> t("srv.err.host")
        portNumber == null -> t("srv.err.proxyPort")
        else -> login.problem()
    }

    /** Записывает значения формы в [e] (пароль уходит в хранилище); `false`, если секрет не удалось сохранить. */
    fun apply(e: ProxyEntry): Boolean {
        val c = Credential(keychainId = e.keychainId, user = e.user, secretId = e.secretId)
        val ok = login.apply(c)
        e.kind = if (kind.selectedIndex == 1) ProxyKind.HTTP else ProxyKind.SOCKS5
        e.host = host.text.trim(); e.port = portNumber ?: e.port
        e.keychainId = c.keychainId; e.user = c.user; e.secretId = c.secretId
        return ok
    }
}

/**
 * Как подключаться: напрямую, через прокси (раздел «Прокси») или через VPN (из приложения vpn2port). Первая строка это заголовок «Маршрут» с переключателем справа, вторая
 * выбранный вид и поле выбора записи; напрямую поле пустое и неактивно. [block] отключает весь выбор с пояснением. Строки добавляются в [grid] окна.
 */
class RouteChoice(proxyId: String, vpnId: String, grid: FormGrid, private val owner: () -> Component? = { null }) {
    private val direct = JRadioButton(t("srv.route.direct"))
    private val viaProxy = JRadioButton(t("srv.route.proxy"))
    private val viaVpn = JRadioButton(t("srv.route.vpn"))
    private val proxyField = PickField(ServerTiles.proxies, owner = { owner() as? Window }, optional = true, noneText = t("srv.proxy.none"), initial = Servers.proxy(proxyId))
    private val vpnField = PickField(ServerTiles.vpns, owner = { owner() as? Window }, optional = true, noneText = t("vpn.none"), initial = Servers.vpn(vpnId))
    // напрямую выбирать нечего: такое же поле с кнопкой, но пустое, без подсказки и неактивное
    private val emptyField = PickField(ServerTiles.proxies, owner = { null }).apply { setEnabled(false) }
    private val cards = JPanel(java.awt.CardLayout()).apply {
        isOpaque = false; add(emptyField.panel, "direct"); add(proxyField.panel, "proxy"); add(vpnField.panel, "vpn")
    }
    private val label = JLabel()
    private var blocked: String? = null

    init {
        javax.swing.ButtonGroup().apply { add(direct); add(viaProxy); add(viaVpn) }
        (if (vpnField.value != null) viaVpn else if (proxyField.value != null) viaProxy else direct).isSelected = true
        val switch = JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply {
            isOpaque = false
            add(direct); add(javax.swing.Box.createHorizontalStrut(10)); add(viaProxy); add(javax.swing.Box.createHorizontalStrut(10)); add(viaVpn)
        }
        grid.full(JPanel(BorderLayout(12, 0)).apply {
            isOpaque = false
            add(FormGrid().also { it.heading(t("srv.route.heading"), 0) }.panel, BorderLayout.WEST)
            add(switch, BorderLayout.EAST)
        }, 14)
        grid.addRow(label, cards, 4)
        listOf(direct, viaProxy, viaVpn).forEach { b -> b.addActionListener { update() } }
        update()
    }

    private fun update() {
        val vpn = viaVpn.isSelected
        // заблокированный выбор показывается пустым полем с причиной вместо записи: высота формы не меняется
        val card = if (blocked != null) "direct" else if (vpn) "vpn" else if (viaProxy.isSelected) "proxy" else "direct"
        label.text = t(when (card) { "vpn" -> "srv.route.vpn"; "proxy" -> "srv.route.proxy"; else -> "srv.route.direct" })
        (cards.layout as java.awt.CardLayout).show(cards, card)
        val on = blocked == null
        listOf(direct, viaProxy, viaVpn).forEach { it.isEnabled = on }
        proxyField.setEnabled(on && viaProxy.isSelected)
        vpnField.setEnabled(on && vpn)
        emptyField.hint(blocked.orEmpty())
        if (!on) label.text = t("srv.route.blocked")
    }

    val proxyId: String get() = if (blocked == null && viaProxy.isSelected) proxyField.value?.id.orEmpty() else ""
    val vpnId: String get() = if (blocked == null && viaVpn.isSelected) vpnField.value?.id.orEmpty() else ""

    /** Выбран прокси или VPN, а сама запись не выбрана. */
    fun problem(): String? = when {
        blocked != null -> null
        viaProxy.isSelected && proxyField.value == null -> t("srv.route.err.proxy")
        viaVpn.isSelected && vpnField.value == null -> t("srv.route.err.vpn")
        else -> null
    }

    fun block(reason: String?) { blocked = reason; update() }
}

/**
 * Пока идёт проверка, кнопка [button] становится кнопкой «Отмена»: её прежние обработчики снимаются (иначе щелчок запустил бы вторую проверку),
 * щелчок вызывает [onCancel]. Возвращает функцию, которая возвращает кнопке прежние подпись и обработчики.
 */
fun swapToCancel(button: JButton, onCancel: () -> Unit): () -> Unit {
    val caption = button.text
    val saved = button.actionListeners
    saved.forEach { button.removeActionListener(it) }
    val cancel = java.awt.event.ActionListener { onCancel() }
    button.addActionListener(cancel)
    button.text = t("common.cancel")
    button.isEnabled = true
    return {
        button.removeActionListener(cancel)
        saved.forEach { button.addActionListener(it) }
        button.text = caption
        button.isEnabled = true
    }
}

/**
 * Проверка из формы в фоне: [work] вызывается не из потока интерфейса; результат или ошибка идут в [dialog] (с отсчётом времени).
 * Проверку можно остановить кнопкой «Отмена»: фоновый поток прерывается, а то, что он успел открыть, закрывается, когда он закончит.
 */
fun runCheck(dialog: ServerFormDialog, button: JButton, work: () -> String) {
    val started = System.nanoTime()
    val watch = ConnectGuard.Stopwatch()
    dialog.info(watch.caption(ConnectGuard.seconds))
    val timer = javax.swing.Timer(1000) { dialog.info(watch.caption(ConnectGuard.seconds)) }.apply { start() }
    lateinit var restore: () -> Unit
    val worker = object : SwingWorker<String, Unit>() {
        override fun doInBackground(): String = work()
        override fun done() {
            if (isCancelled) return
            timer.stop()
            restore()
            try {
                dialog.info(t("srv.check.ok", get(), (System.nanoTime() - started) / 1_000_000), Color(0x2E7D32))
            } catch (e: Exception) {
                val cause = e.cause ?: e
                dialog.error(errorMessage(cause).lineSequence().firstOrNull { it.isNotBlank() } ?: cause.toString())
            }
        }
    }
    restore = swapToCancel(button) {
        timer.stop()
        restore()
        dialog.info(t("check.cancelled"))
        // сам поток прерывается в последнюю очередь: если подъём туннеля не слушает прерывание, он закончится сам, а `use` в work закроет то, что открыл
        worker.cancel(true)
    }
    worker.execute()
}

/** Кнопка «?» разделов окна «Базы данных»: по щелчку под ней всплывает панель с текстом [text], закрывается щелчком в стороне. */
fun sectionHelpButton(text: String): javax.swing.AbstractButton {
    val button = Ui.toolButton("help", t("srv.help.tip")) {}
    button.addActionListener {
        val label = JLabel("<html><body style='width:340px'>$text</body></html>").apply { border = BorderFactory.createEmptyBorder(10, 12, 10, 12) }
        val popup = javax.swing.JPopupMenu().apply { add(label) }
        popup.show(button, button.width - popup.preferredSize.width, button.height + 2)
    }
    return button
}

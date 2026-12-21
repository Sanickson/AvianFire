package avianfire

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Доступ к одной записи системной связки ключей (macOS Keychain, Windows Credential Manager, Secret Service). */
interface KeychainAccess {
    fun read(): String?
    fun write(value: String)
}

/** Связка ключей ОС через java-keyring; `null`, если на этой системе её нет. */
class SystemKeychain private constructor(private val keyring: com.github.javakeyring.Keyring) : KeychainAccess {
    override fun read(): String? = try {
        keyring.getPassword(SERVICE, ACCOUNT)
    } catch (e: com.github.javakeyring.PasswordAccessException) {
        null // записи ещё нет
    }

    override fun write(value: String) = keyring.setPassword(SERVICE, ACCOUNT, value)

    companion object {
        // Имя записи в связке ключей и текст проверки пароля остались от прежнего названия (FBExpert): от них зависит расшифровка уже сохранённых паролей
        private const val SERVICE = "FBExpert"
        private const val ACCOUNT = "master-key"

        fun open(): KeychainAccess? = try {
            SystemKeychain(com.github.javakeyring.Keyring.create())
        } catch (e: Throwable) {
            null
        }
    }
}

@Serializable
private class SecretFile(
    val version: Int = 1,
    /** `keychain`: ключ лежит в связке ОС; `master`: ключ выводится из мастер-пароля. */
    val keySource: String = "",
    val salt: String? = null,
    /** Шифртекст известной константы: по нему проверяется мастер-пароль. */
    val verifier: String? = null,
    val items: Map<String, String> = emptyMap(),
)

/**
 * Хранилище паролей баз. Пароли шифруются AES-256-GCM и лежат в файле `secrets.json`; ключ один на пользователя:
 * случайный, в связке ключей ОС, а если связки нет, выводится из мастер-пароля (PBKDF2). Идентификатор записи входит
 * в проверяемые данные (AAD), поэтому шифртекст нельзя подсунуть под другую запись.
 * [keychain] и [askMaster] подставляются в тестах; [askMaster] получает `true`, если пароль задаётся впервые
 * (нужно подтверждение), и возвращает `null`, если пользователь отказался.
 */
class SecretStore(
    private val file: Path,
    private val keychain: KeychainAccess?,
    private val askMaster: (first: Boolean) -> CharArray?,
) {
    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }
    private val random = SecureRandom()
    private var key: SecretKeySpec? = null

    /** Причина последней неудачи для показа пользователю. */
    var lastError: String? = null
        private set

    private fun readFile(): SecretFile? =
        if (Files.exists(file)) runCatching { json.decodeFromString<SecretFile>(Files.readString(file)) }.getOrNull() else null

    private fun writeFile(f: SecretFile) {
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(file.fileName.toString() + ".tmp")
        Files.writeString(tmp, json.encodeToString(f))
        runCatching {
            Files.setPosixFilePermissions(tmp, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
        }
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun gcm(mode: Int, k: SecretKeySpec, iv: ByteArray, aad: String): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, k, GCMParameterSpec(128, iv))
            updateAAD(aad.toByteArray(UTF_8))
        }

    private fun seal(k: SecretKeySpec, aad: String, plain: String): String {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        return Base64.getEncoder().encodeToString(iv + gcm(Cipher.ENCRYPT_MODE, k, iv, aad).doFinal(plain.toByteArray(UTF_8)))
    }

    private fun open(k: SecretKeySpec, aad: String, sealed: String): String? = try {
        val raw = Base64.getDecoder().decode(sealed)
        String(gcm(Cipher.DECRYPT_MODE, k, raw.copyOfRange(0, 12), aad).doFinal(raw, 12, raw.size - 12), UTF_8)
    } catch (e: Exception) {
        null
    }

    private fun derive(master: CharArray, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(master, salt, ITERATIONS, 256)
        try {
            return SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    /** Ключ шифрования: из памяти, из связки ОС или из мастер-пароля; `null`, если получить не удалось ([lastError]). */
    @Synchronized
    private fun ensureKey(create: Boolean): SecretKeySpec? {
        key?.let { return it }
        val f = readFile()
        val k = when (f?.keySource) {
            "keychain" -> fromKeychain(create = false)
            "master" -> fromMaster(f)
            else -> if (!create) null else (fromKeychain(create = true) ?: fromMaster(null))
        }
        if (k == null && lastError == null) lastError = t("secret.noKey")
        key = k
        return k
    }

    private fun fromKeychain(create: Boolean): SecretKeySpec? {
        val kc = keychain ?: run { lastError = t("secret.noKeychain"); return null }
        try {
            val stored = kc.read()
            if (stored != null) {
                val bytes = Base64.getDecoder().decode(stored)
                if (bytes.size == 32) {
                    if (create) writeFile(SecretFile(keySource = "keychain"))
                    return SecretKeySpec(bytes, "AES")
                }
            }
            if (!create) { lastError = t("secret.keyLost"); return null }
            val bytes = ByteArray(32).also { random.nextBytes(it) }
            kc.write(Base64.getEncoder().encodeToString(bytes))
            if (kc.read() != Base64.getEncoder().encodeToString(bytes)) return null // связка не сохранила ключ
            writeFile(SecretFile(keySource = "keychain"))
            return SecretKeySpec(bytes, "AES")
        } catch (e: Exception) {
            lastError = e.message
            return null
        }
    }

    private fun fromMaster(f: SecretFile?): SecretKeySpec? {
        if (f?.keySource == "master" && f.salt != null && f.verifier != null) {
            val salt = Base64.getDecoder().decode(f.salt)
            repeat(3) {
                val pw = askMaster(false) ?: run { lastError = t("secret.cancelled"); return null }
                val k = derive(pw, salt)
                pw.fill('\u0000')
                if (open(k, VERIFIER_AAD, f.verifier) == VERIFIER_TEXT) return k
            }
            lastError = t("secret.wrongMaster")
            return null
        }
        val pw = askMaster(true) ?: run { lastError = t("secret.cancelled"); return null }
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val k = derive(pw, salt)
        pw.fill('\u0000')
        writeFile(SecretFile(
            keySource = "master", salt = Base64.getEncoder().encodeToString(salt),
            verifier = seal(k, VERIFIER_AAD, VERIFIER_TEXT), items = readFile()?.items.orEmpty(),
        ))
        return k
    }

    /** Есть ли сохранённый пароль (без расшифровки: ключ не запрашивается). */
    fun has(id: String): Boolean = readFile()?.items?.containsKey(id) == true

    /** Расшифрованный пароль или `null`, если его нет или ключ получить не удалось. */
    fun get(id: String): String? {
        val sealed = readFile()?.items?.get(id) ?: return null
        val k = ensureKey(create = false) ?: return null
        return open(k, id, sealed) ?: run { lastError = t("secret.corrupt"); null }
    }

    /** Сохраняет пароль; `false`, если ключ получить не удалось (причина в [lastError]). */
    @Synchronized
    fun put(id: String, password: String): Boolean {
        lastError = null
        val k = ensureKey(create = true) ?: return false
        val f = readFile() ?: return false
        writeFile(SecretFile(f.version, f.keySource, f.salt, f.verifier, f.items + (id to seal(k, id, password))))
        return true
    }

    @Synchronized
    fun remove(id: String) {
        val f = readFile() ?: return
        if (id in f.items) writeFile(SecretFile(f.version, f.keySource, f.salt, f.verifier, f.items - id))
    }

    companion object {
        private const val ITERATIONS = 310_000
        private const val VERIFIER_AAD = "verifier"
        private const val VERIFIER_TEXT = "FBExpert secrets v1"

        /** Хранилище приложения: файл в папке настроек, связка ОС, запрос мастер-пароля диалогом. */
        val app: SecretStore by lazy {
            SecretStore(AppDirs.file("secrets.json"), SystemKeychain.open(), ::askMasterDialog)
        }

        private fun askMasterDialog(first: Boolean): CharArray? {
            var result: CharArray? = null
            val ask = {
                val pw = Ui.passwordField(24)
                val again = Ui.passwordField(24)
                val panel = javax.swing.JPanel(java.awt.GridLayout(0, 1, 0, 4)).apply {
                    add(javax.swing.JLabel("<html><body style='width:320px'>${t(if (first) "secret.master.set" else "secret.master.enter")}</body></html>"))
                    add(pw)
                    if (first) { add(javax.swing.JLabel(t("secret.master.repeat"))); add(again) }
                }
                while (true) {
                    val ok = javax.swing.JOptionPane.showConfirmDialog(
                        null, panel, t("secret.master.title"), javax.swing.JOptionPane.OK_CANCEL_OPTION, javax.swing.JOptionPane.PLAIN_MESSAGE,
                    )
                    if (ok != javax.swing.JOptionPane.OK_OPTION || pw.password.isEmpty()) break
                    if (first && !pw.password.contentEquals(again.password)) {
                        javax.swing.JOptionPane.showMessageDialog(null, t("secret.master.mismatch"))
                        continue
                    }
                    result = pw.password
                    break
                }
            }
            if (javax.swing.SwingUtilities.isEventDispatchThread()) ask() else javax.swing.SwingUtilities.invokeAndWait(ask)
            return result
        }
    }
}

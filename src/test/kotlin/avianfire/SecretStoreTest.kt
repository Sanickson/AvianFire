package avianfire

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SecretStoreTest {
    private class FakeKeychain(var value: String? = null, val fail: Boolean = false) : KeychainAccess {
        override fun read() = value
        override fun write(value: String) { if (fail) error("нет доступа") else this.value = value }
    }

    private fun file() = Files.createTempDirectory("secrets").resolve("secrets.json")

    @Test fun keychainRoundTripAndNoPlainText() {
        I18n.init("ru")
        val f = file()
        val kc = FakeKeychain()
        val s = SecretStore(f, kc) { null }
        assertTrue(s.put("a", "пароль-123"))
        assertEquals("пароль-123", s.get("a"))
        assertFalse(Files.readString(f).contains("пароль-123"))
        // новый экземпляр (новый запуск) читает тем же ключом из связки
        assertEquals("пароль-123", SecretStore(f, kc) { null }.get("a"))
        s.remove("a")
        assertFalse(s.has("a"))
    }

    @Test fun ciphertextCannotBeMovedBetweenIds() {
        I18n.init("ru")
        val f = file()
        val s = SecretStore(f, FakeKeychain()) { null }
        s.put("a", "one"); s.put("b", "two")
        val text = Files.readString(f)
        val json = kotlinx.serialization.json.Json.parseToJsonElement(text).let { it as kotlinx.serialization.json.JsonObject }
        val items = (json["items"] as kotlinx.serialization.json.JsonObject).toMutableMap()
        items["b"] = items["a"]!!
        val forged = kotlinx.serialization.json.JsonObject(json.toMutableMap().apply { put("items", kotlinx.serialization.json.JsonObject(items)) })
        Files.writeString(f, forged.toString())
        assertNull(SecretStore(f, FakeKeychain(s.let { null }), { null }).get("b"))
    }

    @Test fun lostKeychainKeyMeansNoPassword() {
        I18n.init("ru")
        val f = file()
        SecretStore(f, FakeKeychain()) { null }.put("a", "x")
        assertNull(SecretStore(f, FakeKeychain()) { null }.get("a")) // связку очистили
    }

    @Test fun masterPasswordFallback() {
        I18n.init("ru")
        val f = file()
        val s = SecretStore(f, null) { "master-1".toCharArray() }
        assertTrue(s.put("a", "secret"))
        assertFalse(Files.readString(f).contains("secret"))
        assertEquals("secret", SecretStore(f, null) { "master-1".toCharArray() }.get("a"))
        val wrong = SecretStore(f, null) { "other".toCharArray() }
        assertNull(wrong.get("a"))
        assertEquals(t("secret.wrongMaster"), wrong.lastError)
    }

    @Test fun brokenKeychainFallsBackToMaster() {
        I18n.init("ru")
        val f = file()
        val s = SecretStore(f, FakeKeychain(fail = true)) { "m".toCharArray() }
        assertTrue(s.put("a", "p"))
        assertTrue(Files.readString(f).contains("\"master\""))
        assertEquals("p", SecretStore(f, FakeKeychain(fail = true)) { "m".toCharArray() }.get("a"))
    }

    @Test fun cancelledMasterDoesNotSave() {
        I18n.init("ru")
        val s = SecretStore(file(), null) { null }
        assertFalse(s.put("a", "p"))
    }

    @Test fun migrationMovesPlainPasswordsOutOfTheRegistry() {
        I18n.init("ru")
        val s = SecretStore(file(), FakeKeychain()) { null }
        val a = DbEntry("a", savedPassword = "pw-a")
        val b = DbEntry("b")
        val reg = Registry(mutableListOf(a, FolderEntry("f", mutableListOf(b, DbEntry("c", savedPassword = "pw-c")))))
        val (moved, failure) = RegistryStore.migratePasswords(reg, s)
        assertEquals(2, moved)
        assertNull(failure)
        assertNull(a.savedPassword)
        assertEquals("pw-a", s.get(a.secretId))
        assertFalse(s.has(b.secretId))
    }

    @Test fun migrationKeepsPasswordWhenStoreFails() {
        I18n.init("ru")
        val a = DbEntry("a", savedPassword = "pw-a")
        val (moved, failure) = RegistryStore.migratePasswords(Registry(mutableListOf(a)), SecretStore(file(), null) { null })
        assertEquals(0, moved)
        assertTrue(failure != null)
        assertEquals("pw-a", a.savedPassword)
    }
}

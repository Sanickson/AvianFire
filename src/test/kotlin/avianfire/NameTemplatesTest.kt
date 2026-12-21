package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals

class NameTemplatesTest {
    private val names = NameTemplates()

    @Test
    fun defaultsFollowIbexpertStyle() {
        assertEquals("CUSTOMER_IDX_", NameTemplates.prefix(names.indexTemplate, "CUSTOMER"))
        assertEquals("PK_CUSTOMER_", NameTemplates.prefix(names.primaryKeyTemplate, "CUSTOMER"))
        assertEquals("FK_ORDERS_", NameTemplates.prefix(names.forType(ConstraintType.FOREIGN), "ORDERS"))
        assertEquals("UNQ_ORDERS_", NameTemplates.prefix(names.forType(ConstraintType.UNIQUE), "ORDERS"))
        assertEquals("CHK_ORDERS_", NameTemplates.prefix(names.forType(ConstraintType.CHECK), "ORDERS"))
    }

    @Test
    fun nameAppendsFieldsToUnderscoreEndedTemplate() {
        assertEquals("ORDERS_IDX_CUSTOMER_ID_CODE", NameTemplates.name(names.indexTemplate, "ORDERS", listOf("CUSTOMER_ID", "CODE")))
        assertEquals("PK_ORDERS_ID", NameTemplates.name(names.primaryKeyTemplate, "ORDERS", listOf("ID")))
        assertEquals("IDX_ORDERS_QTY", NameTemplates.name("IDX_{table}_{columns}", "ORDERS", listOf("QTY")))
        assertEquals("X_ORDERS_", NameTemplates.prefix("X_{table}_{columns}", "ORDERS"))
    }

    @Test
    fun templatesSurviveRegistryJson() {
        val json = kotlinx.serialization.json.Json { encodeDefaults = true; ignoreUnknownKeys = true }
        val entry = DbEntry("db", path = "x").apply { nameTemplates = NameTemplates(index = "IX_{table}_{columns}", unique = "UQ_{table}_") }
        val back = json.decodeFromString<Registry>(json.encodeToString(Registry(mutableListOf(entry)))).items.single() as DbEntry
        assertEquals("IX_{table}_{columns}", back.nameTemplates.indexTemplate)
        assertEquals("UQ_{table}_", back.nameTemplates.uniqueTemplate)
        assertEquals("PK_{table}_{columns}", back.nameTemplates.primaryKeyTemplate)
        val old = json.decodeFromString<Registry>("""{"items":[{"type":"db","name":"a","path":"p"}]}""").items.single() as DbEntry
        assertEquals("UNQ_{table}_", old.nameTemplates.uniqueTemplate)
    }

    @Test
    fun onlyOverridesAreStored() {
        assertEquals("", NameTemplates.override("{table}_IDX_", NameTemplates.DEFAULT_INDEX))
        assertEquals("", NameTemplates.override("  ", NameTemplates.DEFAULT_INDEX))
        assertEquals("IX_{table}_", NameTemplates.override(" IX_{table}_ ", NameTemplates.DEFAULT_INDEX))
        val custom = NameTemplates(index = "IX_{table}_")
        assertEquals("IX_{table}_", custom.indexTemplate)
        assertEquals(NameTemplates.DEFAULT_UNIQUE, custom.uniqueTemplate)
    }
}

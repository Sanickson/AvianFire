package avianfire.debug

import avianfire.ConnectionProfile
import avianfire.Db
import avianfire.DbEntry
import avianfire.EditMode
import avianfire.EditorHost
import avianfire.ObjClass
import avianfire.PrivChange
import avianfire.PrivKey
import avianfire.Principal
import avianfire.PrincipalType
import avianfire.RoleChange
import avianfire.RoleGraph
import avianfire.ScriptParser
import avianfire.SecurityScripts
import avianfire.SecurityTab
import avianfire.UserInfo
import javax.swing.JLabel
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Выдача и снятие прав и ролей скриптами SecurityScripts на настоящем сервере, и вкладка «Безопасность» (см. [ScratchDb]). */
class SecurityScratchTest {
    @Test
    fun scriptsWorkOnServer() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("SecurityScratchTest skipped: no AVF_SCRATCH_URL")
        val setup = ScratchDb.connect()!!
        setup.autoCommit = true
        fun exec(sql: String) = setup.createStatement().use { it.execute(sql) }
        fun quiet(sql: String) { runCatching { exec(sql) } }
        fun cleanup() {
            quiet("drop user LT_SU"); quiet("drop role LT_SR"); quiet("drop role LT_SR2"); quiet("drop table LT_ST"); quiet("drop generator LT_SG"); quiet("drop procedure LT_SP")
        }
        cleanup()
        exec("create user LT_SU password 'secret1' firstname 'Ann'")
        exec("create role LT_SR"); exec("create role LT_SR2")
        exec("create table LT_ST (A integer, B integer)")
        exec("create generator LT_SG")
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val db = Db(ConnectionProfile(path = path, user = "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        try {
            val who = Principal("LT_SU", PrincipalType.USER)
            fun run(script: String) { for (st in ScriptParser.parse(script)) exec(st.text) }
            fun privs() = db.pooled(false) { m, _ -> m.privilegesOf("LT_SU", 8) }
            fun key(c: Char, f: String? = null) = PrivKey(ObjClass.TABLE, "LT_ST", c, f)

            run(
                SecurityScripts.privileges(
                    who,
                    listOf(
                        PrivChange(key('S'), 0, 1), PrivChange(key('I'), 0, 2), PrivChange(key('U', "A"), 0, 1), PrivChange(key('R', "B"), 0, 1),
                        PrivChange(PrivKey(ObjClass.GENERATOR, "LT_SG", 'G'), 0, 1),
                    ),
                    "SYSDBA",
                ),
            )
            val granted = privs().groupBy { it.objectName }
            assertEquals(setOf("S", "I", "U", "R"), granted["LT_ST"]!!.map { it.privilege }.toSet())
            assertEquals(1, granted["LT_ST"]!!.first { it.privilege == "I" }.grantOption)
            assertEquals("A", granted["LT_ST"]!!.first { it.privilege == "U" }.field)
            assertEquals(14, granted["LT_SG"]!!.single().objectType)
            val fullScript = SecurityScripts.fullScript(who, emptyList(), privs())
            assertTrue(fullScript.contains("GRANT INSERT ON LT_ST TO USER LT_SU WITH GRANT OPTION;"), fullScript)

            // снятие: убрать право передачи, затем право целиком и право на поле
            val now = privs()
            run(
                SecurityScripts.privileges(
                    who,
                    listOf(
                        PrivChange(key('I'), 2, 1, listOf(now.first { it.privilege == "I" }.grantor!!)),
                        PrivChange(key('S'), 1, 0, listOf(now.first { it.privilege == "S" }.grantor!!)),
                        PrivChange(key('U', "A"), 1, 0, listOf(now.first { it.privilege == "U" }.grantor!!)),
                    ),
                    "SYSDBA",
                ),
            )
            val after = privs().filter { it.objectName == "LT_ST" }
            assertEquals(setOf("I", "R"), after.map { it.privilege }.toSet())
            assertEquals(0, after.first { it.privilege == "I" }.grantOption)

            // роли
            run(SecurityScripts.roles(listOf(RoleChange("LT_SR", who, 0, 2), RoleChange("LT_SR2", who, 0, 1)), "SYSDBA"))
            var roles = db.pooled(false) { m, _ -> m.rolesOf("LT_SU", 8) }.associateBy { it.name }
            assertTrue(roles["LT_SR"]!!.adminOption); assertTrue(!roles["LT_SR2"]!!.adminOption)
            assertEquals(listOf("LT_SU"), db.pooled(false) { m, _ -> m.membersOf("LT_SR") }.map { it.name })
            run(SecurityScripts.roles(listOf(RoleChange("LT_SR", who, 2, 1, listOf("SYSDBA")), RoleChange("LT_SR2", who, 1, 0, listOf("SYSDBA"))), "SYSDBA"))
            roles = db.pooled(false) { m, _ -> m.rolesOf("LT_SU", 8) }.associateBy { it.name }
            assertEquals(setOf("LT_SR"), roles.keys)
            assertTrue(!roles["LT_SR"]!!.adminOption)

            // пользователь: чтение и ALTER USER
            val u = db.pooled(false) { m, _ -> m.users() }.first { it.name == "LT_SU" }
            assertEquals("Ann", u.first); assertTrue(u.active)
            run(SecurityScripts.alterUser(u, "", "Ann", "", "Lee", false, true))
            val u2 = db.pooled(false) { m, _ -> m.users() }.first { it.name == "LT_SU" }
            assertEquals("Lee", u2.last); assertTrue(!u2.active && u2.admin)
            assertTrue(db.pooled(false) { m, _ -> m.roles() }.any { it.name == "LT_SR" })
            assertTrue(db.pooled(false) { m, _ -> m.grantees() }.any { it.first == "LT_SU" })

            // граф ролей совпадает с ответом сервера: B включает A, значит выдать B роли A нельзя, а A роли C можно
            quiet("drop role LT_RA"); quiet("drop role LT_RB"); quiet("drop role LT_RC")
            exec("create role LT_RA"); exec("create role LT_RB"); exec("create role LT_RC")
            exec("grant LT_RA to role LT_RB"); exec("grant LT_RB to role LT_RC")
            val edges = RoleGraph.edgesOf(db.pooled(false) { m, _ -> m.grantsFull() })
            assertTrue(RoleGraph.wouldCycle(edges, "LT_RC", "LT_RA") && RoleGraph.wouldCycle(edges, "LT_RB", "LT_RA") && !RoleGraph.wouldCycle(edges, "LT_RA", "LT_RC"))
            assertTrue(runCatching { exec("grant LT_RC to role LT_RA") }.isFailure, "the server must reject the cycle")
            exec("grant LT_RA to role LT_RC")
            quiet("drop role LT_RC"); quiet("drop role LT_RB"); quiet("drop role LT_RA")

            // вкладка: собирается, список наполняется, принципал выбирается
            if (!java.awt.GraphicsEnvironment.isHeadless()) {
                val entry = DbEntry("scratch", path = path, charset = "WIN1251", editMode = EditMode.LAZY)
                val host = EditorHost(
                    entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                    openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
                )
                var tab: SecurityTab? = null
                SwingUtilities.invokeAndWait { tab = SecurityTab(host, Principal("LT_SR", PrincipalType.ROLE)) }
                val end = System.currentTimeMillis() + 15_000
                while (System.currentTimeMillis() < end && tab!!.currentKey() != "R:LT_SR") Thread.sleep(100)
                assertEquals("R:LT_SR", tab!!.currentKey())
                SwingUtilities.invokeAndWait { tab!!.show(Principal("LT_SU", PrincipalType.USER)) }
                assertEquals("U:LT_SU", tab!!.currentKey())
                // при смене принципала остаётся открытым тот же раздел («Права на объекты»), хотя у роли вкладок больше
                fun sectionName() = (tab!!.javaClass.getDeclaredField("tabs").also { it.isAccessible = true }.get(tab) as javax.swing.JTabbedPane).selectedComponent.javaClass.simpleName
                SwingUtilities.invokeAndWait { tab!!.onCycleInnerTab(1); tab!!.onCycleInnerTab(1) }
                assertEquals("PrivilegesSection", sectionName())
                SwingUtilities.invokeAndWait { tab!!.show(Principal("LT_SR", PrincipalType.ROLE)) }
                assertEquals("PrivilegesSection", sectionName())
                SwingUtilities.invokeAndWait { tab!!.show(Principal.PUBLIC) }
                assertEquals("P:PUBLIC", tab!!.currentKey())
                SwingUtilities.invokeAndWait { tab!!.dispose() }
            }
        } finally {
            cleanup()
            setup.close()
        }
    }
}

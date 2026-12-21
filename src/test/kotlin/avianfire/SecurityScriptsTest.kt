package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals

class SecurityScriptsTest {
    private val user = Principal("SCOTT", PrincipalType.USER)
    private val key = { c: Char -> PrivKey(ObjClass.TABLE, "T1", c) }

    @Test
    fun grantsAreGroupedPerObjectAndLevel() {
        val script = SecurityScripts.privileges(
            user,
            listOf(PrivChange(key('S'), 0, 1), PrivChange(key('I'), 0, 1), PrivChange(key('D'), 0, 2), PrivChange(PrivKey(ObjClass.PROCEDURE, "P1", 'X'), 0, 1)),
            "SYSDBA",
        )
        assertEquals(
            "GRANT SELECT, INSERT ON T1 TO USER SCOTT;\nGRANT DELETE ON T1 TO USER SCOTT WITH GRANT OPTION;\nGRANT EXECUTE ON PROCEDURE P1 TO USER SCOTT;\n",
            script,
        )
    }

    @Test
    fun revokeNamesGrantorOnlyWhenItIsNotTheConnectionUser() {
        val script = SecurityScripts.privileges(
            user,
            listOf(PrivChange(key('S'), 1, 0, listOf("SYSDBA")), PrivChange(key('I'), 1, 0, listOf("BOSS")), PrivChange(key('D'), 2, 1, listOf("SYSDBA"))),
            "SYSDBA",
        )
        assertEquals(
            "REVOKE SELECT ON T1 FROM USER SCOTT;\nREVOKE INSERT ON T1 FROM USER SCOTT GRANTED BY BOSS;\nREVOKE GRANT OPTION FOR DELETE ON T1 FROM USER SCOTT;\n",
            script,
        )
    }

    @Test
    fun columnPrivilegesAndTargets() {
        val cols = listOf(PrivChange(PrivKey(ObjClass.TABLE, "T1", 'U', "A"), 0, 1), PrivChange(PrivKey(ObjClass.TABLE, "T1", 'U', "B"), 0, 1), PrivChange(PrivKey(ObjClass.TABLE, "T1", 'R', "A"), 0, 1))
        assertEquals(
            "GRANT UPDATE (A, B) ON T1 TO ROLE MANAGER;\nGRANT REFERENCES (A) ON T1 TO ROLE MANAGER;\n",
            SecurityScripts.privileges(Principal("MANAGER", PrincipalType.ROLE), cols, "SYSDBA"),
        )
        assertEquals("GRANT USAGE ON GENERATOR G1 TO PUBLIC;\n", SecurityScripts.privileges(Principal.PUBLIC, listOf(PrivChange(PrivKey(ObjClass.GENERATOR, "G1", 'G'), 0, 1)), "SYSDBA"))
    }

    @Test
    fun roleGrants() {
        val script = SecurityScripts.roles(
            listOf(RoleChange("R1", user, 0, 2), RoleChange("R2", user, 1, 0, listOf("SYSDBA")), RoleChange("R3", user, 2, 1, listOf("SYSDBA")), RoleChange("R4", user, 1, 1)),
            "SYSDBA",
        )
        assertEquals("GRANT R1 TO USER SCOTT WITH ADMIN OPTION;\nREVOKE R2 FROM USER SCOTT;\nREVOKE ADMIN OPTION FOR R3 FROM USER SCOTT;\n", script)
    }

    @Test
    fun userScripts() {
        assertEquals("CREATE USER BOB\n    PASSWORD 'it''s'\n    FIRSTNAME 'B'\n    GRANT ADMIN ROLE;\n", SecurityScripts.createUser("BOB", "it's", "B", "", "", true))
        val old = UserInfo("BOB", "B", "", "", true, false, null)
        assertEquals("", SecurityScripts.alterUser(old, "", "B", "", "", true, false))
        assertEquals("ALTER USER BOB\n    LASTNAME 'X'\n    GRANT ADMIN ROLE\n    INACTIVE;\n", SecurityScripts.alterUser(old, "", "B", "", "X", false, true))
    }

    @Test
    fun revokeEverythingForOrphan() {
        val script = SecurityScripts.revokeAll(
            user, listOf(MemberRow("R_ADMIN", 13, false, "SYSDBA"), MemberRow("R2", 13, true, "BOSS")),
            listOf(PrivRow(0, "T1", "U", 0, "A", "SYSDBA"), PrivRow(5, "P1", "X", 1, null, "BOSS")), "SYSDBA",
        )
        assertEquals(
            "REVOKE R_ADMIN FROM USER SCOTT;\nREVOKE R2 FROM USER SCOTT GRANTED BY BOSS;\nREVOKE UPDATE (A) ON T1 FROM USER SCOTT;\nREVOKE EXECUTE ON PROCEDURE P1 FROM USER SCOTT GRANTED BY BOSS;\n",
            script,
        )
    }
}

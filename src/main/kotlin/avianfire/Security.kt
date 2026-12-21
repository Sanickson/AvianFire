package avianfire

/** Кому выдаются права: пользователь, роль или все (`PUBLIC`). */
enum class PrincipalType(val code: Int) { USER(8), ROLE(13), PUBLIC(8) }

class Principal(val name: String, val type: PrincipalType) {
    /** Ключ для сравнения и сохранения рабочего стола, например `U:SYSDBA`. */
    val key: String get() = type.name.take(1) + ":" + name

    /** Получатель в операторах GRANT и REVOKE. */
    val target: String get() = when (type) {
        PrincipalType.PUBLIC -> "PUBLIC"
        PrincipalType.USER -> "USER " + quoteIdentifier(name)
        PrincipalType.ROLE -> "ROLE " + quoteIdentifier(name)
    }

    companion object {
        val PUBLIC = Principal("PUBLIC", PrincipalType.PUBLIC)
        fun fromKey(key: String): Principal? {
            val name = key.drop(2)
            return when (key.take(2)) {
                "U:" -> if (name == "PUBLIC") PUBLIC else Principal(name, PrincipalType.USER)
                "R:" -> Principal(name, PrincipalType.ROLE)
                "P:" -> PUBLIC
                else -> null
            }
        }
    }
}

/** Вид объекта, на который выдаются права: код `RDB$OBJECT_TYPE`, слово в GRANT и применимые права. */
enum class ObjClass(val code: Int, val keyword: String, val kind: Kind, val privileges: String) {
    TABLE(0, "", Kind.TABLES, "SIUDR"),
    VIEW(0, "", Kind.VIEWS, "SIUDR"),
    SYSTEM_TABLE(0, "", Kind.SYSTEM_TABLES, "SIUDR"),
    PROCEDURE(5, "PROCEDURE ", Kind.PROCEDURES, "X"),
    FUNCTION(15, "FUNCTION ", Kind.INTERNAL_FUNCTIONS, "X"),
    PACKAGE(18, "PACKAGE ", Kind.PACKAGES, "X"),
    GENERATOR(14, "GENERATOR ", Kind.GENERATORS, "G"),
    EXCEPTION(7, "EXCEPTION ", Kind.EXCEPTIONS, "G");

    companion object {
        fun of(kind: Kind) = entries.firstOrNull { it.kind == kind }
    }
}

/** Права и их слова в SQL: `G` это USAGE. */
object Privileges {
    const val ALL_TABLE = "SIUDR"

    fun word(p: Char) = when (p) {
        'S' -> "SELECT"; 'I' -> "INSERT"; 'U' -> "UPDATE"; 'D' -> "DELETE"; 'R' -> "REFERENCES"; 'X' -> "EXECUTE"; 'G' -> "USAGE"; else -> p.toString()
    }
}

/** Одно право на объект (или на поле объекта, [field]) и его уровень: 0 нет, 1 есть, 2 есть с правом передачи. */
data class PrivKey(val objClass: ObjClass, val objectName: String, val privilege: Char, val field: String? = null)

/** Изменение права: было [from], станет [to]; [grantors] это те, кто выдавал право (нужны для REVOKE). */
class PrivChange(val key: PrivKey, val from: Int, val to: Int, val grantors: List<String> = emptyList())

/** Изменение выдачи роли: [from] и [to] как у [PrivChange], 2 это `WITH ADMIN OPTION`. */
class RoleChange(val role: String, val principal: Principal, val from: Int, val to: Int, val grantors: List<String> = emptyList())

/**
 * Граф ролей: кто какие роли включает. Firebird не даёт выдать роль так, чтобы получился круг (A входит в B, B входит в C, C входит в A),
 * поэтому такие варианты показываются недоступными ещё до выполнения скрипта.
 */
object RoleGraph {
    /** [edges]: роль → роли, выданные ей. Роли, которые [from] включает прямо или через цепочку. */
    fun reachable(edges: Map<String, Set<String>>, from: String): Set<String> {
        val seen = LinkedHashSet<String>()
        val queue = ArrayDeque(listOf(from))
        while (queue.isNotEmpty()) {
            for (next in edges[queue.removeFirst()].orEmpty()) if (seen.add(next)) queue.addLast(next)
        }
        return seen
    }

    /** Выдача роли [role] роли [to] даст круг: [role] уже включает [to] (прямо или через другие роли) или это одна и та же роль. */
    fun wouldCycle(edges: Map<String, Set<String>>, role: String, to: String) = role == to || to in reachable(edges, role)

    /** Роли, выданные ролям, из выданных прав (членство в роли это привилегия `M`). */
    fun edgesOf(grants: List<Metadata.GrantFull>): Map<String, Set<String>> =
        grants.filter { it.privilege == "M" && it.granteeType == PrincipalType.ROLE.code }.groupBy({ it.grantee }, { it.objectName }).mapValues { it.value.toSet() }
}

/** Скрипты GRANT и REVOKE по изменениям; чистые функции, проверяются тестами. */
object SecurityScripts {
    private fun q(name: String) = quoteIdentifier(name)

    private fun grantorClause(grantor: String?, currentUser: String) =
        if (grantor != null && !grantor.equals(currentUser, ignoreCase = true)) " GRANTED BY ${q(grantor)}" else ""

    private fun onObject(c: ObjClass, name: String) = c.keyword + q(name)

    /** Скрипт для принципала [who] по изменениям прав [changes]; [currentUser] это пользователь соединения. */
    fun privileges(who: Principal, changes: List<PrivChange>, currentUser: String): String {
        val out = StringBuilder()
        val real = changes.filter { it.from != it.to }
        // сначала снятие, потом выдача: «со снятием права передачи» и «выдать заново» не пересекаются
        val revokes = LinkedHashMap<List<Any?>, MutableList<PrivKey>>()
        val grants = LinkedHashMap<List<Any?>, MutableList<PrivKey>>()
        for (c in real) {
            val k = c.key
            if (c.to == 0) {
                val grantors = c.grantors.ifEmpty { listOf(null) }
                for (g in grantors) revokes.getOrPut(listOf("REVOKE", k.objClass, k.objectName, g, k.field == null, if (k.field == null) null else k.privilege)) { ArrayList() } += k
            } else if (c.from == 2 && c.to == 1) {
                val grantors = c.grantors.ifEmpty { listOf(null) }
                for (g in grantors) revokes.getOrPut(listOf("OPTION", k.objClass, k.objectName, g, k.field == null, if (k.field == null) null else k.privilege)) { ArrayList() } += k
            } else {
                grants.getOrPut(listOf(c.to == 2, k.objClass, k.objectName, null, k.field == null, if (k.field == null) null else k.privilege)) { ArrayList() } += k
            }
        }
        for ((g, keys) in revokes) {
            val option = g[0] == "OPTION"
            val class_ = g[1] as ObjClass
            val name = g[2] as String
            out.append("REVOKE ").append(if (option) "GRANT OPTION FOR " else "").append(privilegeList(keys))
                .append(" ON ").append(onObject(class_, name)).append(" FROM ").append(who.target).append(grantorClause(g[3] as String?, currentUser)).append(";\n")
        }
        for ((g, keys) in grants) {
            val withOption = g[0] as Boolean
            val class_ = g[1] as ObjClass
            val name = g[2] as String
            out.append("GRANT ").append(privilegeList(keys)).append(" ON ").append(onObject(class_, name)).append(" TO ").append(who.target)
                .append(if (withOption) " WITH GRANT OPTION" else "").append(";\n")
        }
        return out.toString()
    }

    /** Список прав для одного оператора: «SELECT, INSERT» или для полей «UPDATE (A, B)». */
    private fun privilegeList(keys: List<PrivKey>): String {
        val columns = keys.filter { it.field != null }
        if (columns.isNotEmpty()) return columns.first().let { "${Privileges.word(it.privilege)} (${columns.joinToString(", ") { c -> q(c.field!!) }})" }
        return keys.map { it.privilege }.distinct().sortedBy { Privileges.ALL_TABLE.indexOf(it).let { i -> if (i < 0) 99 else i } }.joinToString(", ") { Privileges.word(it) }
    }

    /** Скрипт выдачи и снятия ролей. */
    fun roles(changes: List<RoleChange>, currentUser: String): String {
        val out = StringBuilder()
        for (c in changes.filter { it.from != it.to }) {
            val role = q(c.role)
            val who = c.principal.target
            if (c.to == 0) {
                for (g in c.grantors.ifEmpty { listOf(null) }) out.append("REVOKE $role FROM $who${grantorClause(g, currentUser)};\n")
            } else if (c.from == 2 && c.to == 1) {
                for (g in c.grantors.ifEmpty { listOf(null) }) out.append("REVOKE ADMIN OPTION FOR $role FROM $who${grantorClause(g, currentUser)};\n")
            } else {
                out.append("GRANT $role TO $who").append(if (c.to == 2) " WITH ADMIN OPTION" else "").append(";\n")
            }
        }
        return out.toString()
    }

    /** Все права принципала одним скриптом (вкладка «Скрипт»). */
    fun fullScript(who: Principal, roles: List<MemberRow>, privileges: List<PrivRow>): String {
        val out = StringBuilder()
        for (r in roles) out.append("GRANT ${q(r.name)} TO ${who.target}").append(if (r.adminOption) " WITH ADMIN OPTION" else "").append(";\n")
        if (roles.isNotEmpty() && privileges.isNotEmpty()) out.append('\n')
        val classOf = { type: Int -> ObjClass.entries.firstOrNull { it.code == type } }
        val whole = privileges.filter { it.field == null }.groupBy { Triple(it.objectType, it.objectName, it.grantOption >= 1) }
        for ((k, rows) in whole) {
            val c = classOf(k.first) ?: continue
            val list = rows.map { it.privilege[0] }.distinct().sortedBy { Privileges.ALL_TABLE.indexOf(it).let { i -> if (i < 0) 99 else i } }.joinToString(", ") { Privileges.word(it) }
            out.append("GRANT $list ON ${onObject(c, k.second)} TO ${who.target}").append(if (k.third) " WITH GRANT OPTION" else "").append(";\n")
        }
        val byColumns = privileges.filter { it.field != null }.groupBy { Triple(it.objectName, it.privilege, it.grantOption >= 1) }
        for ((k, rows) in byColumns) {
            val c = classOf(rows.first().objectType) ?: continue
            out.append("GRANT ${Privileges.word(k.second[0])} (${rows.joinToString(", ") { q(it.field!!) }}) ON ${onObject(c, k.first)} TO ${who.target}")
                .append(if (k.third) " WITH GRANT OPTION" else "").append(";\n")
        }
        return out.toString()
    }

    /** Скрипт создания пользователя. */
    fun createUser(name: String, password: String, first: String, middle: String, last: String, admin: Boolean): String {
        fun lit(s: String) = "'" + s.replace("'", "''") + "'"
        val parts = arrayListOf("PASSWORD ${lit(password)}")
        if (first.isNotEmpty()) parts += "FIRSTNAME ${lit(first)}"
        if (middle.isNotEmpty()) parts += "MIDDLENAME ${lit(middle)}"
        if (last.isNotEmpty()) parts += "LASTNAME ${lit(last)}"
        if (admin) parts += "GRANT ADMIN ROLE"
        return "CREATE USER ${quoteIdentifier(name)}\n    " + parts.joinToString("\n    ") + ";\n"
    }

    /** `ALTER USER` только с изменёнными полями; пустая строка, если менять нечего (пустой пароль значит «не менять»). */
    fun alterUser(old: UserInfo, password: String, first: String, middle: String, last: String, active: Boolean, admin: Boolean): String {
        fun lit(s: String) = "'" + s.replace("'", "''") + "'"
        val parts = ArrayList<String>()
        if (password.isNotEmpty()) parts += "PASSWORD ${lit(password)}"
        if (first != old.first) parts += "FIRSTNAME ${lit(first)}"
        if (middle != old.middle) parts += "MIDDLENAME ${lit(middle)}"
        if (last != old.last) parts += "LASTNAME ${lit(last)}"
        if (admin != old.admin) parts += if (admin) "GRANT ADMIN ROLE" else "REVOKE ADMIN ROLE"
        if (active != old.active) parts += if (active) "ACTIVE" else "INACTIVE"
        if (parts.isEmpty()) return ""
        return "ALTER USER ${quoteIdentifier(old.name)}\n    " + parts.joinToString("\n    ") + ";\n"
    }

    /**
     * Снимает все роли и права принципала: для «осиротевших» пользователей (записи в базе безопасности нет, а выданное осталось)
     * `DROP USER` невозможен, зато выданное можно отозвать.
     */
    fun revokeAll(who: Principal, roles: List<MemberRow>, privileges: List<PrivRow>, currentUser: String): String {
        val out = StringBuilder()
        for (r in roles) out.append("REVOKE ${q(r.name)} FROM ${who.target}${grantorClause(r.grantor, currentUser)};\n")
        for (p in privileges) {
            val c = ObjClass.entries.firstOrNull { it.code == p.objectType } ?: continue
            val word = Privileges.word(p.privilege[0]) + (p.field?.let { " (${q(it)})" } ?: "")
            out.append("REVOKE $word ON ${onObject(c, p.objectName)} FROM ${who.target}${grantorClause(p.grantor, currentUser)};\n")
        }
        return out.toString()
    }
}

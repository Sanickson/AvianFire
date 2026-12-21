package avianfire

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class ExtractOptions(
    val roles: Boolean = true,
    val domains: Boolean = true,
    val generators: Boolean = true,
    val generatorValues: Boolean = false,
    val exceptions: Boolean = true,
    val tables: Boolean = true,
    val views: Boolean = true,
    val procedures: Boolean = true,
    val functions: Boolean = true,
    val packages: Boolean = true,
    val constraints: Boolean = true,
    val indices: Boolean = true,
    val triggers: Boolean = true,
    val grants: Boolean = false,
    val comments: Boolean = true,
)

/** Выгрузка метаданных в воспроизводимый скрипт: порядок объектов учитывает зависимости. */
object Extractor {
    private fun names(data: List<CategoryData>, kind: Kind) = data.firstOrNull { it.kind == kind }?.names ?: emptyList()

    /** Представления в порядке, при котором зависимости идут раньше зависимых. */
    fun sortViews(views: List<String>, dependsOn: (String) -> List<String>): List<String> {
        val set = views.toSet()
        val result = ArrayList<String>()
        val state = HashMap<String, Int>() // 1 в обработке, 2 готово
        fun visit(v: String) {
            when (state[v]) { 2, 1 -> return }
            state[v] = 1
            dependsOn(v).filter { it in set && it != v }.sorted().forEach { visit(it) }
            state[v] = 2
            result += v
        }
        views.sorted().forEach { visit(it) }
        return result
    }

    fun generate(m: Metadata, data: List<CategoryData>, o: ExtractOptions, dbName: String, progress: (String) -> Unit = {}): String {
        val sb = StringBuilder()
        fun section(title: String) { sb.append("\n/* ").append(title).append(" */\n") }
        fun commit() { sb.append("COMMIT;\n") }

        sb.append("/* AvianFire metadata extract: ").append(dbName).append(", ")
            .append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))).append(" */\n")
        m.defaultCharset?.let { sb.append("/* Default character set of the source database: ").append(it).append(" (create the target database with the same one) */\n") }

        if (o.roles) {
            val roles = names(data, Kind.ROLES).filter { !it.startsWith("RDB$") }
            if (roles.isNotEmpty()) { section("Roles"); roles.forEach { sb.append("CREATE ROLE ${quoteIdentifier(it)};\n") }; commit() }
        }
        if (o.domains) {
            val list = names(data, Kind.DOMAINS)
            if (list.isNotEmpty()) {
                section("Domains")
                list.forEachIndexed { i, n -> progress("${t("kind.domains")}: ${i + 1}/${list.size}"); m.domain(n)?.let { sb.append(Ddl.domain(it)) } }
                commit()
            }
        }
        if (o.generators) {
            val list = names(data, Kind.GENERATORS)
            if (list.isNotEmpty()) {
                section("Generators")
                list.forEach { sb.append(Ddl.generator(it)) }
                if (o.generatorValues) list.forEach { sb.append("SET GENERATOR ${quoteIdentifier(it)} TO ${m.generatorValue(it)};\n") }
                commit()
            }
        }
        if (o.exceptions) {
            val list = names(data, Kind.EXCEPTIONS)
            if (list.isNotEmpty()) { section("Exceptions"); list.forEach { n -> m.exception(n)?.let { sb.append(Ddl.exception(it)) } }; commit() }
        }

        val tables = if (o.tables) names(data, Kind.TABLES) else emptyList()
        val postponed = ArrayList<String>()
        if (tables.isNotEmpty()) {
            section("Tables")
            tables.forEachIndexed { i, n ->
                progress("${t("kind.tables")}: ${i + 1}/${tables.size}")
                val cols = m.columns(n)
                val cons = m.constraints(n)
                sb.append(Ddl.createTable(n, cols, cons.filter { it.type == ConstraintType.PRIMARY || it.type == ConstraintType.UNIQUE }, m.relationType(n)))
                if (o.constraints) cons.filter { it.type == ConstraintType.FOREIGN || it.type == ConstraintType.CHECK }.forEach { postponed += Ddl.addConstraint(n, it) }
            }
            commit()
        }

        val procs = if (o.procedures) names(data, Kind.PROCEDURES) else emptyList()
        val funcs = if (o.functions) names(data, Kind.INTERNAL_FUNCTIONS) else emptyList()
        val procInfos = procs.mapIndexed { i, n -> progress("${t("kind.procedures")}: ${i + 1}/${procs.size}"); m.procedure(n) }.filterNotNull()
        val funcInfos = funcs.mapNotNull { m.function(it) }
        if (procInfos.isNotEmpty() || funcInfos.isNotEmpty()) {
            section("Stubs of procedures and functions (bodies follow below)")
            funcInfos.forEach { sb.append(Ddl.wrapTerm(Ddl.routineHeader(RoutineKind.FUNCTION, it.name, it.inputs, it.outputs, it.returns) + "\nbegin\n  return null;\nend")) }
            procInfos.forEach { sb.append(Ddl.wrapTerm(Ddl.routineHeader(RoutineKind.PROCEDURE, it.name, it.inputs, it.outputs, null) + "\nbegin\n" + (if (it.outputs.isNotEmpty()) "  suspend;\n" else "") + "end")) }
            commit()
        }

        if (o.packages) {
            val pk = names(data, Kind.PACKAGES).filter { !it.startsWith("RDB$") }
            if (pk.isNotEmpty()) {
                section("Packages")
                pk.forEach { n ->
                    m.pkg(n)?.let { p ->
                        sb.append(Ddl.wrapTerm("CREATE OR ALTER PACKAGE ${quoteIdentifier(p.name)}\n${asClause(p.header)}"))
                        p.body?.let { sb.append(Ddl.wrapTerm("RECREATE PACKAGE BODY ${quoteIdentifier(p.name)}\n${asClause(it)}")) }
                    }
                }
                commit()
            }
        }
        if (postponed.isNotEmpty()) { section("Foreign keys and checks"); postponed.forEach { sb.append(it) }; commit() }
        if (o.indices && o.tables) {
            val idx = m.allIndices().filter { it.constraintName == null }
            if (idx.isNotEmpty()) { section("Indices"); idx.forEach { sb.append(Ddl.createIndex(it)) }; commit() }
        }
        if (o.views) {
            val views = names(data, Kind.VIEWS)
            if (views.isNotEmpty()) {
                section("Views")
                sortViews(views) { v -> m.dependsOn(v).map { it.name } }.forEachIndexed { i, v ->
                    progress("${t("kind.views")}: ${i + 1}/${views.size}")
                    sb.append(Ddl.view(v, m.columns(v), m.viewSource(v)))
                }
                commit()
            }
        }

        if (funcInfos.isNotEmpty() || procInfos.isNotEmpty()) {
            section("Functions and procedures")
            funcInfos.forEach { sb.append(Ddl.routine(it)) }
            procInfos.forEach { sb.append(Ddl.routine(it)) }
            commit()
        }
        if (o.triggers) {
            val list = names(data, Kind.TRIGGERS)
            if (list.isNotEmpty()) {
                section("Triggers")
                list.forEachIndexed { i, n -> progress("${t("kind.triggers")}: ${i + 1}/${list.size}"); m.trigger(n)?.let { sb.append(Ddl.trigger(it)) } }
                commit()
            }
        }
        if (o.grants) {
            val grants = m.allGrants()
            if (grants.isNotEmpty()) {
                section("Grants")
                grants.forEach { g ->
                    val objectKeyword = when (g.objectType) { 5 -> "PROCEDURE "; 15 -> "FUNCTION "; 18 -> "PACKAGE "; else -> "" }
                    val who = when (g.userType) { 13 -> "ROLE "; 5 -> "PROCEDURE "; 2 -> "TRIGGER "; 0 -> "VIEW "; else -> "USER " }
                    val target = if (g.user == "PUBLIC") "PUBLIC" else who + quoteIdentifier(g.user)
                    sb.append("GRANT ${g.privileges.joinToString(", ")} ON $objectKeyword${quoteIdentifier(g.objectName)} TO $target${if (g.grantOption) " WITH GRANT OPTION" else ""};\n")
                }
                commit()
            }
        }
        if (o.comments) {
            val comments = m.commentStatements()
            if (comments.isNotEmpty()) { section("Descriptions"); comments.forEach { sb.append(it).append('\n') }; commit() }
        }
        return sb.toString()
    }

    internal fun asClause(source: String): String {
        val trimmed = source.trim('\r', '\n')
        return if (Regex("^as\\b", RegexOption.IGNORE_CASE).containsMatchIn(trimmed.trimStart())) trimmed else "AS\n$trimmed"
    }
}

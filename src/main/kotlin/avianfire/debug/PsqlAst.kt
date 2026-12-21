package avianfire.debug

/** Положение оператора в тексте: [start, end) и номер строки (с 1) начала. */
class Span(val start: Int, val end: Int, val line: Int)

sealed class Decl { abstract val span: Span }

class VarDecl(override val span: Span, val name: String, val type: String, val default: String?) : Decl()

class CursorDecl(override val span: Span, val name: String, val query: String) : Decl()

/** Параметр локальной подпрограммы: [type] без `NOT NULL`, [default] без `=`/`DEFAULT`. */
class ParamDecl(val name: String, val type: String, val default: String?)

/**
 * `DECLARE PROCEDURE/FUNCTION имя (…) [RETURNS …] AS … BEGIN … END` внутри процедуры. У процедуры выходные параметры в [outputs],
 * у функции один тип результата [returnType].
 */
class SubRoutineDecl(
    override val span: Span, val isFunction: Boolean, val name: String, val inputs: List<ParamDecl>, val outputs: List<ParamDecl>,
    val returnType: String?, val body: Block,
) : Decl()

sealed class Stmt { abstract val span: Span }

class Block(override val span: Span, val decls: List<Decl>, val body: List<Stmt>, val handlers: List<Handler>) : Stmt()

/** `WHEN условия DO оператор`; [conditions] разделены запятыми в исходном тексте. */
class Handler(val span: Span, val conditions: String, val body: Stmt)

class Assign(override val span: Span, val target: String, val expr: String) : Stmt()

class If(override val span: Span, val cond: String, val then: Stmt, val otherwise: Stmt?) : Stmt()

class While(override val span: Span, val label: String?, val cond: String, val body: Stmt) : Stmt()

/** `FOR SELECT … INTO … DO` (или `FOR EXECUTE STATEMENT`, тогда [dynamic]). */
class ForSelect(
    override val span: Span, val label: String?, val query: String, val into: List<String>, val cursor: String?, val dynamic: Boolean, val body: Stmt,
) : Stmt()

class Leave(override val span: Span, val label: String?) : Stmt()
class Continue(override val span: Span, val label: String?) : Stmt()
class Exit(override val span: Span) : Stmt()
class Suspend(override val span: Span) : Stmt()
class Return(override val span: Span, val expr: String) : Stmt()

/** `EXCEPTION имя [сообщение]`; [name] null для повторного выброса внутри `WHEN`. */
class Raise(override val span: Span, val name: String?, val rest: String) : Stmt()

class PostEvent(override val span: Span, val expr: String) : Stmt()

class ExecProcedure(override val span: Span, val name: String, val args: String, val returning: List<String>) : Stmt()

class ExecStatement(override val span: Span, val text: String, val into: List<String>) : Stmt()

/** Прочие запросы: INSERT, UPDATE, DELETE, MERGE, SELECT … INTO, WITH. [into] — переменные из `INTO`, [text] без них. */
class Sql(override val span: Span, val verb: String, val text: String, val into: List<String>) : Stmt()

class OpenCursor(override val span: Span, val name: String) : Stmt()
class FetchCursor(override val span: Span, val name: String, val direction: String, val into: List<String>) : Stmt()
class CloseCursor(override val span: Span, val name: String) : Stmt()
class Autonomous(override val span: Span, val body: Stmt) : Stmt()

/** Оператор, который парсер не узнал; сохраняется как текст, чтобы по статистике видеть, чего не хватает. */
class Unknown(override val span: Span, val text: String) : Stmt()

class PsqlParseException(message: String, val position: Int) : Exception(message)

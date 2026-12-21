package avianfire

import java.io.IOException
import java.sql.SQLException

/** Операция не начата: связь с базой потеряна, нужно переподключиться (кнопка в шапке базы). */
class ConnectionLostException(reason: String?) : RuntimeException(
    if (reason.isNullOrBlank()) t("loss.refused") else t("loss.refusedReason", reason),
)

/** Отличает обрыв связи с сервером от обычных ошибок SQL. */
object NetworkLoss {
    /** Коды Firebird: ошибки сети и потеря соединения с базой (`isc_net_read_err`, `isc_net_write_err`, `isc_lost_db_connection`, `isc_att_shutdown`). */
    private val codes = setOf(335544726, 335544727, 335544741, 335544856)

    private val markers = listOf(
        "error reading data from the connection", "error writing data to the connection", "connection reset", "broken pipe",
        "connection timed out", "no route to host", "network is unreachable", "software caused connection abort",
        "connection is closed", "connection closed", "no connection available", "lost connection",
    )

    fun isLoss(e: Throwable?): Boolean {
        var t = e
        var depth = 0
        while (t != null && depth++ < 12) {
            if (t is ConnectionLostException) return true
            if (t is java.net.SocketException || t is java.io.EOFException || t is java.net.SocketTimeoutException) return true
            if (t is IOException && markers.any { t.message.orEmpty().lowercase().contains(it) }) return true
            if (t is SQLException) {
                var s: SQLException? = t
                while (s != null) {
                    if (s.sqlState?.startsWith("08") == true && s.sqlState != "08004") return true
                    if (s.errorCode in codes) return true
                    s = s.nextException
                }
                if (markers.any { t.message.orEmpty().lowercase().contains(it) }) return true
            }
            t = if (t.cause === t) null else t.cause
        }
        return false
    }
}

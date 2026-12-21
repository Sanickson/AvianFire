package avianfire

import java.nio.ByteBuffer
import java.nio.ByteOrder

class OdsException(message: String) : Exception(message)

/** Ссылка на BLOB: номер записи-«головы» в таблице [relation]. */
class BlobId(val relation: Int, val number: Long)

/**
 * Чтение таблиц прямо из файла базы Firebird 1.5–2.5 (ODS 10–11) без сервера: нужно для файла `IBEXPERT.UDB` (User Database IBExpert,
 * формат Firebird 2.5, которого не открыть ни Jaybird 6, ни серверы 3–5). Только чтение и только то, что нужно для небольших таблиц:
 * страницы данных, сжатые записи (RLE), форматы записей из `RDB$FORMATS`, BLOB уровней 0–2. Не поддерживается: ODS 12 и новее, откат и не завершённые транзакции (файл считается закрытым нормально). Смещения в `RDB$RELATIONS` (идентификатор
 * 32, имя 42) сняты с файла ODS 11.2 и проверяются по системной таблице `RDB$RELATIONS` с номером 6.
 */
class OdsReader(private val bytes: ByteArray) {
    private val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val pageSize: Int
    val major: Int

    private class Slot(val relation: Int, val sequence: Long, val index: Int, val offset: Int, val length: Int, val page: Int)

    private class Descriptor(val type: Int, val length: Int, val offset: Int)

    private val slots = HashMap<Int, MutableList<Slot>>()
    private val spots = HashMap<Long, Slot>()
    private var formats: Map<Pair<Int, Int>, List<Descriptor>>? = null
    private var names: Map<String, Int>? = null

    init {
        if (bytes.size < 64) throw OdsException(t("ods.notDatabase"))
        pageSize = u16(16)
        val ods = u16(18)
        major = ods and 0x7fff
        if (pageSize < 1024 || pageSize % 1024 != 0 || ods and 0x8000 == 0) throw OdsException(t("ods.notDatabase"))
        if (major !in 10..11) throw OdsException(t("ods.unsupportedVersion", major))
        for (page in 0 until bytes.size / pageSize) {
            val base = page * pageSize
            if (bytes[base].toInt() != DATA_PAGE) continue
            val relation = u16(base + 20)
            val sequence = u32(base + 16)
            val count = u16(base + 22)
            for (i in 0 until count) {
                val entry = base + 24 + 4 * i
                if (entry + 4 > base + pageSize) break
                val offset = u16(entry)
                val length = u16(entry + 2)
                if (offset == 0 || offset + length > pageSize || length < RECORD_HEADER) continue
                val slot = Slot(relation, sequence, i, base + offset, length, page)
                slots.getOrPut(relation) { ArrayList() }.add(slot)
                spots[page.toLong() shl 16 or i.toLong()] = slot
            }
        }
    }

    private fun u16(o: Int) = (bytes[o].toInt() and 0xff) or ((bytes[o + 1].toInt() and 0xff) shl 8)
    private fun u32(o: Int) = buf.getInt(o).toLong() and 0xffffffffL

    private fun flags(s: Slot) = u16(s.offset + 10)

    /**
     * Данные записи без заголовка, распакованные. Запись, разбитая на части (флаг 8): у начала и промежуточных частей заголовок на 22 байта
     * со ссылкой на следующую часть (страница и номер записи на ней), у последней части обычный, на 13; сжимается запись целиком, поэтому
     * части склеиваются до распаковки.
     */
    private fun body(s: Slot): ByteArray {
        if (flags(s) and INCOMPLETE == 0) return unsqueeze(bytes, s.offset + RECORD_HEADER, s.offset + s.length)
        val packed = java.io.ByteArrayOutputStream()
        var piece = s
        var steps = 0
        while (flags(piece) and INCOMPLETE != 0) {
            if (piece.length < FRAGMENT_HEADER || ++steps > MAX_FRAGMENTS) throw OdsException(t("ods.fragmented"))
            packed.write(bytes, piece.offset + FRAGMENT_HEADER, piece.length - FRAGMENT_HEADER)
            piece = spots[u32(piece.offset + 16) shl 16 or u16(piece.offset + 20).toLong()] ?: throw OdsException(t("ods.fragmented"))
        }
        packed.write(bytes, piece.offset + RECORD_HEADER, piece.length - RECORD_HEADER)
        val all = packed.toByteArray()
        return unsqueeze(all, 0, all.size)
    }

    private val maxRecords get() = (pageSize - 24) / (4 + RECORD_HEADER)

    /** Номера и имена таблиц из `RDB$RELATIONS` (отношение номер 6). */
    fun relationNames(): Map<String, Int> = names ?: run {
        val result = LinkedHashMap<String, Int>()
        for (s in slots[6].orEmpty()) {
            if (flags(s) and SKIP_MASK != 0) continue
            val data = body(s)
            if (data.size < 73) continue
            result[String(data, 42, 31, Charsets.ISO_8859_1).trim()] = (data[32].toInt() and 0xff) or ((data[33].toInt() and 0xff) shl 8)
        }
        if (result["RDB\$RELATIONS"] != 6) throw OdsException(t("ods.layout"))
        names = result
        result
    }

    private fun formats(): Map<Pair<Int, Int>, List<Descriptor>> = formats ?: run {
        val result = HashMap<Pair<Int, Int>, List<Descriptor>>()
        for (s in slots[8].orEmpty()) {
            if (flags(s) and SKIP_MASK != 0) continue
            val data = body(s)
            if (data.size < 16) continue
            val relation = (data[4].toInt() and 0xff) or ((data[5].toInt() and 0xff) shl 8)
            val format = (data[6].toInt() and 0xff) or ((data[7].toInt() and 0xff) shl 8)
            val id = BlobId((data[8].toInt() and 0xff) or ((data[9].toInt() and 0xff) shl 8), le32(data, 12))
            val raw = blob(id)
            result[relation to format] = (0 until raw.size / 12).map { i ->
                val o = i * 12
                Descriptor(raw[o].toInt() and 0xff, (raw[o + 2].toInt() and 0xff) or ((raw[o + 3].toInt() and 0xff) shl 8), le32(raw, o + 8).toInt())
            }
        }
        formats = result
        result
    }

    private fun le32(a: ByteArray, o: Int): Long =
        (a[o].toLong() and 0xff) or ((a[o + 1].toLong() and 0xff) shl 8) or ((a[o + 2].toLong() and 0xff) shl 16) or ((a[o + 3].toLong() and 0xff) shl 24)

    /**
     * Строки таблицы [table] (последние версии записей). Значения: `Long` для SMALLINT, INTEGER и BIGINT, `ByteArray` для CHAR и VARCHAR,
     * [BlobId] для BLOB, `null` для NULL.
     */
    fun rows(table: String): List<List<Any?>> {
        val relation = relationNames()[table] ?: throw OdsException(t("ods.noTable", table))
        val all = formats()
        val out = ArrayList<List<Any?>>()
        for (s in slots[relation].orEmpty()) {
            val f = flags(s)
            if (f and SKIP_MASK != 0) continue
            val format = bytes[s.offset + 12].toInt() and 0xff
            val descriptors = all[relation to format] ?: continue
            val data = body(s)
            out += descriptors.mapIndexed { i, d -> value(data, i, d) }
        }
        return out
    }

    private fun value(data: ByteArray, i: Int, d: Descriptor): Any? {
        if (i / 8 < data.size && (data[i / 8].toInt() shr (i % 8)) and 1 == 1) return null
        if (d.offset + 1 > data.size) return null
        fun short() = (data[d.offset].toInt() and 0xff) or (data[d.offset + 1].toInt() shl 8)
        return when (d.type) {
            8 -> short().toShort().toLong()
            9 -> le32(data, d.offset).toInt().toLong()
            19 -> le32(data, d.offset) or (le32(data, d.offset + 4) shl 32)
            1 -> data.copyOfRange(d.offset, minOf(data.size, d.offset + d.length))
            3 -> { val n = short() and 0xffff; data.copyOfRange(d.offset + 2, minOf(data.size, d.offset + 2 + n)) }
            17 -> BlobId((data[d.offset].toInt() and 0xff) or ((data[d.offset + 1].toInt() and 0xff) shl 8), le32(data, d.offset + 4))
            else -> null
        }
    }

    /** Содержимое BLOB: сегменты (по два байта длины перед каждым) склеены. */
    fun blob(id: BlobId): ByteArray {
        val head = slots[id.relation].orEmpty().firstOrNull { flags(it) and BLOB != 0 && it.sequence * maxRecords + it.index == id.number }
            ?: throw OdsException(t("ods.noBlob"))
        val level = bytes[head.offset + 12].toInt() and 0xff
        val stream = java.io.ByteArrayOutputStream()
        fun page(p: Long) {
            val base = (p * pageSize).toInt()
            if (base + 28 > bytes.size) throw OdsException(t("ods.noBlob"))
            stream.write(bytes, base + 28, minOf(u16(base + 24), pageSize - 28))
        }
        fun pageNumbers(from: Int, to: Int) = (from until to step 4).map { u32(it) }
        when (level) {
            0 -> stream.write(bytes, head.offset + BLOB_HEADER, head.length - BLOB_HEADER)
            1 -> pageNumbers(head.offset + BLOB_HEADER, head.offset + head.length - 3).forEach { page(it) }
            2 -> for (parent in pageNumbers(head.offset + BLOB_HEADER, head.offset + head.length - 3)) {
                val base = (parent * pageSize).toInt()
                pageNumbers(base + 28, base + 28 + u16(base + 24) - 3).forEach { page(it) }
            }
            else -> throw OdsException(t("ods.noBlob"))
        }
        val data = stream.toByteArray()
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i + 2 <= data.size) {
            val n = (data[i].toInt() and 0xff) or ((data[i + 1].toInt() and 0xff) shl 8)
            i += 2
            out.write(data, i, minOf(n, data.size - i))
            i += n
        }
        return out.toByteArray()
    }

    companion object {
        private const val DATA_PAGE = 5
        private const val RECORD_HEADER = 13
        private const val FRAGMENT_HEADER = 22
        private const val MAX_FRAGMENTS = 10_000
        private const val BLOB_HEADER = 28

        // флаги записи: 1 удалена, 2 старая версия, 4 фрагмент, 8 неполная (разбита на части), 16 BLOB, 32 «предыдущая версия хранится
        // разностью» (сама запись полная и текущая), 64 «большой объект»; пропускаются удалённые, старые версии, фрагменты и BLOB
        private const val SKIP_MASK = 1 or 2 or 4 or 16
        private const val INCOMPLETE = 8
        private const val BLOB = 16

        /** Распаковка записи: байт длины со знаком; положительный: столько байт идёт как есть, отрицательный: следующий байт повторяется -n раз. */
        internal fun unsqueeze(src: ByteArray, from: Int, to: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream(maxOf(64, (to - from) * 2))
            var i = from
            while (i < to) {
                val n = src[i++].toInt()
                when {
                    n > 0 -> { out.write(src, i, minOf(n, to - i)); i += n }
                    n < 0 -> { if (i < to) repeat(-n) { out.write(src[i].toInt()) }; i++ }
                    else -> {}
                }
            }
            return out.toByteArray()
        }
    }
}

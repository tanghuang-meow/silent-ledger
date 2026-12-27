package com.tanghuang.silentledger.core.engine

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.UnsupportedCharsetException

/** An error with a safe, fixed diagnostic. Never include file names, field values or exception text. */
internal class InvalidBillCsv(val diagnostic: String, val truncatedRecord: Boolean = false) : Exception()

internal fun decodeBillCsv(bytes: ByteArray): String {
    if (bytes.isEmpty()) throw InvalidBillCsv("账单文件为空。")
    if (bytes.size > 8 * 1024 * 1024) throw InvalidBillCsv("账单超过 8 MiB，请分段导出。")
    if (bytes.any { it == 0.toByte() }) throw InvalidBillCsv("请选择解压后的 CSV 文件。")

    // A BOM is an explicit declaration. Do not reinterpret a damaged UTF-8 file as legacy text.
    val bom = bytes.size >= 3 && bytes[0] == 0xef.toByte() &&
        bytes[1] == 0xbb.toByte() && bytes[2] == 0xbf.toByte()
    fun decode(charset: Charset): String? = try {
        val offset = if (bom) 3 else 0
        charset.newDecoder().decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
    } catch (_: CharacterCodingException) {
        null
    }
    decode(Charsets.UTF_8)?.let { return it }
    if (!bom) {
        try {
            // GB18030 also covers the GBK repertoire used by old Alipay exports.
            decode(Charset.forName("GB18030"))?.let { return it }
        } catch (_: UnsupportedCharsetException) {
            throw InvalidBillCsv("当前设备不支持 GB18030，请将账单另存为 UTF-8 CSV。")
        }
    }
    throw InvalidBillCsv("账单编码损坏或不支持，请使用 UTF-8 或 GB18030 CSV。")
}

/**
 * Reads a single record at a time. Quoted fields preserve CRLF, CR and LF, including empty
 * lines. An open quote at EOF invalidates the entire unfinished tail, never a previous
 * complete record. Other invalid quoting is a structural error and aborts the file.
 */
internal class BillCsvReader(private val text: String) {
    private var offset = 0
    private val breaks = charArrayOf('\r', '\n')
    var line = 1
        private set

    // Exporters may prepend free-form text that isn't CSV, including unbalanced quotes.
    fun findHeader(): List<String> {
        while (offset < text.length) {
            val end = text.indexOfAny(breaks, offset).let { if (it < 0) text.length else it }
            val candidate = text.substring(offset, end)
            if (',' in candidate && '额' in candidate && '方' in candidate &&
                isStatementHeading(candidate.split(',', limit = 66).map { it.trim().trim('"') })
            ) {
                return next() ?: break
            }
            offset = end
            if (offset < text.length) newline()
        }
        throw InvalidBillCsv("未找到微信或支付宝账单表头，请选择官方导出的 CSV。")
    }

    private fun newline() {
        if (text[offset++] == '\r' && text.getOrNull(offset) == '\n') offset++
        line++
    }

    fun next(): List<String>? {
        if (offset >= text.length) return null
        val row = ArrayList<String>(16)
        val field = StringBuilder()
        var quoted = false
        var closed = false
        val start = line
        fun invalid(): Nothing = throw InvalidBillCsv("第 $start 行 CSV 引号格式错误，请检查文件。")
        fun appendField() {
            if (row.size >= 64) throw InvalidBillCsv("第 $start 行列数超过上限。")
            row.add(field.toString().trim())
            field.setLength(0)
            closed = false
        }
        while (offset < text.length) {
            val ch = text[offset]
            if (closed && ch != ',' && ch != '\r' && ch != '\n') invalid()
            when (ch) {
                '"' -> {
                    offset++
                    if (quoted && text.getOrNull(offset) == '"') {
                        field.append('"')
                        offset++
                    } else if (quoted) {
                        quoted = false
                        closed = true
                    } else if (field.isEmpty()) {
                        quoted = true
                    } else invalid()
                }
                '\r', '\n' -> {
                    val before = offset
                    newline()
                    if (!quoted) break
                    field.append(text, before, offset)
                }
                ',' -> {
                    offset++
                    if (quoted) field.append(',') else appendField()
                }
                else -> {
                    field.append(ch)
                    offset++
                }
            }
            if (field.length > 8192) throw InvalidBillCsv("第 $start 行字段过长，请检查文件。")
        }
        if (quoted) throw InvalidBillCsv("第 $start 行引号未闭合，已跳过该行及后续残缺内容。", truncatedRecord = true)
        appendField()
        return row
    }
}

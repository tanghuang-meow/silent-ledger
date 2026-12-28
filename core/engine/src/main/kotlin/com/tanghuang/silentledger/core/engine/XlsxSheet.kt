package com.tanghuang.silentledger.core.engine

import org.xml.sax.Attributes
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val CELL_LIMIT = 8192
private const val MAX_COLUMNS = 64
private val timePattern = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT)
private val identifierHeading = Regex("(?:.*(?:单号|订单号|交易号)|微信支付单号)")
private val cellReference = Regex("""([A-Z]{1,2})([0-9]{1,7})""")
private val customDate = Regex("""(?i)y+|d+|h+:m+|m+:s+""")
private val formatLiteral = Regex(""""[^"]*"|\\.|\[[^]]*]""")
private val number = Regex("""[+-]?\d+(?:\.\d+)?(?:[Ee][+-]?\d{1,2})?""")

private fun StringBuilder.appendCell(chars: CharArray, off: Int, size: Int) {
    if (length + size > CELL_LIMIT) throw InvalidBillCsv("工作簿单元格内容过长。")
    append(chars, off, size)
}

internal class XlsxMetadata : XlsxHandler() {
    private val strings = ArrayList<String>()
    private val styles = ArrayList<Int>()
    private val dateFormats = HashSet<Int>()
    private var charsStored = 0
    private var charsReferenced = 0
    private var date1904 = false
    private var inCellFormats = false
    private var phonetic = false
    private var collecting = false
    private var shared: StringBuilder? = null

    override fun open(name: String, attrs: Attributes) {
        when (name) {
            "workbookPr" -> date1904 = attrs.getValue("date1904") in setOf("1", "true")
            "numFmt" -> {
                val id = attrs.getValue("numFmtId")?.toIntOrNull() ?: return
                val format = attrs.getValue("formatCode").orEmpty()
                if (dateFormats.size >= 4096 || format.length > 1024) throw InvalidBillCsv("工作簿格式过多。")
                if (customDate.containsMatchIn(format.replace(formatLiteral, ""))) dateFormats.add(id)
            }
            "cellXfs" -> inCellFormats = true
            "xf" -> if (inCellFormats) {
                if (styles.size >= 65536) throw InvalidBillCsv("工作簿样式过多。")
                styles.add(attrs.getValue("numFmtId")?.toIntOrNull() ?: 0)
            }
            "si" -> {
                if (strings.size >= 200_000) throw InvalidBillCsv("工作簿共享文本过多。")
                shared = StringBuilder()
            }
            "rPh" -> phonetic = true
            "t" -> collecting = !phonetic
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        if (collecting) shared?.appendCell(ch, start, length)
    }

    override fun close(name: String) {
        when (name) {
            "cellXfs" -> inCellFormats = false
            "rPh" -> phonetic = false
            "t" -> collecting = false
            "si" -> {
                val text = checkNotNull(shared).toString()
                charsStored += text.length
                if (charsStored > 8 * 1024 * 1024) throw InvalidBillCsv("工作簿共享文本过长。")
                strings.add(text)
                shared = null
            }
        }
    }

    fun sharedString(index: String): String? {
        val text = index.toIntOrNull()?.let { strings.getOrNull(it) } ?: return null
        // A tiny repeated index can cause large downstream allocations during trimming,
        // fingerprinting and normalization even when the uncompressed ZIP is small.
        charsReferenced += text.length
        if (charsReferenced > 16 * 1024 * 1024) throw InvalidBillCsv("工作簿共享文本引用过多，请分段导出。")
        return text
    }

    /** Excel serial days are local wall-clock readings, not UTC instants. */
    fun numeric(text: String, style: Int, isTimeColumn: Boolean): String? {
        if (text.isEmpty()) return ""
        if (text.length > 64 || !number.matches(text)) return null
        val format = styles.getOrNull(style) ?: 0
        val date = format in 14..22 || format in 27..36 || format in 45..47 ||
            format in 50..58 || format in dateFormats
        if (!date && !isTimeColumn) {
            // Preserve digit-only identifiers verbatim, including leading zeroes.
            if (!text.contains('e', ignoreCase = true)) return text
            return BigDecimal(text).toPlainString().takeIf { it.length <= 64 }
        }
        val value = BigDecimal(text)
        if (value.signum() < 0 || value > BigDecimal(2_958_465)) return null
        val days = value.toLong()
        // The 1900 calendar contains a fictitious leap day at serial 60.
        if (!date1904 && days == 60L) return null
        val base = when {
            date1904 -> LocalDate.of(1904, 1, 1)
            days < 60 -> LocalDate.of(1899, 12, 31)
            else -> LocalDate.of(1899, 12, 30)
        }
        val seconds = value.subtract(BigDecimal.valueOf(days)).multiply(BigDecimal.valueOf(86400))
            .setScale(0, RoundingMode.HALF_UP).longValueExact()
        return base.plusDays(days).atStartOfDay().plusSeconds(seconds).format(timePattern)
    }
}

/** A single worksheet. Cells may be sparse (including missing trailing blank columns). */
internal class XlsxSheet(private val meta: XlsxMetadata) : XlsxHandler() {
    private var statements: StatementRows? = null
    private var width = 0
    private var timeColumns = emptySet<Int>()
    private var idColumns = emptySet<Int>()
    private var row = 0
    private var rowCount = 0
    private var inRow = false
    private var inCell = false
    private var inData = false
    private var badRow = false
    private var style = 0
    private var type = ""
    private var phonetic = false
    private var reading = false
    private var hasValue = false
    private val value = StringBuilder()
    private val cells = ArrayList<String>(16)

    override fun open(name: String, attrs: Attributes) {
        if (name == "sheetData") inData = true
        if (!inData) return
        when (name) {
            "row" -> {
                if (++rowCount > 50_000) throw InvalidBillCsv("工作表超过 5 万行，请分段导出。")
                val next = attrs.getValue("r")?.let { it.toIntOrNull() ?: 0 } ?: row + 1
                if (inRow || next <= row || next > 1_048_576) throw InvalidBillCsv("工作簿行号无效。")
                row = next
                inRow = true
                badRow = false
                cells.clear()
            }
            "c" -> {
                if (!inRow || inCell) throw InvalidBillCsv("工作簿单元格结构不完整。")
                val col = attrs.getValue("r")?.let { columnIndex(it) } ?: cells.size
                if (col !in cells.size until MAX_COLUMNS) throw InvalidBillCsv("第 $row 行的列号无效或列数过多。")
                while (cells.size < col) cells.add("")
                value.setLength(0)
                hasValue = false
                inCell = true
                type = attrs.getValue("t") ?: "n"
                style = attrs.getValue("s")?.toIntOrNull() ?: 0
            }
            "rPh" -> phonetic = true
            "v" -> if (inCell) {
                // Never concatenate two cached amounts or treat an inline string as a number.
                if (hasValue || type == "inlineStr") badRow = true
                hasValue = true
                reading = true
            }
            "t" -> reading = inCell && type == "inlineStr" && !phonetic
            "f" -> if (inCell) badRow = true // Never evaluate formulas or rely on stale cached results.
        }
    }

    private fun columnIndex(reference: String): Int {
        val match = cellReference.matchEntire(reference) ?: return -1
        if (match.groupValues[2].toInt() != row) return -1
        return match.groupValues[1].fold(0) { acc, letter -> acc * 26 + (letter - 'A' + 1) } - 1
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        if (reading) value.appendCell(ch, start, length)
    }

    override fun close(name: String) {
        if (!inData) return
        when (name) {
            "sheetData" -> inData = false
            "v", "t" -> reading = false
            "rPh" -> phonetic = false
            "c" -> {
                val raw = value.toString().trim()
                val decoded = when (type) {
                    "inlineStr", "str", "d" -> raw
                    "s" -> meta.sharedString(raw)
                    "n" -> if (cells.size in idColumns && raw.contains('e', ignoreCase = true)) {
                        // A rounded scientific-notation order ID cannot safely serve as an identity.
                        null
                    } else meta.numeric(raw, style, cells.size in timeColumns)
                    else -> null
                }
                if (decoded == null) badRow = true
                cells.add(decoded.orEmpty().trim())
                inCell = false
            }
            "row" -> {
                inRow = false
                val target = statements
                if (target == null) {
                    if (!isStatementHeading(cells)) return
                    if (badRow) throw InvalidBillCsv("第 $row 行表头含无效单元格。")
                    width = cells.indexOfLast(String::isNotEmpty) + 1
                    val headings = cells.map(::normalizedBillHeading)
                    timeColumns = headings.indices.filter { headings[it] in billTimeHeadings }.toSet()
                    idColumns = headings.indices.filter { identifierHeading.matches(headings[it]) }.toSet()
                    statements = StatementRows(cells.take(width))
                } else if (badRow) {
                    target.skip("第 $row 行包含公式或无效单元格，已跳过。")
                } else {
                    while (cells.size < width) cells.add("")
                    target.add(row, cells)
                }
            }
        }
    }

    fun finish(): BillImportParseResult = statements?.finish()
        ?: throw InvalidBillCsv("未在第一张工作表中找到微信或支付宝账单表头。")
}

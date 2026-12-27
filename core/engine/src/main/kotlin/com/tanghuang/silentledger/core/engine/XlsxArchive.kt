package com.tanghuang.silentledger.core.engine

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler
import java.io.FilterInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory

/** Dispatch by content. A renamed, damaged or unsupported ZIP must never fall back to CSV. */
class CompositeBillStatementParser : OfficialBillParser {
    private val csv = CompositeBillCsvParser()

    override fun parse(rawBytes: ByteArray, fileName: String): BillImportParseResult {
        if (rawBytes.size < 4 || rawBytes[0] != 0x50.toByte() || rawBytes[1] != 0x4b.toByte() ||
            rawBytes[2] != 3.toByte() || rawBytes[3] != 4.toByte()
        ) return csv.parse(rawBytes, fileName)
        return try {
            val metadata = XlsxMetadata()
            val sheet = XlsxSheet(metadata)
            val archive = XlsxArchive(rawBytes)
            // Entries can be in arbitrary ZIP order. Two streaming passes avoid holding the
            // inflated sheet (or a tree of all its cells) in memory alongside the ledger.
            archive.scan { name ->
                when (name) {
                    "xl/workbook.xml", "xl/styles.xml", "xl/sharedStrings.xml" -> metadata
                    else -> null
                }
            }
            archive.scan { name -> sheet.takeIf { name == "xl/worksheets/sheet1.xml" } }
            sheet.finish()
        } catch (e: InvalidBillCsv) {
            BillImportParseResult(emptyList(), 0, listOf(e.diagnostic.replace("CSV", "XLSX")))
        } catch (_: Exception) {
            // ZIP/XML exceptions may disclose cell text or private paths from the workbook.
            BillImportParseResult(emptyList(), 0, listOf("工作簿已损坏或格式不受支持，请重新导出官方 XLSX。"))
        }
    }
}

private class XlsxArchive(private val bytes: ByteArray) {
    init {
        if (bytes.size > 8 * 1024 * 1024) throw InvalidBillCsv("账单超过 8 MiB，请分段导出。")
    }

    fun scan(handlerFor: (String) -> XlsxHandler?) {
        val names = HashSet<String>()
        val buffer = ByteArray(8192)
        ZipInputStream(bytes.inputStream()).use { zip ->
            val limited = InflationLimit(zip)
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                if (name.length > 512 || name.startsWith('/') || '\\' in name || ".." in name.split('/') ||
                    !names.add(name) || names.size > 256
                ) throw InvalidBillCsv("工作簿目录异常或文件过多。")
                handlerFor(name)?.parse(limited)
                // Drain even ignored entries through the byte counter. Never trust declared sizes.
                while (limited.read(buffer, 0, buffer.size) >= 0) Unit
            }
        }
        if ("xl/worksheets/sheet1.xml" !in names) throw InvalidBillCsv("未找到 XLSX 的第一张工作表。")
    }
}

/** Shared by all members of one pass. Parsing a part must not close the underlying ZIP. */
private class InflationLimit(source: InputStream) : FilterInputStream(source) {
    private var remaining = 64 * 1024 * 1024
    private fun account(count: Int) {
        if (count > remaining) throw InvalidBillCsv("工作簿解压后超过 64 MiB，请分段导出。")
        if (count > 0) remaining -= count
    }

    override fun read() = super.read().also { if (it != -1) account(1) }
    override fun read(buffer: ByteArray, off: Int, len: Int) =
        super.read(buffer, off, len).also(::account)

    override fun close() = Unit
}

/**
 * Android and desktop SAX drivers recognize different feature sets. Force a UTF-8 character
 * stream and reject DTD and entity declarations before SAX sees them, even across buffer
 * boundaries. An alternate encoding in the XML declaration cannot reinterpret this stream.
 */
private class NoDtdReader(input: InputStream) : Reader() {
    private val source = InputStreamReader(input, Charsets.UTF_8.newDecoder()).buffered()
    private var tail = ""

    init {
        source.mark(1)
        if (source.read() != 0xfeff) source.reset()
    }

    override fun read(buffer: CharArray, off: Int, len: Int): Int {
        val count = source.read(buffer, off, len)
        if (count > 0) {
            val fragment = tail + String(buffer, off, count)
            if ("<!DOCTYPE" in fragment || "<!ENTITY" in fragment || '\u0000' in fragment) {
                throw InvalidBillCsv("工作簿包含不受支持的 XML 声明或编码。")
            }
            tail = fragment.takeLast(8)
        }
        return count
    }

    override fun close() = source.close()
}

internal abstract class XlsxHandler : DefaultHandler() {
    private var depth = 0

    fun parse(stream: InputStream) {
        val factory = SAXParserFactory.newInstance().apply { isNamespaceAware = true }
        val reader = factory.newSAXParser().xmlReader
        for ((feature, value) in listOf(
            "http://xml.org/sax/features/external-general-entities" to false,
            "http://xml.org/sax/features/external-parameter-entities" to false,
            "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false,
            "http://apache.org/xml/features/disallow-doctype-decl" to true,
        )) {
            try {
                reader.setFeature(feature, value)
            } catch (_: SAXException) {
                // NoDtdReader and the denying entity resolver are mandatory on every platform.
            }
        }
        reader.entityResolver = this
        reader.errorHandler = this
        reader.contentHandler = this
        try {
            NoDtdReader(stream).use { reader.parse(InputSource(it)) }
        } catch (e: SAXException) {
            // Some SAX drivers wrap the handler's checked exception. Only unwrap our own
            // fixed diagnostics, never the underlying parser message or workbook contents.
            throw (e.cause as? InvalidBillCsv ?: e)
        }
    }

    final override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
        throw SAXException("External entities disabled")

    final override fun error(e: SAXParseException) = throw e
    final override fun fatalError(e: SAXParseException) = throw e

    final override fun startElement(uri: String?, localName: String, qName: String?, attributes: Attributes) {
        if (++depth > 48 || attributes.length > 128) throw InvalidBillCsv("工作簿的 XML 结构超出限制。")
        open(localName, attributes)
    }

    final override fun endElement(uri: String?, localName: String, qName: String?) {
        close(localName)
        depth--
    }

    protected abstract fun open(name: String, attrs: Attributes)
    protected abstract fun close(name: String)
}

package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.EntryType
import com.tanghuang.silentledger.core.model.SourceType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Synthetic statements. Do not check in real orders, account numbers or exports. */
class XlsxStatementTest {
    private val parser = CompositeBillStatementParser()
    private val wx = "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注"
    private val ali = "交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注"
    private val sheetPath = "xl/worksheets/sheet1.xml"
    private val expectedTime = Instant.parse("2026-12-27T09:02:32Z").toEpochMilli()

    private fun zip(block: ZipOutputStream.() -> Unit): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use(block)
        return out.toByteArray()
    }

    private fun ZipOutputStream.part(name: String, body: String) {
        putNextEntry(ZipEntry(name))
        write(body.toByteArray())
        closeEntry()
    }

    private fun table(rows: String) =
        """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>$rows</sheetData></worksheet>"""

    private fun text(value: String, ref: String = ""): String {
        val marker = if (ref.isEmpty()) "" else "r=\"$ref\""
        return """<c $marker t="inlineStr"><is><t>$value</t></is></c>"""
    }

    private fun header(names: String) = "<row>" + names.split(',').joinToString("") { text(it) } + "</row>"

    private fun row(
        line: Int = 4, amount: String = "24.50", time: String = "46383.71009", style: Int = 0,
    ): String = """
        <row r="$line">
          <c r="A$line" s="$style"><v>$time</v></c>
          <c r="C$line" t="inlineStr"><is><r><t>小镇</t></r><r><t>面馆</t></r></is></c>
          <c r="D$line" t="inlineStr"><is><t>商品&#10;规格</t></is></c>
          <c r="E$line" t="str"><v>支出</v></c>
          <c r="F$line" t="n"><v>$amount</v></c>
          <c r="H$line" t="str"><v>支付成功</v></c>
          <c r="I$line" t="str"><v>000077&#x9;</v></c>
        </row>"""

    private fun file(rows: String) = zip { part(sheetPath, table(header(wx) + rows)) }

    private fun reject(file: ByteArray) {
        val result = parser.parse(file, "private.xlsx")
        assertTrue(result.drafts.isEmpty())
        assertTrue(result.warnings.isNotEmpty())
        assertFalse(result.warnings.any { "private" in it })
    }

    @Test fun magicRoutesRenamedCsvAndXlsxToTheSameLedgerIdentity() {
        val xml = table("<row>" + text("微信支付账单明细") + "</row>" + header(wx) + row())
        val xlsx = parser.parse(zip { part(sheetPath, "\uFEFF$xml") }, "fake.csv")
        val draft = xlsx.drafts.single()
        assertEquals(SourceType.WECHAT_BILL_IMPORT, draft.sourceType)
        assertEquals(2450L, draft.originalAmountMinor)
        assertEquals("000077", draft.externalTradeNo)
        assertEquals("小镇面馆", draft.merchant)
        assertEquals(expectedTime, draft.occurredAtEpochMs)
        val csv = "$wx\r\n2026-12-27\t17:02:32,商户消费,小镇面馆,面,支出,24.50,/,支付成功,000077,,"
        assertEquals(draft.fingerprint, parser.parse(csv.toByteArray(), "fake.xlsx").drafts.single().fingerprint)
    }

    @Test fun alipaySharedStringsAfterWorksheetAndZeroIsolation() {
        val doc = zip {
            part(sheetPath, table(header(ali) + """
                <row r="17">
                  <c r="A17" t="s"><v>0</v></c>
                  <c r="C17" t="s"><v>1</v></c>
                  <c r="F17" t="s"><v>2</v></c>
                  <c r="G17"><v>0.00</v></c>
                  <c r="H17" t="s"><v>3</v></c>
                  <c r="I17" t="s"><v>4</v></c>
                  <c r="J17" t="s"><v>5</v></c>
                </row>"""))
            part("xl/sharedStrings.xml", """
                <sst>
                  <si><t>2026-12-27&#x9;17:02:32</t></si>
                  <si><r><t>测试</t></r><rPh><t>pinyin</t></rPh><r><t>水站</t></r></si>
                  <si><t>支出</t></si><si><t>通用小票</t></si><si><t>交易成功</t></si>
                  <si><t> 0010000000000000000000000099&#x9;</t></si>
                </sst>""")
        }
        val result = parser.parse(doc)
        assertTrue(result.warnings.isEmpty())
        val draft = result.drafts.single()
        assertEquals(SourceType.ALIPAY_BILL_IMPORT, draft.sourceType)
        assertEquals(EntryType.IGNORED, draft.type)
        assertEquals("测试水站", draft.merchant)
        assertEquals("通用小票", draft.paymentChannel)
        assertEquals(0L, draft.originalAmountMinor)
        assertEquals("0010000000000000000000000099", draft.externalTradeNo)
        assertEquals(expectedTime, draft.occurredAtEpochMs)
    }

    @ParameterizedTest
    @ValueSource(ints = [14, 22, 27, 50, 164])
    fun dateStylesAnd1904Epoch(fmt: Int) {
        val styles = """
            <styleSheet>
              <numFmts><numFmt numFmtId="164" formatCode="yyyy-mm-dd hh:mm:ss"/></numFmts>
              <cellStyleXfs><xf numFmtId="1"/></cellStyleXfs>
              <cellXfs><xf numFmtId="0"/><xf numFmtId="$fmt"/></cellXfs>
            </styleSheet>
        """
        val book = zip {
            part("xl/styles.xml", styles)
            part(sheetPath, table(header(wx) + row(style = 1, time = "44921.71009")))
            part("xl/workbook.xml", """<workbook><workbookPr date1904="1"/></workbook>""")
        }
        val draft = parser.parse(book).drafts.single()
        assertEquals(expectedTime, draft.occurredAtEpochMs)
        assertEquals(2450L, draft.originalAmountMinor)
    }

    @Test fun roundingAtMidnightAndNumericScientificNotation() {
        val draft = parser.parse(file(row(amount = "2.45E+1", time = "46383.9999999999"))).drafts.single()
        assertEquals(Instant.parse("2026-12-27T16:00:00Z").toEpochMilli(), draft.occurredAtEpochMs)
        assertEquals(2450L, draft.originalAmountMinor)
    }

    @ParameterizedTest
    @ValueSource(strings = ["60", "-1.01", "1e99", "1e999999999", "Infinity"])
    fun malformedSerialOnlyRejectsTheAffectedRow(serial: String) {
        val result = parser.parse(file(row(48, time = serial) + row(49)))
        assertEquals(1, result.skippedRows)
        assertTrue("48" in result.warnings.single())
        assertEquals(1, result.drafts.size)
    }

    @ParameterizedTest
    @ValueSource(strings = ["<f>1+1</f><v>2</v>", "<v>1e5000000</v>", "<v>private</v>"])
    fun formulaAndInvalidNumbersCannotPoisonAdjacentRows(cell: String) {
        val result = parser.parse(file(row().replace("<v>24.50</v>", cell) + row(7)))
        assertEquals(1, result.skippedRows)
        assertEquals(1, result.drafts.size)
        assertFalse("private" in result.warnings.single())
    }

    @Test fun missingSharedIndexAndExcelErrorAreSafeRowErrors() {
        val first = row().replace("""t="n"><v>24.50""", """t="s"><v>199""")
        val second = row(5).replace("""t="n"><v>24.50""", """t="e"><v>#N/A""")
        val result = parser.parse(file(first + second + row(6)))
        assertEquals(2, result.skippedRows)
        assertEquals("小镇面馆", result.drafts.single().merchant)
    }

    @Test fun booleanAndDuplicateValueElementsCannotBecomePayments() {
        val bool = row().replace("""t="n"><v>24.50""", """t="b"><v>1""")
        val invalid = row(5).replace("<v>24.50</v>", "<v>2</v><v>4.50</v>")
        val result = parser.parse(file(bool + invalid + row(6)))
        assertEquals(2, result.skippedRows)
        assertEquals(2450L, result.drafts.single().originalAmountMinor)
    }

    @Test fun rejectsDoctypeAndEntityDeclarationsInAllReadParts() {
        val declaration = "<!DOCTYPE sst [<!ENTITY x SYSTEM 'file:///private'>]>"
        val sheet = table(header(wx) + row())
        reject(zip { part(sheetPath, declaration + sheet) })
        reject(zip { part(sheetPath, sheet); part("xl/sharedStrings.xml", declaration + "<sst/>") })
        reject(zip { part(sheetPath, sheet); part("xl/workbook.xml", declaration + "<workbook/>") })
        reject(zip { part(sheetPath, sheet); part("xl/styles.xml", declaration + "<styleSheet/>") })
        reject(zip { part(sheetPath, " ".repeat(8190) + declaration + sheet) })
    }

    @Test fun rejectNestedXmlBadPathsAndMissingOrMalformedSheets() {
        val valid = table(header(wx) + row())
        reject(zip { part("xl/sheet.xml", valid) })
        reject(zip { part("../private", "hidden"); part(sheetPath, valid) })
        reject(zip { part(sheetPath, valid.dropLast(1)) })
        reject(zip { part(sheetPath, table("<a>".repeat(49) + "</a>".repeat(49) + header(wx))) })
        reject(zip { part(sheetPath, table(row())) })
        reject(zip { part(sheetPath, valid); repeat(256) { part("other/$it", "x") } })
        reject(file(row().replace("F4", "ZZ4")))
        reject(file(row().replace("F4", "A4")))
        reject(file(row().replace("面馆", "甲".repeat(8193))))
    }

    @Test fun rowLimitAndCompressedByteLimitAreAtomic() {
        reject(file(row() + "<row/>".repeat(50_000)))
        reject(file(row()) + ByteArray(8 * 1024 * 1024))
        reject(byteArrayOf(80, 75, 3, 4, 0, 1))
    }

    @Test fun inflationBudgetAlsoAppliesToUnknownPartsAndUnknownDeclaredSizes() {
        val bomb = zip {
            part(sheetPath, table(header(wx) + row()))
            putNextEntry(ZipEntry("unrelated.bin"))
            val block = ByteArray(64 * 1024)
            repeat(1024) { write(block) }
            closeEntry()
        }
        assertTrue(bomb.size < 1024 * 1024)
        reject(bomb)
    }

    @Test fun repeatedIndexCannotExpandBeyondTheSharedTextBudget() {
        val refs = """<row><c t="s"><v>0</v></c></row>""".repeat(2049)
        val book = zip {
            part("xl/sharedStrings.xml", "<sst><si><t>" + "甲".repeat(8192) + "</t></si></sst>")
            part(sheetPath, table(refs + header(wx) + row(2052)))
        }
        val result = parser.parse(book)
        assertTrue(result.drafts.isEmpty())
        assertTrue("共享文本引用过多" in result.warnings.single(), result.warnings.toString())
    }

    @Test fun anIntactSheetInATruncatedZipIsNotACompleteStatement() {
        val book = file(row())
        reject(book.copyOf(book.size - 1))
        reject(book.copyOf(book.size - 22))
    }

    @Test fun validArchiveCommentAndMetadataMentioningMoneyDoNotMaskTheHeader() {
        val book = zip {
            setComment("local statement")
            part(sheetPath, table("<row>" + text("说明：交易对方、金额") + "</row>" + header(wx) + row()))
        }
        assertEquals(2450L, parser.parse(book).drafts.single().originalAmountMinor)
    }

    @Test fun whitespacePaddedExcelDateHeadingStillConvertsSerialWithoutStyle() {
        val book = zip { part(sheetPath, table(header(wx.replace("交易时间", "交易 时间")) + row())) }
        assertEquals(expectedTime, parser.parse(book).drafts.single().occurredAtEpochMs)
    }

    @ParameterizedTest
    @ValueSource(strings = ["2026-12-27T09:02:32Z", "2026-12-27T17:02:32.000+08:00", "2026-12-27T17:02:32.000"])
    fun excelDateCellUsesOffsetOrShanghaiLocalTime(stamp: String) {
        val data = row().replace("""s="0"><v>46383.71009""", """t="d"><v>$stamp""")
        assertEquals(expectedTime, parser.parse(file(data)).drafts.single().occurredAtEpochMs)
    }

    @Test fun scientificIdentifierCannotSilentlyReplaceAnExactLongOrderNumber() {
        val broken = row().replace("""t="str"><v>000077&#x9;""", """t="n"><v>1.23456789012345E+27""")
        val parsed = parser.parse(file(broken + row(line = 5)))
        assertEquals(1, parsed.skippedRows)
        assertEquals("000077", parsed.drafts.single().externalTradeNo)
    }
}

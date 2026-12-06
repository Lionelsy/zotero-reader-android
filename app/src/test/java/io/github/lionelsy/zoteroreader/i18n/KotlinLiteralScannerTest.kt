package io.github.lionelsy.zoteroreader.i18n

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins [KotlinLiteralScanner]; a miss here would hide hardcoded text from [HardcodedUiTextTest]. */
class KotlinLiteralScannerTest {

    private val scanner = KotlinLiteralScanner()

    @Test
    fun findsAStringNestedInsideATemplate() {
        val literals = scanner.scan(
            "val message = \"导出失败：\${it.message ?: \"无法写入文件\"}\""
        )
        assertEquals(
            listOf("无法写入文件", "导出失败：\${it.message ?: \"无法写入文件\"}"),
            literals.map { it.text }
        )
        assertTrue(literals.all { it.line == 1 })
    }

    @Test
    fun keepsTemplateBracesInsideNestedStringsFromClosingTheTemplate() {
        val literals = scanner.scan(
            "val line = \"已清理 \${items.joinToString(\"、\")} 处\""
        )
        assertEquals(
            listOf("、", "已清理 \${items.joinToString(\"、\")} 处"),
            literals.map { it.text }
        )
    }

    @Test
    fun templatesMaySpanLinesAndKeepTheOuterStartLine() {
        val literals = scanner.scan(
            "val text = \"第一段 \" +\n" +
                "    \"\${value}\" +\n" +
                "    \" 第二段\""
        )
        assertEquals(listOf("第一段 ", "\${value}", " 第二段"), literals.map { it.text })
        assertEquals(listOf(1, 2, 3), literals.map { it.line })
    }

    @Test
    fun ignoresCommentsAndCharLiterals() {
        val literals = scanner.scan(
            "// \"注释里的中文\"\n" +
                "val quote = '\"'\n" +
                "/* \"块注释里的中文\" */\n" +
                "val real = \"真的\""
        )
        assertEquals(listOf("真的"), literals.map { it.text })
    }

    @Test
    fun rawStringsKeepQuotesAndEscapesAsWritten() {
        val literals = scanner.scan("val raw = \"\"\"line \\\\n \"quoted\" 中文\"\"\"")
        assertEquals(listOf("line \\\\n \"quoted\" 中文"), literals.map { it.text })
    }
}

package io.github.lionelsy.zoteroreader.i18n

/**
 * Extracts every Kotlin string literal from a source file, including a string nested inside a
 * `${...}` template expression. [HardcodedUiTextTest] finds UI text with it, and
 * [KotlinLiteralScannerTest] pins what counts as a literal.
 *
 * The text is the source between the quotes, with escapes left as written (`\n` stays two
 * characters). Comments, char literals and the quotes of a nested string never become literals.
 * A template may span lines; a normal string cannot.
 */
internal class KotlinLiteralScanner {

    data class Literal(val line: Int, val text: String)

    private sealed interface Frame {
        class Str(val buffer: StringBuilder, val line: Int, val raw: Boolean) : Frame
        class Template(var depth: Int) : Frame
        data object Block : Frame
        data object LineComment : Frame
    }

    fun scan(source: String): List<Literal> {
        val out = ArrayList<Literal>()
        val stack = ArrayList<Frame>()
        var line = 1
        var index = 0
        val length = source.length

        fun appendAll(text: String) {
            for (frame in stack) {
                if (frame is Frame.Str) frame.buffer.append(text)
            }
        }

        fun appendBelow(text: String) {
            val strings = stack.filterIsInstance<Frame.Str>()
            for (frame in strings.dropLast(1)) frame.buffer.append(text)
        }

        fun emit(frame: Frame.Str) {
            out += Literal(frame.line, frame.buffer.toString())
        }

        while (index < length) {
            val top = stack.lastOrNull()
            val ch = source[index]

            if (top is Frame.Block) {
                val end = source.indexOf("*/", index)
                if (end < 0) {
                    line += source.substring(index).count { it == '\n' }
                    index = length
                    continue
                }
                line += source.substring(index, end + 2).count { it == '\n' }
                index = end + 2
                stack.removeAt(stack.lastIndex)
                continue
            }

            if (top is Frame.LineComment) {
                if (ch == '\n') {
                    stack.removeAt(stack.lastIndex)
                    line++
                    index++
                    continue
                }
                appendBelow(ch.toString())
                index++
                continue
            }

            if (top is Frame.Str && top.raw) {
                when {
                    source.startsWith("\"\"\"", index) -> {
                        appendBelow("\"\"\"")
                        stack.removeAt(stack.lastIndex)
                        emit(top)
                        index += 3
                    }
                    ch == '$' && index + 1 < length && source[index + 1] == '{' -> {
                        appendAll("\${")
                        stack += Frame.Template(1)
                        index += 2
                    }
                    else -> {
                        appendAll(ch.toString())
                        if (ch == '\n') line++
                        index++
                    }
                }
                continue
            }

            if (top is Frame.Str) {
                when {
                    ch == '\\' && index + 1 < length -> {
                        appendAll(source.substring(index, index + 2))
                        if (source[index + 1] == '\n') line++
                        index += 2
                    }
                    ch == '"' -> {
                        appendBelow("\"")
                        stack.removeAt(stack.lastIndex)
                        emit(top)
                        index++
                    }
                    ch == '$' && index + 1 < length && source[index + 1] == '{' -> {
                        appendAll("\${")
                        stack += Frame.Template(1)
                        index += 2
                    }
                    else -> {
                        appendAll(ch.toString())
                        if (ch == '\n') line++
                        index++
                    }
                }
                continue
            }

            if (top is Frame.Template) {
                when {
                    source.startsWith("\"\"\"", index) -> {
                        appendAll("\"\"\"")
                        stack += Frame.Str(StringBuilder(), line, raw = true)
                        index += 3
                    }
                    ch == '"' -> {
                        appendAll("\"")
                        stack += Frame.Str(StringBuilder(), line, raw = false)
                        index++
                    }
                    ch == '\'' -> {
                        appendAll("'")
                        index++
                        while (index < length) {
                            val current = source[index]
                            if (current == '\\' && index + 1 < length) {
                                appendAll(source.substring(index, index + 2))
                                if (source[index + 1] == '\n') line++
                                index += 2
                                continue
                            }
                            appendAll(current.toString())
                            if (current == '\n') line++
                            index++
                            if (current == '\'') break
                        }
                    }
                    source.startsWith("//", index) -> {
                        appendAll("//")
                        stack += Frame.LineComment
                        index += 2
                    }
                    source.startsWith("/*", index) -> {
                        appendAll("/*")
                        stack += Frame.Block
                        index += 2
                    }
                    ch == '{' -> {
                        appendAll("{")
                        top.depth++
                        index++
                    }
                    ch == '}' -> {
                        appendAll("}")
                        top.depth--
                        index++
                        if (top.depth == 0) stack.removeAt(stack.lastIndex)
                    }
                    else -> {
                        appendAll(ch.toString())
                        if (ch == '\n') line++
                        index++
                    }
                }
                continue
            }

            // Code mode.
            when {
                source.startsWith("\"\"\"", index) -> {
                    stack += Frame.Str(StringBuilder(), line, raw = true)
                    index += 3
                }
                ch == '"' -> {
                    stack += Frame.Str(StringBuilder(), line, raw = false)
                    index++
                }
                ch == '\'' -> {
                    index++
                    while (index < length) {
                        val current = source[index]
                        if (current == '\\' && index + 1 < length) {
                            if (source[index + 1] == '\n') line++
                            index += 2
                            continue
                        }
                        if (current == '\n') line++
                        index++
                        if (current == '\'') break
                    }
                }
                source.startsWith("//", index) -> {
                    stack += Frame.LineComment
                    index += 2
                }
                source.startsWith("/*", index) -> {
                    stack += Frame.Block
                    index += 2
                }
                ch == '\n' -> {
                    line++
                    index++
                }
                else -> index++
            }
        }

        while (stack.isNotEmpty()) {
            val frame = stack.removeAt(stack.lastIndex)
            if (frame is Frame.Str) emit(frame)
        }
        return out
    }
}

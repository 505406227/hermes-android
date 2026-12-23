package app.hermes.android

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import app.hermes.android.designsystem.HermesSemanticColors
import app.hermes.android.designsystem.ensureMinimumContrast

internal const val CODE_HIGHLIGHT_MAX_CHARS = 20_000
internal const val CODE_HIGHLIGHT_MAX_LINES = 500

internal enum class SyntaxTokenKind {
    Plain,
    Keyword,
    StringLiteral,
    NumberOrConst,
    TypeName,
    FunctionOrKey,
    Comment,
    Punctuation,
}

@Immutable
internal data class SyntaxTokenSpan(
    val start: Int,
    val end: Int,
    val kind: SyntaxTokenKind,
)

@Immutable
internal data class SyntaxTokenColors(
    val background: Color,
    val plain: Color,
    val keyword: Color,
    val string: Color,
    val number: Color,
    val type: Color,
    val function: Color,
    val comment: Color,
    val punctuation: Color,
) {
    fun colorFor(kind: SyntaxTokenKind): Color =
        when (kind) {
            SyntaxTokenKind.Plain -> plain
            SyntaxTokenKind.Keyword -> keyword
            SyntaxTokenKind.StringLiteral -> string
            SyntaxTokenKind.NumberOrConst -> number
            SyntaxTokenKind.TypeName -> type
            SyntaxTokenKind.FunctionOrKey -> function
            SyntaxTokenKind.Comment -> comment
            SyntaxTokenKind.Punctuation -> punctuation
        }

    fun allForegroundColors(): Map<SyntaxTokenKind, Color> =
        mapOf(
            SyntaxTokenKind.Plain to plain,
            SyntaxTokenKind.Keyword to keyword,
            SyntaxTokenKind.StringLiteral to string,
            SyntaxTokenKind.NumberOrConst to number,
            SyntaxTokenKind.TypeName to type,
            SyntaxTokenKind.FunctionOrKey to function,
            SyntaxTokenKind.Comment to comment,
            SyntaxTokenKind.Punctuation to punctuation,
        )
}

internal fun resolveCodeSyntaxColors(
    scheme: ColorScheme,
    semantic: HermesSemanticColors,
    isDark: Boolean,
    dynamicColor: Boolean,
): SyntaxTokenColors {
    val codeBg = scheme.surfaceContainerLowest

    fun clamp(color: Color): Color =
        ensureMinimumContrast(
            foreground = color,
            background = codeBg,
            minContrast = 4.5,
            preferLight = isDark,
        )

    if (!dynamicColor) {
        return if (isDark) {
            SyntaxTokenColors(
                background = codeBg,
                plain = clamp(Color(0xFFEFEBE4)),
                keyword = clamp(Color(0xFFF59670)),
                string = clamp(Color(0xFF7CD9AE)),
                number = clamp(Color(0xFFF2C26B)),
                type = clamp(Color(0xFF8BC2FF)),
                function = clamp(Color(0xFFD4A5FF)),
                comment = clamp(Color(0xFF9E968B)),
                punctuation = clamp(Color(0xFFB8AFA4)),
            )
        } else {
            SyntaxTokenColors(
                background = codeBg,
                plain = clamp(Color(0xFF1F1B16)),
                keyword = clamp(Color(0xFFB53D1B)),
                string = clamp(Color(0xFF1B6B46)),
                number = clamp(Color(0xFF8C4E00)),
                type = clamp(Color(0xFF1E5B99)),
                function = clamp(Color(0xFF6D3B8E)),
                comment = clamp(Color(0xFF6B6359)),
                punctuation = clamp(Color(0xFF5E564D)),
            )
        }
    }

    val baseFunction = if (isDark) Color(0xFFD4A5FF) else Color(0xFF6D3B8E)
    return SyntaxTokenColors(
        background = codeBg,
        plain = clamp(scheme.onSurface),
        keyword = clamp(scheme.primary),
        string = clamp(semantic.success),
        number = clamp(semantic.warning),
        type = clamp(scheme.tertiary),
        function = clamp(lerp(baseFunction, scheme.primary, 0.12f)),
        comment = clamp(scheme.onSurfaceVariant),
        punctuation = clamp(scheme.onSurfaceVariant),
    )
}

internal fun canonicalCodeLanguage(raw: String): String =
    when (raw.trim().lowercase()) {
        "kt", "kts", "kotlin" -> "kotlin"
        "java" -> "java"
        "py", "python", "python3" -> "python"
        "js", "jsx", "mjs", "cjs", "javascript" -> "javascript"
        "ts", "tsx", "typescript" -> "typescript"
        "json", "jsonc", "json5" -> "json"
        "yml", "yaml" -> "yaml"
        "sh", "bash", "zsh", "shell", "console", "pwsh", "ps1", "powershell" -> "bash"
        "sql", "sqlite", "postgres", "postgresql", "mysql" -> "sql"
        "xml", "html", "htm", "svg", "xhtml" -> "xml"
        "css", "scss", "less" -> "css"
        "rs", "rust" -> "rust"
        "go", "golang" -> "go"
        "c", "h", "cpp", "cc", "cxx", "hpp", "c++" -> "c"
        "swift" -> "swift"
        "md", "markdown" -> "markdown"
        "diff", "patch" -> "diff"
        else -> ""
    }

internal fun exceedsHighlightBudget(code: String): Boolean {
    if (code.length > CODE_HIGHLIGHT_MAX_CHARS) return true
    var lines = 1
    for (i in code.indices) {
        if (code[i] == '\n') {
            lines++
            if (lines > CODE_HIGHLIGHT_MAX_LINES) return true
        }
    }
    return false
}

internal fun highlightCode(
    code: String,
    language: String,
    colors: SyntaxTokenColors,
    streaming: Boolean = false,
): AnnotatedString {
    if (code.isEmpty() || exceedsHighlightBudget(code)) {
        return AnnotatedString(code)
    }
    val limit =
        if (streaming) {
            val lastNewline = code.lastIndexOf('\n')
            if (lastNewline < 0) return AnnotatedString(code)
            lastNewline + 1
        } else {
            code.length
        }
    val spans = tokenizeCode(code.substring(0, limit), language)
    if (spans.isEmpty()) return AnnotatedString(code)
    return buildAnnotatedString {
        append(code)
        for (span in spans) {
            if (span.kind == SyntaxTokenKind.Plain) continue
            val start = span.start.coerceIn(0, code.length)
            val end = span.end.coerceIn(start, code.length)
            if (start >= end) continue
            addStyle(
                SpanStyle(
                    color = colors.colorFor(span.kind),
                    fontWeight = if (span.kind == SyntaxTokenKind.Keyword) FontWeight.Medium else null,
                    fontStyle = if (span.kind == SyntaxTokenKind.Comment) FontStyle.Italic else null,
                ),
                start = start,
                end = end,
            )
        }
    }
}

internal fun tokenizeCode(
    code: String,
    language: String,
): List<SyntaxTokenSpan> {
    if (code.isEmpty() || exceedsHighlightBudget(code)) return emptyList()
    return when (val lang = canonicalCodeLanguage(language)) {
        "diff" -> tokenizeDiff(code)
        "json" -> tokenizeJson(code)
        "yaml" -> tokenizeYaml(code)
        "xml" -> tokenizeXml(code)
        "markdown" -> tokenizeMarkdown(code)
        else -> tokenizeGeneral(code, lang)
    }
}

private fun tokenizeDiff(code: String): List<SyntaxTokenSpan> =
    buildList {
        var lineStart = 0
        while (lineStart < code.length) {
            val nl = code.indexOf('\n', lineStart)
            val lineEnd = if (nl < 0) code.length else nl
            if (lineEnd > lineStart) {
                val c = code[lineStart]
                val kind =
                    when {
                        code.startsWith("@@", lineStart) -> SyntaxTokenKind.TypeName
                        code.startsWith("+++", lineStart) || code.startsWith("---", lineStart) -> SyntaxTokenKind.FunctionOrKey
                        code.startsWith("diff ", lineStart) || code.startsWith("index ", lineStart) -> SyntaxTokenKind.Comment
                        c == '+' -> SyntaxTokenKind.StringLiteral
                        c == '-' -> SyntaxTokenKind.Keyword
                        else -> SyntaxTokenKind.Plain
                    }
                if (kind != SyntaxTokenKind.Plain) add(SyntaxTokenSpan(lineStart, lineEnd, kind))
            }
            lineStart = if (nl < 0) code.length else nl + 1
        }
    }

private fun tokenizeJson(code: String): List<SyntaxTokenSpan> =
    buildList {
        var i = 0
        val n = code.length
        while (i < n) {
            val c = code[i]
            when {
                c.isWhitespace() -> i++
                c == '/' && i + 1 < n && code[i + 1] == '/' -> {
                    val end = lineEnd(code, i)
                    add(SyntaxTokenSpan(i, end, SyntaxTokenKind.Comment))
                    i = end
                }
                c == '"' -> {
                    val end = scanQuoted(code, i, '"', allowMultiline = false)
                    var peek = end
                    while (peek < n && code[peek].isWhitespace()) peek++
                    val kind = if (peek < n && code[peek] == ':') SyntaxTokenKind.FunctionOrKey else SyntaxTokenKind.StringLiteral
                    add(SyntaxTokenSpan(i, end, kind))
                    i = end
                }
                c == '-' || c.isDigit() -> {
                    val end = scanNumber(code, i)
                    if (end > i && (c.isDigit() || end > i + 1)) {
                        add(SyntaxTokenSpan(i, end, SyntaxTokenKind.NumberOrConst))
                        i = end
                    } else {
                        add(SyntaxTokenSpan(i, i + 1, SyntaxTokenKind.Punctuation))
                        i++
                    }
                }
                c.isLetter() -> {
                    val end = scanIdentifier(code, i)
                    val word = code.substring(i, end)
                    if (word == "true" || word == "false" || word == "null") {
                        add(SyntaxTokenSpan(i, end, SyntaxTokenKind.NumberOrConst))
                    }
                    i = end
                }
                c in "{}[],:" -> {
                    add(SyntaxTokenSpan(i, i + 1, SyntaxTokenKind.Punctuation))
                    i++
                }
                else -> i++
            }
        }
    }

private fun tokenizeYaml(code: String): List<SyntaxTokenSpan> =
    buildList {
        var lineStart = 0
        val n = code.length
        while (lineStart < n) {
            val nl = code.indexOf('\n', lineStart)
            val lineEnd = if (nl < 0) n else nl
            var i = lineStart
            while (i < lineEnd && code[i].isWhitespace()) i++
            if (i < lineEnd && code[i] == '#') {
                add(SyntaxTokenSpan(i, lineEnd, SyntaxTokenKind.Comment))
            } else if (i < lineEnd) {
                if (code[i] == '-' && (i + 1 == lineEnd || code[i + 1].isWhitespace())) {
                    add(SyntaxTokenSpan(i, i + 1, SyntaxTokenKind.Punctuation))
                    i++
                    while (i < lineEnd && code[i].isWhitespace()) i++
                }
                val colon = findYamlColon(code, i, lineEnd)
                if (colon > i) {
                    add(SyntaxTokenSpan(i, colon, SyntaxTokenKind.FunctionOrKey))
                    add(SyntaxTokenSpan(colon, colon + 1, SyntaxTokenKind.Punctuation))
                    i = colon + 1
                }
                tokenizeYamlValue(code, i, lineEnd, this)
            }
            lineStart = if (nl < 0) n else nl + 1
        }
    }

private fun findYamlColon(
    code: String,
    start: Int,
    end: Int,
): Int {
    var quote: Char? = null
    for (i in start until end) {
        val c = code[i]
        if (quote != null) {
            if (c == quote && (i == start || code[i - 1] != '\\')) quote = null
            continue
        }
        if (c == '"' || c == '\'') {
            quote = c
            continue
        }
        if (c == '#') return -1
        if (c == ':' && (i + 1 == end || code[i + 1].isWhitespace())) return i
    }
    return -1
}

private fun tokenizeYamlValue(
    code: String,
    start: Int,
    end: Int,
    out: MutableList<SyntaxTokenSpan>,
) {
    var i = start
    while (i < end) {
        val c = code[i]
        when {
            c.isWhitespace() -> i++
            c == '#' && (i == start || code[i - 1].isWhitespace()) -> {
                out.add(SyntaxTokenSpan(i, end, SyntaxTokenKind.Comment))
                return
            }
            c == '"' || c == '\'' -> {
                val qEnd = scanQuoted(code, i, c, allowMultiline = false).coerceAtMost(end)
                out.add(SyntaxTokenSpan(i, qEnd, SyntaxTokenKind.StringLiteral))
                i = qEnd
            }
            c.isDigit() || (c == '-' && i + 1 < end && code[i + 1].isDigit()) -> {
                val nEnd = scanNumber(code, i).coerceAtMost(end)
                out.add(SyntaxTokenSpan(i, nEnd, SyntaxTokenKind.NumberOrConst))
                i = nEnd
            }
            c.isLetter() -> {
                val wEnd = scanIdentifier(code, i).coerceAtMost(end)
                val word = code.substring(i, wEnd).lowercase()
                if (word in YAML_CONSTS) out.add(SyntaxTokenSpan(i, wEnd, SyntaxTokenKind.NumberOrConst))
                i = wEnd
            }
            c in "[]{},|>*" -> {
                out.add(SyntaxTokenSpan(i, i + 1, SyntaxTokenKind.Punctuation))
                i++
            }
            else -> i++
        }
    }
}

private fun tokenizeXml(code: String): List<SyntaxTokenSpan> =
    buildList {
        var i = 0
        val n = code.length
        while (i < n) {
            when {
                code.startsWith("<!--", i) -> {
                    val close = code.indexOf("-->", i + 4)
                    val end = if (close < 0) n else close + 3
                    add(SyntaxTokenSpan(i, end, SyntaxTokenKind.Comment))
                    i = end
                }
                code[i] == '<' -> {
                    val tagStart = i
                    i++
                    if (i < n && (code[i] == '/' || code[i] == '?' || code[i] == '!')) i++
                    add(SyntaxTokenSpan(tagStart, i, SyntaxTokenKind.Punctuation))
                    val nameStart = i
                    while (i < n && (code[i].isLetterOrDigit() || code[i] in ":_.-")) i++
                    if (i > nameStart) add(SyntaxTokenSpan(nameStart, i, SyntaxTokenKind.Keyword))
                    while (i < n && code[i] != '>') {
                        when {
                            code[i].isWhitespace() -> i++
                            code[i] == '"' || code[i] == '\'' -> {
                                val end = scanQuoted(code, i, code[i], allowMultiline = true)
                                add(SyntaxTokenSpan(i, end, SyntaxTokenKind.StringLiteral))
                                i = end
                            }
                            code[i] == '=' || code[i] == '/' || code[i] == '?' -> {
                                add(SyntaxTokenSpan(i, i + 1, SyntaxTokenKind.Punctuation))
                                i++
                            }
                            code[i].isLetter() || code[i] == '_' -> {
                                val attrStart = i
                                while (i < n && (code[i].isLetterOrDigit() || code[i] in ":_.-")) i++
                                add(SyntaxTokenSpan(attrStart, i, SyntaxTokenKind.FunctionOrKey))
                            }
                            else -> i++
                        }
                    }
                    if (i < n && code[i] == '>') {
                        add(SyntaxTokenSpan(i, i + 1, SyntaxTokenKind.Punctuation))
                        i++
                    }
                }
                else -> i++
            }
        }
    }

private fun tokenizeMarkdown(code: String): List<SyntaxTokenSpan> =
    buildList {
        var lineStart = 0
        val n = code.length
        while (lineStart < n) {
            val nl = code.indexOf('\n', lineStart)
            val lineEnd = if (nl < 0) n else nl
            var i = lineStart
            while (i < lineEnd && code[i] == ' ') i++
            if (i < lineEnd && code[i] == '#') {
                add(SyntaxTokenSpan(i, lineEnd, SyntaxTokenKind.Keyword))
            } else if (i < lineEnd && code[i] == '>') {
                add(SyntaxTokenSpan(i, lineEnd, SyntaxTokenKind.Comment))
            } else {
                while (i < lineEnd) {
                    if (code[i] == '`') {
                        val close = code.indexOf('`', i + 1)
                        if (close in (i + 1) until lineEnd) {
                            add(SyntaxTokenSpan(i, close + 1, SyntaxTokenKind.StringLiteral))
                            i = close + 1
                            continue
                        }
                    }
                    i++
                }
            }
            lineStart = if (nl < 0) n else nl + 1
        }
    }

private fun tokenizeGeneral(
    code: String,
    lang: String,
): List<SyntaxTokenSpan> =
    buildList {
        val keywords = KEYWORDS_BY_LANG[lang] ?: COMMON_KEYWORDS
        val constants = CONSTANTS_BY_LANG[lang] ?: COMMON_CONSTANTS
        val hashComments = lang in HASH_COMMENT_LANGS
        val dashComments = lang == "sql"
        val slashComments = lang !in NO_SLASH_COMMENT_LANGS
        val sqlCaseInsensitive = lang == "sql"
        var i = 0
        val n = code.length
        while (i < n) {
            val c = code[i]
            when {
                c.isWhitespace() -> i++
                slashComments && c == '/' && i + 1 < n && code[i + 1] == '/' -> {
                    val end = lineEnd(code, i)
                    add(SyntaxTokenSpan(i, end, SyntaxTokenKind.Comment))
                    i = end
                }
                slashComments && c == '/' && i + 1 < n && code[i + 1] == '*' -> {
                    val close = code.indexOf("*/", i + 2)
                    val end = if (close < 0) n else close + 2
                    add(SyntaxTokenSpan(i, end, SyntaxTokenKind.Comment))
                    i = end
                }
                hashComments && c == '#' -> {
                    val end = lineEnd(code, i)
                    add(SyntaxTokenSpan(i, end, SyntaxTokenKind.Comment))
                    i = end
                }
                dashComments && c == '-' && i + 1 < n && code[i + 1] == '-' -> {
                    val end = lineEnd(code, i)
                    add(SyntaxTokenSpan(i, end, SyntaxTokenKind.Comment))
                    i = end
                }
                (c == '"' || c == '\'') && i + 2 < n && code[i + 1] == c && code[i + 2] == c -> {
                    val triple = "$c$c$c"
                    val close = code.indexOf(triple, i + 3)
                    val end = if (close < 0) n else close + 3
                    add(SyntaxTokenSpan(i, end, SyntaxTokenKind.StringLiteral))
                    i = end
                }
                c == '"' || c == '\'' || (c == '`' && lang in BACKTICK_STRING_LANGS) -> {
                    val end = scanQuoted(code, i, c, allowMultiline = c == '`')
                    add(SyntaxTokenSpan(i, end, SyntaxTokenKind.StringLiteral))
                    i = end
                }
                c == '@' && i + 1 < n && (code[i + 1].isLetter() || code[i + 1] == '_') -> {
                    val end = scanIdentifier(code, i + 1)
                    add(SyntaxTokenSpan(i, end, SyntaxTokenKind.FunctionOrKey))
                    i = end
                }
                c == '$' && lang == "bash" && i + 1 < n && (code[i + 1].isLetter() || code[i + 1] == '_' || code[i + 1] == '{') -> {
                    val end =
                        if (code[i + 1] == '{') {
                            val close = code.indexOf('}', i + 2)
                            if (close < 0) lineEnd(code, i) else close + 1
                        } else {
                            scanIdentifier(code, i + 1)
                        }
                    add(SyntaxTokenSpan(i, end, SyntaxTokenKind.TypeName))
                    i = end
                }
                c.isDigit() -> {
                    val end = scanNumber(code, i)
                    add(SyntaxTokenSpan(i, end, SyntaxTokenKind.NumberOrConst))
                    i = end
                }
                c.isLetter() || c == '_' -> {
                    val end = scanIdentifier(code, i)
                    val word = code.substring(i, end)
                    val lookup = if (sqlCaseInsensitive) word.lowercase() else word
                    var peek = end
                    while (peek < n && code[peek] == ' ') peek++
                    val followedByParen = peek < n && code[peek] == '('
                    val kind =
                        when {
                            lookup in keywords -> SyntaxTokenKind.Keyword
                            lookup in constants -> SyntaxTokenKind.NumberOrConst
                            word.length >= 2 && word[0].isUpperCase() && word.any { it.isLowerCase() } -> SyntaxTokenKind.TypeName
                            followedByParen -> SyntaxTokenKind.FunctionOrKey
                            else -> SyntaxTokenKind.Plain
                        }
                    if (kind != SyntaxTokenKind.Plain) add(SyntaxTokenSpan(i, end, kind))
                    i = end
                }
                c in PUNCTUATION_CHARS -> {
                    add(SyntaxTokenSpan(i, i + 1, SyntaxTokenKind.Punctuation))
                    i++
                }
                else -> i++
            }
        }
    }

private fun lineEnd(
    code: String,
    start: Int,
): Int {
    val nl = code.indexOf('\n', start)
    return if (nl < 0) code.length else nl
}

private fun scanQuoted(
    code: String,
    start: Int,
    quote: Char,
    allowMultiline: Boolean,
): Int {
    var i = start + 1
    val n = code.length
    while (i < n) {
        val c = code[i]
        if (c == '\\' && i + 1 < n) {
            i += 2
            continue
        }
        if (c == quote) return i + 1
        if (!allowMultiline && c == '\n') return i
        i++
    }
    return n
}

private fun scanNumber(
    code: String,
    start: Int,
): Int {
    var i = start
    val n = code.length
    if (i < n && code[i] == '-') i++
    if (i + 1 < n && code[i] == '0' && (code[i + 1] == 'x' || code[i + 1] == 'X' || code[i + 1] == 'b' || code[i + 1] == 'B')) {
        i += 2
        while (i < n && (code[i].isDigit() || code[i] in 'a'..'f' || code[i] in 'A'..'F' || code[i] == '_')) i++
        return i
    }
    while (i < n && (code[i].isDigit() || code[i] == '_')) i++
    if (i + 1 < n && code[i] == '.' && code[i + 1].isDigit()) {
        i++
        while (i < n && (code[i].isDigit() || code[i] == '_')) i++
    }
    if (i < n && (code[i] == 'e' || code[i] == 'E')) {
        val expStart = i
        i++
        if (i < n && (code[i] == '+' || code[i] == '-')) i++
        if (i < n && code[i].isDigit()) {
            while (i < n && code[i].isDigit()) i++
        } else {
            i = expStart
        }
    }
    if (i < n && code[i] in "fFdDlLuU") i++
    return i
}

private fun scanIdentifier(
    code: String,
    start: Int,
): Int {
    var i = start
    val n = code.length
    while (i < n && (code[i].isLetterOrDigit() || code[i] == '_')) i++
    return i
}

private const val PUNCTUATION_CHARS = "(){}[].,;:=+-*/%<>!&|^~?:"

private fun wordSet(raw: String): Set<String> = raw.split(' ').filterTo(HashSet()) { it.isNotEmpty() }

private val HASH_COMMENT_LANGS = setOf("python", "bash", "yaml")
private val NO_SLASH_COMMENT_LANGS = setOf("python", "bash", "sql")
private val BACKTICK_STRING_LANGS = setOf("javascript", "typescript", "go", "bash")
private val YAML_CONSTS = setOf("true", "false", "null", "yes", "no", "on", "off")

private val COMMON_CONSTANTS =
    wordSet("true false null nil None True False undefined NaN Infinity")

private val COMMON_KEYWORDS =
    wordSet(
        "if else for while do switch case break continue return " +
            "try catch finally throw class interface struct enum import " +
            "export from function fun def fn val var let const public " +
            "private protected internal static final async await new in",
    )

private val KEYWORDS_BY_LANG: Map<String, Set<String>> =
    mapOf(
        "kotlin" to
            wordSet(
                "package import class interface object fun val var data " +
                    "sealed enum inner open abstract override private protected " +
                    "public internal companion init constructor if else when " +
                    "for while do try catch finally throw return break " +
                    "continue in is as by suspend inline reified tailrec " +
                    "operator infix vararg lateinit const this super typealias",
            ),
        "java" to
            wordSet(
                "package import class interface enum record extends implements " +
                    "public private protected static final abstract synchronized " +
                    "volatile transient void boolean byte short int long float " +
                    "double char if else switch case default for while do " +
                    "try catch finally throw throws return break continue new " +
                    "this super instanceof var",
            ),
        "python" to
            wordSet(
                "def class return if elif else for while break continue " +
                    "pass try except finally raise with as import from yield " +
                    "lambda async await and or not in is global nonlocal " +
                    "del assert match case",
            ),
        "javascript" to
            wordSet(
                "function const let var class extends import export from " +
                    "default if else switch case for while do try catch " +
                    "finally throw return break continue new this super async " +
                    "await yield typeof instanceof in of delete void",
            ),
        "typescript" to
            wordSet(
                "function const let var class interface type enum extends " +
                    "implements import export from default if else switch case " +
                    "for while do try catch finally throw return break " +
                    "continue new this super async await yield typeof keyof " +
                    "readonly private public protected abstract as in of satisfies",
            ),
        "bash" to
            wordSet(
                "if then else elif fi for while until do done case " +
                    "esac in function return local export readonly exit set " +
                    "unset shift trap source echo printf cd pwd test",
            ),
        "sql" to
            wordSet(
                "select from where insert into values update set delete " +
                    "create table index view alter drop join inner left " +
                    "right outer on group by order having limit offset " +
                    "union all distinct as and or not in is like between " +
                    "case when then else end exists primary key foreign " +
                    "references begin commit rollback with asc desc",
            ),
        "rust" to
            wordSet(
                "fn let mut const static struct enum trait impl pub " +
                    "mod use crate self super if else match for while " +
                    "loop break continue return async await move ref where " +
                    "type unsafe extern in as dyn",
            ),
        "go" to
            wordSet(
                "package import func var const type struct interface map " +
                    "chan if else switch case default for range break " +
                    "continue return go defer select fallthrough goto",
            ),
        "c" to
            wordSet(
                "int long short char float double void bool auto const " +
                    "static extern struct union enum class namespace template " +
                    "typename public private protected virtual override if else " +
                    "switch case default for while do break continue return " +
                    "try catch throw new delete sizeof typedef using nullptr " +
                    "include define ifdef ifndef endif",
            ),
        "swift" to
            wordSet(
                "import class struct enum protocol extension func let var " +
                    "init deinit guard if else switch case default for while " +
                    "repeat break continue return throw throws try catch async " +
                    "await actor public private fileprivate internal open static " +
                    "final override in is as self super nil",
            ),
        "css" to
            wordSet(
                "import media keyframes supports from to important var " +
                    "calc rgb rgba hsl none auto inherit initial flex grid " +
                    "block inline relative absolute fixed sticky",
            ),
    )

private val CONSTANTS_BY_LANG: Map<String, Set<String>> =
    mapOf(
        "python" to setOf("True", "False", "None"),
        "sql" to setOf("true", "false", "null"),
        "rust" to setOf("true", "false", "Some", "None", "Ok", "Err"),
        "go" to setOf("true", "false", "nil", "iota"),
    )

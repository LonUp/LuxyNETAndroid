package com.example

import java.io.File
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidIcuRegexCompatibilityTest {
    @Test fun productionPatternsUsePortableSyntax() {
        val main = listOf(File("src/main"), File("app/src/main")).firstOrNull(File::isDirectory)
            ?: error("Cannot find app/src/main")
        val patterns = main.walkTopDown()
            .filter { it.isFile && it.extension in setOf("kt", "java", "kts") }
            .sortedBy { it.invariantSeparatorsPath }
            .flatMap { findPatterns(it.relativeTo(main).invariantSeparatorsPath, it.readText()).asSequence() }
            .toList()
        assertTrue("No production patterns found", patterns.isNotEmpty())
        val failures = patterns.mapNotNull { (location, pattern) ->
            syntaxProblem(pattern)?.let { "$location: $it ($pattern)" }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test fun rejectsBareMetacharactersWithoutRejectingEscapesOrQuantifiers() {
        val invalid = mapOf(
            """\{[ \t\r\n]*}""" to "Unescaped '}' outside a character class",
            "a{b" to "Unescaped '{' outside a quantifier",
            "a]" to "Unescaped ']' outside a character class",
            "[a[b]]" to "Unescaped '[' inside a character class"
        )
        for ((pattern, reason) in invalid) assertEquals(pattern, reason, syntaxProblem(pattern))

        for (pattern in listOf(
            """\{[ \t\r\n]*\}""", """\[\]""", """[^\[\]}]""", """\Q[]{}\E""",
            """[\p{L}\p{N}]{2}""", """[\x{1F1E6}-\x{1F1FF}]{2}""", "a{1,}b{0,3}"
        )) assertNull(pattern, syntaxProblem(pattern))
    }

    @Test fun scansConstructorExtensionJavaAndXrayLiteralsWithoutScanningComments() {
        val source = """
            // Regex("ignored}")
            val text = "Regex(\"also ignored}\")"
            val first = Regex(
                "\\{[ \\t\\r\\n]*\\}"
            )
            val second = ${tripleQuote}a{1,2}$tripleQuote.toRegex()
            val third = Pattern.compile("[\\x{1F1E6}-\\x{1F1FF}]{2}")
            val fourth = Regex(${tripleQuote}(?:${'$'}{Regex.escape(value)})$tripleQuote, RegexOption.IGNORE_CASE)
            val route = "regexp:^[^.]+$"
        """.trimIndent()
        assertEquals(
            listOf(
                """\{[ \t\r\n]*\}""", "a{1,2}", """[\x{1F1E6}-\x{1F1FF}]{2}""",
                "(?:${Pattern.quote("[]{}")})", "^[^.]+$"
            ),
            findPatterns("Example.kt", source).map { it.pattern }
        )
        assertThrows(IllegalStateException::class.java) {
            findPatterns("Example.kt", """val unauditable = Regex(prefix + "}")""")
        }
    }

    private data class SourcePattern(val location: String, val pattern: String)

    private val tripleQuote = "\"\"\""
    // Keep strings and comments whole so API names inside them are not mistaken for calls.
    private val sourceToken = Regex(
        "$tripleQuote[\\s\\S]*?$tripleQuote|" +
            """["](?:\\.|[^"\\\r\n])*["]|'(?:\\.|[^'\\\r\n])*'|//[^\r\n]*|/\*[\s\S]*?\*/|[A-Za-z_][A-Za-z0-9_]*|\S"""
    )
    private val quotedTemplate = Regex("""[$]\{Regex\.escape\([A-Za-z_][A-Za-z0-9_]*\)\}""")
    private val templateStart = """[$](?=[\p{L}_{])"""
    private val rawTemplateStart = Regex(templateStart)
    private val stringEscapeOrTemplate = Regex("""\\(?:u[0-9a-fA-F]{4}|.)|$templateStart""")
    // Consume escapes (including braced Unicode escapes and quoted regions) and valid quantifiers
    // before inspecting punctuation that is still unescaped.
    private val syntaxToken = Regex(
        """\\(?:[pPx]\{[^{}]+\}|Q.*?\\E|.)|\{[0-9]+(?:,[0-9]*)?\}|[\[\]{}]""",
        RegexOption.DOT_MATCHES_ALL
    )

    private fun findPatterns(file: String, source: String): List<SourcePattern> {
        val tokens = sourceToken.findAll(source)
            .filterNot { it.value.startsWith("//") || it.value.startsWith("/*") }
            .toList()
        fun tokenAt(index: Int) = tokens.getOrNull(index)?.value
        return buildList {
            for ((index, token) in tokens.withIndex()) {
                val literalIndex = when {
                    token.value == "Regex" && tokenAt(index + 1) == "(" -> index + 2
                    token.value == "Pattern" && tokenAt(index + 1) == "." &&
                        tokenAt(index + 2) in listOf("compile", "matches") && tokenAt(index + 3) == "(" -> index + 4
                    token.value == "toRegex" && tokenAt(index - 1) == "." && tokenAt(index + 1) == "(" -> index - 2
                    token.value.startsWith("\"regexp:") || token.value.startsWith("${tripleQuote}regexp:") -> index
                    else -> continue
                }
                val location = "$file:${source.take(token.range.first).count { it == '\n' } + 1}"
                val literal = tokenAt(literalIndex).orEmpty()
                check(literal.length >= 2 && literal.startsWith('"') && literal.endsWith('"') &&
                    (literalIndex <= index || tokenAt(literalIndex + 1) in listOf(",", ")"))
                ) { "$location: use an auditable string literal for this pattern" }
                val pattern = decodeLiteral(literal, location)
                add(SourcePattern(location, if (literalIndex == index) pattern.removePrefix("regexp:") else pattern))
            }
        }
    }

    private fun decodeLiteral(literal: String, location: String): String {
        val templateError = "$location: use Regex.escape for any dynamic content in a raw regex literal"
        if (literal.startsWith(tripleQuote)) {
            val body = literal.removeSurrounding(tripleQuote)
            val pattern = quotedTemplate.replace(body) { Pattern.quote("[]{}") }
            check(!rawTemplateStart.containsMatchIn(pattern)) { templateError }
            return pattern
        }
        return stringEscapeOrTemplate.replace(literal.substring(1, literal.lastIndex)) { match ->
            val escape = match.value
            check(escape.startsWith('\\')) { templateError }
            when (val char = escape[1]) {
                '\\', '"', '\'', '$' -> char.toString()
                'b' -> "\b"
                'f' -> "\u000c"
                'n' -> "\n"
                'r' -> "\r"
                't' -> "\t"
                'u' -> escape.substring(2).toInt(16).toChar().toString()
                else -> error("$location: unsupported source escape $escape")
            }
        }
    }

    private fun syntaxProblem(pattern: String): String? {
        var inClass = false
        for (token in syntaxToken.findAll(pattern)) {
            when (token.value) {
                "[" -> {
                    if (inClass) return "Unescaped '[' inside a character class"
                    inClass = true
                }
                "]" -> {
                    if (!inClass) return "Unescaped ']' outside a character class"
                    inClass = false
                }
                "{" -> if (!inClass) return "Unescaped '{' outside a quantifier"
                "}" -> if (!inClass) return "Unescaped '}' outside a character class"
            }
        }
        return try {
            Pattern.compile(pattern)
            null
        } catch (failure: PatternSyntaxException) {
            failure.description
        }
    }
}

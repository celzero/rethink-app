/*
 * Copyright 2026 RethinkDNS and its authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.celzero.bravedns.pac

internal enum class TokenType {
    NUMBER,
    STRING,
    IDENT,
    KEYWORD,
    REGEX,
    PUNCT,
    EOF
}

internal data class Token(
    val type: TokenType,
    val text: String,
    val number: Double = 0.0,
    val string: String = "",
    val regexFlags: String = "",
    val line: Int = 0,
    val newlineBefore: Boolean = false
) {
    fun isPunct(value: String) = type == TokenType.PUNCT && text == value

    fun isKeyword(value: String) = type == TokenType.KEYWORD && text == value

    override fun toString() = "$type($text)@$line"
}

/** Raised for any problem while lexing or parsing a PAC file. */
class PacSyntaxException(message: String, val line: Int = 0) : Exception(
    if (line > 0) "$message (line $line)" else message
)

/**
 * Tokenizer for the ECMAScript subset found in proxy auto-config files.
 *
 * Supports identifiers, decimal/hex numbers, single and double quoted strings with the usual
 * escapes, regular expression literals, block/line comments and the common operators. Semicolons
 * are optional at statement boundaries: [Token.newlineBefore] is set for tokens that start a new
 * line, which the parser uses for automatic semicolon insertion.
 */
internal class PacLexer(private val source: String) {

    private var index = 0
    private var line = 1
    private var newlineSeen = false
    private val tokens = mutableListOf<Token>()

    fun tokenize(): List<Token> {
        while (true) {
            val token = next()
            tokens.add(token)
            if (token.type == TokenType.EOF) return tokens
        }
    }

    private fun next(): Token {
        skipTrivia()
        val startLine = line
        val newline = newlineSeen
        newlineSeen = false

        if (index >= source.length) {
            return Token(TokenType.EOF, "", line = line, newlineBefore = newline)
        }

        val c = source[index]
        if (c.isDigit() || (c == '.' && index + 1 < source.length && source[index + 1].isDigit())) {
            return readNumber(startLine, newline)
        }
        if (c == '"' || c == '\'') {
            return readString(c, startLine, newline)
        }
        if (isIdentifierStart(c)) {
            return readIdentifier(startLine, newline)
        }
        if (c == '/' && regexAllowed()) {
            return readRegex(startLine, newline)
        }
        return readPunctuation(startLine, newline)
    }

    private fun skipTrivia() {
        while (index < source.length) {
            val c = source[index]
            when {
                c == '\n' -> {
                    line++
                    newlineSeen = true
                    index++
                }

                c == '\r' || c == '\t' || c == ' ' || c == '\u000B' || c == '\u000C' -> index++

                c == '/' && index + 1 < source.length && source[index + 1] == '/' -> {
                    while (index < source.length && source[index] != '\n') index++
                }

                c == '/' && index + 1 < source.length && source[index + 1] == '*' -> {
                    index += 2
                    while (index + 1 < source.length &&
                        !(source[index] == '*' && source[index + 1] == '/')
                    ) {
                        if (source[index] == '\n') {
                            line++
                            newlineSeen = true
                        }
                        index++
                    }
                    index = minOf(index + 2, source.length)
                }

                else -> return
            }
        }
    }

    private fun readNumber(tokenLine: Int, newline: Boolean): Token {
        val start = index
        if (source[index] == '0' && index + 1 < source.length &&
            (source[index + 1] == 'x' || source[index + 1] == 'X')
        ) {
            index += 2
            while (index < source.length && source[index].isHexDigit()) index++
            val text = source.substring(start, index)
            val value = text.substring(2).toLongOrNull(16)?.toDouble() ?: 0.0
            return Token(TokenType.NUMBER, text, number = value, line = tokenLine, newlineBefore = newline)
        }
        while (index < source.length && source[index].isDigit()) index++
        if (index < source.length && source[index] == '.') {
            index++
            while (index < source.length && source[index].isDigit()) index++
        }
        if (index < source.length && (source[index] == 'e' || source[index] == 'E')) {
            val mark = index
            index++
            if (index < source.length && (source[index] == '+' || source[index] == '-')) index++
            if (index < source.length && source[index].isDigit()) {
                while (index < source.length && source[index].isDigit()) index++
            } else {
                index = mark
            }
        }
        val text = source.substring(start, index)
        return Token(
            TokenType.NUMBER,
            text,
            number = text.toDoubleOrNull() ?: 0.0,
            line = tokenLine,
            newlineBefore = newline
        )
    }

    private fun readString(quote: Char, tokenLine: Int, newline: Boolean): Token {
        index++ // opening quote
        val sb = StringBuilder()
        while (index < source.length) {
            val c = source[index]
            if (c == quote) {
                index++
                return Token(TokenType.STRING, sb.toString(), string = sb.toString(), line = tokenLine, newlineBefore = newline)
            }
            if (c == '\\' && index + 1 < source.length) {
                index++
                val escaped = source[index]
                when (escaped) {
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    'v' -> sb.append('\u000B')
                    '0' -> sb.append('\u0000')
                    'x' -> {
                        val hex = sliceHex(2)
                        sb.append(hex?.toIntOrNull(16)?.toChar() ?: 'x')
                    }

                    'u' -> {
                        val hex = sliceHex(4)
                        sb.append(hex?.toIntOrNull(16)?.toChar() ?: 'u')
                    }

                    '\n' -> {
                        line++
                    }

                    else -> sb.append(escaped)
                }
                index++
                continue
            }
            if (c == '\n') {
                throw PacSyntaxException("unterminated string literal", tokenLine)
            }
            sb.append(c)
            index++
        }
        throw PacSyntaxException("unterminated string literal", tokenLine)
    }

    private fun sliceHex(length: Int): String? {
        if (index + length >= source.length) return null
        val hex = source.substring(index + 1, index + 1 + length)
        if (!hex.all { it.isHexDigit() }) return null
        index += length
        return hex
    }

    private fun readIdentifier(tokenLine: Int, newline: Boolean): Token {
        val start = index
        while (index < source.length && isIdentifierPart(source[index])) index++
        val text = source.substring(start, index)
        val type = if (text in KEYWORDS) TokenType.KEYWORD else TokenType.IDENT
        return Token(type, text, line = tokenLine, newlineBefore = newline)
    }

    private fun regexAllowed(): Boolean {
        val previous = tokens.lastOrNull() ?: return true
        return when (previous.type) {
            TokenType.NUMBER, TokenType.STRING, TokenType.IDENT, TokenType.REGEX -> false
            TokenType.KEYWORD -> previous.text !in PREFIX_KEYWORDS
            TokenType.PUNCT -> previous.text !in NON_PREFIX_PUNCT
            TokenType.EOF -> true
        }
    }

    private fun readRegex(tokenLine: Int, newline: Boolean): Token {
        index++ // opening slash
        val sb = StringBuilder()
        var inClass = false
        while (index < source.length) {
            val c = source[index]
            when {
                c == '\\' && index + 1 < source.length -> {
                    sb.append(c).append(source[index + 1])
                    index += 2
                    continue
                }

                c == '[' -> {
                    inClass = true
                    sb.append(c)
                }

                c == ']' -> {
                    inClass = false
                    sb.append(c)
                }

                c == '/' && !inClass -> {
                    index++
                    val flagStart = index
                    while (index < source.length && source[index].isLetter()) index++
                    val flags = source.substring(flagStart, index)
                    val pattern = sb.toString()
                    return Token(
                        TokenType.REGEX,
                        pattern,
                        string = pattern,
                        regexFlags = flags,
                        line = tokenLine,
                        newlineBefore = newline
                    )
                }

                c == '\n' -> throw PacSyntaxException("unterminated regular expression", tokenLine)

                else -> sb.append(c)
            }
            index++
        }
        throw PacSyntaxException("unterminated regular expression", tokenLine)
    }

    private fun readPunctuation(tokenLine: Int, newline: Boolean): Token {
        for (op in MULTI_CHAR_OPERATORS) {
            if (source.startsWith(op, index)) {
                index += op.length
                return Token(TokenType.PUNCT, op, line = tokenLine, newlineBefore = newline)
            }
        }
        val text = source[index].toString()
        index++
        return Token(TokenType.PUNCT, text, line = tokenLine, newlineBefore = newline)
    }

    private fun Char.isHexDigit() = this.isDigit() || this in 'a'..'f' || this in 'A'..'F'

    companion object {
        private val KEYWORDS = setOf(
            "var", "let", "const", "function", "return", "if", "else", "while", "for",
            "break", "continue", "true", "false", "null", "undefined", "typeof", "in", "new"
        )

        // keywords after which an expression (and hence a regex literal) may begin
        private val PREFIX_KEYWORDS = setOf("return", "typeof", "in", "new", "else")

        // punctuation after which '/' is division, not the start of a regex literal
        private val NON_PREFIX_PUNCT = setOf(")", "]", "}")

        private val MULTI_CHAR_OPERATORS = listOf(
            "===", "!==", "==", "!=", "<=", ">=", "&&", "||", "+=", "-=", "*=", "/=", "%=",
            "<<", ">>", "++", "--", "=>"
        )

        fun isIdentifierStart(c: Char): Boolean =
            c.isLetter() || c == '_' || c == '$'

        fun isIdentifierPart(c: Char): Boolean =
            c.isLetterOrDigit() || c == '_' || c == '$'
    }
}

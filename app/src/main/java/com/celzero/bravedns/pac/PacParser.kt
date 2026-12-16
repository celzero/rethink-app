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

/** Expression nodes produced by [PacParser]. */
internal sealed interface Expr {
    val line: Int
}

internal data class LiteralExpr(val value: PacValue, override val line: Int) : Expr

internal data class IdentifierExpr(val name: String, override val line: Int) : Expr

internal data class ArrayExpr(val items: List<Expr>, override val line: Int) : Expr

internal data class ObjectExpr(val properties: List<Pair<String, Expr>>, override val line: Int) : Expr

internal data class RegexExpr(val pattern: String, val flags: String, override val line: Int) : Expr

internal data class UnaryExpr(val op: String, val operand: Expr, override val line: Int) : Expr

internal data class BinaryExpr(
    val op: String,
    val left: Expr,
    val right: Expr,
    override val line: Int
) : Expr

internal data class LogicalExpr(
    val op: String,
    val left: Expr,
    val right: Expr,
    override val line: Int
) : Expr

internal data class ConditionalExpr(
    val condition: Expr,
    val thenBranch: Expr,
    val elseBranch: Expr,
    override val line: Int
) : Expr

internal data class AssignExpr(
    val target: Expr,
    val op: String,
    val value: Expr,
    override val line: Int
) : Expr

internal data class MemberExpr(val obj: Expr, val name: String, override val line: Int) : Expr

internal data class IndexExpr(val obj: Expr, val index: Expr, override val line: Int) : Expr

internal data class CallExpr(val callee: Expr, val args: List<Expr>, override val line: Int) : Expr

internal data class UpdateExpr(
    val target: Expr,
    val op: String,
    val prefix: Boolean,
    override val line: Int
) : Expr

internal data class FunctionExpr(
    val name: String?,
    val params: List<String>,
    val body: List<Stmt>,
    override val line: Int
) : Expr

/** Statement nodes produced by [PacParser]. */
internal sealed interface Stmt {
    val line: Int
}

internal data class BlockStmt(val statements: List<Stmt>, override val line: Int) : Stmt

internal data class EmptyStmt(override val line: Int) : Stmt

internal data class VarStmt(val declarations: List<Pair<String, Expr?>>, override val line: Int) : Stmt

internal data class FunctionStmt(
    val name: String,
    val params: List<String>,
    val body: List<Stmt>,
    override val line: Int
) : Stmt

internal data class ReturnStmt(val value: Expr?, override val line: Int) : Stmt

internal data class IfStmt(
    val condition: Expr,
    val thenBranch: Stmt,
    val elseBranch: Stmt?,
    override val line: Int
) : Stmt

internal data class WhileStmt(val condition: Expr, val body: Stmt, override val line: Int) : Stmt

internal data class ForStmt(
    val init: Stmt?,
    val condition: Expr?,
    val update: Expr?,
    val body: Stmt,
    override val line: Int
) : Stmt

internal data class BreakStmt(override val line: Int) : Stmt

internal data class ContinueStmt(override val line: Int) : Stmt

internal data class ExprStmt(val expr: Expr, override val line: Int) : Stmt

/**
 * Recursive descent parser for the ECMAScript subset found in proxy auto-config files.
 *
 * Grammar covers what practical PAC files use: function declarations, `var`/`let`/`const`,
 * `if`/`else`, `while`, `for`, `return`, and expressions with the usual operator precedence,
 * including calls, member access, array/object literals and regex literals.
 */
internal class PacParser(private val tokens: List<Token>) {

    private var position = 0
    private var depth = 0

    fun parseProgram(): List<Stmt> {
        val statements = mutableListOf<Stmt>()
        while (!atEnd()) {
            statements.add(parseStatement())
        }
        return statements
    }

    private fun parseStatement(): Stmt {
        val token = peek()
        if (token.isPunct("{")) return parseBlock()
        if (token.isPunct(";")) {
            advance()
            return EmptyStmt(token.line)
        }
        if (token.type == TokenType.KEYWORD) {
            when (token.text) {
                "function" -> return parseFunctionStatement()
                "var", "let", "const" -> return parseVarStatement()
                "return" -> return parseReturnStatement()
                "if" -> return parseIfStatement()
                "while" -> return parseWhileStatement()
                "for" -> return parseForStatement()
                "break" -> {
                    advance()
                    consumeSemicolon()
                    return BreakStmt(token.line)
                }

                "continue" -> {
                    advance()
                    consumeSemicolon()
                    return ContinueStmt(token.line)
                }

                "else" -> throw PacSyntaxException("unexpected 'else'", token.line)
            }
        }
        val expr = parseExpression()
        consumeSemicolon()
        return ExprStmt(expr, token.line)
    }

    private fun parseBlock(): BlockStmt {
        val open = expectPunct("{")
        val statements = mutableListOf<Stmt>()
        while (!peek().isPunct("}")) {
            if (atEnd()) throw PacSyntaxException("unterminated block", open.line)
            statements.add(parseStatement())
        }
        expectPunct("}")
        return BlockStmt(statements, open.line)
    }

    private fun parseFunctionStatement(): FunctionStmt {
        val keyword = expectKeyword("function")
        val name = expectIdentifier("function name")
        val (params, body) = parseFunctionRest()
        return FunctionStmt(name, params, body, keyword.line)
    }

    private fun parseFunctionRest(): Pair<List<String>, List<Stmt>> {
        expectPunct("(")
        val params = mutableListOf<String>()
        if (!peek().isPunct(")")) {
            do {
                params.add(expectIdentifier("parameter name"))
            } while (acceptPunct(","))
        }
        expectPunct(")")
        val body = parseBlock().statements
        return params to body
    }

    private fun parseVarStatement(consumeSemicolon: Boolean = true): VarStmt {
        val keyword = peek()
        advance() // var / let / const
        val declarations = mutableListOf<Pair<String, Expr?>>()
        do {
            val name = expectIdentifier("variable name")
            val initializer = if (acceptPunct("=")) parseAssignment() else null
            declarations.add(name to initializer)
        } while (acceptPunct(","))
        if (consumeSemicolon) consumeSemicolon()
        return VarStmt(declarations, keyword.line)
    }

    private fun parseReturnStatement(): ReturnStmt {
        val keyword = expectKeyword("return")
        val next = peek()
        val hasValue = !next.isPunct(";") && !next.isPunct("}") && next.type != TokenType.EOF &&
            !next.newlineBefore
        val value = if (hasValue) parseExpression() else null
        consumeSemicolon()
        return ReturnStmt(value, keyword.line)
    }

    private fun parseIfStatement(): IfStmt {
        val keyword = expectKeyword("if")
        expectPunct("(")
        val condition = parseExpression()
        expectPunct(")")
        val thenBranch = parseStatement()
        val elseBranch = if (acceptKeyword("else")) parseStatement() else null
        return IfStmt(condition, thenBranch, elseBranch, keyword.line)
    }

    private fun parseWhileStatement(): WhileStmt {
        val keyword = expectKeyword("while")
        expectPunct("(")
        val condition = parseExpression()
        expectPunct(")")
        val body = parseStatement()
        return WhileStmt(condition, body, keyword.line)
    }

    private fun parseForStatement(): ForStmt {
        val keyword = expectKeyword("for")
        expectPunct("(")
        val init: Stmt? = when {
            peek().isPunct(";") -> {
                advance()
                null
            }

            peek().type == TokenType.KEYWORD &&
                peek().text in setOf("var", "let", "const") -> {
                // parseVarStatement leaves the terminating ';' in place
                val declaration = parseVarStatement(consumeSemicolon = false)
                expectPunct(";")
                declaration
            }

            else -> {
                val expr = parseExpression()
                expectPunct(";")
                ExprStmt(expr, keyword.line)
            }
        }
        val condition = if (peek().isPunct(";")) null else parseExpression()
        expectPunct(";")
        val update = if (peek().isPunct(")")) null else parseExpression()
        expectPunct(")")
        val body = parseStatement()
        return ForStmt(init, condition, update, body, keyword.line)
    }

    private fun parseExpression(): Expr = parseAssignment()

    private fun parseAssignment(): Expr {
        if (++depth > MAX_NESTING) {
            throw PacSyntaxException("expression nesting is too deep", peek().line)
        }
        try {
            val left = parseConditional()
            val token = peek()
            if (token.type == TokenType.PUNCT && token.text in ASSIGN_OPERATORS) {
                if (left !is IdentifierExpr && left !is MemberExpr && left !is IndexExpr) {
                    throw PacSyntaxException("invalid assignment target", token.line)
                }
                advance()
                val value = parseAssignment()
                return AssignExpr(left, token.text, value, token.line)
            }
            return left
        } finally {
            depth--
        }
    }

    private fun parseConditional(): Expr {
        val condition = parseBinary(0)
        if (!peek().isPunct("?")) return condition
        val token = advance()
        val thenBranch = parseAssignment()
        expectPunct(":")
        val elseBranch = parseAssignment()
        return ConditionalExpr(condition, thenBranch, elseBranch, token.line)
    }

    private fun parseBinary(level: Int): Expr {
        if (level >= BINARY_LEVELS.size) return parseUnary()
        var left = parseBinary(level + 1)
        while (true) {
            val token = peek()
            val isOperator = token.type == TokenType.PUNCT ||
                (token.type == TokenType.KEYWORD && token.text == "in")
            if (!isOperator || token.text !in BINARY_LEVELS[level]) return left
            advance()
            val right = parseBinary(level + 1)
            left = if (token.text == "&&" || token.text == "||") {
                LogicalExpr(token.text, left, right, token.line)
            } else {
                BinaryExpr(token.text, left, right, token.line)
            }
        }
    }

    private fun parseUnary(): Expr {
        val token = peek()
        if (token.type == TokenType.PUNCT && token.text in setOf("!", "-", "+", "~")) {
            advance()
            return UnaryExpr(token.text, parseUnary(), token.line)
        }
        if (token.isKeyword("typeof")) {
            advance()
            return UnaryExpr("typeof", parseUnary(), token.line)
        }
        if (token.type == TokenType.PUNCT && token.text in setOf("++", "--")) {
            advance()
            val target = parseUnary()
            if (target !is IdentifierExpr && target !is MemberExpr && target !is IndexExpr) {
                throw PacSyntaxException("invalid update target", token.line)
            }
            return UpdateExpr(target, token.text, prefix = true, line = token.line)
        }
        if (token.isKeyword("new")) {
            throw PacSyntaxException("'new' is not supported in PAC scripts", token.line)
        }
        return parsePostfix()
    }

    private fun parsePostfix(): Expr {
        var expr = parsePrimary()
        while (true) {
            val token = peek()
            when {
                token.isPunct(".") -> {
                    advance()
                    val name = expectIdentifier("property name")
                    expr = MemberExpr(expr, name, token.line)
                }

                token.isPunct("[") -> {
                    advance()
                    val index = parseExpression()
                    expectPunct("]")
                    expr = IndexExpr(expr, index, token.line)
                }

                token.isPunct("(") -> {
                    advance()
                    val args = mutableListOf<Expr>()
                    if (!peek().isPunct(")")) {
                        do {
                            args.add(parseAssignment())
                        } while (acceptPunct(","))
                    }
                    expectPunct(")")
                    expr = CallExpr(expr, args, token.line)
                }

                token.type == TokenType.PUNCT && token.text in setOf("++", "--") && !token.newlineBefore -> {
                    if (expr !is IdentifierExpr && expr !is MemberExpr && expr !is IndexExpr) {
                        throw PacSyntaxException("invalid update target", token.line)
                    }
                    advance()
                    expr = UpdateExpr(expr, token.text, prefix = false, line = token.line)
                }

                else -> return expr
            }
        }
    }

    private fun parsePrimary(): Expr {
        val token = peek()
        when (token.type) {
            TokenType.NUMBER -> {
                advance()
                return LiteralExpr(PacValue.Num(token.number), token.line)
            }

            TokenType.STRING -> {
                advance()
                return LiteralExpr(PacValue.Str(token.string), token.line)
            }

            TokenType.REGEX -> {
                advance()
                return RegexExpr(token.string, token.regexFlags, token.line)
            }

            TokenType.IDENT -> {
                advance()
                return IdentifierExpr(token.text, token.line)
            }

            TokenType.KEYWORD -> {
                when (token.text) {
                    "true" -> {
                        advance()
                        return LiteralExpr(PacValue.TRUE, token.line)
                    }

                    "false" -> {
                        advance()
                        return LiteralExpr(PacValue.FALSE, token.line)
                    }

                    "null" -> {
                        advance()
                        return LiteralExpr(PacValue.Null, token.line)
                    }

                    "undefined" -> {
                        advance()
                        return LiteralExpr(PacValue.Undefined, token.line)
                    }

                    "function" -> {
                        advance()
                        val name = if (peek().type == TokenType.IDENT) advance().text else null
                        val (params, body) = parseFunctionRest()
                        return FunctionExpr(name, params, body, token.line)
                    }
                }
                throw PacSyntaxException("unexpected keyword '${token.text}'", token.line)
            }

            TokenType.PUNCT -> {
                if (token.text == "(") {
                    advance()
                    val expr = parseExpression()
                    expectPunct(")")
                    return expr
                }
                if (token.text == "[") {
                    advance()
                    val items = mutableListOf<Expr>()
                    if (!peek().isPunct("]")) {
                        do {
                            items.add(parseAssignment())
                        } while (acceptPunct(","))
                    }
                    expectPunct("]")
                    return ArrayExpr(items, token.line)
                }
                if (token.text == "{") {
                    advance()
                    val properties = mutableListOf<Pair<String, Expr>>()
                    if (!peek().isPunct("}")) {
                        do {
                            val key = when (peek().type) {
                                TokenType.STRING -> advance().string
                                TokenType.IDENT, TokenType.KEYWORD -> advance().text
                                else -> throw PacSyntaxException(
                                    "expected object key",
                                    peek().line
                                )
                            }
                            expectPunct(":")
                            properties.add(key to parseAssignment())
                        } while (acceptPunct(","))
                    }
                    expectPunct("}")
                    return ObjectExpr(properties, token.line)
                }
            }

            else -> Unit
        }
        throw PacSyntaxException(
            if (token.type == TokenType.EOF) "unexpected end of script" else "unexpected token '${token.text}'",
            token.line
        )
    }

    private fun consumeSemicolon() {
        if (acceptPunct(";")) return
        val token = peek()
        if (token.type == TokenType.EOF || token.isPunct("}") || token.newlineBefore) return
        throw PacSyntaxException("expected ';' but found '${token.text}'", token.line)
    }

    private fun atEnd() = peek().type == TokenType.EOF

    private fun peek(): Token = tokens[minOf(position, tokens.size - 1)]

    private fun advance(): Token {
        val token = peek()
        if (position < tokens.size - 1) position++
        return token
    }

    private fun acceptPunct(value: String): Boolean {
        if (!peek().isPunct(value)) return false
        advance()
        return true
    }

    private fun acceptKeyword(value: String): Boolean {
        if (!peek().isKeyword(value)) return false
        advance()
        return true
    }

    private fun expectPunct(value: String): Token {
        val token = peek()
        if (!token.isPunct(value)) {
            throw PacSyntaxException("expected '$value' but found '${token.text}'", token.line)
        }
        return advance()
    }

    private fun expectKeyword(value: String): Token {
        val token = peek()
        if (!token.isKeyword(value)) {
            throw PacSyntaxException("expected '$value' but found '${token.text}'", token.line)
        }
        return advance()
    }

    private fun expectIdentifier(what: String): String {
        val token = peek()
        if (token.type != TokenType.IDENT) {
            throw PacSyntaxException("expected $what but found '${token.text}'", token.line)
        }
        advance()
        return token.text
    }

    companion object {
        private val ASSIGN_OPERATORS = setOf("=", "+=", "-=", "*=", "/=", "%=")

        // bounds parser recursion so a pathological script cannot overflow the stack
        private const val MAX_NESTING = 200

        // operator precedence, lowest first; "&&" and "||" collapse to [LogicalExpr] so that
        // they short-circuit
        private val BINARY_LEVELS = listOf(
            setOf("||"),
            setOf("&&"),
            setOf("|"),
            setOf("^"),
            setOf("&"),
            setOf("==", "!=", "===", "!=="),
            setOf("<", ">", "<=", ">=", "in"),
            setOf("<<", ">>"),
            setOf("+", "-"),
            setOf("*", "/", "%")
        )

        fun parse(source: String): List<Stmt> {
            val tokens = PacLexer(source).tokenize()
            return PacParser(tokens).parseProgram()
        }
    }
}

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

/** Raised when a PAC script fails while being executed. */
class PacRuntimeException(message: String, val line: Int = 0) : Exception(
    if (line > 0) "$message (line $line)" else message
)

/** Lexical scope used by the interpreter; the global scope holds the PAC helper library. */
internal class Scope(
    private val parent: Scope? = null,
    private val functionScope: Boolean = false
) {

    private val variables = HashMap<String, PacValue>()

    fun get(name: String): PacValue? = variables[name] ?: parent?.get(name)

    fun has(name: String): Boolean = variables.containsKey(name) || parent?.has(name) == true

    fun declare(name: String, value: PacValue) {
        variables[name] = value
    }

    /** `var` is function scoped in JavaScript, so it lands in the nearest function scope. */
    fun declareVar(name: String, value: PacValue) {
        if (functionScope || parent == null) {
            variables[name] = value
        } else {
            parent.declareVar(name, value)
        }
    }

    fun assign(name: String, value: PacValue): Boolean {
        if (variables.containsKey(name)) {
            variables[name] = value
            return true
        }
        return parent?.assign(name, value) ?: false
    }
}

private class ReturnSignal(val value: PacValue) : RuntimeException(null, null, false, false)

private class BreakSignal : RuntimeException(null, null, false, false)

private class ContinueSignal : RuntimeException(null, null, false, false)

/**
 * Tree-walking interpreter for the PAC JavaScript subset.
 *
 * The interpreter is deliberately bounded: a PAC file that loops forever must not hang the
 * tunnel, so [MAX_STEPS] terminates evaluation with an error. Function declarations are hoisted
 * within their block, and `FindProxyForURL` is expected to be declared at the top level.
 */
internal class PacInterpreter(private val environment: PacEnvironment) {

    private var steps = 0
    private var callDepth = 0

    val globalScope: Scope = Scope(functionScope = true).also { PacLibrary.install(it, environment) }

    fun execute(program: List<Stmt>) {
        execStatements(program, globalScope)
    }

    fun findFunction(name: String): PacValue.Func? = globalScope.get(name) as? PacValue.Func

    fun callFunction(function: PacValue.Func, args: List<PacValue>): PacValue =
        invoke(function, args)

    private fun execStatements(statements: List<Stmt>, scope: Scope) {
        // function declarations are hoisted, so a PAC file may call them before their definition
        for (statement in statements) {
            if (statement is FunctionStmt) {
                scope.declare(
                    statement.name,
                    PacValue.Func(statement.name, statement.params, statement.body, scope)
                )
            }
        }
        for (statement in statements) {
            exec(statement, scope)
        }
    }

    private fun exec(statement: Stmt, scope: Scope) {
        tick(statement.line)
        when (statement) {
            is BlockStmt -> execStatements(statement.statements, Scope(scope))
            is EmptyStmt -> Unit
            is VarStmt -> statement.declarations.forEach { (name, initializer) ->
                scope.declareVar(name, initializer?.let { eval(it, scope) } ?: PacValue.Undefined)
            }

            is FunctionStmt -> Unit // hoisted by execStatements
            is ReturnStmt -> throw ReturnSignal(
                statement.value?.let { eval(it, scope) } ?: PacValue.Undefined
            )

            is IfStmt -> if (eval(statement.condition, scope).isTruthy()) {
                exec(statement.thenBranch, scope)
            } else {
                statement.elseBranch?.let { exec(it, scope) }
            }

            is WhileStmt -> {
                while (eval(statement.condition, scope).isTruthy()) {
                    tick(statement.line)
                    try {
                        exec(statement.body, scope)
                    } catch (e: ContinueSignal) {
                        continue
                    } catch (e: BreakSignal) {
                        break
                    }
                }
            }

            is ForStmt -> {
                val loopScope = Scope(scope)
                statement.init?.let { exec(it, loopScope) }
                while (statement.condition?.let { eval(it, loopScope).isTruthy() } ?: true) {
                    tick(statement.line)
                    try {
                        exec(statement.body, loopScope)
                    } catch (e: ContinueSignal) {
                        // fall through to the update expression
                    } catch (e: BreakSignal) {
                        break
                    }
                    statement.update?.let { eval(it, loopScope) }
                }
            }

            is BreakStmt -> throw BreakSignal()
            is ContinueStmt -> throw ContinueSignal()
            is ExprStmt -> eval(statement.expr, scope)
        }
    }

    private fun eval(expression: Expr, scope: Scope): PacValue {
        tick(expression.line)
        return when (expression) {
            is LiteralExpr -> expression.value
            is IdentifierExpr -> scope.get(expression.name) ?: PacValue.Undefined
            is ArrayExpr -> PacValue.Arr(expression.items.map { eval(it, scope) }.toMutableList())
            is ObjectExpr -> PacValue.Obj(
                expression.properties.associateTo(mutableMapOf<String, PacValue>()) { (key, value) ->
                    key to eval(value, scope)
                }
            )

            is RegexExpr -> PacValue.RegExp(expression.pattern, expression.flags)
            is FunctionExpr -> PacValue.Func(
                expression.name ?: "",
                expression.params,
                expression.body,
                scope
            )

            is UnaryExpr -> evalUnary(expression, scope)
            is BinaryExpr -> evalBinary(expression, scope)
            is LogicalExpr -> {
                val left = eval(expression.left, scope)
                when (expression.op) {
                    "&&" -> if (left.isTruthy()) eval(expression.right, scope) else left
                    else -> if (left.isTruthy()) left else eval(expression.right, scope)
                }
            }

            is ConditionalExpr -> if (eval(expression.condition, scope).isTruthy()) {
                eval(expression.thenBranch, scope)
            } else {
                eval(expression.elseBranch, scope)
            }

            is AssignExpr -> evalAssign(expression, scope)
            is UpdateExpr -> evalUpdate(expression, scope)
            is MemberExpr -> getMember(eval(expression.obj, scope), expression.name)
            is IndexExpr -> getIndex(
                eval(expression.obj, scope),
                eval(expression.index, scope)
            )

            is CallExpr -> {
                val callee = eval(expression.callee, scope)
                if (callee !is PacValue.Native && callee !is PacValue.Func) {
                    throw PacRuntimeException("not a function", expression.line)
                }
                val args = expression.args.map { eval(it, scope) }
                invoke(callee, args)
            }
        }
    }

    private fun invoke(callee: PacValue, args: List<PacValue>): PacValue {
        when (callee) {
            is PacValue.Native -> return callee.call(args)
            is PacValue.Func -> {
                if (++callDepth > MAX_CALL_DEPTH) {
                    throw PacRuntimeException("script exceeded the call depth limit")
                }
                try {
                    val functionScope = Scope(callee.closure, functionScope = true)
                    callee.params.forEachIndexed { index, name ->
                        functionScope.declare(name, args.getOrNull(index) ?: PacValue.Undefined)
                    }
                    return try {
                        execStatements(callee.body, functionScope)
                        PacValue.Undefined
                    } catch (e: ReturnSignal) {
                        e.value
                    }
                } finally {
                    callDepth--
                }
            }

            else -> throw PacRuntimeException("not a function")
        }
    }

    private fun evalUnary(expression: UnaryExpr, scope: Scope): PacValue {
        val operand = eval(expression.operand, scope)
        return when (expression.op) {
            "!" -> PacValue.of(!operand.isTruthy())
            "-" -> PacValue.of(-operand.toNumber())
            "+" -> PacValue.of(operand.toNumber())
            "~" -> PacValue.of(operand.toNumber().toLong().inv().toDouble())
            "typeof" -> PacValue.of(typeOf(operand))
            else -> throw PacRuntimeException("unsupported unary operator '${expression.op}'")
        }
    }

    private fun typeOf(value: PacValue): String = when (value) {
        is PacValue.Undefined -> "undefined"
        is PacValue.Null -> "object"
        is PacValue.Bool -> "boolean"
        is PacValue.Num -> "number"
        is PacValue.Str -> "string"
        is PacValue.Func, is PacValue.Native -> "function"
        else -> "object"
    }

    private fun evalBinary(expression: BinaryExpr, scope: Scope): PacValue {
        val left = eval(expression.left, scope)
        val right = eval(expression.right, scope)
        return when (expression.op) {
            "+" -> pacAdd(left, right)
            "-" -> PacValue.of(left.toNumber() - right.toNumber())
            "*" -> PacValue.of(left.toNumber() * right.toNumber())
            "/" -> PacValue.of(left.toNumber() / right.toNumber())
            "%" -> PacValue.of(left.toNumber() % right.toNumber())
            "==" -> PacValue.of(pacEquals(left, right, strict = false))
            "!=" -> PacValue.of(!pacEquals(left, right, strict = false))
            "===" -> PacValue.of(pacEquals(left, right, strict = true))
            "!==" -> PacValue.of(!pacEquals(left, right, strict = true))
            "<" -> PacValue.of(compare(left, right) < 0)
            ">" -> PacValue.of(compare(left, right) > 0)
            "<=" -> PacValue.of(compare(left, right) <= 0)
            ">=" -> PacValue.of(compare(left, right) >= 0)
            "&" -> PacValue.of(left.toNumber().toLong().and(right.toNumber().toLong()).toDouble())
            "|" -> PacValue.of(left.toNumber().toLong().or(right.toNumber().toLong()).toDouble())
            "^" -> PacValue.of(left.toNumber().toLong().xor(right.toNumber().toLong()).toDouble())
            "<<" -> PacValue.of(
                (left.toNumber().toLong() shl (right.toNumber().toInt() and 31)).toDouble()
            )

            ">>" -> PacValue.of(
                (left.toNumber().toLong() shr (right.toNumber().toInt() and 31)).toDouble()
            )

            "in" -> PacValue.of((right as? PacValue.Obj)?.properties?.containsKey(
                left.toDisplayString()
            ) ?: false)

            else -> throw PacRuntimeException("unsupported operator '${expression.op}'")
        }
    }

    // JavaScript relational comparison: strings compare lexicographically, everything else as
    // numbers.
    private fun compare(left: PacValue, right: PacValue): Int {
        if (left is PacValue.Str && right is PacValue.Str) {
            return left.value.compareTo(right.value)
        }
        return left.toNumber().compareTo(right.toNumber())
    }

    private fun evalAssign(expression: AssignExpr, scope: Scope): PacValue {
        val newValue = when (expression.op) {
            "=" -> eval(expression.value, scope)
            "+=" -> pacAdd(currentValue(expression.target, scope), eval(expression.value, scope))
            "-=" -> PacValue.of(
                currentValue(expression.target, scope).toNumber() - eval(
                    expression.value,
                    scope
                ).toNumber()
            )

            "*=" -> PacValue.of(
                currentValue(expression.target, scope).toNumber() * eval(
                    expression.value,
                    scope
                ).toNumber()
            )

            "/=" -> PacValue.of(
                currentValue(expression.target, scope).toNumber() / eval(
                    expression.value,
                    scope
                ).toNumber()
            )

            "%=" -> PacValue.of(
                currentValue(expression.target, scope).toNumber() % eval(
                    expression.value,
                    scope
                ).toNumber()
            )

            else -> throw PacRuntimeException("unsupported assignment '${expression.op}'")
        }
        return assignTo(expression.target, newValue, scope)
    }

    private fun evalUpdate(expression: UpdateExpr, scope: Scope): PacValue {
        val oldValue = currentValue(expression.target, scope).toNumber()
        val newValue = if (expression.op == "++") oldValue + 1 else oldValue - 1
        assignTo(expression.target, PacValue.of(newValue), scope)
        return PacValue.of(if (expression.prefix) newValue else oldValue)
    }

    private fun currentValue(target: Expr, scope: Scope): PacValue = when (target) {
        is IdentifierExpr -> scope.get(target.name) ?: PacValue.Undefined
        is MemberExpr -> getMember(eval(target.obj, scope), target.name)
        is IndexExpr -> getIndex(eval(target.obj, scope), eval(target.index, scope))
        else -> PacValue.Undefined
    }

    private fun assignTo(target: Expr, value: PacValue, scope: Scope): PacValue {
        when (target) {
            is IdentifierExpr -> {
                if (!scope.assign(target.name, value)) scope.declare(target.name, value)
            }

            is MemberExpr -> {
                val obj = eval(target.obj, scope)
                if (obj is PacValue.Obj) obj.properties[target.name] = value
            }

            is IndexExpr -> {
                val obj = eval(target.obj, scope)
                val index = eval(target.index, scope)
                when (obj) {
                    is PacValue.Arr -> {
                        val position = index.toNumber().toInt()
                        if (position >= 0) {
                            while (obj.items.size <= position) obj.items.add(PacValue.Undefined)
                            obj.items[position] = value
                        }
                    }

                    is PacValue.Obj -> obj.properties[index.toDisplayString()] = value
                    else -> Unit
                }
            }

            else -> Unit
        }
        return value
    }

    private fun getMember(target: PacValue, name: String): PacValue {
        return when (target) {
            is PacValue.Str -> stringMember(target, name)
            is PacValue.Arr -> arrayMember(target, name)
            is PacValue.RegExp -> when (name) {
                "test" -> PacValue.Native("test") { args ->
                    PacValue.of(target.compiled.containsMatchIn(args.firstOrNull()?.toDisplayString().orEmpty()))
                }

                "source" -> PacValue.Str(target.pattern)
                "flags" -> PacValue.Str(target.flags)
                "toString" -> PacValue.Native("toString") { PacValue.Str(target.toString()) }
                else -> PacValue.Undefined
            }

            is PacValue.Obj -> target.properties[name] ?: PacValue.Undefined
            is PacValue.Num -> when (name) {
                "toString" -> PacValue.Native("toString") { PacValue.Str(target.toDisplayString()) }
                "toFixed" -> PacValue.Native("toFixed") { args ->
                    val decimals = args.firstOrNull()?.toNumber()?.toInt() ?: 0
                    PacValue.Str(String.format("%.${decimals.coerceIn(0, 20)}f", target.value))
                }

                else -> PacValue.Undefined
            }

            is PacValue.Bool -> when (name) {
                "toString" -> PacValue.Native("toString") { PacValue.Str(target.toString()) }
                else -> PacValue.Undefined
            }

            PacValue.Null, PacValue.Undefined -> throw PacRuntimeException(
                "cannot read property '$name' of ${target.toDisplayString()}"
            )

            else -> PacValue.Undefined
        }
    }

    private fun getIndex(target: PacValue, index: PacValue): PacValue {
        return when (target) {
            is PacValue.Arr -> {
                if (index is PacValue.Str && index.value == "length") return PacValue.of(target.items.size)
                target.items.getOrNull(index.toNumber().toInt()) ?: PacValue.Undefined
            }

            is PacValue.Str -> {
                if (index is PacValue.Str && index.value == "length") return PacValue.of(target.value.length)
                val position = index.toNumber().toInt()
                target.value.getOrNull(position)?.let { PacValue.of(it.toString()) } ?: PacValue.Undefined
            }

            is PacValue.Obj -> target.properties[index.toDisplayString()] ?: PacValue.Undefined
            PacValue.Null, PacValue.Undefined -> throw PacRuntimeException("cannot index ${target.toDisplayString()}")
            else -> PacValue.Undefined
        }
    }

    private fun stringMember(target: PacValue.Str, name: String): PacValue {
        val value = target.value
        return when (name) {
            "length" -> PacValue.of(value.length)
            "charAt" -> PacValue.Native("charAt") { args ->
                val position = args.firstOrNull()?.toNumber()?.toInt() ?: 0
                PacValue.Str(value.getOrNull(position)?.toString().orEmpty())
            }

            "charCodeAt" -> PacValue.Native("charCodeAt") { args ->
                val position = args.firstOrNull()?.toNumber()?.toInt() ?: 0
                val c = value.getOrNull(position)
                if (c == null) PacValue.Num(Double.NaN) else PacValue.of(c.code)
            }

            "indexOf" -> PacValue.Native("indexOf") { args ->
                PacValue.of(value.indexOf(args.firstOrNull()?.toDisplayString().orEmpty()))
            }

            "lastIndexOf" -> PacValue.Native("lastIndexOf") { args ->
                PacValue.of(value.lastIndexOf(args.firstOrNull()?.toDisplayString().orEmpty()))
            }

            "substring" -> PacValue.Native("substring") { args ->
                val from = (args.getOrNull(0)?.toNumber()?.toInt() ?: 0).coerceIn(0, value.length)
                val to = (args.getOrNull(1)?.toNumber()?.toInt() ?: value.length).coerceIn(0, value.length)
                PacValue.Str(value.substring(minOf(from, to), maxOf(from, to)))
            }

            "substr" -> PacValue.Native("substr") { args ->
                val from = (args.getOrNull(0)?.toNumber()?.toInt() ?: 0).let {
                    if (it < 0) (value.length + it).coerceAtLeast(0) else it.coerceAtMost(value.length)
                }
                val length = args.getOrNull(1)?.toNumber()?.toInt() ?: (value.length - from)
                PacValue.Str(value.substring(from, (from + length).coerceIn(from, value.length)))
            }

            "slice" -> PacValue.Native("slice") { args ->
                val from = normalizeSliceIndex(args.getOrNull(0)?.toNumber()?.toInt() ?: 0, value.length)
                val to = normalizeSliceIndex(
                    args.getOrNull(1)?.toNumber()?.toInt() ?: value.length,
                    value.length
                )
                PacValue.Str(if (from < to) value.substring(from, to) else "")
            }

            "toLowerCase" -> PacValue.Native("toLowerCase") { PacValue.Str(value.lowercase()) }
            "toUpperCase" -> PacValue.Native("toUpperCase") { PacValue.Str(value.uppercase()) }
            "trim" -> PacValue.Native("trim") { PacValue.Str(value.trim()) }
            "split" -> PacValue.Native("split") { args ->
                val separator = args.firstOrNull()?.toDisplayString().orEmpty()
                val parts = if (separator.isEmpty()) {
                    value.map { it.toString() }
                } else {
                    value.split(separator)
                }
                PacValue.Arr(parts.map { PacValue.Str(it) }.toMutableList())
            }

            "replace" -> PacValue.Native("replace") { args ->
                val pattern = args.getOrNull(0)
                val replacement = args.getOrNull(1)?.toDisplayString().orEmpty()
                when (pattern) {
                    is PacValue.RegExp -> {
                        val match = pattern.compiled.find(value)
                        PacValue.Str(
                            if (match == null) {
                                value
                            } else {
                                value.substring(0, match.range.first) +
                                    expandReplacement(replacement, match) +
                                    value.substring(match.range.last + 1)
                            }
                        )
                    }

                    else -> {
                        val needle = pattern?.toDisplayString().orEmpty()
                        val at = value.indexOf(needle)
                        PacValue.Str(
                            if (at < 0 || needle.isEmpty()) value
                            else value.substring(0, at) + replacement + value.substring(at + needle.length)
                        )
                    }
                }
            }

            "startsWith" -> PacValue.Native("startsWith") { args ->
                PacValue.of(value.startsWith(args.firstOrNull()?.toDisplayString().orEmpty()))
            }

            "endsWith" -> PacValue.Native("endsWith") { args ->
                PacValue.of(value.endsWith(args.firstOrNull()?.toDisplayString().orEmpty()))
            }

            "includes" -> PacValue.Native("includes") { args ->
                PacValue.of(value.contains(args.firstOrNull()?.toDisplayString().orEmpty()))
            }

            "concat" -> PacValue.Native("concat") { args ->
                PacValue.Str(value + args.joinToString("") { it.toDisplayString() })
            }

            "repeat" -> PacValue.Native("repeat") { args ->
                PacValue.Str(value.repeat((args.firstOrNull()?.toNumber()?.toInt() ?: 0).coerceIn(0, 1024)))
            }

            "match" -> PacValue.Native("match") { args ->
                val pattern = args.firstOrNull()
                val regex = when (pattern) {
                    is PacValue.RegExp -> pattern.compiled
                    else -> Regex(Regex.escape(pattern?.toDisplayString().orEmpty()))
                }
                val match = regex.find(value)
                if (match == null) {
                    PacValue.Null
                } else {
                    PacValue.Arr(match.groupValues.map { PacValue.Str(it) }.toMutableList())
                }
            }

            "toString" -> PacValue.Native("toString") { PacValue.Str(value) }
            else -> PacValue.Undefined
        }
    }

    private fun arrayMember(target: PacValue.Arr, name: String): PacValue {
        return when (name) {
            "length" -> PacValue.of(target.items.size)
            "push" -> PacValue.Native("push") { args ->
                target.items.addAll(args)
                PacValue.of(target.items.size)
            }

            "join" -> PacValue.Native("join") { args ->
                val separator = args.firstOrNull()?.toDisplayString() ?: ","
                PacValue.Str(target.items.joinToString(separator) { it.toDisplayString() })
            }

            "indexOf" -> PacValue.Native("indexOf") { args ->
                val needle = args.firstOrNull() ?: PacValue.Undefined
                PacValue.of(target.items.indexOfFirst { pacEquals(it, needle, strict = true) })
            }

            "includes" -> PacValue.Native("includes") { args ->
                val needle = args.firstOrNull() ?: PacValue.Undefined
                PacValue.of(target.items.any { pacEquals(it, needle, strict = true) })
            }

            "slice" -> PacValue.Native("slice") { args ->
                val from = normalizeSliceIndex(args.getOrNull(0)?.toNumber()?.toInt() ?: 0, target.items.size)
                val to = normalizeSliceIndex(
                    args.getOrNull(1)?.toNumber()?.toInt() ?: target.items.size,
                    target.items.size
                )
                PacValue.Arr(
                    if (from < to) target.items.subList(from, to).toMutableList() else mutableListOf()
                )
            }

            "reverse" -> PacValue.Native("reverse") { target.items.reverse(); target }
            "toString" -> PacValue.Native("toString") { PacValue.Str(target.toString()) }
            else -> PacValue.Undefined
        }
    }

    private fun normalizeSliceIndex(index: Int, length: Int): Int =
        (if (index < 0) length + index else index).coerceIn(0, length)

    private fun expandReplacement(replacement: String, match: MatchResult): String {
        val sb = StringBuilder()
        var i = 0
        while (i < replacement.length) {
            val c = replacement[i]
            if (c == '$' && i + 1 < replacement.length) {
                val next = replacement[i + 1]
                if (next.isDigit()) {
                    val group = next.digitToInt()
                    sb.append(match.groupValues.getOrNull(group).orEmpty())
                    i += 2
                    continue
                }
                if (next == '&') {
                    sb.append(match.value)
                    i += 2
                    continue
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    private fun tick(line: Int) {
        if (++steps > MAX_STEPS) {
            throw PacRuntimeException("script exceeded the evaluation step limit", line)
        }
    }

    companion object {
        // roughly a second of interpretation; real PAC files need a few hundred steps
        private const val MAX_STEPS = 2_000_000
        // guards against runaway recursion crashing the app with a StackOverflowError
        private const val MAX_CALL_DEPTH = 128
    }
}

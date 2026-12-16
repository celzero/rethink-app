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

/**
 * Values manipulated by the PAC (JavaScript subset) interpreter.
 *
 * PAC files are plain JavaScript. The app does not ship a JavaScript engine, so a small
 * tree-walking interpreter over these values is used to evaluate `FindProxyForURL`.
 */
internal sealed class PacValue {

    object Undefined : PacValue() {
        override fun toString() = "undefined"
    }

    object Null : PacValue() {
        override fun toString() = "null"
    }

    data class Num(val value: Double) : PacValue() {
        override fun toString(): String {
            if (value.isNaN()) return "NaN"
            if (value.isInfinite()) return if (value > 0) "Infinity" else "-Infinity"
            if (value == value.toLong().toDouble()) return value.toLong().toString()
            return value.toString()
        }
    }

    data class Str(val value: String) : PacValue() {
        override fun toString() = value
    }

    data class Bool(val value: Boolean) : PacValue() {
        override fun toString() = value.toString()
    }

    class Arr(val items: MutableList<PacValue> = mutableListOf()) : PacValue() {
        override fun toString() = items.joinToString(",") { it.toDisplayString() }
    }

    class Obj(val properties: MutableMap<String, PacValue> = mutableMapOf()) : PacValue() {
        override fun toString() = "[object Object]"
    }

    data class RegExp(val pattern: String, val flags: String) : PacValue() {
        val compiled: kotlin.text.Regex by lazy { compilePattern(pattern, flags) }

        override fun toString() = "/$pattern/$flags"

        companion object {
            // JS patterns are largely compatible with java.util.regex for the constructs that
            // show up in proxy auto-config files; unsupported escapes fall back to a literal.
            private fun compilePattern(
                pattern: String,
                flags: String
            ): kotlin.text.Regex {
                var options: Set<kotlin.text.RegexOption> = emptySet()
                if (flags.contains('i')) {
                    options = options + kotlin.text.RegexOption.IGNORE_CASE
                }
                if (flags.contains('m')) {
                    options = options + kotlin.text.RegexOption.MULTILINE
                }
                return try {
                    kotlin.text.Regex(pattern, options)
                } catch (_: Exception) {
                    kotlin.text.Regex(kotlin.text.Regex.escape(pattern), options)
                }
            }
        }
    }

    /** A function declared inside the PAC file. Its body is executed by the interpreter. */
    class Func(
        val name: String,
        val params: List<String>,
        val body: List<Stmt>,
        val closure: Scope
    ) : PacValue() {
        override fun toString() = "function $name() { [code] }"
    }

    /** A function provided by the host (the PAC helper library or built-in methods). */
    class Native(
        val name: String,
        val fn: (List<PacValue>) -> PacValue
    ) : PacValue() {
        fun call(args: List<PacValue>): PacValue = fn(args)

        override fun toString() = "function $name() { [native code] }"
    }

    fun isTruthy(): Boolean = when (this) {
        is Undefined, is Null -> false
        is Bool -> value
        is Num -> value != 0.0 && !value.isNaN()
        is Str -> value.isNotEmpty()
        else -> true
    }

    fun toDisplayString(): String = when (this) {
        is Undefined -> "undefined"
        is Null -> "null"
        is Bool -> value.toString()
        is Num -> toString()
        is Str -> value
        is Arr -> items.joinToString(",") { it.toDisplayString() }
        else -> toString()
    }

    fun toNumber(): Double = when (this) {
        is Undefined -> Double.NaN
        is Null -> 0.0
        is Bool -> if (value) 1.0 else 0.0
        is Num -> value
        is Str -> value.trim().toDoubleOrNull() ?: if (value.isBlank()) 0.0 else Double.NaN
        else -> Double.NaN
    }

    companion object {
        fun of(value: Boolean) = Bool(value)
        fun of(value: Double) = Num(value)
        fun of(value: Int) = Num(value.toDouble())
        fun of(value: String) = Str(value)
        val TRUE = Bool(true)
        val FALSE = Bool(false)
    }
}

/** Compares two values with JavaScript's abstract (==) or strict (===) equality. */
internal fun pacEquals(left: PacValue, right: PacValue, strict: Boolean): Boolean {
    if (!strict) {
        val leftNullish = left is PacValue.Undefined || left is PacValue.Null
        val rightNullish = right is PacValue.Undefined || right is PacValue.Null
        if (leftNullish || rightNullish) return leftNullish && rightNullish
        if (left is PacValue.Str && right is PacValue.Str) return left.value == right.value
        if (left is PacValue.Num && right is PacValue.Num) return left.value == right.value
        if (left is PacValue.Bool && right is PacValue.Bool) return left.value == right.value
        if (left is PacValue.Str && right is PacValue.Num) return left.value.trim().toDoubleOrNull() == right.value
        if (left is PacValue.Num && right is PacValue.Str) return right.value.trim().toDoubleOrNull() == left.value
    }
    return when {
        left is PacValue.Undefined && right is PacValue.Undefined -> true
        left is PacValue.Null && right is PacValue.Null -> true
        left is PacValue.Str && right is PacValue.Str -> left.value == right.value
        left is PacValue.Num && right is PacValue.Num -> left.value == right.value
        left is PacValue.Bool && right is PacValue.Bool -> left.value == right.value
        left is PacValue.Null && right is PacValue.Undefined -> !strict
        left is PacValue.Undefined && right is PacValue.Null -> !strict
        else -> left === right
    }
}

/** JavaScript's `+`: string concatenation when either side is a string, addition otherwise. */
internal fun pacAdd(left: PacValue, right: PacValue): PacValue {
    if (left is PacValue.Str || right is PacValue.Str) {
        return PacValue.Str(left.toDisplayString() + right.toDisplayString())
    }
    if (left is PacValue.Num && right is PacValue.Num) {
        return PacValue.Num(left.value + right.value)
    }
    return PacValue.Num(left.toNumber() + right.toNumber())
}

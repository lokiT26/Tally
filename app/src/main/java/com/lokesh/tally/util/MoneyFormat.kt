package com.lokesh.tally.util

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToLong

enum class GroupingStyle {
    INDIAN,        // 12,34,56,789
    INTERNATIONAL, // 123,456,789
}

data class CurrencySpec(
    val code: String = "INR",
    val name: String = "Indian Rupee",
    val symbol: String = "₹",
    val minorDigits: Int = 2,
    val grouping: GroupingStyle = GroupingStyle.INDIAN,
    val symbolPrefix: Boolean = true,
) {
    val scaleFactor: Long
        get() = when (minorDigits) {
            0 -> 1L
            1 -> 10L
            2 -> 100L
            3 -> 1000L
            else -> 10.0.pow(minorDigits).roundToLong()
        }

    companion object {
        val INR = CurrencySpec("INR", "Indian Rupee", "₹", 2, GroupingStyle.INDIAN, true)
        val USD = CurrencySpec("USD", "US Dollar", "$", 2, GroupingStyle.INTERNATIONAL, true)
        val EUR = CurrencySpec("EUR", "Euro", "€", 2, GroupingStyle.INTERNATIONAL, true)
        val GBP = CurrencySpec("GBP", "British Pound", "£", 2, GroupingStyle.INTERNATIONAL, true)
        val JPY = CurrencySpec("JPY", "Japanese Yen", "¥", 0, GroupingStyle.INTERNATIONAL, true)
        val AED = CurrencySpec("AED", "UAE Dirham", "AED ", 2, GroupingStyle.INTERNATIONAL, true)
        val SGD = CurrencySpec("SGD", "Singapore Dollar", "S$", 2, GroupingStyle.INTERNATIONAL, true)

        val presets = listOf(INR, USD, EUR, GBP, JPY, AED, SGD)

        fun byCode(code: String): CurrencySpec =
            presets.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: INR
    }
}

object MoneyFormat {

    /**
     * Fast, zero-BigDecimal formatter for minor-unit Long amounts.
     * Hides trailing ".00" when [trimZeroFraction] is true so everyday amounts look clean ("₹1,85,000"),
     * while preserving exact paise/cents whenever non-zero ("₹1,499.50").
     */
    fun format(
        amountMinor: Long,
        spec: CurrencySpec = CurrencySpec.INR,
        showPlus: Boolean = false,
        trimZeroFraction: Boolean = true,
        masked: Boolean = false,
    ): String {
        if (masked) {
            return if (spec.symbolPrefix) "${spec.symbol} •••••" else "••••• ${spec.symbol.trim()}"
        }
        val sign = when {
            amountMinor < 0L -> "-"
            amountMinor > 0L && showPlus -> "+"
            else -> ""
        }
        // Safe absolute value even for Long.MIN_VALUE
        val scale = spec.scaleFactor
        val majorAbs = if (amountMinor == Long.MIN_VALUE) Long.MAX_VALUE / scale else abs(amountMinor / scale)
        val minorAbs = if (scale <= 1L) 0L else abs(amountMinor % scale)

        val groupedMajor = groupDigits(majorAbs, spec.grouping)
        val fractionPart = if (spec.minorDigits <= 0 || (trimZeroFraction && minorAbs == 0L)) {
            ""
        } else {
            "." + minorAbs.toString().padStart(spec.minorDigits, '0')
        }
        val numeric = groupedMajor + fractionPart
        return if (spec.symbolPrefix) {
            "$sign${spec.symbol}$numeric"
        } else {
            "$sign$numeric ${spec.symbol.trim()}"
        }
    }

    /** Compact summary formatting: ₹1.85L / ₹2.4Cr for INDIAN, $185K / $2.4M for INTERNATIONAL. */
    fun formatCompact(
        amountMinor: Long,
        spec: CurrencySpec = CurrencySpec.INR,
        masked: Boolean = false,
    ): String {
        if (masked) return format(amountMinor, spec, masked = true)
        val major = amountMinor.toDouble() / spec.scaleFactor.toDouble()
        val absMajor = abs(major)
        val sign = if (amountMinor < 0) "-" else ""
        val compact = if (spec.grouping == GroupingStyle.INDIAN) {
            when {
                absMajor >= 1_00_00_000.0 -> trimDecimal(absMajor / 1_00_00_000.0) + "Cr"
                absMajor >= 1_00_000.0 -> trimDecimal(absMajor / 1_00_000.0) + "L"
                absMajor >= 1_000.0 -> trimDecimal(absMajor / 1_000.0) + "K"
                else -> return format(amountMinor, spec)
            }
        } else {
            when {
                absMajor >= 1_000_000_000.0 -> trimDecimal(absMajor / 1_000_000_000.0) + "B"
                absMajor >= 1_000_000.0 -> trimDecimal(absMajor / 1_000_000.0) + "M"
                absMajor >= 1_000.0 -> trimDecimal(absMajor / 1_000.0) + "K"
                else -> return format(amountMinor, spec)
            }
        }
        return if (spec.symbolPrefix) "$sign${spec.symbol}$compact" else "$sign$compact ${spec.symbol.trim()}"
    }

    private fun trimDecimal(v: Double): String {
        val rounded10 = (v * 100.0).roundToLong() / 100.0
        val s = String.format(java.util.Locale.US, "%.2f", rounded10)
        return s.trimEnd('0').trimEnd('.')
    }

    fun groupDigits(nonNegativeValue: Long, style: GroupingStyle): String {
        val raw = nonNegativeValue.toString()
        if (raw.length <= 3) return raw
        val sb = StringBuilder(raw.length + raw.length / 2)
        val lastThree = raw.substring(raw.length - 3)
        val head = raw.substring(0, raw.length - 3)
        when (style) {
            GroupingStyle.INDIAN -> {
                var i = head.length
                val chunks = ArrayList<String>((head.length + 1) / 2)
                while (i > 0) {
                    val start = (i - 2).coerceAtLeast(0)
                    chunks.add(head.substring(start, i))
                    i = start
                }
                for (idx in chunks.indices.reversed()) {
                    sb.append(chunks[idx]).append(',')
                }
                sb.append(lastThree)
            }
            GroupingStyle.INTERNATIONAL -> {
                var i = head.length
                val chunks = ArrayList<String>((head.length + 2) / 3)
                while (i > 0) {
                    val start = (i - 3).coerceAtLeast(0)
                    chunks.add(head.substring(start, i))
                    i = start
                }
                for (idx in chunks.indices.reversed()) {
                    sb.append(chunks[idx]).append(',')
                }
                sb.append(lastThree)
            }
        }
        return sb.toString()
    }

    /**
     * Converts an amount in [sourceSpec] minor units to [baseSpec] minor units using [fxRateMicros]
     * (1_000_000L == 1.000000 exchange rate from 1 major unit of source -> base).
     */
    fun convertToBaseMinor(
        amountMinor: Long,
        fxRateMicros: Long = 1_000_000L,
        sourceSpec: CurrencySpec = CurrencySpec.INR,
        baseSpec: CurrencySpec = CurrencySpec.INR,
    ): Long {
        if (fxRateMicros == 1_000_000L && sourceSpec.minorDigits == baseSpec.minorDigits) {
            return amountMinor
        }
        val majorSource = amountMinor.toDouble() / sourceSpec.scaleFactor.toDouble()
        val majorBase = majorSource * (fxRateMicros.toDouble() / 1_000_000.0)
        return (majorBase * baseSpec.scaleFactor.toDouble()).roundToLong()
    }

    /** Formats minor units into a plain numeric string for text inputs ("1250" or "1250.50", without symbols or commas). */
    fun formatPlainInput(amountMinor: Long, spec: CurrencySpec = CurrencySpec.INR): String {
        val scale = spec.scaleFactor
        if (scale <= 1L || spec.minorDigits <= 0) return amountMinor.toString()
        val sign = if (amountMinor < 0L) "-" else ""
        val absMinor = if (amountMinor == Long.MIN_VALUE) Long.MAX_VALUE else abs(amountMinor)
        val major = absMinor / scale
        val rem = absMinor % scale
        return if (rem == 0L) {
            "$sign$major"
        } else {
            val frac = rem.toString().padStart(spec.minorDigits, '0').trimEnd('0')
            "$sign$major.$frac"
        }
    }

    /** Parses plain major-unit string ("1,85,000.50" or "1499") into minor units. */
    fun parseInputToMinor(raw: String, spec: CurrencySpec = CurrencySpec.INR): Long? {
        val cleaned = raw.replace(",", "")
            .replace(spec.symbol, "")
            .replace("₹", "")
            .replace("$", "")
            .trim()
        if (cleaned.isEmpty()) return null
        val d = cleaned.toDoubleOrNull() ?: return null
        if (d.isNaN() || d.isInfinite()) return null
        return (d * spec.scaleFactor.toDouble()).roundToLong()
    }

    /**
     * Evaluates an inline arithmetic expression (e.g. "340 + 85", "1200 / 2 + 50")
     * safely into minor units, returning null if incomplete/invalid.
     */
    fun evaluateExpressionToMinor(expr: String, spec: CurrencySpec = CurrencySpec.INR): Long? {
        val normalized = expr
            .replace(",", "")
            .replace("×", "*")
            .replace("÷", "/")
            .replace("−", "-")
            .replace(spec.symbol, "")
            .trim()
            .trimEnd('+', '-', '*', '/', '.')
        if (normalized.isEmpty()) return null
        val result = ExpressionParser(normalized).parse() ?: return null
        if (result.isNaN() || result.isInfinite()) return null
        return (result * spec.scaleFactor.toDouble()).roundToLong()
    }

    fun hasOperators(expr: String): Boolean {
        val trimmed = expr.trim().removePrefix("-").removePrefix("+")
        return trimmed.any { it == '+' || it == '-' || it == '*' || it == '×' || it == '/' || it == '÷' }
    }

    private class ExpressionParser(private val s: String) {
        private var pos = 0

        fun parse(): Double? {
            val v = parseAddSub() ?: return null
            skipSpaces()
            return if (pos == s.length) v else null
        }

        private fun skipSpaces() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        private fun parseAddSub(): Double? {
            var left = parseMulDiv() ?: return null
            while (true) {
                skipSpaces()
                val op = if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) s[pos++] else break
                val right = parseMulDiv() ?: return left
                left = if (op == '+') left + right else left - right
            }
            return left
        }

        private fun parseMulDiv(): Double? {
            var left = parseUnary() ?: return null
            while (true) {
                skipSpaces()
                val op = if (pos < s.length && (s[pos] == '*' || s[pos] == '/')) s[pos++] else break
                val right = parseUnary() ?: return left
                if (op == '*') {
                    left *= right
                } else {
                    if (abs(right) < 1e-12) return null
                    left /= right
                }
            }
            return left
        }

        private fun parseUnary(): Double? {
            skipSpaces()
            if (pos >= s.length) return null
            if (s[pos] == '+') { pos++; return parseUnary() }
            if (s[pos] == '-') { pos++; val v = parseUnary() ?: return null; return -v }
            if (s[pos] == '(') {
                pos++
                val v = parseAddSub() ?: return null
                skipSpaces()
                if (pos < s.length && s[pos] == ')') pos++
                return v
            }
            val start = pos
            var seenDot = false
            while (pos < s.length && (s[pos].isDigit() || (!seenDot && s[pos] == '.'))) {
                if (s[pos] == '.') seenDot = true
                pos++
            }
            if (start == pos) return null
            val token = s.substring(start, pos)
            if (token == ".") return 0.0
            return token.toDoubleOrNull()
        }
    }
}

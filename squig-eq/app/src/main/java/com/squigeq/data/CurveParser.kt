package com.squigeq.data

import com.squigeq.model.Curve
import com.squigeq.model.Point
import java.io.IOException
import kotlin.math.abs

/**
 * Squiglink measurement files are REW exports: comment lines beginning with
 * `*`, then `frequency <sep> SPL [<sep> phase]`. Separators vary by site
 * (tabs, spaces, commas, semicolons), and some European exports use a comma as
 * the decimal mark, so the parser is deliberately forgiving.
 */
object CurveParser {

    fun parse(text: String): Curve {
        val points = parsePoints(text)
        if (points.size < 2) throw IOException("No frequency response data found")
        return Curve(points)
    }

    fun parsePoints(text: String): List<Point> {
        val raw = ArrayList<Point>(2048)
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.startsWith("*") || trimmed.startsWith("#") || trimmed.startsWith("//")) continue
            val fields = splitFields(trimmed)
            if (fields.size < 2) continue
            val freq = parseNumber(fields[0]) ?: continue
            val db = parseNumber(fields[1]) ?: continue
            if (!freq.isFinite() || !db.isFinite() || freq <= 0.0) continue
            raw.add(Point(freq, db))
        }
        raw.sortBy { it.freq }
        if (raw.isEmpty()) return raw

        val deduped = ArrayList<Point>(raw.size)
        var i = 0
        while (i < raw.size) {
            var j = i
            var sum = 0.0
            while (j < raw.size && abs(raw[j].freq - raw[i].freq) < 1e-6) {
                sum += raw[j].db
                j++
            }
            deduped.add(Point(raw[i].freq, sum / (j - i)))
            i = j
        }
        return deduped
    }

    private fun splitFields(line: String): List<String> {
        val separator = when {
            line.contains('\t') -> '\t'
            line.contains(';') -> ';'
            line.contains(',') && !line.contains(' ') -> ','
            else -> null
        }
        val parts = if (separator == null) line.split(Regex("\\s+")) else line.split(separator)
        return parts.map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun parseNumber(field: String): Double? {
        val text = field.trim().trimEnd(',', ';')
        text.toDoubleOrNull()?.let { return it }
        if (text.count { it == ',' } == 1 && !text.contains('.')) {
            return text.replace(',', '.').toDoubleOrNull()
        }
        val match = Regex("""[-+]?\d*\.?\d+(?:[eE][-+]?\d+)?""").find(text) ?: return null
        return match.value.toDoubleOrNull()
    }
}

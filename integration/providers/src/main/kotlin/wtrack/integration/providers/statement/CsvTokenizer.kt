package wtrack.integration.providers.statement

/**
 * Pure-Kotlin RFC-4180 CSV/TSV/semicolon tokenizer supporting quoted fields, escaped quotes (`""`),
 * UTF-8 BOM stripping, CRLF/LF newlines, and automatic delimiter detection.
 */
object CsvTokenizer {

    fun stripBom(raw: String): String =
        if (raw.startsWith("\uFEFF")) raw.substring(1) else raw

    fun detectDelimiter(sampleLines: List<String>): Char {
        val candidates = listOf(',', ';', '\t')
        val nonEmpty = sampleLines.filter { it.isNotBlank() }.take(5)
        if (nonEmpty.isEmpty()) return ','
        return candidates.maxByOrNull { delim ->
            val counts = nonEmpty.map { line -> countUnquoted(line, delim) }
            val minCount = counts.minOrNull() ?: 0
            val avgCount = counts.sum()
            if (minCount == 0) 0 else minCount * 100 + avgCount
        } ?: ','
    }

    fun parseAll(rawContent: String, delimiter: Char? = null): List<List<String>> {
        val cleaned = stripBom(rawContent)
        if (cleaned.isBlank()) return emptyList()
        val resolvedDelim = delimiter ?: detectDelimiter(cleaned.lineSequence().take(8).toList())

        val rows = mutableListOf<List<String>>()
        val currentRow = mutableListOf<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        val len = cleaned.length

        while (i < len) {
            val ch = cleaned[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < len && cleaned[i + 1] == '"') {
                        cell.append('"')
                        i += 2
                        continue
                    } else {
                        inQuotes = false
                    }
                } else {
                    cell.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    resolvedDelim -> {
                        currentRow.add(cell.toString().trim())
                        cell.setLength(0)
                    }
                    '\r' -> {
                        if (i + 1 < len && cleaned[i + 1] == '\n') i++
                        currentRow.add(cell.toString().trim())
                        cell.setLength(0)
                        if (currentRow.any { it.isNotEmpty() }) {
                            rows.add(currentRow.toList())
                        }
                        currentRow.clear()
                    }
                    '\n' -> {
                        currentRow.add(cell.toString().trim())
                        cell.setLength(0)
                        if (currentRow.any { it.isNotEmpty() }) {
                            rows.add(currentRow.toList())
                        }
                        currentRow.clear()
                    }
                    else -> cell.append(ch)
                }
            }
            i++
        }

        if (cell.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(cell.toString().trim())
            if (currentRow.any { it.isNotEmpty() }) {
                rows.add(currentRow.toList())
            }
        }
        return rows
    }

    private fun countUnquoted(line: String, delimiter: Char): Int {
        var inQuotes = false
        var count = 0
        for (ch in line) {
            if (ch == '"') inQuotes = !inQuotes
            else if (!inQuotes && ch == delimiter) count++
        }
        return count
    }
}

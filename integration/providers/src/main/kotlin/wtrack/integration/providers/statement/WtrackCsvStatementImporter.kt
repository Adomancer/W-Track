package wtrack.integration.providers.statement

import java.time.Instant
import wtrack.integration.Direction
import wtrack.integration.StatementImporter
import wtrack.integration.StatementParseResult
import wtrack.integration.StatementTransactionRow
import wtrack.integration.TransactionType
import wtrack.integration.providers.common.LocaleNumberParser
import wtrack.integration.providers.common.ParseAmountResult
import wtrack.integration.providers.common.ProviderNumberLocale

/**
 * Statement importer for W-Track's own RFC-4180 CSV export (`CsvExporter`).
 */
class WtrackCsvStatementImporter : StatementImporter {
    override val id: String = "wtrack_csv"
    override val displayName: String = "W-Track CSV"
    override val supportedExtensions: Set<String> = setOf("csv")

    override fun canParse(fileName: String?, contentPreview: String): Boolean {
        val firstLine = CsvTokenizer.stripBom(contentPreview)
            .lineSequence()
            .firstOrNull { it.isNotBlank() }
            ?.lowercase()
            ?: return false
        return firstLine.contains("occurred_at_utc") &&
            firstLine.contains("direction") &&
            firstLine.contains("transaction_type")
    }

    override fun parse(content: String, defaultCurrency: String): StatementParseResult {
        val rows = CsvTokenizer.parseAll(content, delimiter = ',')
        if (rows.size < 2) {
            return StatementParseResult(id, displayName, emptyList(), skippedRowCount = 0)
        }
        val headerIndex = rows.first()
            .mapIndexed { idx, col -> col.lowercase().trim() to idx }
            .toMap()

        val timeIdx = headerIndex["occurred_at_utc"] ?: return StatementParseResult(id, displayName, emptyList(), rows.size - 1)
        val amountIdx = headerIndex["amount"] ?: return StatementParseResult(id, displayName, emptyList(), rows.size - 1)
        val currencyIdx = headerIndex["currency"]
        val dirIdx = headerIndex["direction"] ?: return StatementParseResult(id, displayName, emptyList(), rows.size - 1)
        val typeIdx = headerIndex["transaction_type"]
        val statusIdx = headerIndex["status"]
        val merchantIdx = headerIndex["merchant"]
        val descIdx = headerIndex["description"]
        val refIdx = headerIndex["provider_reference"]

        val parsed = mutableListOf<StatementTransactionRow>()
        var skipped = 0

        rows.drop(1).forEachIndexed { offset, cols ->
            val status = statusIdx?.let { cols.getOrNull(it) }?.uppercase()
            if (status != null && status != "CONFIRMED") {
                skipped++
                return@forEachIndexed
            }
            val occurredAt = runCatching {
                Instant.parse(cols.getOrNull(timeIdx).orEmpty().trim()).toEpochMilli()
            }.getOrNull()
            val direction = runCatching {
                Direction.valueOf(cols.getOrNull(dirIdx).orEmpty().trim().uppercase())
            }.getOrNull()
            val currency = currencyIdx?.let { cols.getOrNull(it) }
                ?.trim()
                ?.uppercase()
                ?.takeIf { it.length == 3 }
                ?: defaultCurrency.uppercase()
            val rawAmount = cols.getOrNull(amountIdx).orEmpty().trim().removePrefix("-").removePrefix("+")
            val amountMinor = (LocaleNumberParser.parse(rawAmount, currency, ProviderNumberLocale.ENGLISH) as? ParseAmountResult.Parsed)
                ?.amountMinor
                ?.takeIf { it > 0L }

            if (occurredAt == null || direction == null || amountMinor == null) {
                skipped++
                return@forEachIndexed
            }

            val txType = typeIdx?.let { idx ->
                runCatching { TransactionType.valueOf(cols.getOrNull(idx).orEmpty().trim().uppercase()) }.getOrNull()
            } ?: if (direction == Direction.INFLOW) TransactionType.TRANSFER else TransactionType.PURCHASE

            parsed += StatementTransactionRow(
                occurredAtEpochMillis = occurredAt,
                amountMinor = amountMinor,
                currency = currency,
                direction = direction,
                type = txType,
                merchantRaw = merchantIdx?.let { unescapeFormula(cols.getOrNull(it)) },
                description = descIdx?.let { unescapeFormula(cols.getOrNull(it)) },
                providerReference = refIdx?.let { unescapeFormula(cols.getOrNull(it)) },
                sourceLineNumber = offset + 2,
            )
        }

        return StatementParseResult(
            importerId = id,
            providerLabel = displayName,
            rows = parsed,
            skippedRowCount = skipped,
        )
    }

    private fun unescapeFormula(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (trimmed.startsWith("'") && trimmed.length > 1 && trimmed[1] in setOf('=', '+', '-', '@')) {
            trimmed.substring(1)
        } else {
            trimmed
        }
    }
}

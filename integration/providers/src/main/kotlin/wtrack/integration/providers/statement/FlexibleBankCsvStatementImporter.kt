package wtrack.integration.providers.statement

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import wtrack.integration.Direction
import wtrack.integration.StatementImporter
import wtrack.integration.StatementParseResult
import wtrack.integration.StatementTransactionRow
import wtrack.integration.TransactionType
import wtrack.integration.providers.common.NotificationParsingSupport
import wtrack.integration.providers.common.ParseAmountResult

/**
 * Header-detecting CSV statement importer for Indonesian & international bank / e-wallet exports.
 *
 * Supports:
 * - Comma, semicolon, or tab delimiters (auto-detected)
 * - Split Debit / Credit columns (`Debit` / `Kredit` / `Keluar` / `Masuk`)
 * - Single signed or typed Amount column (`Amount` / `Nominal` / `Jumlah` / `Mutasi` + `CR`/`DB`)
 * - Indonesian & English date and currency formats (`Rp50.000`, `IDR 50,000.00`, `-25000`, etc.)
 */
class FlexibleBankCsvStatementImporter(
    private val defaultZoneId: ZoneId = ZoneId.of("Asia/Jakarta"),
) : StatementImporter {
    override val id: String = "flexible_bank_csv"
    override val displayName: String = "Bank / E-Wallet CSV"
    override val supportedExtensions: Set<String> = setOf("csv", "tsv", "txt")

    override fun canParse(fileName: String?, contentPreview: String): Boolean {
        val rows = CsvTokenizer.parseAll(contentPreview.lineSequence().take(15).joinToString("\n"))
        return findHeaderMapping(rows) != null
    }

    override fun parse(content: String, defaultCurrency: String): StatementParseResult {
        val allRows = CsvTokenizer.parseAll(content)
        val mapping = findHeaderMapping(allRows)
            ?: return StatementParseResult(
                importerId = id,
                providerLabel = displayName,
                rows = emptyList(),
                skippedRowCount = allRows.size,
                warnings = listOf("Could not detect Date and Amount/Debit/Credit columns in CSV header."),
            )

        val normalizedCurrency = defaultCurrency.trim().uppercase().ifEmpty { "IDR" }
        val parsed = mutableListOf<StatementTransactionRow>()
        var skipped = 0

        for (rowIdx in (mapping.headerRowIndex + 1) until allRows.size) {
            val cols = allRows[rowIdx]
            val dateRaw = cols.getOrNull(mapping.dateIdx).orEmpty().trim()
            val occurredAt = parseFlexibleDate(dateRaw)
            if (occurredAt == null) {
                skipped++
                continue
            }

            val resolvedMoney = resolveAmountAndDirection(cols, mapping, normalizedCurrency)
            if (resolvedMoney == null) {
                skipped++
                continue
            }

            val (amountMinor, direction) = resolvedMoney
            val description = mapping.descriptionIdx?.let { cols.getOrNull(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            val merchant = mapping.merchantIdx?.let { cols.getOrNull(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
                ?: description?.let { NotificationParsingSupport.extractCounterpartyHint(it) }
            val ref = mapping.referenceIdx?.let { cols.getOrNull(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            val balanceAfter = mapping.balanceIdx
                ?.let { cols.getOrNull(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
                ?.let { parseUnsignedAmount(it, normalizedCurrency) }

            parsed += StatementTransactionRow(
                occurredAtEpochMillis = occurredAt,
                amountMinor = amountMinor,
                currency = normalizedCurrency,
                direction = direction,
                type = inferType(description.orEmpty(), direction),
                merchantRaw = merchant,
                description = description,
                providerReference = ref,
                balanceAfterMinor = balanceAfter,
                sourceLineNumber = rowIdx + 1,
            )
        }

        return StatementParseResult(
            importerId = id,
            providerLabel = displayName,
            rows = parsed,
            skippedRowCount = skipped,
        )
    }

    private data class HeaderMapping(
        val headerRowIndex: Int,
        val dateIdx: Int,
        val descriptionIdx: Int?,
        val merchantIdx: Int?,
        val amountIdx: Int?,
        val debitIdx: Int?,
        val creditIdx: Int?,
        val directionIdx: Int?,
        val referenceIdx: Int?,
        val balanceIdx: Int?,
    )

    private fun findHeaderMapping(rows: List<List<String>>): HeaderMapping? {
        val maxScan = minOf(rows.size, 15)
        for (idx in 0 until maxScan) {
            val headers = rows[idx].map { it.lowercase().trim() }
            if (headers.size < 2) continue

            val dateIdx = headers.indexOfFirst { h -> DATE_HEADERS.any { h == it || h.contains(it) } }
            if (dateIdx < 0) continue

            val debitIdx = headers.indexOfFirst { h -> DEBIT_HEADERS.any { h == it || h.contains(it) } }.takeIf { it >= 0 }
            val creditIdx = headers.indexOfFirst { h -> CREDIT_HEADERS.any { h == it || h.contains(it) } }.takeIf { it >= 0 }
            val amountIdx = headers.indexOfFirst { h -> AMOUNT_HEADERS.any { h == it || h.contains(it) } }.takeIf { it >= 0 }
            if (amountIdx == null && (debitIdx == null && creditIdx == null)) continue

            val descIdx = headers.indexOfFirst { h -> DESC_HEADERS.any { h == it || h.contains(it) } }.takeIf { it >= 0 }
            val merchantIdx = headers.indexOfFirst { h -> MERCHANT_HEADERS.any { h == it || h.contains(it) } }.takeIf { it >= 0 }
            val dirIdx = headers.indexOfFirst { h -> DIR_HEADERS.any { h == it || h.contains(it) } }.takeIf { it >= 0 }
            val refIdx = headers.indexOfFirst { h -> REF_HEADERS.any { h == it || h.contains(it) } }.takeIf { it >= 0 }
            val balIdx = headers.indexOfFirst { h -> BALANCE_HEADERS.any { h == it || h.contains(it) } }.takeIf { it >= 0 }

            return HeaderMapping(
                headerRowIndex = idx,
                dateIdx = dateIdx,
                descriptionIdx = descIdx,
                merchantIdx = merchantIdx,
                amountIdx = amountIdx,
                debitIdx = debitIdx,
                creditIdx = creditIdx,
                directionIdx = dirIdx,
                referenceIdx = refIdx,
                balanceIdx = balIdx,
            )
        }
        return null
    }

    private fun resolveAmountAndDirection(
        cols: List<String>,
        mapping: HeaderMapping,
        currency: String,
    ): Pair<Long, Direction>? {
        if (mapping.debitIdx != null || mapping.creditIdx != null) {
            val debitAmt = mapping.debitIdx?.let { parseUnsignedAmount(cols.getOrNull(it).orEmpty(), currency) }
            val creditAmt = mapping.creditIdx?.let { parseUnsignedAmount(cols.getOrNull(it).orEmpty(), currency) }
            if (debitAmt != null && debitAmt > 0L && (creditAmt == null || creditAmt == 0L)) {
                return debitAmt to Direction.OUTFLOW
            }
            if (creditAmt != null && creditAmt > 0L && (debitAmt == null || debitAmt == 0L)) {
                return creditAmt to Direction.INFLOW
            }
        }

        val rawAmountCell = mapping.amountIdx?.let { cols.getOrNull(it)?.trim() }.orEmpty()
        if (rawAmountCell.isEmpty()) return null

        val explicitDirCell = mapping.directionIdx?.let { cols.getOrNull(it)?.trim() }.orEmpty()
        val combinedDirHint = "$rawAmountCell $explicitDirCell".trim()
        val isNegative = rawAmountCell.startsWith("-") || (rawAmountCell.startsWith("(") && rawAmountCell.endsWith(")"))
        val isPositiveSign = rawAmountCell.startsWith("+")
        val direction = when {
            CR_HINT_REGEX.containsMatchIn(combinedDirHint) -> Direction.INFLOW
            DB_HINT_REGEX.containsMatchIn(combinedDirHint) -> Direction.OUTFLOW
            isNegative -> Direction.OUTFLOW
            isPositiveSign -> Direction.INFLOW
            else -> Direction.OUTFLOW
        }

        val amountMinor = parseUnsignedAmount(rawAmountCell, currency)?.takeIf { it > 0L } ?: return null
        return amountMinor to direction
    }

    private fun parseUnsignedAmount(raw: String, currency: String): Long? {
        val cleaned = raw
            .replace("(", "")
            .replace(")", "")
            .replace(Regex("""\b(?:CR|DB|DR|CREDIT|DEBIT|KREDIT|MASUK|KELUAR)\b""", RegexOption.IGNORE_CASE), "")
            .trim()
            .removePrefix("+")
            .removePrefix("-")
            .trim()
        if (cleaned.isEmpty() || cleaned == "-" || cleaned == "0" || cleaned == "0.00" || cleaned == "0,00") {
            return null
        }
        val numberToken = cleaned.replace(Regex("""^(?:Rp\.?|IDR|USD|SGD|EUR|GBP|MYR)\s*""", RegexOption.IGNORE_CASE), "").trim()
        val locale = NotificationParsingSupport.inferLocaleFromToken(numberToken, cleaned, currency)
        val (result, _) = NotificationParsingSupport.parseAmountSmart(cleaned, currency, locale)
        return (result as? ParseAmountResult.Parsed)?.amountMinor?.takeIf { it > 0L }
    }

    private fun parseFlexibleDate(raw: String): Long? {
        if (raw.isBlank()) return null
        runCatching { return Instant.parse(raw).toEpochMilli() }

        for (fmt in DATE_TIME_FORMATTERS) {
            runCatching {
                return LocalDateTime.parse(raw, fmt).atZone(defaultZoneId).toInstant().toEpochMilli()
            }
        }
        for (fmt in DATE_ONLY_FORMATTERS) {
            runCatching {
                return LocalDate.parse(raw, fmt).atStartOfDay(defaultZoneId).toInstant().toEpochMilli()
            }
        }
        return null
    }

    private fun inferType(description: String, direction: Direction): TransactionType {
        val lower = description.lowercase()
        return when {
            lower.contains("biaya") || lower.contains("admin") || lower.contains("fee") -> TransactionType.FEE
            direction == Direction.INFLOW && (lower.contains("refund") || lower.contains("reversal") || lower.contains("pengembalian")) -> TransactionType.REFUND
            lower.contains("tarik tunai") || lower.contains("atm") || lower.contains("cash withdrawal") -> TransactionType.CASH
            lower.contains("transfer") || lower.contains("trf") || lower.contains("top up") || lower.contains("topup") || lower.contains("isi saldo") -> TransactionType.TRANSFER
            direction == Direction.INFLOW -> TransactionType.TRANSFER
            else -> TransactionType.PURCHASE
        }
    }

    private companion object {
        val DATE_HEADERS = listOf("tanggal", "date", "waktu", "timestamp", "tgl", "trx date")
        val DESC_HEADERS = listOf("keterangan", "description", "catatan", "detail", "uraian", "memo", "note", "transaksi")
        val MERCHANT_HEADERS = listOf("merchant", "penerima", "pengirim", "counterparty", "nama")
        val AMOUNT_HEADERS = listOf("jumlah", "amount", "nominal", "mutasi", "nilai", "total")
        val DEBIT_HEADERS = listOf("debit", "keluar", "outflow", "pengeluaran", "withdrawal")
        val CREDIT_HEADERS = listOf("kredit", "credit", "masuk", "inflow", "pemasukan", "deposit")
        val DIR_HEADERS = listOf("tipe", "type", "direction", "arah", "cr/db", "db/cr", "dk", "d/k")
        val REF_HEADERS = listOf("referensi", "reference", "no ref", "ref", "trx id", "transaction id")
        val BALANCE_HEADERS = listOf("saldo", "balance")

        val CR_HINT_REGEX = Regex("""\b(?:CR|CREDIT|KREDIT|INFLOW|MASUK)\b""", RegexOption.IGNORE_CASE)
        val DB_HINT_REGEX = Regex("""\b(?:DB|DR|DEBIT|OUTFLOW|KELUAR)\b""", RegexOption.IGNORE_CASE)

        val DATE_TIME_FORMATTERS = listOf(
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
            DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss"),
            DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm"),
            DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm:ss"),
            DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm"),
            DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm", Locale.ENGLISH),
        )

        val DATE_ONLY_FORMATTERS = listOf(
            DateTimeFormatter.ISO_LOCAL_DATE,
            DateTimeFormatter.ofPattern("dd/MM/yyyy"),
            DateTimeFormatter.ofPattern("dd-MM-yyyy"),
            DateTimeFormatter.ofPattern("d/M/yyyy"),
            DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.forLanguageTag("id-ID")),
        )
    }
}

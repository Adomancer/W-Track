package wtrack.integration

/**
 * A single normalized transaction row parsed from a bank or e-wallet statement export (CSV / PDF).
 */
data class StatementTransactionRow(
    val occurredAtEpochMillis: Long,
    val amountMinor: Long,
    val currency: String,
    val direction: Direction,
    val type: TransactionType,
    val merchantRaw: String?,
    val description: String?,
    val providerReference: String?,
    val balanceAfterMinor: Long? = null,
    val sourceLineNumber: Int = 0,
)

/**
 * Output of a [StatementImporter] parse pass before reconciliation or persistence.
 */
data class StatementParseResult(
    val importerId: String,
    val providerLabel: String,
    val rows: List<StatementTransactionRow>,
    val skippedRowCount: Int,
    val warnings: List<String> = emptyList(),
)

/**
 * Provider-agnostic contract for parsing exported bank/e-wallet transaction histories (CSV/PDF)
 * into canonical [StatementTransactionRow] records.
 */
interface StatementImporter {
    val id: String
    val displayName: String
    val supportedExtensions: Set<String>

    /**
     * Returns true if this importer recognizes the file name or header/preview text.
     */
    fun canParse(fileName: String?, contentPreview: String): Boolean

    /**
     * Parses full UTF-8 text content of a statement into canonical rows.
     * Malformed or non-transaction summary lines should be skipped and counted in [StatementParseResult.skippedRowCount].
     */
    fun parse(content: String, defaultCurrency: String = "IDR"): StatementParseResult
}

package wtrack.integration.providers.statement

import wtrack.integration.StatementImporter
import wtrack.integration.StatementParseResult

/**
 * Registry of built-in bank & e-wallet statement importers, ordered from most specific to generic.
 */
object StatementImporters {
    fun registered(): List<StatementImporter> = listOf(
        WtrackCsvStatementImporter(),
        FlexibleBankCsvStatementImporter(),
    )

    fun parseAuto(
        fileName: String?,
        content: String,
        defaultCurrency: String = "IDR",
    ): StatementParseResult? {
        val preview = content.take(4_096)
        val importer = registered().firstOrNull { it.canParse(fileName, preview) } ?: return null
        return importer.parse(content, defaultCurrency)
    }
}

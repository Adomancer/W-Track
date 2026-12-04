package wtrack.integration.providers.bca

import wtrack.integration.Direction
import wtrack.integration.NotTransactionReason
import wtrack.integration.NotificationEvent
import wtrack.integration.ParseResult
import wtrack.integration.ParsedTransaction
import wtrack.integration.PartialTransaction
import wtrack.integration.ReviewReason
import wtrack.integration.TransactionParser
import wtrack.integration.TransactionType
import wtrack.integration.providers.common.LocaleNumberParser
import wtrack.integration.providers.common.NotificationParsingSupport
import wtrack.integration.providers.common.ParseAmountResult
import wtrack.integration.providers.common.ProviderNumberLocale
import wtrack.integration.providers.common.SensitiveContentGuard

/**
 * Production parser for myBCA (`com.bca.mybca.omni.android`) Financial Diary alerts, grounded in
 * verified `iQOO Z10R` Android 16 M3a captures (`docs/PROVIDERS.md`).
 *
 * Handled patterns (v2):
 * - Incoming (EN/ID): `You received IDR 50,000.00 from <SENDER> at <CATEGORY> category.` (or without `from <SENDER>`)
 *   and Indonesian equivalents (`Anda menerima Rp50.000 dari <SENDER> pada kategori <CATEGORY>.`).
 * - Outgoing (EN/ID): `You spent IDR 50,000.00 at <CATEGORY>.` /
 *   `Anda mengeluarkan Rp50.000 di <CATEGORY>.`
 * - Promo/marketing pushes evaluated AFTER exact transaction patterns so real merchant/category
 *   names containing promo words are never dropped.
 * - Android 16 auto-group summaries (`isGroupSummary = true`) -> [NotTransactionReason.OTHER].
 * - Unseen templates route safely to [ReviewReason.UNKNOWN_FORMAT] without guessing direction.
 */
class BcaTransactionParser : TransactionParser {
    override val sourceId: String = MYBCA_SOURCE_ID
    override val version: Int = 2

    override fun supports(event: NotificationEvent): Boolean = event.packageName == MYBCA_SOURCE_ID

    override suspend fun parse(event: NotificationEvent): ParseResult {
        if (event.isGroupSummary) {
            return ParseResult.NotTransaction(NotTransactionReason.OTHER)
        }
        SensitiveContentGuard.inspectPreconditions(event)?.let { return it }
        SensitiveContentGuard.inspectFailedAttempt(event)?.let { return it }

        val rawBody = (event.bigText?.takeIf { it.isNotBlank() } ?: event.text).trim()
        val cleanBody = rawBody.replace(multiSpaceRegex, " ").trim()

        receivedWithSenderRegex.find(cleanBody)?.let { match ->
            val currency = match.groupValues[1].uppercase()
            val numberToken = match.groupValues[2]
            val sender = match.groupValues[3].trim()
            val categoryLabel = match.groupValues[4].trim()
            return parseMoneyMatch(
                rawAmount = "$currency $numberToken",
                currency = currency,
                direction = Direction.INFLOW,
                type = classifyIncomingType(categoryLabel),
                merchantRaw = sender,
                description = "Received from $sender ($categoryLabel)",
            )
        }

        receivedWithoutSenderRegex.find(cleanBody)?.let { match ->
            val currency = match.groupValues[1].uppercase()
            val numberToken = match.groupValues[2]
            val categoryLabel = match.groupValues[3].trim()
            return parseMoneyMatch(
                rawAmount = "$currency $numberToken",
                currency = currency,
                direction = Direction.INFLOW,
                type = classifyIncomingType(categoryLabel),
                merchantRaw = categoryLabel,
                description = "Received ($categoryLabel)",
            )
        }

        spentRegex.find(cleanBody)?.let { match ->
            val currency = match.groupValues[1].uppercase()
            val numberToken = match.groupValues[2]
            val target = match.groupValues[3].trim()
            return parseMoneyMatch(
                rawAmount = "$currency $numberToken",
                currency = currency,
                direction = Direction.OUTFLOW,
                type = classifyOutgoingType(target),
                merchantRaw = target,
                description = "Spent at $target",
            )
        }

        // Indonesian myBCA Financial Diary templates
        idReceivedWithSenderRegex.find(cleanBody)?.let { match ->
            val rawCurrency = match.groupValues[1]
            val currency = normalizeCurrencyToken(rawCurrency)
            val numberToken = match.groupValues[2]
            val sender = match.groupValues[3].trim()
            val categoryLabel = match.groupValues[4].trim()
            val locale = NotificationParsingSupport.inferLocaleFromToken(numberToken, rawCurrency, currency)
            return parseMoneyMatch(
                rawAmount = "$currency $numberToken",
                currency = currency,
                direction = Direction.INFLOW,
                type = classifyIncomingType(categoryLabel),
                merchantRaw = sender,
                description = "Received from $sender ($categoryLabel)",
                locale = locale,
            )
        }

        idReceivedWithoutSenderRegex.find(cleanBody)?.let { match ->
            val rawCurrency = match.groupValues[1]
            val currency = normalizeCurrencyToken(rawCurrency)
            val numberToken = match.groupValues[2]
            val categoryLabel = match.groupValues[3].trim()
            val locale = NotificationParsingSupport.inferLocaleFromToken(numberToken, rawCurrency, currency)
            return parseMoneyMatch(
                rawAmount = "$currency $numberToken",
                currency = currency,
                direction = Direction.INFLOW,
                type = classifyIncomingType(categoryLabel),
                merchantRaw = categoryLabel,
                description = "Received ($categoryLabel)",
                locale = locale,
            )
        }

        idSpentRegex.find(cleanBody)?.let { match ->
            val rawCurrency = match.groupValues[1]
            val currency = normalizeCurrencyToken(rawCurrency)
            val numberToken = match.groupValues[2]
            val target = match.groupValues[3].trim()
            val locale = NotificationParsingSupport.inferLocaleFromToken(numberToken, rawCurrency, currency)
            return parseMoneyMatch(
                rawAmount = "$currency $numberToken",
                currency = currency,
                direction = Direction.OUTFLOW,
                type = classifyOutgoingType(target),
                merchantRaw = target,
                description = "Spent at $target",
                locale = locale,
            )
        }

        SensitiveContentGuard.inspectPromoNotice(event)?.let { return it }

        val combinedTitleAndBody = listOfNotNull(
            event.title?.replace(multiSpaceRegex, " ")?.trim()?.takeIf { it.isNotBlank() },
            cleanBody.takeIf { it.isNotBlank() },
        ).joinToString(" ").trim()
        if (bcaPromoNoisePatterns.any { it.containsMatchIn(combinedTitleAndBody) }) {
            return ParseResult.NotTransaction(NotTransactionReason.PROMOTION)
        }

        val fallbackMatch = fallbackCurrencyAmountRegex.find(cleanBody)
        val partial = if (fallbackMatch != null) {
            val currency = fallbackMatch.groupValues[1].uppercase()
            val parsed = LocaleNumberParser.parse(
                rawAmount = "$currency ${fallbackMatch.groupValues[2]}",
                currencyCode = currency,
                locale = ProviderNumberLocale.ENGLISH,
            )
            if (parsed is ParseAmountResult.Parsed) {
                PartialTransaction(
                    amountMinor = parsed.amountMinor,
                    currency = currency,
                    description = cleanBody.ifBlank { null },
                )
            } else {
                null
            }
        } else {
            null
        }
        return ParseResult.NeedsReview(ReviewReason.UNKNOWN_FORMAT, partial)
    }

    private fun parseMoneyMatch(
        rawAmount: String,
        currency: String,
        direction: Direction,
        type: TransactionType,
        merchantRaw: String,
        description: String,
        locale: ProviderNumberLocale = ProviderNumberLocale.ENGLISH,
    ): ParseResult = when (
        val amount = LocaleNumberParser.parse(rawAmount, currency, locale)
    ) {
        is ParseAmountResult.Parsed -> ParseResult.Success(
            ParsedTransaction(
                amountMinor = amount.amountMinor,
                currency = currency,
                direction = direction,
                type = type,
                occurredAtEpochMillis = null,
                merchantRaw = merchantRaw,
                description = description,
                accountHint = null,
                providerReference = null,
                reportedBalanceMinor = null,
            ),
        )

        is ParseAmountResult.Ambiguous -> ParseResult.NeedsReview(
            reason = ReviewReason.AMBIGUOUS_FIELD,
            partial = PartialTransaction(
                currency = currency,
                direction = direction,
                type = type,
                merchantRaw = merchantRaw,
                description = description,
            ),
        )

        is ParseAmountResult.Invalid -> ParseResult.NeedsReview(
            reason = ReviewReason.INVALID_VALUE,
            partial = PartialTransaction(
                currency = currency,
                direction = direction,
                type = type,
                merchantRaw = merchantRaw,
                description = description,
            ),
        )
    }

    private fun normalizeCurrencyToken(rawToken: String): String =
        if (rawToken.startsWith("Rp", ignoreCase = true)) "IDR" else rawToken.uppercase()

    private fun classifyIncomingType(categoryLabel: String): TransactionType {
        val lower = categoryLabel.lowercase()
        return when {
            lower.contains("transfer") -> TransactionType.TRANSFER
            lower.contains("refund") || lower.contains("reversal") || lower.contains("pengembalian") -> TransactionType.REFUND
            lower.contains("cash") || lower.contains("atm") || lower.contains("tunai") -> TransactionType.CASH
            else -> TransactionType.OTHER
        }
    }

    private fun classifyOutgoingType(target: String): TransactionType {
        val lower = target.lowercase()
        return when {
            lower.contains("transfer") -> TransactionType.TRANSFER
            lower.contains("fee") || lower.contains("admin") || lower.contains("biaya") -> TransactionType.FEE
            lower.contains("atm") || lower.contains("cash withdrawal") || lower.contains("tarik tunai") -> TransactionType.CASH
            else -> TransactionType.PURCHASE
        }
    }

    companion object {
        const val MYBCA_SOURCE_ID = "com.bca.mybca.omni.android"

        private val multiSpaceRegex = Regex("""\s+""")
        private val receivedWithSenderRegex = Regex(
            """^You\s+received\s+([A-Z]{3})\s*([0-9]+(?:[.,][0-9]+)*)\s+from\s+(.+?)\s+at\s+(.+?)(?:\s+category)?\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val receivedWithoutSenderRegex = Regex(
            """^You\s+received\s+([A-Z]{3})\s*([0-9]+(?:[.,][0-9]+)*)\s+at\s+(.+?)(?:\s+category)?\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val spentRegex = Regex(
            """^You\s+spent\s+([A-Z]{3})\s*([0-9]+(?:[.,][0-9]+)*)\s+at\s+(.+?)(?:\s+category)?\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val idReceivedWithSenderRegex = Regex(
            """^(?:Anda|Kamu)\s+(?:telah\s+)?menerima\s+(Rp\.?|[A-Z]{3})\s*([0-9]+(?:[.,][0-9]+)*)\s+dari\s+(.+?)\s+(?:pada|di)\s+(?:kategori\s+)?(.+?)\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val idReceivedWithoutSenderRegex = Regex(
            """^(?:Anda|Kamu)\s+(?:telah\s+)?menerima\s+(Rp\.?|[A-Z]{3})\s*([0-9]+(?:[.,][0-9]+)*)\s+(?:pada|di)\s+(?:kategori\s+)?(.+?)\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val idSpentRegex = Regex(
            """^(?:Anda|Kamu)\s+(?:telah\s+)?(?:mengeluarkan|membelanjakan|bertransaksi)\s+(Rp\.?|[A-Z]{3})\s*([0-9]+(?:[.,][0-9]+)*)\s+(?:pada|di|untuk)\s+(?:kategori\s+)?(.+?)\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val fallbackCurrencyAmountRegex = Regex(
            """\b(IDR|USD|SGD|MYR|EUR|GBP|AUD|JPY|CNY|THB|HKD|KRW)\s*([0-9]+(?:[.,][0-9]+)*)""",
            RegexOption.IGNORE_CASE,
        )
        private val bcaPromoNoisePatterns = listOf(
            Regex("""\bpenawaran\s+menarik\b""", RegexOption.IGNORE_CASE),
            Regex("""\bnikmati\s+(?:kemudahan|berbagai)\b""", RegexOption.IGNORE_CASE),
            Regex("""\b(?:pelajari|cek)\s+selengkapnya\b""", RegexOption.IGNORE_CASE),
            Regex("""\binfo\s+promo\b""", RegexOption.IGNORE_CASE),
            Regex("""\bcashback\b""", RegexOption.IGNORE_CASE),
            Regex("""\bspecial\s+offer\b""", RegexOption.IGNORE_CASE),
            Regex("""\blearn\s+more\b""", RegexOption.IGNORE_CASE),
        )
    }
}

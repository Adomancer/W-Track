package wtrack.integration.providers.jago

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
import wtrack.integration.providers.common.ParseAmountResult
import wtrack.integration.providers.common.ProviderNumberLocale
import wtrack.integration.providers.common.SensitiveContentGuard

/**
 * Production parser for Bank Jago (`com.jago.digitalBanking`), grounded in verified `iQOO Z10R`
 * Android 16 M3a & daily-driver captures (`docs/PROVIDERS.md`).
 *
 * Handled patterns (v3):
 * - Incoming transfer: `<SENDER> has sent Rp50.000 to you.` / `You've received Rp21.000 from <SENDER>.` -> `INFLOW` / `TRANSFER`
 * - Outgoing transfer: `You've transferred Rp50.000 to <RECIPIENT>.` -> `OUTFLOW` / `TRANSFER`
 * - Outgoing payment: `You have paid Rp 5.000 to <MERCHANT>.` -> `OUTFLOW` / `PURCHASE`
 * - Top-up: `You've topped up Rp20.000 to <TARGET>.` -> `OUTFLOW` / `TRANSFER`
 * - Pocket payment: `You've paid Rp33.000 with <POCKET> Transaction.` -> `OUTFLOW` / `PURCHASE` if
 *   `Main Pocket`, or [NotTransactionReason.OTHER] for sub-pockets (e.g., GoPay Tabungan) to keep
 *   Bank Jago strictly tracking `Main Pocket` and prevent double-counting.
 * - Pocket-to-Pocket movements (`passive`, `active`, `out-of-pocket`): monitors `Main Pocket`
 *   (`Kantong Utama`) exclusively, ignoring sub-pocket <-> sub-pocket movements as [NotTransactionReason.OTHER].
 * - Feature promos without amounts (e.g., Auto-Budgeting) -> [NotTransactionReason.PROMOTION].
 * - Android 16 auto-group summaries (`isGroupSummary = true`) -> [NotTransactionReason.OTHER].
 * - Unseen Jago templates route safely to [ReviewReason.UNKNOWN_FORMAT] without guessing direction.
 */
class JagoTransactionParser : TransactionParser {
    override val sourceId: String = SOURCE_ID
    override val version: Int = 3

    override fun supports(event: NotificationEvent): Boolean = event.packageName == SOURCE_ID

    override suspend fun parse(event: NotificationEvent): ParseResult {
        if (event.isGroupSummary) {
            return ParseResult.NotTransaction(NotTransactionReason.OTHER)
        }
        SensitiveContentGuard.inspectPreconditions(event)?.let { return it }
        SensitiveContentGuard.inspectNonTransactionNotice(event)?.let { return it }

        val rawBody = (event.bigText?.takeIf { it.isNotBlank() } ?: event.text).trim()
        val cleanBody = rawBody
            .replace(tanyaJagoFooterRegex, "")
            .replace(addMoneyBannerRegex, "")
            .replace(multiSpaceRegex, " ")
            .trim()

        incomingTransferRegex.find(cleanBody)?.let { match ->
            val counterparty = match.groupValues[1].trim()
            return parseTransferMatch(
                rawAmount = match.groupValues[2],
                counterparty = counterparty,
                direction = Direction.INFLOW,
                description = "Transfer from $counterparty",
            )
        }

        receivedFromRegex.find(cleanBody)?.let { match ->
            val sender = match.groupValues[2].trim()
            return parseTransferMatch(
                rawAmount = match.groupValues[1],
                counterparty = sender,
                direction = Direction.INFLOW,
                description = "Received from $sender",
            )
        }

        outgoingTransferRegex.find(cleanBody)?.let { match ->
            val counterparty = match.groupValues[2].trim()
            return parseTransferMatch(
                rawAmount = match.groupValues[1],
                counterparty = counterparty,
                direction = Direction.OUTFLOW,
                description = "Transfer to $counterparty",
            )
        }

        outgoingPaymentRegex.find(cleanBody)?.let { match ->
            val merchant = match.groupValues[2].trim()
            return parseTransferMatch(
                rawAmount = match.groupValues[1],
                counterparty = merchant,
                direction = Direction.OUTFLOW,
                type = TransactionType.PURCHASE,
                description = "Paid to $merchant",
            )
        }

        topUpRegex.find(cleanBody)?.let { match ->
            val target = match.groupValues[2].trim()
            return parseTransferMatch(
                rawAmount = match.groupValues[1],
                counterparty = target,
                direction = Direction.OUTFLOW,
                type = TransactionType.TRANSFER,
                description = "Top up to $target",
            )
        }

        paidWithPocketRegex.find(cleanBody)?.let { match ->
            val rawPocket = match.groupValues[2]
                .replace(trailingTransactionSuffixRegex, "")
                .trim()
            val pocket = normalizePocketName(rawPocket)
            return if (isMainPocket(pocket)) {
                parseTransferMatch(
                    rawAmount = match.groupValues[1],
                    counterparty = MAIN_POCKET_HINT,
                    direction = Direction.OUTFLOW,
                    type = TransactionType.PURCHASE,
                    description = "Paid with $MAIN_POCKET_HINT",
                    accountHint = MAIN_POCKET_HINT,
                )
            } else {
                ParseResult.NotTransaction(NotTransactionReason.OTHER)
            }
        }

        passivePocketMoveRegex.find(cleanBody)?.let { match ->
            return resolvePocketToPocketMove(
                rawAmount = match.groupValues[1],
                rawSource = match.groupValues[2],
                rawDest = match.groupValues[3],
            )
        }

        activePocketMoveRegex.find(cleanBody)?.let { match ->
            return resolvePocketToPocketMove(
                rawAmount = match.groupValues[1],
                rawSource = match.groupValues[2],
                rawDest = match.groupValues[3],
            )
        }

        outOfPocketRegex.find(cleanBody)?.let { match ->
            val sourcePocket = normalizePocketName(match.groupValues[2])
            val (direction, counterparty, description) = if (isMainPocket(sourcePocket)) {
                Triple(Direction.OUTFLOW, "Jago Pocket", "Moved out of $MAIN_POCKET_HINT")
            } else {
                Triple(Direction.INFLOW, sourcePocket, "Moved from $sourcePocket to $MAIN_POCKET_HINT")
            }
            return parseTransferMatch(
                rawAmount = match.groupValues[1],
                counterparty = counterparty,
                direction = direction,
                description = description,
                accountHint = MAIN_POCKET_HINT,
            )
        }

        val amountToken = anyCurrencyAmountRegex.find(cleanBody)?.groupValues?.get(1)
        if (amountToken == null) {
            val combinedTitleAndBody = listOfNotNull(
                event.title?.replace(multiSpaceRegex, " ")?.trim()?.takeIf { it.isNotBlank() },
                cleanBody.takeIf { it.isNotBlank() },
            ).joinToString(" ").trim()
            if (jagoPromoNoisePatterns.any { it.containsMatchIn(combinedTitleAndBody) }) {
                return ParseResult.NotTransaction(NotTransactionReason.PROMOTION)
            }
        }
        val parsedFallbackAmount = amountToken?.let {
            LocaleNumberParser.parse(it, "IDR", ProviderNumberLocale.INDONESIAN)
        }
        val partial = if (parsedFallbackAmount is ParseAmountResult.Parsed) {
            PartialTransaction(
                amountMinor = parsedFallbackAmount.amountMinor,
                currency = "IDR",
                description = cleanBody.ifBlank { null },
            )
        } else {
            null
        }
        return ParseResult.NeedsReview(ReviewReason.UNKNOWN_FORMAT, partial)
    }

    private fun resolvePocketToPocketMove(
        rawAmount: String,
        rawSource: String,
        rawDest: String,
    ): ParseResult {
        val source = normalizePocketName(rawSource)
        val dest = normalizePocketName(rawDest)
        val sourceIsMain = isMainPocket(source)
        val destIsMain = isMainPocket(dest)
        return when {
            sourceIsMain && !destIsMain -> parseTransferMatch(
                rawAmount = rawAmount,
                counterparty = dest,
                direction = Direction.OUTFLOW,
                description = "Moved from $MAIN_POCKET_HINT to $dest",
                accountHint = MAIN_POCKET_HINT,
            )

            !sourceIsMain && destIsMain -> parseTransferMatch(
                rawAmount = rawAmount,
                counterparty = source,
                direction = Direction.INFLOW,
                description = "Moved from $source to $MAIN_POCKET_HINT",
                accountHint = MAIN_POCKET_HINT,
            )

            else -> ParseResult.NotTransaction(NotTransactionReason.OTHER)
        }
    }

    private fun normalizePocketName(raw: String): String {
        var normalized = raw.trim().trimEnd('.').trim()
        if (normalized.startsWith("your ", ignoreCase = true)) {
            normalized = normalized.substring(5).trim()
        }
        if (isMainPocket(normalized)) {
            return if (normalized.equals(MAIN_POCKET_HINT, ignoreCase = true)) MAIN_POCKET_HINT else normalized
        }
        if (normalized.endsWith(" Pocket", ignoreCase = true)) {
            normalized = normalized.dropLast(7).trim()
        }
        return if (normalized.equals(MAIN_POCKET_HINT, ignoreCase = true)) MAIN_POCKET_HINT else normalized
    }

    private fun isMainPocket(normalizedName: String): Boolean {
        return normalizedName.equals(MAIN_POCKET_HINT, ignoreCase = true) ||
            normalizedName.equals("Kantong Utama", ignoreCase = true)
    }

    private fun parseTransferMatch(
        rawAmount: String,
        counterparty: String,
        direction: Direction,
        description: String,
        type: TransactionType = TransactionType.TRANSFER,
        accountHint: String? = null,
    ): ParseResult = when (
        val amount = LocaleNumberParser.parse(rawAmount, "IDR", ProviderNumberLocale.INDONESIAN)
    ) {
        is ParseAmountResult.Parsed -> ParseResult.Success(
            ParsedTransaction(
                amountMinor = amount.amountMinor,
                currency = "IDR",
                direction = direction,
                type = type,
                occurredAtEpochMillis = null,
                merchantRaw = counterparty,
                description = description,
                accountHint = accountHint,
                providerReference = null,
                reportedBalanceMinor = null,
            ),
        )

        is ParseAmountResult.Ambiguous -> ParseResult.NeedsReview(
            reason = ReviewReason.AMBIGUOUS_FIELD,
            partial = PartialTransaction(
                currency = "IDR",
                direction = direction,
                type = type,
                merchantRaw = counterparty,
                description = description,
                accountHint = accountHint,
            ),
        )

        is ParseAmountResult.Invalid -> ParseResult.NeedsReview(
            reason = ReviewReason.INVALID_VALUE,
            partial = PartialTransaction(
                currency = "IDR",
                direction = direction,
                type = type,
                merchantRaw = counterparty,
                description = description,
                accountHint = accountHint,
            ),
        )
    }

    companion object {
        const val SOURCE_ID = "com.jago.digitalBanking"
        const val MAIN_POCKET_HINT = "Main Pocket"

        private val tanyaJagoFooterRegex = Regex(
            """\s*(?:Need\s+help\?\s+Contact\s+Tanya\s+Jago.*|Butuh\s+bantuan\?\s+Hubungi\s+Tanya\s+Jago.*)$""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val addMoneyBannerRegex = Regex(
            """\s*Click\s+here\s+to\s+see\s+how\s+to\s+add\s+money\s+to\s+Jago\.?""",
            RegexOption.IGNORE_CASE,
        )
        private val multiSpaceRegex = Regex("""\s+""")
        private val trailingTransactionSuffixRegex = Regex("""\s+Transaction$""", RegexOption.IGNORE_CASE)
        private val incomingTransferRegex = Regex(
            """^(.+?)\s+has\s+sent\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+to\s+you\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val receivedFromRegex = Regex(
            """^You(?:'ve|’ve|\s+have)\s+received\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+from\s+(.+?)\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val outgoingTransferRegex = Regex(
            """^You(?:'ve|’ve|\s+have)\s+transferred\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+to\s+(.+?)\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val outgoingPaymentRegex = Regex(
            """^You(?:'ve|’ve|\s+have)\s+paid\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+to\s+(.+?)\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val topUpRegex = Regex(
            """^You(?:'ve|’ve|\s+have)\s+topped\s+up\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+to\s+(.+?)\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val paidWithPocketRegex = Regex(
            """^You(?:'ve|’ve|\s+have)\s+paid\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+with\s+(?:your\s+)?(.+?)(?:\s+Transaction)?\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val passivePocketMoveRegex = Regex(
            """^((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+has\s+been\s+moved\s+from\s+(?:your\s+)?(.+?)\s+to\s+(?:your\s+)?(.+?)\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val activePocketMoveRegex = Regex(
            """^You(?:'ve|’ve|\s+have)\s+moved\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+from\s+(?:your\s+)?(.+?)\s+to\s+(?:your\s+)?(.+?)\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val outOfPocketRegex = Regex(
            """^You(?:'ve|’ve|\s+have)\s+moved\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+out\s+of\s+(?:your\s+)?(.+?)\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val anyCurrencyAmountRegex = Regex(
            """((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)""",
            RegexOption.IGNORE_CASE,
        )
        private val jagoPromoNoisePatterns = listOf(
            Regex("""auto[\s-]*budgeting""", RegexOption.IGNORE_CASE),
            Regex("""\bcoba\s+fitur\b""", RegexOption.IGNORE_CASE),
            Regex("""\batur\s+budget\b""", RegexOption.IGNORE_CASE),
        )
    }
}

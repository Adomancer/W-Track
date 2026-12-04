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
 * Handled patterns (v4):
 * - Incoming transfer (EN/ID): `<SENDER> has sent Rp50.000 to you.` / `You've received Rp21.000 from <SENDER>.` /
 *   `<SENDER> telah mengirim Rp50.000 ke kamu.` / `Kamu menerima Rp21.000 dari <SENDER>.` -> `INFLOW` / `TRANSFER`
 * - Outgoing transfer (EN/ID): `You've transferred Rp50.000 to <RECIPIENT>.` /
 *   `Kamu telah transfer Rp50.000 ke <RECIPIENT>.` -> `OUTFLOW` / `TRANSFER`
 * - Outgoing payment (EN/ID): `You have paid Rp 5.000 to <MERCHANT>.` /
 *   `Kamu telah membayar Rp 5.000 ke <MERCHANT>.` -> `OUTFLOW` / `PURCHASE`
 * - Top-up (EN/ID): `You've topped up Rp20.000 to <TARGET>.` /
 *   `Kamu telah top up Rp20.000 ke <TARGET>.` -> `OUTFLOW` / `TRANSFER`
 * - Pocket payment (EN/ID): `You've paid Rp33.000 with <POCKET> Transaction.` -> `OUTFLOW` / `PURCHASE` if
 *   `Main Pocket` (`Kantong Utama`), or [NotTransactionReason.OTHER] for sub-pockets (e.g., GoPay Tabungan).
 * - Pocket-to-Pocket movements (`passive`, `active`, `out-of-pocket`, EN/ID): monitors `Main Pocket`
 *   (`Kantong Utama`) exclusively, ignoring sub-pocket <-> sub-pocket movements as [NotTransactionReason.OTHER].
 * - Marketing/deposit/investment/education promos (including promos mentioning Rp amounts) ->
 *   [NotTransactionReason.PROMOTION], evaluated AFTER exact transaction patterns so real merchants
 *   whose names contain promo words (e.g. "Toko Hadiah") are never dropped.
 * - Android 16 auto-group summaries (`isGroupSummary = true`) -> [NotTransactionReason.OTHER].
 * - Unseen Jago templates route safely to [ReviewReason.UNKNOWN_FORMAT] without guessing direction.
 */
class JagoTransactionParser : TransactionParser {
    override val sourceId: String = SOURCE_ID
    override val version: Int = 4

    override fun supports(event: NotificationEvent): Boolean = event.packageName == SOURCE_ID

    override suspend fun parse(event: NotificationEvent): ParseResult {
        if (event.isGroupSummary) {
            return ParseResult.NotTransaction(NotTransactionReason.OTHER)
        }
        SensitiveContentGuard.inspectPreconditions(event)?.let { return it }
        SensitiveContentGuard.inspectFailedAttempt(event)?.let { return it }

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
            return resolveOutOfPocketMove(
                rawAmount = match.groupValues[1],
                rawSource = match.groupValues[2],
            )
        }

        // Indonesian Bank Jago transaction templates
        idIncomingTransferRegex.find(cleanBody)?.let { match ->
            val counterparty = match.groupValues[1].trim()
            return parseTransferMatch(
                rawAmount = match.groupValues[2],
                counterparty = counterparty,
                direction = Direction.INFLOW,
                description = "Transfer from $counterparty",
            )
        }

        idReceivedFromRegex.find(cleanBody)?.let { match ->
            val sender = match.groupValues[2].trim()
            return parseTransferMatch(
                rawAmount = match.groupValues[1],
                counterparty = sender,
                direction = Direction.INFLOW,
                description = "Received from $sender",
            )
        }

        idOutgoingTransferRegex.find(cleanBody)?.let { match ->
            val counterparty = match.groupValues[2].trim()
            return parseTransferMatch(
                rawAmount = match.groupValues[1],
                counterparty = counterparty,
                direction = Direction.OUTFLOW,
                description = "Transfer to $counterparty",
            )
        }

        idOutgoingPaymentRegex.find(cleanBody)?.let { match ->
            val merchant = match.groupValues[2].trim()
            return parseTransferMatch(
                rawAmount = match.groupValues[1],
                counterparty = merchant,
                direction = Direction.OUTFLOW,
                type = TransactionType.PURCHASE,
                description = "Paid to $merchant",
            )
        }

        idTopUpRegex.find(cleanBody)?.let { match ->
            val target = match.groupValues[2].trim()
            return parseTransferMatch(
                rawAmount = match.groupValues[1],
                counterparty = target,
                direction = Direction.OUTFLOW,
                type = TransactionType.TRANSFER,
                description = "Top up to $target",
            )
        }

        idPaidWithPocketRegex.find(cleanBody)?.let { match ->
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

        idPocketMoveRegex.find(cleanBody)?.let { match ->
            return resolvePocketToPocketMove(
                rawAmount = match.groupValues[1],
                rawSource = match.groupValues[2],
                rawDest = match.groupValues[3],
            )
        }

        idOutOfPocketRegex.find(cleanBody)?.let { match ->
            return resolveOutOfPocketMove(
                rawAmount = match.groupValues[1],
                rawSource = match.groupValues[2],
            )
        }

        SensitiveContentGuard.inspectPromoNotice(event)?.let { return it }

        val combinedTitleAndBody = listOfNotNull(
            event.title?.replace(multiSpaceRegex, " ")?.trim()?.takeIf { it.isNotBlank() },
            cleanBody.takeIf { it.isNotBlank() },
        ).joinToString(" ").trim()
        if (jagoPromoNoisePatterns.any { it.containsMatchIn(combinedTitleAndBody) }) {
            return ParseResult.NotTransaction(NotTransactionReason.PROMOTION)
        }

        val amountToken = anyCurrencyAmountRegex.find(cleanBody)?.groupValues?.get(1)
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

    private fun resolveOutOfPocketMove(
        rawAmount: String,
        rawSource: String,
    ): ParseResult {
        val sourcePocket = normalizePocketName(rawSource)
        val (direction, counterparty, description) = if (isMainPocket(sourcePocket)) {
            Triple(Direction.OUTFLOW, "Jago Pocket", "Moved out of $MAIN_POCKET_HINT")
        } else {
            Triple(Direction.INFLOW, sourcePocket, "Moved from $sourcePocket to $MAIN_POCKET_HINT")
        }
        return parseTransferMatch(
            rawAmount = rawAmount,
            counterparty = counterparty,
            direction = direction,
            description = description,
            accountHint = MAIN_POCKET_HINT,
        )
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
        if (normalized.endsWith(" kamu", ignoreCase = true)) {
            normalized = normalized.dropLast(5).trim()
        } else if (normalized.endsWith(" Anda", ignoreCase = true)) {
            normalized = normalized.dropLast(5).trim()
        }
        if (isMainPocket(normalized)) {
            return MAIN_POCKET_HINT
        }
        if (normalized.endsWith(" Pocket", ignoreCase = true)) {
            normalized = normalized.dropLast(7).trim()
        }
        if (isMainPocket(normalized)) {
            return MAIN_POCKET_HINT
        }
        if (normalized.startsWith("Kantong ", ignoreCase = true)) {
            val withoutPrefix = normalized.substring(8).trim()
            if (withoutPrefix.isNotEmpty()) {
                normalized = withoutPrefix
            }
        }
        return if (isMainPocket(normalized)) MAIN_POCKET_HINT else normalized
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
            """\s*(?:Click\s+here\s+to\s+see\s+how\s+to\s+add\s+money\s+to\s+Jago\.?|Klik\s+di\s+sini\s+untuk\s+melihat\s+cara\s+tambah\s+uang\s+ke\s+Jago\.?)""",
            RegexOption.IGNORE_CASE,
        )
        private val multiSpaceRegex = Regex("""\s+""")
        private val trailingTransactionSuffixRegex = Regex("""\s+(?:Transaction|Transaksi)$""", RegexOption.IGNORE_CASE)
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
        private val idIncomingTransferRegex = Regex(
            """^(.+?)\s+telah\s+mengirim(?:kan)?\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+ke(?:pada)?\s+(?:kamu|Anda)\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val idReceivedFromRegex = Regex(
            """^(?:Kamu|Anda)\s+(?:telah\s+)?menerima\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+dari\s+(.+?)\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val idOutgoingTransferRegex = Regex(
            """^(?:Kamu|Anda)\s+(?:telah\s+)?(?:men)?transfer\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+ke\s+(.+?)\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val idOutgoingPaymentRegex = Regex(
            """^(?:Kamu|Anda)\s+(?:telah\s+)?(?:mem)?bayar\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+ke\s+(.+?)\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val idTopUpRegex = Regex(
            """^(?:Kamu|Anda)\s+(?:telah\s+)?top[\s-]*up\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+ke\s+(.+?)\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val idPaidWithPocketRegex = Regex(
            """^(?:Kamu|Anda)\s+(?:telah\s+)?(?:mem)?bayar\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+(?:dengan|menggunakan|pakai)\s+(.+?)(?:\s+Transaksi|\s+Transaction)?\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val idPocketMoveRegex = Regex(
            """^(?:(?:Kamu|Anda)\s+(?:telah\s+)?memindahkan\s+)?((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+(?:telah\s+dipindahkan\s+)?dari\s+(.+?)\s+ke\s+(.+?)\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val idOutOfPocketRegex = Regex(
            """^(?:Kamu|Anda)\s+(?:telah\s+)?memindahkan\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+keluar\s+dari\s+(.+?)\.?$""",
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
            Regex("""\bcashback\b""", RegexOption.IGNORE_CASE),
            Regex("""\bbuy\s+gold\b""", RegexOption.IGNORE_CASE),
            Regex("""\btap\s+here\b""", RegexOption.IGNORE_CASE),
            Regex("""\btap\s+to\s+check\s+out\b""", RegexOption.IGNORE_CASE),
            Regex("""\bspecial\s+interest\b""", RegexOption.IGNORE_CASE),
            Regex("""\bno\s+quota\b""", RegexOption.IGNORE_CASE),
            Regex("""\bterm\s+deposit\b""", RegexOption.IGNORE_CASE),
            Regex("""\bdeposit\s+pocket\b""", RegexOption.IGNORE_CASE),
            Regex("""\binterest\s+rates?\b""", RegexOption.IGNORE_CASE),
            Regex("""\bp\.a\.""", RegexOption.IGNORE_CASE),
            Regex("""\btop\s+spender\b""", RegexOption.IGNORE_CASE),
            Regex("""\bwin\s+up\s+to\b""", RegexOption.IGNORE_CASE),
            Regex("""\bforex\s+investing\b""", RegexOption.IGNORE_CASE),
            Regex("""\bbeware\s+of\s+scams?\b""", RegexOption.IGNORE_CASE),
            Regex("""\binvestment\s+opportunities\b""", RegexOption.IGNORE_CASE),
            Regex("""\bdana\s+darurat\b""", RegexOption.IGNORE_CASE),
            Regex("""\bcek\s+penjelasan\b""", RegexOption.IGNORE_CASE),
        )
    }
}

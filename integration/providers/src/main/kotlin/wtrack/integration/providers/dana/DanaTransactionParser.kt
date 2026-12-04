package wtrack.integration.providers.dana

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
 * Production parser for DANA (`id.dana`), grounded in verified `iQOO Z10R` Android 16 M3a &
 * daily-driver captures (`docs/PROVIDERS.md`).
 *
 * Handled patterns (v3):
 * - Incoming transfer (ID/EN): `Rp2.000 telah diterima dari <SENDER> 💰` /
 *   `You've received Rp2.000 from <SENDER>.` -> `INFLOW` / `TRANSFER`
 * - Incoming top-up (ID): `Isi Saldo Rp50.000 berhasil.` / `Top up Rp50.000 dari <SRC> berhasil.` -> `INFLOW` / `TRANSFER`
 * - Outgoing transfer (ID): `Kirim uang Rp50.000 ke <RECIPIENT> berhasil.` /
 *   `Transfer Rp50.000 ke <RECIPIENT> berhasil.` -> `OUTFLOW` / `TRANSFER`
 * - Outgoing merchant payment (ID/EN): `Pembayaran Rp27.000 ke <MERCHANT> berhasil.` /
 *   `Payment of Rp27.000 to <MERCHANT> successful.` -> `OUTFLOW` / `PURCHASE`
 * - QRIS coin-claim pushes (`Transaksi QRIS-mu berhasil!`) & PLN electricity token purchases
 *   (`Yay! You bought electricity token...`) without Rp amount -> pre-filled `NeedsReview`
 *   (`OUTFLOW` / `PURCHASE`) so the user can enter the missing amount manually.
 * - High-volume quest/mission/reward/promo/feature pushes (including promos mentioning Rp prizes,
 *   DANA Cicil, Joy Games, Alipay+, SmartPay, and `VPushChannel_*` marketing pushes) ->
 *   [NotTransactionReason.PROMOTION], evaluated AFTER exact transaction patterns so real merchants
 *   containing promo words (e.g. "Toko Hadiah") are never dropped.
 * - Android 16 auto-group summaries (`isGroupSummary = true`) -> [NotTransactionReason.OTHER]
 * - Unseen transaction templates route safely to [ReviewReason.UNKNOWN_FORMAT].
 */
class DanaTransactionParser : TransactionParser {
    override val sourceId: String = SOURCE_ID
    override val version: Int = 3

    override fun supports(event: NotificationEvent): Boolean = event.packageName == SOURCE_ID

    override suspend fun parse(event: NotificationEvent): ParseResult {
        if (event.isGroupSummary) {
            return ParseResult.NotTransaction(NotTransactionReason.OTHER)
        }
        SensitiveContentGuard.inspectPreconditions(event)?.let { return it }
        SensitiveContentGuard.inspectFailedAttempt(event)?.let { return it }

        val rawBody = (event.bigText?.takeIf { it.isNotBlank() } ?: event.text).trim()
        val cleanBody = rawBody.replace(multiSpaceRegex, " ").trim()

        incomingTransferRegex.find(cleanBody)?.let { match ->
            val rawAmount = match.groupValues[1]
            val counterparty = trimTrailingNoise(match.groupValues[2])
            if (counterparty.isEmpty()) {
                return ParseResult.NeedsReview(
                    ReviewReason.UNKNOWN_FORMAT,
                    PartialTransaction(
                        currency = "IDR",
                        direction = Direction.INFLOW,
                        type = TransactionType.TRANSFER,
                        description = cleanBody,
                    ),
                )
            }
            return parseAmountMatch(
                rawAmount = rawAmount,
                counterparty = counterparty,
                direction = Direction.INFLOW,
                type = TransactionType.TRANSFER,
                description = "Diterima dari $counterparty",
            )
        }

        outgoingPaymentRegex.find(cleanBody)?.let { match ->
            val rawAmount = match.groupValues[1]
            val merchant = trimTrailingNoise(match.groupValues[2])
            if (merchant.isEmpty()) {
                return ParseResult.NeedsReview(
                    ReviewReason.UNKNOWN_FORMAT,
                    PartialTransaction(
                        currency = "IDR",
                        direction = Direction.OUTFLOW,
                        type = TransactionType.PURCHASE,
                        description = cleanBody,
                    ),
                )
            }
            return parseAmountMatch(
                rawAmount = rawAmount,
                counterparty = merchant,
                direction = Direction.OUTFLOW,
                type = TransactionType.PURCHASE,
                description = "Pembayaran ke $merchant",
            )
        }

        outgoingTransferRegex.find(cleanBody)?.let { match ->
            val rawAmount = match.groupValues[1]
            val recipient = trimTrailingNoise(match.groupValues[2])
            if (recipient.isNotEmpty()) {
                return parseAmountMatch(
                    rawAmount = rawAmount,
                    counterparty = recipient,
                    direction = Direction.OUTFLOW,
                    type = TransactionType.TRANSFER,
                    description = "Transfer ke $recipient",
                )
            }
        }

        incomingTopUpRegex.find(cleanBody)?.let { match ->
            val rawAmount = match.groupValues[1]
            val source = trimTrailingNoise(match.groupValues[2]).ifEmpty { "DANA Top Up" }
            return parseAmountMatch(
                rawAmount = rawAmount,
                counterparty = source,
                direction = Direction.INFLOW,
                type = TransactionType.TRANSFER,
                description = "Isi saldo dari $source",
            )
        }

        enIncomingTransferRegex.find(cleanBody)?.let { match ->
            val rawAmount = match.groupValues[1]
            val sender = trimTrailingNoise(match.groupValues[2])
            if (sender.isNotEmpty()) {
                return parseAmountMatch(
                    rawAmount = rawAmount,
                    counterparty = sender,
                    direction = Direction.INFLOW,
                    type = TransactionType.TRANSFER,
                    description = "Diterima dari $sender",
                )
            }
        }

        enOutgoingPaymentRegex.find(cleanBody)?.let { match ->
            val rawAmount = match.groupValues[1]
            val merchant = trimTrailingNoise(match.groupValues[2])
            if (merchant.isNotEmpty()) {
                return parseAmountMatch(
                    rawAmount = rawAmount,
                    counterparty = merchant,
                    direction = Direction.OUTFLOW,
                    type = TransactionType.PURCHASE,
                    description = "Pembayaran ke $merchant",
                )
            }
        }

        val amountToken = anyCurrencyAmountRegex.find(cleanBody)?.groupValues?.get(1)
        if (amountToken == null && qrisSuccessWithoutAmountRegex.containsMatchIn(cleanBody)) {
            return ParseResult.NeedsReview(
                reason = ReviewReason.UNKNOWN_FORMAT,
                partial = PartialTransaction(
                    amountMinor = null,
                    currency = "IDR",
                    direction = Direction.OUTFLOW,
                    type = TransactionType.PURCHASE,
                    description = "Pembayaran QRIS DANA",
                ),
            )
        }

        if (amountToken == null && electricityTokenWithoutAmountRegex.containsMatchIn(cleanBody)) {
            return ParseResult.NeedsReview(
                reason = ReviewReason.UNKNOWN_FORMAT,
                partial = PartialTransaction(
                    amountMinor = null,
                    currency = "IDR",
                    direction = Direction.OUTFLOW,
                    type = TransactionType.PURCHASE,
                    description = "Pembelian Token Listrik PLN",
                ),
            )
        }

        SensitiveContentGuard.inspectPromoNotice(event)?.let { return it }

        if (event.channelId?.startsWith(VPUSH_MARKETING_CHANNEL_PREFIX, ignoreCase = true) == true) {
            return ParseResult.NotTransaction(NotTransactionReason.PROMOTION)
        }

        val combinedTitleAndBody = listOfNotNull(
            event.title?.replace(multiSpaceRegex, " ")?.trim()?.takeIf { it.isNotBlank() },
            cleanBody.takeIf { it.isNotBlank() },
        ).joinToString(" ").trim()
        if (danaLoyaltyNoisePatterns.any { it.containsMatchIn(combinedTitleAndBody) }) {
            return ParseResult.NotTransaction(NotTransactionReason.PROMOTION)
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

    private fun parseAmountMatch(
        rawAmount: String,
        counterparty: String,
        direction: Direction,
        type: TransactionType,
        description: String,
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
                accountHint = null,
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
            ),
        )
    }

    private fun trimTrailingNoise(raw: String): String {
        var end = raw.length
        while (end > 0) {
            val cp = Character.codePointBefore(raw, end)
            val charCount = Character.charCount(cp)
            val type = Character.getType(cp)
            val isNoise = Character.isWhitespace(cp) ||
                cp == '.'.code ||
                cp == ','.code ||
                cp == '!'.code ||
                cp == '?'.code ||
                cp == 0xFE0F ||
                cp == 0xFE0E ||
                type == Character.OTHER_SYMBOL.toInt() ||
                type == Character.MODIFIER_SYMBOL.toInt() ||
                type == Character.FORMAT.toInt()
            if (!isNoise) break
            end -= charCount
        }
        return raw.substring(0, end).trim()
    }

    companion object {
        const val SOURCE_ID = "id.dana"
        private const val VPUSH_MARKETING_CHANNEL_PREFIX = "VPushChannel"

        private val multiSpaceRegex = Regex("""\s+""")
        private val incomingTransferRegex = Regex(
            """^((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+telah\s+diterima\s+dari\s+(.+)$""",
            RegexOption.IGNORE_CASE,
        )
        private val outgoingPaymentRegex = Regex(
            """^Pembayaran\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+ke\s+(.+?)\s+berhasil\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val outgoingTransferRegex = Regex(
            """^(?:(?:Kamu|Anda)\s+(?:telah\s+)?)?(?:Kirim\s+uang|Transfer)\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+ke\s+(.+?)\s+berhasil\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val incomingTopUpRegex = Regex(
            """^(?:Isi\s+saldo|Top[\s-]*up)\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)(?:\s+dari\s+(.+?))?\s+berhasil\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val enIncomingTransferRegex = Regex(
            """^You(?:'ve|’ve|\s+have)\s+received\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+from\s+(.+?)\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val enOutgoingPaymentRegex = Regex(
            """^Payment\s+of\s+((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)\s+to\s+(.+?)\s+(?:was\s+)?successful\.?$""",
            RegexOption.IGNORE_CASE,
        )
        private val qrisSuccessWithoutAmountRegex = Regex(
            """transaksi\s+qris(?:-mu)?\s+berhasil""",
            RegexOption.IGNORE_CASE,
        )
        private val electricityTokenWithoutAmountRegex = Regex(
            """(?:bought\s+electricity\s+token|beli\s+token\s+listrik.*berhasil)""",
            RegexOption.IGNORE_CASE,
        )
        private val anyCurrencyAmountRegex = Regex(
            """((?:Rp\.?|IDR)\s*[0-9]+(?:[.,][0-9]+)*)""",
            RegexOption.IGNORE_CASE,
        )
        private val danaLoyaltyNoisePatterns = listOf(
            Regex("""\bquest\b""", RegexOption.IGNORE_CASE),
            Regex("""selesaikan\s+(?:quest|misi)""", RegexOption.IGNORE_CASE),
            Regex("""misi\s+selesai""", RegexOption.IGNORE_CASE),
            Regex("""klaim\s+hadiah""", RegexOption.IGNORE_CASE),
            Regex("""\bhadiahmu\b""", RegexOption.IGNORE_CASE),
            Regex("""\bpoin\s+dana\b""", RegexOption.IGNORE_CASE),
            Regex("""\bdana\s+points?\b""", RegexOption.IGNORE_CASE),
            Regex("""\ba\+?\s*rewards?\b""", RegexOption.IGNORE_CASE),
            Regex("""\bmenangin\b""", RegexOption.IGNORE_CASE),
            Regex("""\bcheck[\s-]*in\s*(?:&|dan)\s*klaim\b""", RegexOption.IGNORE_CASE),
            Regex("""\bdana\s+cicil\b""", RegexOption.IGNORE_CASE),
            Regex("""\bklaim\s+\d+\s+coin\b""", RegexOption.IGNORE_CASE),
            Regex("""\bbaru\s+di\s+dana\b""", RegexOption.IGNORE_CASE),
            Regex("""\bjoy\s+games\b""", RegexOption.IGNORE_CASE),
            Regex("""\bbonus\s+beans\b""", RegexOption.IGNORE_CASE),
            Regex("""\bkoleksi\s+semua\s+skin""", RegexOption.IGNORE_CASE),
            Regex("""\bklaim\s+gratis\b""", RegexOption.IGNORE_CASE),
            Regex("""\bajak\s+teman\b""", RegexOption.IGNORE_CASE),
            Regex("""\bmenang\s+bersama\b""", RegexOption.IGNORE_CASE),
            Regex("""\balipay\+""", RegexOption.IGNORE_CASE),
            Regex("""\btambah\s+daya\s+listrik\b""", RegexOption.IGNORE_CASE),
            Regex("""\bbayar\s+pakai\s+dana\s+yuk\b""", RegexOption.IGNORE_CASE),
            Regex("""\byuk,?\s+pelajari\s+cara\b""", RegexOption.IGNORE_CASE),
        )
    }
}

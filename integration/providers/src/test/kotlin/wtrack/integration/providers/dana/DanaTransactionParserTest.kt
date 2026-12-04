package wtrack.integration.providers.dana

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test
import wtrack.integration.Direction
import wtrack.integration.NotTransactionReason
import wtrack.integration.NotificationEvent
import wtrack.integration.ParseResult
import wtrack.integration.ParsedTransaction
import wtrack.integration.PartialTransaction
import wtrack.integration.ReviewReason
import wtrack.integration.TransactionType
import wtrack.integration.providers.loadAnonymizedFixtureSamples

class DanaTransactionParserTest {

    private val parser = DanaTransactionParser()

    @Test
    fun parsesCapturedAnonymizedDanaM3aSamplesFixture() = runTest {
        val fixtureEvents = loadAnonymizedFixtureSamples("/fixtures/dana/dana_m3a_samples.json")
        assertThat(fixtureEvents).hasSize(7)

        // Samples 0, 1, 4, 5, 6 are quest/mission pushes on the same channel -> PROMOTION
        listOf(0, 1, 4, 5, 6).forEach { idx ->
            assertThat(parser.parse(fixtureEvents[idx]))
                .isEqualTo(ParseResult.NotTransaction(NotTransactionReason.PROMOTION))
        }

        // Sample 2 is Android 16 auto-group summary -> OTHER
        assertThat(parser.parse(fixtureEvents[2]))
            .isEqualTo(ParseResult.NotTransaction(NotTransactionReason.OTHER))

        // Sample 3 is incoming transfer with trailing emoji stripped cleanly
        assertThat(parser.parse(fixtureEvents[3])).isEqualTo(
            ParseResult.Success(
                ParsedTransaction(
                    amountMinor = 200_000L,
                    currency = "IDR",
                    direction = Direction.INFLOW,
                    type = TransactionType.TRANSFER,
                    occurredAtEpochMillis = null,
                    merchantRaw = "ALEX PRATAMA",
                    description = "Diterima dari ALEX PRATAMA",
                    accountHint = null,
                    providerReference = null,
                    reportedBalanceMinor = null,
                ),
            ),
        )
    }

    @Test
    fun parsesLargeIndonesianAmountAndStripsTrailingSymbols() = runTest {
        val result = parser.parse(
            danaEvent(text = "Rp1.250.000,50 telah diterima dari BUDI SANTOSO! 🎉💰"),
        ) as ParseResult.Success
        assertThat(result.transaction.amountMinor).isEqualTo(125_000_050L)
        assertThat(result.transaction.direction).isEqualTo(Direction.INFLOW)
        assertThat(result.transaction.type).isEqualTo(TransactionType.TRANSFER)
        assertThat(result.transaction.merchantRaw).isEqualTo("BUDI SANTOSO")
    }

    @Test
    fun blocksSecurityNoticesPromosFailedAttemptsAndRedactedNotificationsSafely() = runTest {
        assertThat(
            parser.parse(danaEvent(title = "OTP", text = "Kode OTP Anda 482910. Jangan berikan kode ini.")),
        ).isEqualTo(ParseResult.NotTransaction(NotTransactionReason.SECURITY_NOTICE))

        assertThat(
            parser.parse(danaEvent(text = "Pembayaran Rp50.000 gagal karena saldo tidak cukup.")),
        ).isEqualTo(ParseResult.NotTransaction(NotTransactionReason.FAILED_ATTEMPT))

        assertThat(
            parser.parse(danaEvent(text = "Promo voucher cashback hingga Rp25.000 hari ini!")),
        ).isEqualTo(ParseResult.NotTransaction(NotTransactionReason.PROMOTION))

        assertThat(
            parser.parse(danaEvent(title = null, text = "", isContentRedacted = true)),
        ).isEqualTo(ParseResult.NeedsReview(ReviewReason.UNKNOWN_FORMAT, null))
    }

    @Test
    fun routesUnseenOutgoingFormatToNeedsReviewWithAmountOnlyNeverGuessingDirection() = runTest {
        val unseen = parser.parse(
            danaEvent(text = "Pembayaran Rp25.000 di Kopi Kenangan berhasil"),
        )
        assertThat(unseen).isEqualTo(
            ParseResult.NeedsReview(
                reason = ReviewReason.UNKNOWN_FORMAT,
                partial = PartialTransaction(
                    amountMinor = 2_500_000L,
                    currency = "IDR",
                    direction = null,
                    type = null,
                    description = "Pembayaran Rp25.000 di Kopi Kenangan berhasil",
                ),
            ),
        )
    }

    @Test
    fun parsesOutgoingMerchantPaymentToPurchase() = runTest {
        val result = parser.parse(
            danaEvent(text = "Pembayaran Rp27.000 ke INDOMARET berhasil."),
        )
        assertThat(result).isEqualTo(
            ParseResult.Success(
                ParsedTransaction(
                    amountMinor = 2_700_000L,
                    currency = "IDR",
                    direction = Direction.OUTFLOW,
                    type = TransactionType.PURCHASE,
                    occurredAtEpochMillis = null,
                    merchantRaw = "INDOMARET",
                    description = "Pembayaran ke INDOMARET",
                    accountHint = null,
                    providerReference = null,
                    reportedBalanceMinor = null,
                ),
            ),
        )
    }

    @Test
    fun routesQrisCoinClaimWithoutAmountToPrefilledNeedsReview() = runTest {
        val result = parser.parse(
            danaEvent(
                title = "🚨 Klaim 20 Coin gratis kamu SEKARANG!",
                text = "Transaksi QRIS-mu berhasil! Token kontribusimu sudah siap, klik di sini untuk klaim sebelum hangus! 🌊💙",
            ),
        )
        assertThat(result).isEqualTo(
            ParseResult.NeedsReview(
                reason = ReviewReason.UNKNOWN_FORMAT,
                partial = PartialTransaction(
                    amountMinor = null,
                    currency = "IDR",
                    direction = Direction.OUTFLOW,
                    type = TransactionType.PURCHASE,
                    description = "Pembayaran QRIS DANA",
                ),
            ),
        )
    }

    @Test
    fun blocksDanaPromosWithAmountsAndDanaCicilAsPromotion() = runTest {
        assertThat(
            parser.parse(danaEvent(text = "KONG🀄 Main Mahjong & menangin Saldo DANA Rp100Rb tiap hari yuk!")),
        ).isEqualTo(ParseResult.NotTransaction(NotTransactionReason.PROMOTION))

        assertThat(
            parser.parse(danaEvent(text = "Wih, kamu dapet Saldo DANA Rp400. Yuk, check in & klaim di A+ Rewards💰")),
        ).isEqualTo(ParseResult.NotTransaction(NotTransactionReason.PROMOTION))

        assertThat(
            parser.parse(danaEvent(text = "Saatnya nikmati kemudahan bertransaksi tanpa biaya tambahan. Pakai DANA CICIL👆")),
        ).isEqualTo(ParseResult.NotTransaction(NotTransactionReason.PROMOTION))
    }

    @Test
    fun routesElectricityTokenWithoutAmountToPrefilledNeedsReview() = runTest {
        val result = parser.parse(
            danaEvent(
                title = "DANA",
                text = "Yay! You bought electricity token. The number's 123456789012.",
            ),
        )
        assertThat(result).isEqualTo(
            ParseResult.NeedsReview(
                reason = ReviewReason.UNKNOWN_FORMAT,
                partial = PartialTransaction(
                    amountMinor = null,
                    currency = "IDR",
                    direction = Direction.OUTFLOW,
                    type = TransactionType.PURCHASE,
                    description = "Pembelian Token Listrik PLN",
                ),
            ),
        )
    }

    @Test
    fun blocksRealCapturedDanaMarketingPromosAndVpushChannel() = runTest {
        val fcmPromos = listOf(
            "DANA" to "Baru di DANA: Fitur Komunitas, bisa atur acara sampai iuran anggotamu!",
            "DANA" to "Cuma weekend! BONUS Beans 2x di Joy Games siap ditukar jadi Saldo DANA😍",
            "DANA" to "Koleksi semua skinnya & dapetin kesempatan tiket Pokémon Run GRATIS!",
            "DANA" to "Elektronikmu nambah lagi? Tambah daya listrik & bayar pakai DANA yuk💡",
            "DANA" to "Yuk, pelajari cara SmartPay buat pembayaran kamu mudah dan cepat ✅",
            "DANA" to "Jangan sampai kelewatan Skin Snorlax💤 Yuk, klaim gratis sekarang!",
            "Gunakan DANA lewat Alipay+" to "Ajak Teman, Bayar, dan Menang Bersama!",
        )
        fcmPromos.forEach { (title, text) ->
            assertThat(parser.parse(danaEvent(title = title, text = text)))
                .isEqualTo(ParseResult.NotTransaction(NotTransactionReason.PROMOTION))
        }

        // VPushChannel_* marketing push without matching transaction format -> PROMOTION
        assertThat(
            parser.parse(
                danaEvent(
                    title = "Info Spesial",
                    text = "Cek fitur terbaru sekarang!",
                    channelId = "VPushChannel_0",
                ),
            ),
        ).isEqualTo(ParseResult.NotTransaction(NotTransactionReason.PROMOTION))
    }

    @Test
    fun parsesAdditionalIdEnTransactionsAndProtectsPromoNamedMerchants() = runTest {
        val promoNamedMerchant = parser.parse(
            danaEvent(text = "Pembayaran Rp27.000 ke TOKO VOUCHER HADIAH berhasil."),
        ) as ParseResult.Success
        assertThat(promoNamedMerchant.transaction.amountMinor).isEqualTo(2_700_000L)
        assertThat(promoNamedMerchant.transaction.direction).isEqualTo(Direction.OUTFLOW)
        assertThat(promoNamedMerchant.transaction.type).isEqualTo(TransactionType.PURCHASE)
        assertThat(promoNamedMerchant.transaction.merchantRaw).isEqualTo("TOKO VOUCHER HADIAH")

        val sendMoney = parser.parse(
            danaEvent(text = "Kirim uang Rp50.000 ke BUDI SANTOSO berhasil."),
        ) as ParseResult.Success
        assertThat(sendMoney.transaction.amountMinor).isEqualTo(5_000_000L)
        assertThat(sendMoney.transaction.direction).isEqualTo(Direction.OUTFLOW)
        assertThat(sendMoney.transaction.type).isEqualTo(TransactionType.TRANSFER)
        assertThat(sendMoney.transaction.merchantRaw).isEqualTo("BUDI SANTOSO")

        val topUp = parser.parse(
            danaEvent(text = "Isi saldo Rp100.000 dari Bank Jago berhasil."),
        ) as ParseResult.Success
        assertThat(topUp.transaction.amountMinor).isEqualTo(10_000_000L)
        assertThat(topUp.transaction.direction).isEqualTo(Direction.INFLOW)
        assertThat(topUp.transaction.type).isEqualTo(TransactionType.TRANSFER)
        assertThat(topUp.transaction.merchantRaw).isEqualTo("Bank Jago")

        val enPayment = parser.parse(
            danaEvent(text = "Payment of Rp15.000 to Coffee Shop successful."),
        ) as ParseResult.Success
        assertThat(enPayment.transaction.amountMinor).isEqualTo(1_500_000L)
        assertThat(enPayment.transaction.direction).isEqualTo(Direction.OUTFLOW)
        assertThat(enPayment.transaction.type).isEqualTo(TransactionType.PURCHASE)
        assertThat(enPayment.transaction.merchantRaw).isEqualTo("Coffee Shop")
    }

    @Test
    fun parserVersionIsThree() {
        assertThat(parser.version).isEqualTo(3)
    }

    @Test
    fun supportsOnlyDanaPackage() {
        assertThat(parser.supports(danaEvent(text = "anything"))).isTrue()
        assertThat(parser.supports(danaEvent(packageName = "com.jago.digitalBanking", text = "anything"))).isFalse()
        assertThat(parser.supports(danaEvent(packageName = "com.bca.mybca.omni.android", text = "anything"))).isFalse()
    }

    private fun danaEvent(
        packageName: String = DanaTransactionParser.SOURCE_ID,
        title: String? = "DANA",
        text: String,
        channelId: String = "fcm_default_channel_sound_2131951648",
        isGroupSummary: Boolean = false,
        isContentRedacted: Boolean = false,
    ): NotificationEvent = NotificationEvent(
        sourceId = packageName,
        packageName = packageName,
        title = title,
        text = text,
        bigText = text.takeIf { it.isNotBlank() },
        subText = null,
        channelId = channelId,
        isGroupSummary = isGroupSummary,
        isContentRedacted = isContentRedacted,
        postedAtEpochMillis = 1_795_266_394_676L,
        notificationKey = "k",
        notificationId = 21006,
        notificationTag = null,
        sourceEventReference = null,
    )
}

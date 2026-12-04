package wtrack.app.data.backup

import com.google.common.truth.Truth.assertThat
import java.time.Instant
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import wtrack.app.data.ingestion.IngestionTestHarness
import wtrack.app.data.local.entity.AccountEntity
import wtrack.app.data.local.entity.AccountSourceEntity
import wtrack.app.data.local.entity.NotificationEventEntity
import wtrack.app.data.local.entity.TransactionEntity
import wtrack.app.data.local.entity.TransactionSourceEntity
import wtrack.app.data.local.mapper.LocalJson
import wtrack.app.domain.model.NotificationEventStatus
import wtrack.app.domain.model.TransactionStatus
import wtrack.integration.Direction
import wtrack.integration.PartialTransaction
import wtrack.integration.TransactionType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StatementImportServiceTest {

    private lateinit var harness: IngestionTestHarness
    private lateinit var importService: StatementImportService

    @Before
    fun setUp() {
        harness = IngestionTestHarness()
        importService = StatementImportService(
            holder = harness.holder,
            clock = harness.clock,
        )
    }

    @After
    fun tearDown() {
        harness.tearDown()
    }

    @Test
    fun importsBankCsvIdempotentlyDeduplicatesExistingTxAndReconcilesMissingAmountReview() = runTest {
        val db = harness.db()
        val now = harness.clock.nowEpochMillis()
        val accountId = db.accountDao().insert(
            AccountEntity(
                name = "DANA",
                provider = "DANA",
                accountType = "EWALLET",
                currency = "IDR",
                initialBalanceMinor = null,
                initialBalanceAt = null,
                lastReconciledAt = null,
                isActive = true,
                createdAt = now,
                updatedAt = now,
            ),
        )
        db.transactionSourceDao().upsert(
            TransactionSourceEntity(
                id = "id.dana",
                packageName = "id.dana",
                displayName = "DANA",
                isAllowlisted = true,
                parserVersion = 3,
                sampleCollectionUntil = null,
                createdAt = now,
                updatedAt = now,
            ),
        )
        db.accountSourceDao().insert(
            AccountSourceEntity(
                accountId = accountId,
                sourceId = "id.dana",
                accountHint = null,
                createdAt = now,
            ),
        )

        // 1. Existing confirmed tx from notification (Rp27.000 at 2026-11-27T07:30:00Z = 14:30 WIB)
        val existingTime = Instant.parse("2026-11-27T07:30:00Z").toEpochMilli()
        db.transactionDao().insert(
            TransactionEntity(
                accountId = accountId,
                sourceId = "id.dana",
                eventId = null,
                amountMinor = 2_700_000L,
                currency = "IDR",
                direction = Direction.OUTFLOW.name,
                transactionType = "PURCHASE",
                merchantId = null,
                description = "Pembayaran ke INDOMARET",
                note = null,
                occurredAt = existingTime,
                categoryId = null,
                categorySource = null,
                appliedRuleId = null,
                status = TransactionStatus.CONFIRMED.name,
                fingerprint = "fp-existing",
                parserVersion = 3,
                originalJson = null,
                providerReference = null,
                relatedTransactionId = null,
                reportedBalanceMinor = null,
                createdAt = now,
                updatedAt = now,
            ),
        )

        // 2. Pending NeedsReview event missing amount (DANA QRIS coin-claim at 2026-11-28T05:02:00Z = 12:02 WIB)
        val reviewTime = Instant.parse("2026-11-28T05:02:00Z").toEpochMilli()
        val reviewEventId = db.notificationEventDao().insertIgnore(
            NotificationEventEntity(
                sourceId = "id.dana",
                packageName = "id.dana",
                stableEventKey = "stable-qris-1",
                notificationKey = "k-qris-1",
                notificationId = 101,
                notificationTag = null,
                postedAt = reviewTime,
                payloadJson = null,
                purgeAfter = null,
                processingStatus = NotificationEventStatus.NEEDS_REVIEW.name,
                attemptCount = 1,
                failureReason = "UNKNOWN_FORMAT",
                reviewDraftJson = LocalJson.encodePartialDraft(
                    PartialTransaction(
                        amountMinor = null,
                        currency = "IDR",
                        direction = Direction.OUTFLOW,
                        type = TransactionType.PURCHASE,
                        occurredAtEpochMillis = reviewTime,
                        merchantRaw = null,
                        description = "Pembayaran QRIS DANA",
                        accountHint = null,
                        providerReference = null,
                        reportedBalanceMinor = null,
                    ),
                ),
                receivedAt = reviewTime,
                processedAt = null,
                updatedAt = reviewTime,
            ),
        )

        val csv = """
            Tanggal;Keterangan;Debit;Kredit;Referensi
            27/11/2026 14:30;QRIS INDOMARET;Rp27.000;;REF-DUP
            28/11/2026 12:00;QRIS Warung Kopi;Rp18.000;;REF-QRIS
            28/11/2026 16:00;Isi Saldo Bank Jago;;Rp100.000;REF-TOPUP
        """.trimIndent()

        // First import pass: 1 duplicate skipped, 2 new rows (1 reconciles the missing-amount QRIS review!)
        val preview = importService.previewImport(accountId, "dana.csv", csv)
        assertThat(preview.duplicateCount).isEqualTo(1)
        assertThat(preview.newCandidates).hasSize(2)
        assertThat(preview.reconciledReviewCount).isEqualTo(1)

        val commit = importService.commitImport(preview)
        assertThat(commit.importedCount).isEqualTo(2)
        assertThat(commit.reconciledReviewCount).isEqualTo(1)

        // Pending NeedsReview event must now be PROCESSED and linked to the imported transaction
        val updatedReview = db.notificationEventDao().getById(reviewEventId)
        assertThat(updatedReview?.processingStatus).isEqualTo(NotificationEventStatus.PROCESSED.name)
        val linkedTx = db.transactionDao().findByEventId(reviewEventId)
        assertThat(linkedTx?.amountMinor).isEqualTo(1_800_000L)

        // Second import of the EXACT same CSV must be 100% idempotent (0 new rows, 3 duplicates skipped)
        val secondPreview = importService.previewImport(accountId, "dana.csv", csv)
        assertThat(secondPreview.newCandidates).isEmpty()
        assertThat(secondPreview.duplicateCount).isEqualTo(3)
    }
}

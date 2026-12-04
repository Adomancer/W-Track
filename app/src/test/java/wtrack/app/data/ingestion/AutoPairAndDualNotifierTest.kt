package wtrack.app.data.ingestion

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import wtrack.app.data.local.entity.AccountEntity
import wtrack.app.data.local.entity.TransactionEntity
import wtrack.app.data.local.entity.TransactionSourceEntity
import wtrack.app.domain.model.DomainTransactionType
import wtrack.app.domain.model.TransactionStatus
import wtrack.app.domain.model.TransferOrigin
import wtrack.app.domain.model.TransferStatus
import wtrack.integration.Direction

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutoPairAndDualNotifierTest {

    private lateinit var harness: IngestionTestHarness
    private val autoPairer = InternalTransferAutoPairer()
    private val deduplicationEngine = DeduplicationEngine()

    @Before
    fun setUp() {
        harness = IngestionTestHarness()
    }

    @After
    fun tearDown() {
        harness.tearDown()
    }

    @Test
    fun autoPairsOppositeDirectionTransfersAcrossDifferentAccountsWithinFiveMinutes() = runTest {
        val db = harness.db()
        val now = harness.clock.nowEpochMillis()
        val jagoId = db.accountDao().insert(
            AccountEntity(
                name = "Bank Jago",
                provider = "Bank Jago",
                accountType = "BANK",
                currency = "IDR",
                initialBalanceMinor = null,
                initialBalanceAt = null,
                lastReconciledAt = null,
                isActive = true,
                createdAt = now,
                updatedAt = now,
            ),
        )
        val danaId = db.accountDao().insert(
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

        val outgoingEntity = TransactionEntity(
            accountId = jagoId,
            sourceId = null,
            eventId = null,
            amountMinor = 5_000_000L,
            currency = "IDR",
            direction = Direction.OUTFLOW.name,
            transactionType = DomainTransactionType.TRANSFER.name,
            merchantId = null,
            description = "Top up to DANA",
            note = null,
            occurredAt = now,
            categoryId = null,
            categorySource = null,
            appliedRuleId = null,
            status = TransactionStatus.CONFIRMED.name,
            fingerprint = "fp-out",
            parserVersion = 4,
            originalJson = null,
            providerReference = null,
            relatedTransactionId = null,
            reportedBalanceMinor = null,
            createdAt = now,
            updatedAt = now,
        )
        val outId = db.transactionDao().insert(outgoingEntity)
        assertThat(autoPairer.tryAutoPair(db, outgoingEntity.copy(id = outId), now)).isNull()

        val incomingEntity = outgoingEntity.copy(
            id = 0L,
            accountId = danaId,
            direction = Direction.INFLOW.name,
            description = "Diterima dari Bank Jago",
            occurredAt = now + 60_000L,
            fingerprint = "fp-in",
        )
        val inId = db.transactionDao().insert(incomingEntity)
        val matchId = autoPairer.tryAutoPair(db, incomingEntity.copy(id = inId), now + 60_000L)

        assertThat(matchId).isNotNull()
        val match = db.transferMatchDao().getAllOnce().single()
        assertThat(match.outgoingTransactionId).isEqualTo(outId)
        assertThat(match.incomingTransactionId).isEqualTo(inId)
        assertThat(match.origin).isEqualTo(TransferOrigin.AUTO.name)
        assertThat(match.status).isEqualTo(TransferStatus.CONFIRMED.name)
        assertThat(match.feeMinor).isEqualTo(0L)
    }

    @Test
    fun detectsCrossSourceDualNotifierForSameMerchantPurchaseWithoutFalsePositives() = runTest {
        val db = harness.db()
        val now = harness.clock.nowEpochMillis()
        val jagoId = db.accountDao().insert(
            AccountEntity(
                name = "Bank Jago",
                provider = "Bank Jago",
                accountType = "BANK",
                currency = "IDR",
                initialBalanceMinor = null,
                initialBalanceAt = null,
                lastReconciledAt = null,
                isActive = true,
                createdAt = now,
                updatedAt = now,
            ),
        )
        val danaId = db.accountDao().insert(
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
            TransactionSourceEntity("com.jago.digitalBanking", "com.jago.digitalBanking", "Jago", true, 4, null, now, now),
        )
        db.transactionSourceDao().upsert(
            TransactionSourceEntity("id.dana", "id.dana", "DANA", true, 3, null, now, now),
        )

        val jagoTxId = db.transactionDao().insert(
            TransactionEntity(
                accountId = jagoId,
                sourceId = "com.jago.digitalBanking",
                eventId = null,
                amountMinor = 2_700_000L,
                currency = "IDR",
                direction = Direction.OUTFLOW.name,
                transactionType = DomainTransactionType.PURCHASE.name,
                merchantId = null,
                description = "Paid to INDOMARET",
                note = null,
                occurredAt = now,
                categoryId = null,
                categorySource = null,
                appliedRuleId = null,
                status = TransactionStatus.CONFIRMED.name,
                fingerprint = "fp-jago-indomaret",
                parserVersion = 4,
                originalJson = null,
                providerReference = null,
                relatedTransactionId = null,
                reportedBalanceMinor = null,
                createdAt = now,
                updatedAt = now,
            ),
        )

        // Same merchant + amount + OUTFLOW PURCHASE from DANA 15s later -> CROSS_SOURCE_DUAL_NOTIFIER
        val (dualMatch, _) = deduplicationEngine.findDuplicate(
            db = db,
            sourceId = "id.dana",
            eventId = 999L,
            accountId = danaId,
            amountMinor = 2_700_000L,
            currency = "IDR",
            direction = Direction.OUTFLOW,
            occurredAtEpochMillis = now + 15_000L,
            merchantKeyOrDesc = "INDOMARET",
            providerReference = null,
            notificationKeyOrId = "dana-notif-1",
            transactionType = DomainTransactionType.PURCHASE,
        )
        assertThat(dualMatch?.existingTransactionId).isEqualTo(jagoTxId)
        assertThat(dualMatch?.tier).isEqualTo(DuplicateMatchTier.CROSS_SOURCE_DUAL_NOTIFIER)

        // Different merchant (ALFAMART) at same amount 15s later -> NOT a duplicate
        val (nonDup, _) = deduplicationEngine.findDuplicate(
            db = db,
            sourceId = "id.dana",
            eventId = 1000L,
            accountId = danaId,
            amountMinor = 2_700_000L,
            currency = "IDR",
            direction = Direction.OUTFLOW,
            occurredAtEpochMillis = now + 15_000L,
            merchantKeyOrDesc = "ALFAMART",
            providerReference = null,
            notificationKeyOrId = "dana-notif-2",
            transactionType = DomainTransactionType.PURCHASE,
        )
        assertThat(nonDup).isNull()
    }
}

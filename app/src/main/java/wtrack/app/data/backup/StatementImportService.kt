package wtrack.app.data.backup

import androidx.room.withTransaction
import kotlin.math.abs
import wtrack.app.data.crypto.WtrackDatabaseHolder
import wtrack.app.data.local.WtrackDatabase
import wtrack.app.data.local.entity.MerchantEntity
import wtrack.app.data.local.entity.TransactionEntity
import wtrack.app.data.local.mapper.LocalJson
import wtrack.app.data.local.mapper.toDomain
import wtrack.app.domain.exception.ValidationException
import wtrack.app.domain.model.CategorySource
import wtrack.app.domain.model.DomainTransactionType
import wtrack.app.domain.model.NotificationEventStatus
import wtrack.app.domain.model.TransactionStatus
import wtrack.app.domain.time.Clock
import wtrack.app.domain.usecase.CategoryRuleMatcher
import wtrack.app.domain.usecase.IdentityHashGenerator
import wtrack.app.domain.usecase.MerchantKeyNormalizer
import wtrack.integration.Direction
import wtrack.integration.StatementTransactionRow
import wtrack.integration.TransactionType
import wtrack.integration.providers.statement.StatementImporters

data class StatementImportCandidate(
    val row: StatementTransactionRow,
    val reconciledReviewEventId: Long? = null,
)

data class StatementImportPreview(
    val accountId: Long,
    val accountName: String,
    val fileName: String?,
    val providerLabel: String,
    val newCandidates: List<StatementImportCandidate>,
    val duplicateCount: Int,
    val skippedRowCount: Int,
    val reconciledReviewCount: Int,
    val warnings: List<String> = emptyList(),
)

data class StatementImportCommitResult(
    val importedCount: Int,
    val reconciledReviewCount: Int,
    val duplicateCount: Int,
)

/**
 * Modular statement import & reconciliation engine (Phase 3):
 * 1. Auto-detects statement format via [StatementImporters.parseAuto].
 * 2. Deduplicates against existing confirmed transactions in the target account (reference or
 *    amount + direction + currency within a bounded 24h window).
 * 3. Reconciles pending `NEEDS_REVIEW` notification items missing an amount (e.g., DANA QRIS /
 *    PLN electricity token) when a matching imported row falls within +/- 15 minutes.
 * 4. Commits new transactions and review resolutions atomically inside SQLCipher.
 */
class StatementImportService(
    private val holder: WtrackDatabaseHolder,
    private val clock: Clock,
    private val ruleMatcher: CategoryRuleMatcher = CategoryRuleMatcher(),
    private val transferAutoPairer: wtrack.app.data.ingestion.InternalTransferAutoPairer =
        wtrack.app.data.ingestion.InternalTransferAutoPairer(),
) {

    suspend fun previewImport(
        accountId: Long,
        fileName: String?,
        content: String,
    ): StatementImportPreview {
        val db = holder.requireDatabase()
        val account = db.accountDao().getById(accountId)
            ?: throw ValidationException("Target account not found.")

        val parseResult = StatementImporters.parseAuto(
            fileName = fileName,
            content = content,
            defaultCurrency = account.currency,
        ) ?: throw ValidationException("Unsupported CSV format. Ensure the file has Date and Amount/Debit/Credit headers.")

        val existingTxs = db.transactionDao().getAllOnce()
            .filter { it.accountId == accountId && it.status == TransactionStatus.CONFIRMED.name }
        val existingRefs = existingTxs
            .mapNotNull { tx ->
                tx.providerReference?.trim()?.takeIf { it.isNotEmpty() }?.let { ref ->
                    "${tx.direction}:${ref.lowercase()}"
                }
            }
            .toMutableSet()

        val linkedSourceIds = db.accountSourceDao().getAllOnce()
            .filter { it.accountId == accountId }
            .map { it.sourceId }
            .toSet()

        val pendingMissingAmountReviews = db.notificationEventDao().getAllOnce()
            .filter { event ->
                event.processingStatus == NotificationEventStatus.NEEDS_REVIEW.name &&
                    (linkedSourceIds.isEmpty() || event.sourceId in linkedSourceIds)
            }
            .mapNotNull { event ->
                val draft = LocalJson.decodePartialDraft(event.reviewDraftJson)
                if (draft != null && draft.amountMinor == null && draft.direction != null) {
                    event to draft
                } else {
                    null
                }
            }
            .toMutableList()

        val newCandidates = mutableListOf<StatementImportCandidate>()
        val acceptedInBatch = mutableListOf<StatementTransactionRow>()
        var duplicateCount = 0
        var reconciledCount = 0

        for (row in parseResult.rows) {
            val refKey = row.providerReference?.trim()?.takeIf { it.isNotEmpty() }?.let {
                "${row.direction.name}:${it.lowercase()}"
            }
            val isDuplicateExisting = (refKey != null && refKey in existingRefs) ||
                existingTxs.any { tx -> isLikelyDuplicate(tx, row) }
            val isDuplicateInBatch = acceptedInBatch.any { prev -> isLikelyDuplicateRow(prev, row) }

            if (isDuplicateExisting || isDuplicateInBatch) {
                duplicateCount++
                continue
            }

            // Try to match a pending NeedsReview notification missing an amount within +/- 15 minutes
            val matchedReviewIdx = pendingMissingAmountReviews.indexOfFirst { (ev, draft) ->
                draft.direction == row.direction &&
                    abs(ev.postedAt - row.occurredAtEpochMillis) <= REVIEW_RECONCILE_WINDOW_MILLIS
            }
            val matchedEventId = if (matchedReviewIdx >= 0) {
                val (ev, _) = pendingMissingAmountReviews.removeAt(matchedReviewIdx)
                reconciledCount++
                ev.id
            } else {
                null
            }

            if (refKey != null) existingRefs.add(refKey)
            acceptedInBatch.add(row)
            newCandidates += StatementImportCandidate(
                row = row,
                reconciledReviewEventId = matchedEventId,
            )
        }

        return StatementImportPreview(
            accountId = account.id,
            accountName = account.name,
            fileName = fileName,
            providerLabel = parseResult.providerLabel,
            newCandidates = newCandidates,
            duplicateCount = duplicateCount,
            skippedRowCount = parseResult.skippedRowCount,
            reconciledReviewCount = reconciledCount,
            warnings = parseResult.warnings,
        )
    }

    suspend fun commitImport(preview: StatementImportPreview): StatementImportCommitResult {
        if (preview.newCandidates.isEmpty()) {
            return StatementImportCommitResult(
                importedCount = 0,
                reconciledReviewCount = 0,
                duplicateCount = preview.duplicateCount,
            )
        }
        val db = holder.requireDatabase()
        val now = clock.nowEpochMillis()
        var importedCount = 0
        var reconciledCount = 0

        db.withTransaction {
            val txDao = db.transactionDao()
            val merchantDao = db.merchantDao()
            val eventDao = db.notificationEventDao()
            val categories = db.categoryDao().getAllOnce()
            val uncategorizedId = categories.firstOrNull { it.systemKey == WtrackDatabase.SYSTEM_KEY_UNCATEGORIZED }?.id
            val rules = db.transactionRuleDao().getEnabledOnce().map { it.toDomain() }

            for (candidate in preview.newCandidates) {
                val row = candidate.row
                val merchantRaw = row.merchantRaw?.trim()?.takeIf { it.isNotEmpty() }
                val merchantKey = merchantRaw?.let { MerchantKeyNormalizer.normalize(it) }?.takeIf { it.isNotEmpty() }
                val merchantId = if (merchantRaw != null && merchantKey != null) {
                    val existing = merchantDao.findByKey(merchantKey)
                    existing?.id ?: merchantDao.insert(
                        MerchantEntity(
                            displayName = merchantRaw,
                            key = merchantKey,
                            createdAt = now,
                        ),
                    )
                } else {
                    null
                }

                val matchedRule = ruleMatcher.findBestMatch(
                    rules = rules,
                    merchantKey = merchantKey,
                    description = row.description,
                    accountId = preview.accountId,
                    direction = row.direction,
                )
                val categoryId = matchedRule?.categoryId ?: uncategorizedId
                val categorySource = if (matchedRule != null) CategorySource.RULE.name else null

                val domainType = row.type.toDomainTransactionType()
                val fp = IdentityHashGenerator.transactionFingerprint(
                    accountId = preview.accountId,
                    amountMinor = row.amountMinor,
                    currency = row.currency,
                    direction = row.direction,
                    occurredAtEpochMillis = row.occurredAtEpochMillis,
                    merchantKeyOrDesc = merchantKey ?: row.description.orEmpty(),
                    providerReference = row.providerReference,
                    notificationKeyOrId = "stmt:${preview.providerLabel}:${row.sourceLineNumber}",
                )

                val reconciledEvent = candidate.reconciledReviewEventId?.let { eventDao.getById(it) }
                val canBindEvent = reconciledEvent != null &&
                    reconciledEvent.processingStatus == NotificationEventStatus.NEEDS_REVIEW.name &&
                    txDao.findByEventId(reconciledEvent.id) == null

                val txEntity = TransactionEntity(
                    accountId = preview.accountId,
                    sourceId = if (canBindEvent) reconciledEvent!!.sourceId else null,
                    eventId = if (canBindEvent) reconciledEvent!!.id else null,
                    amountMinor = row.amountMinor,
                    currency = row.currency,
                    direction = row.direction.name,
                    transactionType = domainType.name,
                    merchantId = merchantId,
                    description = row.description ?: merchantRaw,
                    note = "Imported (${preview.providerLabel})",
                    occurredAt = row.occurredAtEpochMillis,
                    categoryId = categoryId,
                    categorySource = categorySource,
                    appliedRuleId = matchedRule?.id,
                    status = TransactionStatus.CONFIRMED.name,
                    fingerprint = fp,
                    parserVersion = null,
                    originalJson = null,
                    providerReference = row.providerReference,
                    relatedTransactionId = null,
                    reportedBalanceMinor = row.balanceAfterMinor,
                    createdAt = now,
                    updatedAt = now,
                )
                val insertedId = txDao.insert(txEntity)
                transferAutoPairer.tryAutoPair(db, txEntity.copy(id = insertedId), now)
                importedCount++

                if (canBindEvent) {
                    eventDao.updateOutcome(
                        id = reconciledEvent!!.id,
                        newStatus = NotificationEventStatus.PROCESSED.name,
                        failureReason = null,
                        reviewDraftJson = null,
                        payloadJson = reconciledEvent.payloadJson,
                        purgeAfter = reconciledEvent.purgeAfter,
                        processedAt = now,
                        updatedAt = now,
                    )
                    reconciledCount++
                }
            }
        }

        return StatementImportCommitResult(
            importedCount = importedCount,
            reconciledReviewCount = reconciledCount,
            duplicateCount = preview.duplicateCount,
        )
    }

    private fun isLikelyDuplicate(existing: TransactionEntity, row: StatementTransactionRow): Boolean {
        if (existing.amountMinor != row.amountMinor) return false
        if (existing.direction != row.direction.name) return false
        if (!existing.currency.equals(row.currency, ignoreCase = true)) return false
        return abs(existing.occurredAt - row.occurredAtEpochMillis) <= DUPLICATE_WINDOW_MILLIS
    }

    private fun isLikelyDuplicateRow(a: StatementTransactionRow, b: StatementTransactionRow): Boolean {
        if (a.providerReference != null && b.providerReference != null &&
            a.providerReference.equals(b.providerReference, ignoreCase = true) &&
            a.direction == b.direction
        ) {
            return true
        }
        return a.amountMinor == b.amountMinor &&
            a.direction == b.direction &&
            a.currency.equals(b.currency, ignoreCase = true) &&
            a.occurredAtEpochMillis == b.occurredAtEpochMillis &&
            a.description.orEmpty().equals(b.description.orEmpty(), ignoreCase = true)
    }

    private fun TransactionType.toDomainTransactionType(): DomainTransactionType = when (this) {
        TransactionType.PURCHASE -> DomainTransactionType.PURCHASE
        TransactionType.TRANSFER -> DomainTransactionType.TRANSFER
        TransactionType.FEE -> DomainTransactionType.FEE
        TransactionType.REFUND -> DomainTransactionType.REFUND
        TransactionType.CASH -> DomainTransactionType.CASH
        TransactionType.OTHER -> DomainTransactionType.OTHER
    }

    private companion object {
        const val DUPLICATE_WINDOW_MILLIS = 86_400_000L // 24 hours (covers date-only CSV rows vs exact notification timestamps)
        const val REVIEW_RECONCILE_WINDOW_MILLIS = 900_000L // 15 minutes
    }
}

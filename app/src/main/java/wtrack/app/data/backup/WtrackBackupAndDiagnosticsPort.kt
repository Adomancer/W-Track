package wtrack.app.data.backup

import java.io.InputStream
import java.io.OutputStream
import androidx.room.withTransaction
import wtrack.app.core.logging.WtrackLogger
import wtrack.app.data.crypto.WtrackDatabaseHolder
import wtrack.app.data.ingestion.AllowlistCache
import wtrack.app.data.ingestion.CaptureStatusTracker
import wtrack.app.data.ingestion.CustomParserRuleCache
import wtrack.app.data.ingestion.IngestionPipeline
import wtrack.app.data.local.entity.TransactionEntity
import wtrack.app.data.local.mapper.LocalJson
import wtrack.app.domain.exception.TransferPairEditBlockedException
import wtrack.app.domain.model.DatabaseHealthState
import wtrack.app.domain.model.DomainTransactionType
import wtrack.app.domain.model.NotificationEventStatus
import wtrack.app.domain.model.TransactionStatus
import wtrack.app.domain.parser.ParserRegistry
import wtrack.app.domain.repository.AccountRepository
import wtrack.app.domain.repository.BackupAndDiagnosticsPort
import wtrack.app.domain.repository.BackupVerificationResult
import wtrack.app.domain.repository.CaptureSelfCheckResult
import wtrack.app.domain.repository.CategoryRepository
import wtrack.app.domain.repository.DatabaseHealthRepository
import wtrack.app.domain.repository.ProviderCatalogEntry
import wtrack.app.domain.repository.ReparseProposal
import wtrack.app.domain.repository.RestoreResult
import wtrack.app.domain.repository.SampleExportResult
import wtrack.app.domain.repository.TransactionRepository
import wtrack.app.domain.time.Clock
import wtrack.app.domain.usecase.TransactionValidator
import wtrack.app.domain.usecase.ValidationOutcome
import wtrack.integration.Direction
import wtrack.integration.NotificationEvent
import wtrack.integration.ParseResult
import wtrack.integration.providers.bca.BcaTransactionParser
import wtrack.integration.providers.catalog.ProviderCatalog
import wtrack.integration.providers.dana.DanaTransactionParser
import wtrack.integration.providers.jago.JagoTransactionParser

class WtrackBackupAndDiagnosticsPort(
    private val holder: WtrackDatabaseHolder,
    private val backupService: BackupService,
    private val csvExporter: CsvExporter,
    private val m3aSampleExporter: M3aSampleExporter,
    private val accountRepository: AccountRepository,
    private val transactionRepository: TransactionRepository,
    private val categoryRepository: CategoryRepository,
    private val databaseHealthRepository: DatabaseHealthRepository,
    private val logger: WtrackLogger,
    private val allowlistCache: AllowlistCache,
    private val parserRegistry: ParserRegistry,
    private val ingestionPipeline: IngestionPipeline,
    private val clock: Clock,
    private val captureStatusTracker: CaptureStatusTracker? = null,
    private val customParserRuleCache: CustomParserRuleCache? = null,
    private val statementImportService: StatementImportService = StatementImportService(holder, clock),
) : BackupAndDiagnosticsPort {

    override suspend fun exportEncryptedBackup(
        passphrase: String,
        outputStream: OutputStream,
        verifyStreamOpener: (() -> InputStream?)?,
    ): BackupVerificationResult =
        backupService.exportEncryptedBackup(passphrase, outputStream, verifyStreamOpener)

    override suspend fun restoreEncryptedBackup(
        passphrase: String,
        inputStream: InputStream,
    ): RestoreResult = backupService.restoreEncryptedBackup(passphrase, inputStream)

    override suspend fun exportCsv(outputStream: OutputStream): Int {
        val transactions = transactionRepository.getAllOnce()
        val accounts = accountRepository.getAllOnce()
        val categories = categoryRepository.getAllOnce()
        return csvExporter.writeTransactionsCsv(outputStream, transactions, accounts, categories)
    }

    override suspend fun listActiveAccountsForImport(): List<Pair<Long, String>> =
        accountRepository.getAllOnce()
            .filter { it.isActive }
            .map { it.id to it.name }

    override suspend fun previewStatementCsvImport(
        accountId: Long,
        fileName: String?,
        csvContent: String,
    ): wtrack.app.domain.repository.StatementImportPreviewSummary {
        val preview = statementImportService.previewImport(accountId, fileName, csvContent)
        return wtrack.app.domain.repository.StatementImportPreviewSummary(
            accountId = preview.accountId,
            accountName = preview.accountName,
            fileName = preview.fileName,
            providerLabel = preview.providerLabel,
            newCount = preview.newCandidates.size,
            duplicateCount = preview.duplicateCount,
            skippedRowCount = preview.skippedRowCount,
            reconciledReviewCount = preview.reconciledReviewCount,
        )
    }

    override suspend fun commitStatementCsvImport(
        accountId: Long,
        fileName: String?,
        csvContent: String,
    ): wtrack.app.domain.repository.StatementImportOutcome {
        val preview = statementImportService.previewImport(accountId, fileName, csvContent)
        val result = statementImportService.commitImport(preview)
        return wtrack.app.domain.repository.StatementImportOutcome(
            importedCount = result.importedCount,
            reconciledReviewCount = result.reconciledReviewCount,
            duplicateCount = result.duplicateCount,
        )
    }

    override suspend fun wipeAllDataAndReset() {
        databaseHealthRepository.wipeAllDataAndReset()
        logger.clearAll()
        allowlistCache.startObserving()
        allowlistCache.refreshSnapshotNow()
        customParserRuleCache?.startObserving()
        customParserRuleCache?.refreshSnapshotNow()
    }

    override fun readDiagnosticLogLines(limit: Int): List<String> = logger.readRecentLines(limit)

    override fun clearDiagnosticLogs() = logger.clearAll()

    override fun providerCatalogEntries(): List<ProviderCatalogEntry> =
        ProviderCatalog.initialPoCTargets.map { item ->
            ProviderCatalogEntry(
                priority = item.priority,
                id = item.id,
                displayName = item.displayName,
                category = item.category,
                candidatePackageIds = item.candidatePackageIds,
                verifiedPackageId = item.verifiedPackageId,
                verificationStatus = item.verificationStatus.name,
                notes = item.notes,
            )
        }

    override suspend fun refreshAllowlistCache() {
        allowlistCache.refreshSnapshotNow()
    }

    override suspend fun countRetainedM3aSamples(): Int {
        if (holder.healthState.value !is DatabaseHealthState.Ready) return 0
        return holder.requireDatabase().notificationEventDao().countRetainedSamples()
    }

    override suspend fun countExportableSamples(): Int {
        if (holder.healthState.value !is DatabaseHealthState.Ready) return 0
        return holder.requireDatabase().notificationEventDao().countExportableSamples()
    }

    override suspend fun exportAnonymizedM3aSamples(
        outputStream: OutputStream,
        redactTerms: List<String>,
    ): SampleExportResult {
        if (holder.healthState.value !is DatabaseHealthState.Ready) {
            return SampleExportResult(exportedCount = 0, skippedSecurityCount = 0)
        }
        val samples = holder.requireDatabase().notificationEventDao().getExportableSamplesOnce()
        return m3aSampleExporter.export(samples, outputStream, redactTerms)
    }

    override suspend fun purgeRetainedM3aSamplesNow(): Int {
        if (holder.healthState.value !is DatabaseHealthState.Ready) return 0
        return holder.requireDatabase().notificationEventDao()
            .purgeRetainedSamplesNow(clock.nowEpochMillis())
    }

    override suspend fun reparseRetainedM3aSamples(): Int {
        if (holder.healthState.value !is DatabaseHealthState.Ready) return 0
        val db = holder.requireDatabase()
        val eventDao = db.notificationEventDao()
        val txDao = db.transactionDao()
        val samples = eventDao.getRetainedSamplesOnce()
        var reparsed = 0
        samples.forEach { entity ->
            if (parserRegistry.parserVersionForSource(entity.sourceId) != null &&
                txDao.findByEventId(entity.id) == null
            ) {
                eventDao.update(
                    entity.copy(
                        processingStatus = NotificationEventStatus.RECEIVED.name,
                        failureReason = null,
                        attemptCount = 0,
                        processedAt = null,
                        updatedAt = clock.nowEpochMillis(),
                    ),
                )
                ingestionPipeline.processEvent(entity.id)
                reparsed++
            }
        }
        return reparsed
    }

    override suspend fun findReparseProposals(): List<ReparseProposal> {
        if (holder.healthState.value !is DatabaseHealthState.Ready) return emptyList()
        val db = holder.requireDatabase()
        val events = db.notificationEventDao().getRetainedProcessedEventsOnce()
        if (events.isEmpty()) return emptyList()
        val validator = TransactionValidator()
        val proposals = mutableListOf<ReparseProposal>()
        for (entity in events) {
            val payload = LocalJson.decodePayload(entity.payloadJson) ?: continue
            val tx = db.transactionDao().findByEventId(entity.id) ?: continue
            if (tx.status != TransactionStatus.CONFIRMED.name) continue
            val oldVersion = tx.parserVersion ?: continue
            if (isUserEditedTransaction(tx)) continue

            val envelope = NotificationEvent(
                sourceId = entity.sourceId,
                packageName = entity.packageName,
                title = payload.title,
                text = payload.text,
                bigText = payload.bigText,
                subText = payload.subText,
                channelId = payload.channelId,
                isGroupSummary = payload.isGroupSummary,
                isContentRedacted = payload.isContentRedacted,
                postedAtEpochMillis = entity.postedAt,
                notificationKey = entity.notificationKey,
                notificationId = entity.notificationId,
                notificationTag = entity.notificationTag,
                sourceEventReference = null,
            )
            if (envelope.isContentRedacted) continue
            val parser = parserRegistry.resolve(envelope) ?: continue
            if (parser.version <= oldVersion) continue

            val parsedResult = parser.parse(envelope) as? ParseResult.Success ?: continue
            val validated = validator.validate(parsedResult.transaction, entity.postedAt) as? ValidationOutcome.Valid
                ?: continue
            if (!validated.currency.equals(tx.currency, ignoreCase = true)) continue

            val proposedDesc = parsedResult.transaction.description?.trim()
            val hasDiff = validated.amountMinor != tx.amountMinor ||
                validated.direction.name != tx.direction ||
                validated.transactionType.name != tx.transactionType ||
                proposedDesc != tx.description?.trim()

            if (hasDiff) {
                proposals += ReparseProposal(
                    eventId = entity.id,
                    transactionId = tx.id,
                    sourceId = entity.sourceId,
                    oldParserVersion = oldVersion,
                    newParserVersion = parser.version,
                    currency = tx.currency,
                    currentAmountMinor = tx.amountMinor,
                    proposedAmountMinor = validated.amountMinor,
                    currentDirection = Direction.valueOf(tx.direction),
                    proposedDirection = validated.direction,
                    currentType = DomainTransactionType.valueOf(tx.transactionType),
                    proposedType = validated.transactionType,
                    currentDescription = tx.description,
                    proposedDescription = proposedDesc,
                )
            }
        }
        return proposals
    }

    override suspend fun applyReparseProposal(proposal: ReparseProposal): Boolean {
        if (holder.healthState.value !is DatabaseHealthState.Ready) return false
        val db = holder.requireDatabase()
        val now = clock.nowEpochMillis()
        return db.withTransaction {
            val tx = db.transactionDao().getById(proposal.transactionId) ?: return@withTransaction false
            if (tx.eventId != proposal.eventId || tx.status != TransactionStatus.CONFIRMED.name) {
                return@withTransaction false
            }
            val currentVersion = tx.parserVersion ?: 0
            if (proposal.newParserVersion <= currentVersion) return@withTransaction false
            if (isUserEditedTransaction(tx)) return@withTransaction false

            val confirmedPair = db.transferMatchDao().findConfirmedForTransaction(tx.id)
            var recomputedFeeMinor: Long? = null
            if (confirmedPair != null) {
                val isOutgoingLeg = confirmedPair.outgoingTransactionId == tx.id
                val counterpartId = if (isOutgoingLeg) {
                    confirmedPair.incomingTransactionId
                } else {
                    confirmedPair.outgoingTransactionId
                }
                val counterpart = db.transactionDao().getById(counterpartId)
                    ?: throw TransferPairEditBlockedException("Counterpart transfer leg missing; unlink pair first.")
                val expectedDir = if (isOutgoingLeg) Direction.OUTFLOW else Direction.INFLOW
                val newOutAmount = if (isOutgoingLeg) proposal.proposedAmountMinor else counterpart.amountMinor
                val newInAmount = if (isOutgoingLeg) counterpart.amountMinor else proposal.proposedAmountMinor
                val invalidPair = proposal.proposedDirection != expectedDir ||
                    !proposal.currency.equals(counterpart.currency, ignoreCase = true) ||
                    newOutAmount < newInAmount ||
                    proposal.proposedType == DomainTransactionType.ADJUSTMENT ||
                    proposal.proposedType == DomainTransactionType.REFUND
                if (invalidPair) {
                    throw TransferPairEditBlockedException(
                        "Applying this re-parse proposal would break a confirmed transfer pair. Unlink the transfer pair first (TRF-04).",
                    )
                }
                recomputedFeeMinor = newOutAmount - newInAmount
            }

            // Preserve originalJson (TX-03) and never overwrite user-assigned categoryId/categorySource.
            db.transactionDao().update(
                tx.copy(
                    amountMinor = proposal.proposedAmountMinor,
                    direction = proposal.proposedDirection.name,
                    transactionType = proposal.proposedType.name,
                    description = proposal.proposedDescription?.trim(),
                    parserVersion = proposal.newParserVersion,
                    updatedAt = now,
                ),
            )
            if (confirmedPair != null && recomputedFeeMinor != null && recomputedFeeMinor != confirmedPair.feeMinor) {
                db.transferMatchDao().updateFee(confirmedPair.id, recomputedFeeMinor)
            }
            db.transactionSourceDao().updateParserVersion(proposal.sourceId, proposal.newParserVersion, now)
            logger.logEvent(
                "REPARSE",
                "PROPOSAL_APPLIED",
                mapOf(
                    "txId" to tx.id.toString(),
                    "oldVer" to currentVersion.toString(),
                    "newVer" to proposal.newParserVersion.toString(),
                ),
            )
            true
        }
    }

    private fun isUserEditedTransaction(tx: TransactionEntity): Boolean {
        val original = LocalJson.decodeOriginalSnapshot(tx.originalJson) ?: return true
        return tx.amountMinor != original.amountMinor ||
            !tx.currency.equals(original.currency, ignoreCase = true) ||
            tx.direction != original.direction.name ||
            tx.transactionType != original.transactionType.name ||
            tx.accountId != original.accountId ||
            tx.occurredAt != original.occurredAt ||
            tx.description?.trim() != original.description?.trim()
    }

    override suspend fun runCaptureSelfCheck(): CaptureSelfCheckResult {
        val permissionGranted = captureStatusTracker?.isNotificationAccessGranted() == true
        val listenerConnected = captureStatusTracker?.isListenerConnected?.value == true
        val databaseReady = holder.healthState.value is DatabaseHealthState.Ready
        val parserCount = parserRegistry.registeredCount()
        val dryRunPassed = runBuiltInParserSelfCheck(
            parserRegistry = parserRegistry,
            nowEpochMillis = clock.nowEpochMillis(),
        )

        val summary = when {
            !databaseReady -> "Encrypted database is not ready."
            !permissionGranted -> "Dry-run parser passed ($parserCount parsers active). Grant Notification Access to start background capture."
            !listenerConnected -> "Permission granted ($parserCount parsers active); awaiting Android listener service bind."
            !dryRunPassed -> "Listener bound, but synthetic parser dry-run did not pass."
            else -> "All capture checks passed ($parserCount parsers active)."
        }

        return CaptureSelfCheckResult(
            permissionGranted = permissionGranted,
            listenerConnected = listenerConnected,
            databaseReady = databaseReady,
            registeredParserCount = parserCount,
            dryRunParserPassed = dryRunPassed,
            summary = summary,
        )
    }
}

internal data class BuiltInSelfCheckProbe(
    val sourceId: String,
    val title: String,
    val text: String,
    val expectedAmountMinor: Long,
    val expectedDirection: Direction,
)

internal val builtInSelfCheckProbes: List<BuiltInSelfCheckProbe> = listOf(
    BuiltInSelfCheckProbe(
        sourceId = JagoTransactionParser.SOURCE_ID,
        title = "Jago",
        text = "SelfCheck has sent Rp50.000 to you.",
        expectedAmountMinor = 5_000_000L,
        expectedDirection = Direction.INFLOW,
    ),
    BuiltInSelfCheckProbe(
        sourceId = DanaTransactionParser.SOURCE_ID,
        title = "DANA",
        text = "Rp50.000 telah diterima dari SelfCheck",
        expectedAmountMinor = 5_000_000L,
        expectedDirection = Direction.INFLOW,
    ),
    BuiltInSelfCheckProbe(
        sourceId = BcaTransactionParser.MYBCA_SOURCE_ID,
        title = "myBCA",
        text = "You received IDR 50,000.00 from SelfCheck at Transfer category.",
        expectedAmountMinor = 5_000_000L,
        expectedDirection = Direction.INFLOW,
    ),
)

internal suspend fun runBuiltInParserSelfCheck(
    parserRegistry: ParserRegistry,
    nowEpochMillis: Long,
): Boolean {
    val matchingProbes = builtInSelfCheckProbes.filter { probe ->
        parserRegistry.parserVersionForSource(probe.sourceId) != null
    }
    if (matchingProbes.isEmpty()) return false
    return matchingProbes.all { probe ->
        val syntheticEvent = NotificationEvent(
            sourceId = probe.sourceId,
            packageName = probe.sourceId,
            title = probe.title,
            text = probe.text,
            bigText = null,
            subText = null,
            channelId = "foreground",
            isGroupSummary = false,
            isContentRedacted = false,
            postedAtEpochMillis = nowEpochMillis,
            notificationKey = "wtrack_self_check_${probe.sourceId}",
            notificationId = 0,
            notificationTag = null,
            sourceEventReference = null,
        )
        val dryRunResult = parserRegistry.resolve(syntheticEvent)?.parse(syntheticEvent)
        dryRunResult is ParseResult.Success &&
            dryRunResult.transaction.amountMinor == probe.expectedAmountMinor &&
            dryRunResult.transaction.direction == probe.expectedDirection
    }
}

package wtrack.app.data.ingestion

import kotlin.math.abs
import wtrack.app.data.local.WtrackDatabase
import wtrack.app.data.local.entity.TransactionEntity
import wtrack.app.data.local.entity.TransferMatchEntity
import wtrack.app.domain.model.DomainTransactionType
import wtrack.app.domain.model.TransactionStatus
import wtrack.app.domain.model.TransferOrigin
import wtrack.app.domain.model.TransferStatus
import wtrack.integration.Direction

/**
 * Automatically pairs matching opposite-direction internal transfers across two different accounts
 * (e.g., Bank Jago OUTFLOW Rp50.000 -> DANA INFLOW Rp50.000 within +/- 5 minutes) so Insights and
 * net cash flow never double-count self-transfers.
 */
class InternalTransferAutoPairer {

    suspend fun tryAutoPair(
        db: WtrackDatabase,
        newTx: TransactionEntity,
        nowEpochMillis: Long,
    ): Long? {
        if (newTx.status != TransactionStatus.CONFIRMED.name) return null
        if (newTx.transactionType != DomainTransactionType.TRANSFER.name) return null
        if (newTx.amountMinor <= 0L) return null

        val matchDao = db.transferMatchDao()
        if (matchDao.findConfirmedForTransaction(newTx.id) != null) return null

        val oppositeDirection = when (newTx.direction) {
            Direction.OUTFLOW.name -> Direction.INFLOW.name
            Direction.INFLOW.name -> Direction.OUTFLOW.name
            else -> return null
        }

        val candidates = db.transactionDao().getAllOnce()
            .asSequence()
            .filter { other ->
                other.id != newTx.id &&
                    other.accountId != newTx.accountId &&
                    other.status == TransactionStatus.CONFIRMED.name &&
                    other.transactionType == DomainTransactionType.TRANSFER.name &&
                    other.direction == oppositeDirection &&
                    other.amountMinor == newTx.amountMinor &&
                    other.currency.equals(newTx.currency, ignoreCase = true) &&
                    abs(other.occurredAt - newTx.occurredAt) <= AUTO_PAIR_WINDOW_MILLIS
            }
            .sortedBy { abs(it.occurredAt - newTx.occurredAt) }
            .toList()

        for (candidate in candidates) {
            if (matchDao.findConfirmedForTransaction(candidate.id) != null) continue
            val (outgoingId, incomingId) = if (newTx.direction == Direction.OUTFLOW.name) {
                newTx.id to candidate.id
            } else {
                candidate.id to newTx.id
            }
            return matchDao.insert(
                TransferMatchEntity(
                    outgoingTransactionId = outgoingId,
                    incomingTransactionId = incomingId,
                    origin = TransferOrigin.AUTO.name,
                    confidence = 0.95,
                    status = TransferStatus.CONFIRMED.name,
                    feeMinor = 0L,
                    createdAt = nowEpochMillis,
                ),
            )
        }
        return null
    }

    private companion object {
        const val AUTO_PAIR_WINDOW_MILLIS = 300_000L // +/- 5 minutes
    }
}

package wtrack.integration.providers.statement

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import wtrack.integration.Direction
import wtrack.integration.TransactionType

class StatementImporterTest {

    @Test
    fun parsesWtrackExportCsvRoundTripAndSkipsNonConfirmedRows() {
        val csv = """
            id,occurred_at_utc,account_name,account_currency,amount,currency,direction,transaction_type,status,category,merchant,description,note,provider_reference
            1,2026-11-27T10:15:00Z,Bank Jago,IDR,25000.00,IDR,OUTFLOW,PURCHASE,CONFIRMED,Food,Warung Kopi,"Paid to Warung Kopi, Jakarta",,REF-001
            2,2026-11-27T11:00:00Z,Bank Jago,IDR,100000.00,IDR,INFLOW,TRANSFER,CONFIRMED,Transfer,'=SUM(A1),Incoming transfer,,REF-002
            3,2026-11-27T12:00:00Z,Bank Jago,IDR,5000.00,IDR,OUTFLOW,PURCHASE,PENDING,Food,Ignored,,,
        """.trimIndent()

        val result = StatementImporters.parseAuto("wtrack-transactions.csv", csv, "IDR")
        assertThat(result).isNotNull()
        assertThat(result!!.importerId).isEqualTo("wtrack_csv")
        assertThat(result.rows).hasSize(2)
        assertThat(result.skippedRowCount).isEqualTo(1)

        assertThat(result.rows[0].amountMinor).isEqualTo(2_500_000L)
        assertThat(result.rows[0].direction).isEqualTo(Direction.OUTFLOW)
        assertThat(result.rows[0].type).isEqualTo(TransactionType.PURCHASE)
        assertThat(result.rows[0].description).isEqualTo("Paid to Warung Kopi, Jakarta")
        assertThat(result.rows[0].providerReference).isEqualTo("REF-001")

        assertThat(result.rows[1].amountMinor).isEqualTo(10_000_000L)
        assertThat(result.rows[1].direction).isEqualTo(Direction.INFLOW)
        assertThat(result.rows[1].merchantRaw).isEqualTo("=SUM(A1)")
    }

    @Test
    fun parsesIndonesianBankCsvWithSplitDebitCreditAndSemicolonDelimiter() {
        val csv = "\uFEFF" + """
            Tanggal;Keterangan;Debit;Kredit;Saldo;Referensi
            27/11/2026 14:30;QRIS INDOMARET;Rp27.000;;Rp473.000;TRX1001
            27/11/2026 15:00;Transfer masuk dari BUDI;;Rp500.000;Rp973.000;TRX1002
            28/11/2026;Biaya Admin Bulanan;Rp2.500;;Rp970.500;
            TOTAL;;Rp29.500;Rp500.000;;
        """.trimIndent()

        val result = StatementImporters.parseAuto("mutasi_bank.csv", csv, "IDR")
        assertThat(result).isNotNull()
        assertThat(result!!.importerId).isEqualTo("flexible_bank_csv")
        assertThat(result.rows).hasSize(3)
        assertThat(result.skippedRowCount).isEqualTo(1) // TOTAL summary line skipped safely

        assertThat(result.rows[0].amountMinor).isEqualTo(2_700_000L)
        assertThat(result.rows[0].direction).isEqualTo(Direction.OUTFLOW)
        assertThat(result.rows[0].type).isEqualTo(TransactionType.PURCHASE)
        assertThat(result.rows[0].providerReference).isEqualTo("TRX1001")
        assertThat(result.rows[0].balanceAfterMinor).isEqualTo(47_300_000L)

        assertThat(result.rows[1].amountMinor).isEqualTo(50_000_000L)
        assertThat(result.rows[1].direction).isEqualTo(Direction.INFLOW)
        assertThat(result.rows[1].type).isEqualTo(TransactionType.TRANSFER)

        assertThat(result.rows[2].amountMinor).isEqualTo(250_000L)
        assertThat(result.rows[2].type).isEqualTo(TransactionType.FEE)
    }

    @Test
    fun parsesSingleSignedAndCrDbAmountColumns() {
        val csv = """
            Date,Description,Amount,Type
            2026-11-28,Coffee Shop,-15000.00,
            2026-11-29,Salary Transfer,5000000.00,CR
            2026-11-30,ATM Tarik Tunai,200000.00,DB
        """.trimIndent()

        val result = StatementImporters.parseAuto("statement.csv", csv, "IDR")!!
        assertThat(result.rows).hasSize(3)
        assertThat(result.rows[0].direction).isEqualTo(Direction.OUTFLOW)
        assertThat(result.rows[0].amountMinor).isEqualTo(1_500_000L)
        assertThat(result.rows[1].direction).isEqualTo(Direction.INFLOW)
        assertThat(result.rows[1].amountMinor).isEqualTo(500_000_000L)
        assertThat(result.rows[2].direction).isEqualTo(Direction.OUTFLOW)
        assertThat(result.rows[2].type).isEqualTo(TransactionType.CASH)
    }
}

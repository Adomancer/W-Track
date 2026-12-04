package wtrack.app.feature.common

import android.content.pm.PackageManager
import wtrack.app.domain.model.AccountType

data class AccountProviderPreset(
    val displayName: String,
    val accountType: AccountType,
)

data class WalletPackagePreset(
    val displayName: String,
    val packageName: String,
)

data class DetectedProviderApp(
    val displayName: String,
    val packageName: String,
    val accountType: AccountType,
    val hasBuiltInParser: Boolean,
)

object ProviderPresets {
    val quickAccountProviders: List<AccountProviderPreset> = listOf(
        AccountProviderPreset("Jago", AccountType.BANK),
        AccountProviderPreset("myBCA", AccountType.BANK),
        AccountProviderPreset("Mandiri", AccountType.BANK),
        AccountProviderPreset("DANA", AccountType.EWALLET),
        AccountProviderPreset("OVO", AccountType.EWALLET),
        AccountProviderPreset("GoPay", AccountType.EWALLET),
        AccountProviderPreset("Cash", AccountType.CASH),
    )

    val commonWalletPackages: List<WalletPackagePreset> = listOf(
        WalletPackagePreset("GoPay / Gojek", "com.gojek.app"),
        WalletPackagePreset("OVO", "ovo.id"),
        WalletPackagePreset("Shopee", "com.shopee.id"),
        WalletPackagePreset("SeaBank", "id.co.seabank.id"),
        WalletPackagePreset("blu", "com.bcadigital.blu"),
        WalletPackagePreset("Livin'", "id.bmri.livin"),
        WalletPackagePreset("BRImo", "id.co.bri.brimo"),
        WalletPackagePreset("wondr BNI", "id.co.bni.wondr"),
    )

    val detectableProviders: List<DetectedProviderApp> = listOf(
        DetectedProviderApp("Bank Jago", "com.jago.digitalBanking", AccountType.BANK, hasBuiltInParser = true),
        DetectedProviderApp("DANA", "id.dana", AccountType.EWALLET, hasBuiltInParser = true),
        DetectedProviderApp("myBCA", "com.bca.mybca.omni.android", AccountType.BANK, hasBuiltInParser = true),
        DetectedProviderApp("GoPay / Gojek", "com.gojek.app", AccountType.EWALLET, hasBuiltInParser = false),
        DetectedProviderApp("OVO", "ovo.id", AccountType.EWALLET, hasBuiltInParser = false),
        DetectedProviderApp("Shopee", "com.shopee.id", AccountType.EWALLET, hasBuiltInParser = false),
        DetectedProviderApp("SeaBank", "id.co.seabank.id", AccountType.BANK, hasBuiltInParser = false),
        DetectedProviderApp("blu", "com.bcadigital.blu", AccountType.BANK, hasBuiltInParser = false),
        DetectedProviderApp("Livin'", "id.bmri.livin", AccountType.BANK, hasBuiltInParser = false),
        DetectedProviderApp("BRImo", "id.co.bri.brimo", AccountType.BANK, hasBuiltInParser = false),
        DetectedProviderApp("wondr BNI", "id.co.bni.wondr", AccountType.BANK, hasBuiltInParser = false),
    )

    fun detectInstalledProviders(packageManager: PackageManager): List<DetectedProviderApp> =
        detectableProviders.filter { app ->
            runCatching {
                packageManager.getPackageInfo(app.packageName, 0)
                true
            }.getOrDefault(false)
        }
}

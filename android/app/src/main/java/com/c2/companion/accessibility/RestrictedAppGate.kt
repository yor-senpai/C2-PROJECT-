package com.c2.companion.accessibility

object RestrictedAppGate {
    private val restrictedPackagePrefixes = listOf(
        "com.android.settings.password",
        "com.google.android.gms.auth",
        "com.whatsapp.payments",
        "com.phonepe.app",
        "com.google.android.apps.nbu.paisa.user",
        "net.one97.paytm",
        "com.paypal.android.p2pmobile",
        "com.agilebits.onepassword",
        "com.x8bit.bitwarden",
        "keepass2android.",
        "com.lastpass.",
    )

    fun isRestrictedPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val lower = packageName.lowercase()
        return restrictedPackagePrefixes.any { lower.startsWith(it) || lower.contains("bank") }
    }
}

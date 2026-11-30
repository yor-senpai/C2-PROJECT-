package com.c2.companion.accessibility

/**
 * Deterministic safety barrier adapted from AURA's SensitivePolicy and
 * RestrictedAppAccessibilityGate:
 * 1. Prevents automated observation/gestures on banking, UPI/wallets,
 *    password managers, authenticators, and OS credential/security surfaces.
 * 2. Screens sensitive URIs/deep-links and redacts API keys/secrets from
 *    agent transcripts, tool outputs, and egress text.
 */
object RestrictedAppGate {
    private val blockedPackageKeywords = listOf(
        // Banking & payments
        "bank",
        "banking",
        "wallet",
        "upi",
        "payments",
        "paypal",
        "venmo",
        "cashapp",
        "paytm",
        "phonepe",
        "nbu.paisa",
        "gpay",
        "bhim",
        "mobikwik",
        "freecharge",
        "cred.android",
        "razorpay",
        "stripe",
        // Crypto / Trading
        "coinbase",
        "binance",
        "metamask",
        "trustwallet",
        "zerodha",
        "groww",
        // Passwords & 2FA
        "1password",
        "bitwarden",
        "lastpass",
        "keepass",
        "dashlane",
        "authenticator",
        "authy",
        // Android sensitive security dialogs
        "packageinstaller",
        "permissioncontroller",
        "credentialmanager",
        "biometric",
        "lockscreen",
        "keyguard",
    )

    private val exactSensitivePackages = setOf(
        "com.google.android.apps.nbu.paisa.user", // Google Pay (Tez)
        "com.phonepe.app",
        "net.one97.paytm",
        "in.org.npci.upiapp", // BHIM
        "com.dreamplug.androidapp", // CRED
        "com.paypal.android.p2pmobile",
        "com.whatsapp.payments",
        "com.google.android.apps.authenticator2",
        "com.azure.authenticator",
        "com.x8bit.bitwarden",
        "com.agilebits.onepassword",
        "com.android.vending", // Play Store purchases
    )

    private val restrictedUriPrefixes = listOf(
        "upi://",
        "tez://",
        "gpay://",
        "phonepe://",
        "paytmmp://",
        "bhim://",
        "cred://",
    )

    fun isRestrictedPackage(
        packageName: String?,
        userBlockedPackages: Set<String> = emptySet(),
    ): Boolean {
        if (packageName.isNullOrBlank()) return false
        val normalized = packageName.lowercase().trim()
        if (normalized in exactSensitivePackages) return true
        if (userBlockedPackages.any { it.isNotBlank() && normalized.contains(it.lowercase().trim()) }) {
            return true
        }
        return blockedPackageKeywords.any { normalized.contains(it) }
    }

    fun isRestrictedUri(uri: String?): Boolean {
        if (uri.isNullOrBlank()) return false
        val normalized = uri.lowercase().trim()
        if (restrictedUriPrefixes.any { normalized.startsWith(it) }) return true
        if (normalized.startsWith("intent://") && (normalized.contains("upi") || normalized.contains("pay"))) {
            return true
        }
        return false
    }

    fun guardReason(packageName: String?, userBlockedPackages: Set<String> = emptySet()): String? {
        if (!isRestrictedPackage(packageName, userBlockedPackages)) return null
        return "Blocked by C2 Privacy Gate: '$packageName' is a restricted financial, authentication, or security app. Please complete this action manually."
    }
}

/**
 * Redacts API keys, bearer tokens, and secret-shaped strings from logs, UI,
 * and assistant memory/egress outputs.
 */
object SecretPatterns {
    private val googleApiKeyRegex = Regex("""AIza[0-9A-Za-z\-_]{16,}""")
    private val openAiKeyRegex = Regex("""\bsk-[A-Za-z0-9\-_]{16,}\b""")
    private val githubTokenRegex = Regex("""\bgh[pousr]_[A-Za-z0-9]{16,}\b""")
    private val bearerRegex = Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-]{16,}""")

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        return text
            .replace(googleApiKeyRegex, "[REDACTED_API_KEY]")
            .replace(openAiKeyRegex, "[REDACTED_SECRET]")
            .replace(githubTokenRegex, "[REDACTED_TOKEN]")
            .replace(bearerRegex, "Bearer [REDACTED_TOKEN]")
    }

    fun containsSecret(text: String): Boolean {
        return googleApiKeyRegex.containsMatchIn(text) ||
            openAiKeyRegex.containsMatchIn(text) ||
            githubTokenRegex.containsMatchIn(text) ||
            bearerRegex.containsMatchIn(text)
    }
}

package com.c2.companion.perf

import android.app.ActivityManager
import android.content.Context

enum class C2PerfMode {
    AUTO,
    LOW,
    BALANCED,
    HIGH,
    ;

    companion object {
        fun fromString(raw: String): C2PerfMode {
            return entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) } ?: AUTO
        }
    }
}

enum class C2EffectiveTier {
    LOW,
    BALANCED,
    HIGH,
}

data class DevicePerfSnapshot(
    val configuredMode: C2PerfMode,
    val effectiveTier: C2EffectiveTier,
    val totalRamMb: Long,
    val availRamMb: Long,
    val isLowRamDevice: Boolean,
)

/**
 * Adaptive device capability resolver for 2 GB RAM Android 12+ targets.
 * Pure resolution logic is unit-tested on JVM without Android Context.
 */
object DevicePerformanceProfile {

    fun resolveTier(
        configuredMode: C2PerfMode,
        totalRamMb: Long,
        availRamMb: Long,
        isLowRamDevice: Boolean,
    ): C2EffectiveTier {
        return when (configuredMode) {
            C2PerfMode.LOW -> C2EffectiveTier.LOW
            C2PerfMode.BALANCED -> C2EffectiveTier.BALANCED
            C2PerfMode.HIGH -> C2EffectiveTier.HIGH
            C2PerfMode.AUTO -> when {
                isLowRamDevice || totalRamMb <= 2560L || availRamMb in 1..450L -> C2EffectiveTier.LOW
                totalRamMb <= 4608L -> C2EffectiveTier.BALANCED
                else -> C2EffectiveTier.HIGH
            }
        }
    }

    fun detect(context: Context, configuredModeRaw: String): DevicePerfSnapshot {
        val mode = C2PerfMode.fromString(configuredModeRaw)
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        val totalMb = info.totalMem / (1024L * 1024L)
        val availMb = info.availMem / (1024L * 1024L)
        val lowRam = am?.isLowRamDevice == true
        return DevicePerfSnapshot(
            configuredMode = mode,
            effectiveTier = resolveTier(mode, totalMb, availMb, lowRam),
            totalRamMb = totalMb,
            availRamMb = availMb,
            isLowRamDevice = lowRam,
        )
    }

    fun avatarMaxDimPx(tier: C2EffectiveTier): Int = when (tier) {
        C2EffectiveTier.LOW -> 280
        C2EffectiveTier.BALANCED -> 420
        C2EffectiveTier.HIGH -> 640
    }

    fun galleryMaxDimPx(tier: C2EffectiveTier): Int = when (tier) {
        C2EffectiveTier.LOW -> 512
        C2EffectiveTier.BALANCED -> 768
        C2EffectiveTier.HIGH -> 1024
    }

    fun animationsEnabled(tier: C2EffectiveTier): Boolean = tier != C2EffectiveTier.LOW

    fun initialHistoryPageSize(tier: C2EffectiveTier): Int = when (tier) {
        C2EffectiveTier.LOW -> 12
        C2EffectiveTier.BALANCED -> 20
        C2EffectiveTier.HIGH -> 35
    }
}

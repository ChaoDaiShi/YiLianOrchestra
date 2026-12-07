package com.yilian.orchestra

import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

internal enum class LifeInterventionDecision { NO_ACTION, DEFER, SUGGEST, REQUEST_CONFIRMATION, EXECUTE_AUTHORIZED }

internal data class LifeInterventionSettings(
    val paused: Boolean = false,
    val quietFrom: LocalTime = LocalTime.of(22, 0),
    val quietUntil: LocalTime = LocalTime.of(7, 0),
    val dailyBudget: Int = 2,
    val mutedUntil: Instant? = null,
    val disabled: Set<LifeFindingKind> = emptySet(),
    val notificationOptIn: Boolean = false,
)

internal data class LifeNotice(val predictionId: String, val kind: LifeFindingKind, val at: Instant)

internal object InterventionPolicyEngine {
    fun decide(
        prediction: LifePrediction,
        settings: LifeInterventionSettings,
        now: Instant,
        zone: ZoneId,
        notices: List<LifeNotice> = emptyList(),
        dismissed: Boolean = false,
        authorized: Boolean = false,
        executable: Boolean = true,
    ): LifeInterventionDecision {
        if (dismissed || !executable) return LifeInterventionDecision.NO_ACTION
        if (authorized) return LifeInterventionDecision.EXECUTE_AUTHORIZED
        if (settings.paused || prediction.kind in settings.disabled || prediction.evidenceIds.isEmpty() ||
            notices.any { it.predictionId == prediction.id }) return LifeInterventionDecision.NO_ACTION
        val local = now.atZone(zone)
        val hour = local.toLocalTime()
        val quiet = when {
            settings.quietFrom < settings.quietUntil -> hour >= settings.quietFrom && hour < settings.quietUntil
            settings.quietFrom > settings.quietUntil -> hour >= settings.quietFrom || hour < settings.quietUntil
            else -> false
        }
        if (quiet || settings.mutedUntil?.isAfter(now) == true) return LifeInterventionDecision.DEFER
        val dailyCount = notices.count { it.at.atZone(zone).toLocalDate() == local.toLocalDate() }
        if (dailyCount >= settings.dailyBudget ||
            notices.any { it.kind == prediction.kind && it.at > now.minus(Duration.ofHours(4)) })
            return LifeInterventionDecision.DEFER
        return if (prediction.needsConfirmation) LifeInterventionDecision.REQUEST_CONFIRMATION else LifeInterventionDecision.SUGGEST
    }
}

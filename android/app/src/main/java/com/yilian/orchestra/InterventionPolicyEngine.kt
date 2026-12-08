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
        return decideNotice(prediction.kind, prediction.id, prediction.evidenceIds.isNotEmpty(),
            prediction.needsConfirmation, settings, now, zone, notices)
    }

    fun decideNotice(
        kind: LifeFindingKind, id: String, hasEvidence: Boolean, needsConfirmation: Boolean,
        settings: LifeInterventionSettings, now: Instant, zone: ZoneId, notices: List<LifeNotice>,
        reopening: Boolean = false,
    ): LifeInterventionDecision {
        val alreadyShown = notices.any { it.predictionId == id }
        if (settings.paused || kind in settings.disabled || !hasEvidence ||
            (alreadyShown && !reopening)) return LifeInterventionDecision.NO_ACTION
        val local = now.atZone(zone)
        val hour = local.toLocalTime()
        val quiet = when {
            settings.quietFrom < settings.quietUntil -> hour >= settings.quietFrom && hour < settings.quietUntil
            settings.quietFrom > settings.quietUntil -> hour >= settings.quietFrom || hour < settings.quietUntil
            else -> false
        }
        if (quiet || settings.mutedUntil?.isAfter(now) == true) return LifeInterventionDecision.DEFER
        val dailyCount = notices.count { it.at.atZone(zone).toLocalDate() == local.toLocalDate() }
        if (!alreadyShown && (dailyCount >= settings.dailyBudget ||
            notices.any { it.kind == kind && it.at > now.minus(Duration.ofHours(4)) }))
            return LifeInterventionDecision.DEFER
        return if (needsConfirmation) LifeInterventionDecision.REQUEST_CONFIRMATION else LifeInterventionDecision.SUGGEST
    }
}

package com.yilian.orchestra

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal val ALL_LIFE_DOMAINS = lifeDomainMask(LifeDomain.entries)
internal fun lifeDomainMask(domains: Iterable<LifeDomain>) = domains.fold(0) { mask, domain -> mask or (1 shl domain.ordinal) }

internal data class LifeAnalysisView(
    val snapshot: LifeSnapshot,
    val baselines: List<RoutineBaseline>,
    val findings: List<LifePrediction>,
    val at: Instant,
)

internal object LifeAnalysisCoordinator {
    private data class Cache(
        val profile: String,
        val generation: Long,
        val zone: ZoneId,
        val nextReview: Instant,
        val preferences: List<LifePreference>,
        val result: LifeAnalysisView,
    )

    private val lock = Mutex()
    private var cache: Cache? = null

    suspend fun evaluate(
        store: LifeTwinStore,
        now: Instant = Instant.now(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): LifeAnalysisView = withContext(Dispatchers.Default) {
        lock.withLock {
            evaluateLocked(store, now, zone)
        }
    }

    private suspend fun evaluateLocked(store: LifeTwinStore, now: Instant, zone: ZoneId): LifeAnalysisView {
        while (true) {
            val stamp = store.analysisStamp()
            val prefs = store.linkedPreferences()
            val last = cache?.takeIf { it.profile == store.profile && it.zone == zone && now >= it.result.at }
            val fresh = last != null && now < last.nextReview
            if (fresh && last.generation == stamp.generation && last.preferences == prefs) return last.result
            val data = store.snapshot(now)
            // Taking a snapshot can retire expired records and advance the input generation.
            if (store.analysisStamp().generation != stamp.generation) continue
            val dirty = if (fresh && last.generation <= stamp.generation) stamp.dirtyDomains else ALL_LIFE_DOMAINS
            val domains = LifeDomain.entries.filter { dirty and (1 shl it.ordinal) != 0 }.toSet()
            val prior = if (fresh) last.result.baselines.filter { it.domain !in domains } else emptyList()
            val baselines = prior + TemporalFeatureEngine.analyze(data.events.filter { it.domain in domains }, now, data.coverage)
            val relations = if (fresh && dirty == 0) data.relations.filter {
                it.status != LifeRelationStatus.REVOKED && it.validUntil > now
            } else LifeRelationDiscovery.discover(data.events, now)
            val recordedRelations = data.relations.associateBy(LifeRelationCandidate::id)
            val currentRelations = relations.map { observed ->
                recordedRelations[observed.id]?.takeIf {
                    it.evidenceIds == observed.evidenceIds && it.validUntil == observed.validUntil &&
                        it.explanation == observed.explanation && it.status != LifeRelationStatus.REVOKED
                } ?: observed
            }
            val candidates = LifeForecastEngine.evaluate(data.copy(relations = currentRelations), now, zone)
                .filter { it.evidenceIds.isNotEmpty() }
            val settings = data.interventions
            val displayed = candidates.filter { it.kind !in settings.disabled }
                .filterNot { settings.paused || settings.mutedUntil?.isAfter(now) == true }
            if (!store.completeAnalysis(stamp.generation, now, displayed, relations)) continue
            val next = (data.events.mapNotNull(LifeEvent::retentionUntil) +
                displayed.flatMap { row -> row.options.mapNotNull(LifePredictionOption::at) } +
                listOfNotNull(settings.mutedUntil)).filter { it > now }.minOrNull()
            val result = LifeAnalysisView(data.copy(relations = store.relations()), baselines, displayed, now)
            cache = Cache(store.profile, stamp.generation, zone,
                minOf(now.plus(Duration.ofMinutes(15)), next ?: Instant.MAX), prefs, result)
            return result
        }
    }

    fun request(context: Context, profile: String) {
        val task = OneTimeWorkRequestBuilder<LifeAnalysisWorker>()
            .setInitialDelay(2, TimeUnit.SECONDS)
            .setInputData(workDataOf("profile" to profile))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "life-twin-analysis-${lifeStableId(profile)}", ExistingWorkPolicy.APPEND_OR_REPLACE, task,
        )
    }

    suspend fun publishIfEligible(context: Context, store: LifeTwinStore, view: LifeAnalysisView) {
        if (!view.snapshot.interventions.notificationOptIn) return
        val notifications = context.getSystemService(NotificationManager::class.java)
        if (!notifications.areNotificationsEnabled()) return
        val channel = "life.twin.suggestions"
        notifications.createNotificationChannel(NotificationChannel(channel, "生活孪生建议", NotificationManager.IMPORTANCE_DEFAULT))
        if (notifications.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return
        val now = Instant.now()
        val zone = ZoneId.systemDefault()
        val next = view.findings.firstOrNull { candidate ->
            InterventionPolicyEngine.decide(candidate, view.snapshot.interventions, now, zone,
                view.snapshot.notices) in setOf(LifeInterventionDecision.SUGGEST, LifeInterventionDecision.REQUEST_CONFIRMATION)
        } ?: return
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).setAction(OPEN_LIFE_TWIN),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        store.publishNotice(next, now, zone) {
            val notice = Notification.Builder(context, channel).setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("有新的生活建议").setContentText("打开万象序查看依据和可选方案")
                .setVisibility(Notification.VISIBILITY_PRIVATE).setAutoCancel(true).setOnlyAlertOnce(true)
                .setContentIntent(open).build()
            notifications.notify(next.id, 0, notice)
        }
    }
}

internal const val OPEN_LIFE_TWIN = "com.yilian.orchestra.OPEN_LIFE_TWIN"

class LifeAnalysisWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val sync = OrchestraSync.get(applicationContext)
        val session = sync.sessions.load()
        val profile = lifeTwinProfile(session)
        if (inputData.getString("profile") != profile) return Result.success()
        val store = sync.lifeTwin(profile, session)
        val view = LifeAnalysisCoordinator.evaluate(store)
        if (lifeTwinProfile(sync.sessions.load()) == profile) {
            LifeAnalysisCoordinator.publishIfEligible(applicationContext, store, view)
            LifeCollectionWorker.maintain(applicationContext, view.snapshot)
        }
        return Result.success()
    }
}

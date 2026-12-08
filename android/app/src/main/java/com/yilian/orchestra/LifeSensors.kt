package com.yilian.orchestra

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

internal fun lifeTwinProfile(session: Session?) = microRipplePartition(BuildConfig.API_URL, session?.userId)

internal fun lifeStableId(reference: String): String = UUID.nameUUIDFromBytes(reference.toByteArray(Charsets.UTF_8)).toString()

internal fun Context.lifeCalendarAllowed() =
    ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

@Suppress("DEPRECATION")
internal fun Context.lifeUsageAllowed(): Boolean = Build.VERSION.SDK_INT >= 28 &&
    getSystemService(AppOpsManager::class.java).checkOpNoThrow(
        AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName,
    ) == AppOpsManager.MODE_ALLOWED

internal interface LifeSensorAdapter {
    val source: LifeSource
    suspend fun collect(now: Instant, zone: ZoneId): List<LifeEvent>
}

internal class CalendarLifeSensor(private val context: Context) : LifeSensorAdapter {
    override val source = LifeSource.LOCAL_AGENDA

    override suspend fun collect(now: Instant, zone: ZoneId): List<LifeEvent> = withContext(Dispatchers.IO) {
        val scopeEnd = now.atZone(zone).toLocalDate().plusDays(15).atStartOfDay(zone).toInstant()
        val columns = arrayOf(
            CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
            CalendarContract.Events.TITLE, CalendarContract.Events.ALL_DAY, CalendarContract.Events.STATUS,
            CalendarContract.Events.AVAILABILITY, CalendarContract.Events.EVENT_TIMEZONE,
        )
        CalendarContract.Instances.query(context.contentResolver, columns, now.toEpochMilli(), scopeEnd.toEpochMilli())
            ?.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val start = Instant.ofEpochMilli(cursor.getLong(1))
                        val end = Instant.ofEpochMilli(cursor.getLong(2))
                        if (end <= maxOf(now, start) || cursor.getInt(4) != 0 ||
                            cursor.getInt(5) == CalendarContract.Events.STATUS_CANCELED ||
                            cursor.getInt(6) == CalendarContract.Events.AVAILABILITY_FREE
                        ) continue
                        val reference = "calendar:" + cursor.getLong(0) + ":" + start
                        val eventZone = cursor.getString(7)?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: zone
                        add(LifeEvent(
                            lifeStableId(reference), LifeDomain.SCHEDULE, LifeEventTypes.AGENDA, start, now, eventZone,
                            source, reference, LifeEvidence.PLANNED, LifeEventShape.INTERVAL, end,
                            label = cursor.getString(3)?.trim()?.ifEmpty { null } ?: "系统日历安排",
                            retentionUntil = end.plus(90, ChronoUnit.DAYS),
                        ))
                    }
                }
            } ?: error("系统日历暂不可读取。")
    }
}

internal class UsageLifeSensor(private val context: Context) : LifeSensorAdapter {
    override val source = LifeSource.APP_USAGE

    override suspend fun collect(now: Instant, zone: ZoneId): List<LifeEvent> = withContext(Dispatchers.IO) {
        val manager = context.getSystemService(UsageStatsManager::class.java)
        val events = manager.queryEvents(now.minus(3, ChronoUnit.DAYS).toEpochMilli(), now.toEpochMilli())
            ?: error("设备未解锁，应用使用记录暂不可读取。")
        val event = UsageEvents.Event()
        val transitions = sequence {
            while (events.hasNextEvent() && events.getNextEvent(event)) {
                val kind = when (event.eventType) {
                    UsageEvents.Event.SCREEN_INTERACTIVE -> ScreenTransitionKind.ACTIVE
                    UsageEvents.Event.SCREEN_NON_INTERACTIVE -> ScreenTransitionKind.INACTIVE
                    UsageEvents.Event.DEVICE_SHUTDOWN, UsageEvents.Event.DEVICE_STARTUP -> ScreenTransitionKind.RESET
                    else -> continue
                }
                yield(ScreenTransition(Instant.ofEpochMilli(event.timeStamp), kind))
            }
        }
        screenUsageIntervals(transitions).map { (start, end) ->
            val reference = "screen:$start/$end"
            LifeEvent(
                lifeStableId(reference), LifeDomain.DIGITAL, LifeEventTypes.APP_USAGE, start, now, zone,
                source, reference, LifeEvidence.PROXY_OBSERVATION, LifeEventShape.INTERVAL, end,
                value = Duration.between(start, end).toMillis() / 60_000.0, unit = "minutes",
                label = "本机屏幕可交互", retentionUntil = start.plus(180, ChronoUnit.DAYS),
            )
        }
    }
}

internal class LifeEventCollector(private val context: Context, private val store: LifeTwinStore) {
    suspend fun collectCalendar(): Int {
        val sensor = CalendarLifeSensor(context)
        if (store.consent(sensor.source)?.enabled != true) return 0
        if (!context.lifeCalendarAllowed()) {
            store.reconcileAgenda("calendar:", emptyList())
            return 0
        }
        val now = Instant.now()
        val events = sensor.collect(now, ZoneId.systemDefault())
        store.recordCoverage(sensor.source, listOf(ObservationCoverage(sensor.source, now, now, CoverageStatus.OBSERVED, now)), now)
        return store.reconcileAgenda("calendar:", events)
    }

    suspend fun collectUsage(): Int {
        val sensor = UsageLifeSensor(context)
        if (store.consent(sensor.source)?.enabled != true) return 0
        if (!context.lifeUsageAllowed()) {
            store.setConsent(sensor.source, false)
            return 0
        }
        val now = Instant.now()
        val events = try {
            sensor.collect(now, ZoneId.systemDefault())
        } catch (unavailable: IllegalStateException) {
            store.recordCoverage(sensor.source,
                listOf(ObservationCoverage(sensor.source, now, now, CoverageStatus.UNAVAILABLE, now)), now)
            throw unavailable
        }
        val observed = events.mapNotNull { event ->
            event.endedAt?.let { ObservationCoverage(sensor.source, event.occurredAt, it, CoverageStatus.OBSERVED, now) }
        }
        store.recordCoverage(sensor.source, observed, now)
        return store.recordAll(events)
    }
}

class LifeCollectionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val sync = OrchestraSync.get(applicationContext)
        val session = sync.sessions.load()
        val profile = lifeTwinProfile(session)
        val store = sync.lifeTwin(profile, session)
        val collector = LifeEventCollector(applicationContext, store)
        var retry = false
        try {
            collector.collectUsage()
        } catch (_: SecurityException) {
            retry = true
        } catch (_: IllegalStateException) {
            retry = true
        }
        try {
            collector.collectCalendar()
        } catch (_: SecurityException) {
            retry = true
        } catch (_: IllegalStateException) {
            retry = true
        }
        refreshSelectedAssistantEntries(store, sync.assistantDao.entries(assistantProfile(session)).first())
        val view = LifeAnalysisCoordinator.evaluate(store)
        if (lifeTwinProfile(sync.sessions.load()) == profile)
            LifeAnalysisCoordinator.publishIfEligible(applicationContext, store, view)
        PersonalFabric(applicationContext).resume(profile)
        maintain(applicationContext, view.snapshot)
        return if (retry) Result.retry() else Result.success()
    }

    companion object {
        internal fun maintain(context: Context, snapshot: LifeSnapshot) {
            if (snapshot.events.isNotEmpty() || snapshot.consents.any {
                    it.enabled && it.source in setOf(LifeSource.APP_USAGE, LifeSource.LOCAL_AGENDA)
                }) schedule(context)
            else WorkManager.getInstance(context).cancelUniqueWork("life-twin-collect-local")
        }

        internal fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<LifeCollectionWorker>(30, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "life-twin-collect-local", ExistingPeriodicWorkPolicy.UPDATE, request,
            )
        }

        internal fun requestForeground(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                "life-twin-foreground-refresh", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<LifeCollectionWorker>().build(),
            )
        }
    }
}

internal fun AssistantEntry.asLifeAgenda(now: Instant): LifeEvent? {
    if (status != "active" || type !in setOf("agenda", "task", "event", "schedule")) return null
    val start = startAt?.let { runCatching { OffsetDateTime.parse(it) }.getOrNull() } ?: return null
    val end = endAt?.let { runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull() } ?: return null
    if (end <= start.toInstant()) return null
    val task = type == "task"
    val reference = "assistant:$id"
    return LifeEvent(
        lifeStableId(reference), if (task) LifeDomain.WORK else LifeDomain.SCHEDULE,
        if (task) LifeEventTypes.TASK else LifeEventTypes.AGENDA, start.toInstant(), now, start.offset,
        LifeSource.LOCAL_AGENDA, reference, LifeEvidence.PLANNED, LifeEventShape.INTERVAL, end, label = title,
    )
}

internal suspend fun refreshSelectedAssistantEntries(store: LifeTwinStore, entries: List<AssistantEntry>) {
    if (store.consent(LifeSource.LOCAL_AGENDA)?.enabled != true) return
    val current = store.selectedAssistantReferences()
    val now = Instant.now()
    val selected = entries.filter { "assistant:" + it.id in current }.mapNotNull { it.asLifeAgenda(now) }
    store.reconcileAgenda("assistant:", selected)
}

internal fun SpendingRow.asLifeSpendingEvent(now: Instant): LifeEvent {
    require(time.toInstant() <= now) { "消费记录或预算声明时间晚于当前时间。" }
    val reference = "spending:$id"
    return LifeEvent(
        lifeStableId(reference), LifeDomain.SPENDING, kind, time.toInstant(), now, time.offset,
        LifeSource.SPENDING_IMPORT, reference, LifeEvidence.USER_REPORTED, value = amount.toDouble(),
        unit = currency, label = label.ifBlank { category.ifBlank { "月度总预算" } }, category = category.ifBlank { null },
    )
}

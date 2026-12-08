package com.yilian.orchestra

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import java.time.Instant
import java.time.LocalTime
import java.time.temporal.ChronoUnit
import java.time.ZoneId
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject

@Entity(tableName = "life_twin_events", primaryKeys = ["profile", "id"])
data class LifeEventRow(
    val profile: String,
    val id: String,
    val source: String,
    val reference: String,
    val payload: String?,
    val corrected: Boolean,
)

@Entity(tableName = "life_twin_records", primaryKeys = ["profile", "type", "id"])
data class LifeRecordRow(val profile: String, val type: String, val id: String, val payload: String)

@Entity(tableName = "life_twin_analysis")
data class LifeAnalysisStamp(
    @PrimaryKey val profile: String,
    val generation: Long,
    val completedGeneration: Long,
    val dirtyDomains: Int,
    val evaluatedAt: String?,
    val modelVersion: String?,
    val activeIds: String,
)

@Dao
interface LifeTwinDao {
    @Query("SELECT * FROM life_twin_events WHERE profile = :profile")
    suspend fun events(profile: String): List<LifeEventRow>

    @Query("SELECT * FROM life_twin_events WHERE profile = :profile AND id = :id")
    suspend fun event(profile: String, id: String): LifeEventRow?

    @Query("SELECT id FROM life_twin_events WHERE profile = :profile AND id IN (:ids)")
    suspend fun existingEvents(profile: String, ids: List<String>): List<String>

    @Query("SELECT * FROM life_twin_events WHERE profile = :profile AND id IN (:ids)")
    suspend fun eventsById(profile: String, ids: List<String>): List<LifeEventRow>

    @Query("SELECT * FROM life_twin_events WHERE profile = :profile AND source = 'local_agenda' AND reference LIKE :prefix || '%'")
    suspend fun agendaEvents(profile: String, prefix: String): List<LifeEventRow>

    @Upsert
    suspend fun saveEvents(rows: List<LifeEventRow>)

    @Query("DELETE FROM life_twin_events WHERE profile = :profile AND id IN (:ids)")
    suspend fun removeEvents(profile: String, ids: List<String>)

    @Query("DELETE FROM life_twin_events WHERE profile = :profile")
    suspend fun clearEvents(profile: String)

    @Query("SELECT * FROM life_twin_records WHERE profile = :profile")
    suspend fun records(profile: String): List<LifeRecordRow>

    @Query("SELECT * FROM life_twin_records WHERE profile = :profile AND type = :type AND id = :id")
    suspend fun record(profile: String, type: String, id: String): LifeRecordRow?

    @Upsert
    suspend fun saveRecord(row: LifeRecordRow)

    @Query("DELETE FROM life_twin_records WHERE profile = :profile AND type = :type AND id = :id")
    suspend fun removeRecord(profile: String, type: String, id: String)

    @Query("DELETE FROM life_twin_records WHERE profile = :profile")
    suspend fun clearRecords(profile: String)

    @Query("SELECT * FROM life_twin_records WHERE profile = :profile AND type = :type")
    suspend fun recordsByType(profile: String, type: String): List<LifeRecordRow>

    @Query("SELECT * FROM life_twin_analysis WHERE profile = :profile")
    suspend fun analysis(profile: String): LifeAnalysisStamp?

    @Query("SELECT * FROM life_twin_analysis WHERE profile = :profile")
    fun observeAnalysis(profile: String): Flow<LifeAnalysisStamp?>

    @Upsert
    suspend fun saveAnalysis(row: LifeAnalysisStamp)
}

internal fun createLifeTwinAnalysisTable(db: SupportSQLiteDatabase) {
    db.execSQL("""CREATE TABLE life_twin_analysis (
        profile TEXT NOT NULL PRIMARY KEY, generation INTEGER NOT NULL,
        completedGeneration INTEGER NOT NULL, dirtyDomains INTEGER NOT NULL,
        evaluatedAt TEXT, modelVersion TEXT, activeIds TEXT NOT NULL
    )""")
}

internal fun createLifeTwinTables(db: SupportSQLiteDatabase) {
    db.execSQL(
        """CREATE TABLE life_twin_events (
            profile TEXT NOT NULL, id TEXT NOT NULL, source TEXT NOT NULL, reference TEXT NOT NULL,
            payload TEXT, corrected INTEGER NOT NULL, PRIMARY KEY(profile, id)
        )""",
    )
    db.execSQL(
        """CREATE TABLE life_twin_records (
            profile TEXT NOT NULL, type TEXT NOT NULL, id TEXT NOT NULL, payload TEXT NOT NULL,
            PRIMARY KEY(profile, type, id)
        )""",
    )
}

internal class LifeTwinStore(
    private val database: PrivateDatabase,
    internal val profile: String,
    private val personalModel: (() -> PersonalModel)? = null,
    private val requestAnalysis: (() -> Unit)? = null,
) {
    private val dao = database.lifeTwinDao()

    fun observeAnalysis() = dao.observeAnalysis(profile)

    suspend fun analysisStamp() = database.withTransaction { currentStamp() }

    fun linkedPreferences() = personalModel?.invoke()?.let(::compatibilityPreferences).orEmpty()

    private suspend fun currentStamp() = dao.analysis(profile) ?: LifeAnalysisStamp(
        profile, 0, -1, ALL_LIFE_DOMAINS, null, null, "[]",
    )

    private suspend fun changed(domains: Iterable<LifeDomain> = LifeDomain.entries) {
        val stamp = currentStamp()
        dao.saveAnalysis(stamp.copy(generation = stamp.generation + 1, dirtyDomains = stamp.dirtyDomains or lifeDomainMask(domains)))
        requestAnalysis?.invoke()
    }

    suspend fun completeAnalysis(
        generation: Long, now: Instant, findings: List<LifePrediction>, candidates: List<LifeRelationCandidate>,
    ): Boolean = database.withTransaction {
        val stamp = currentStamp()
        if (stamp.generation != generation) return@withTransaction false
        val active = findings.mapTo(linkedSetOf(), LifePrediction::id)
        for (finding in findings) {
            savePrediction(finding)
            val status = dao.record(profile, "prediction_lifecycle", finding.id)?.json()?.toLifecycle()
            if (status == null || status.stage in setOf(LifePredictionStage.EXPIRED, LifePredictionStage.INVALIDATED))
                markPrediction(finding.id, LifePredictionStage.PENDING, now)
        }
        for (id in stringList(JSONArray(stamp.activeIds)).filterNot { it in active }) {
            val status = dao.record(profile, "prediction_lifecycle", id)?.json()?.toLifecycle()
            val previous = dao.record(profile, "prediction", id)?.json()?.toPrediction()
            if (previous != null && (status == null || status.stage in setOf(LifePredictionStage.PENDING, LifePredictionStage.SEEN))) {
                val expired = previous.options.mapNotNull(LifePredictionOption::at).any { it <= now } ||
                    (previous.windowEnd > previous.evaluatedAt && previous.windowEnd <= now)
                markPrediction(id, if (expired) LifePredictionStage.EXPIRED else LifePredictionStage.INVALIDATED,
                    now, if (expired) "window_ended" else "no_longer_applicable")
                val phase = if (expired) FabricActionPhase.EXPIRED else FabricActionPhase.PLAN_CHANGED
                database.personalFabricDao().closeUnapproved(profile, id, phase.name)
            }
        }
        reconcileRelations(candidates)
        dao.saveAnalysis(stamp.copy(completedGeneration = generation, dirtyDomains = 0,
            evaluatedAt = now.toString(), modelVersion = LIFE_MODEL_VERSION,
            activeIds = JSONArray(findings.map(LifePrediction::id)).toString()))
        true
    }

    suspend fun consent(source: LifeSource): LifeConsent? =
        dao.record(profile, "consent", source.wire)?.json()?.toConsent()

    suspend fun setConsent(source: LifeSource, enabled: Boolean, at: Instant = Instant.now()) = database.withTransaction {
        if (consent(source)?.enabled == enabled) return@withTransaction
        save("consent", source.wire, LifeConsent(source, enabled, at).encode())
        if (!enabled) {
            val sourceRows = dao.events(profile).filter { it.source == source.wire }
            removeRows(sourceRows, tombstone = false)
            dao.recordsByType(profile, "coverage").filter { it.json().getString("source") == source.wire }
                .forEach { dao.removeRecord(profile, "coverage", it.id) }
            saveCoverage(ObservationCoverage(source, at, at, CoverageStatus.REVOKED, at))
        }
        changed()
    }

    suspend fun record(event: LifeEvent): Boolean = recordAll(listOf(event)) == 1

    suspend fun recordAll(events: List<LifeEvent>): Int = database.withTransaction {
        val existing = events.map(LifeEvent::eventId).distinct().chunked(500)
            .flatMap { dao.existingEvents(profile, it) }.toHashSet()
        val grants = grants()
        val rows = events.filter { event ->
            canRecordLifeEvent(event, grants[event.sourceType]) && existing.add(event.eventId)
        }
        if (rows.isNotEmpty()) {
            dao.saveEvents(rows.map { it.row() })
            changed(rows.map(LifeEvent::domain).distinct())
        }
        rows.size
    }

    suspend fun correct(event: LifeEvent): Boolean = database.withTransaction {
        val current = dao.event(profile, event.eventId) ?: return@withTransaction false
        if (current.payload == null || current.source != event.sourceType.wire || current.reference != event.sourceReference ||
            !canRecordLifeEvent(event, consent(event.sourceType))
        ) return@withTransaction false
        dao.saveEvents(listOf(event.row(corrected = true)))
        clearDerived(setOf(event.eventId), removeLinks = false)
        changed(listOf(event.domain, JSONObject(current.payload).toEvent().domain))
        true
    }

    suspend fun reconcileAgenda(prefix: String, events: List<LifeEvent>): Int = database.withTransaction {
        require(prefix.isNotBlank() && events.all { it.sourceType == LifeSource.LOCAL_AGENDA && it.sourceReference.startsWith(prefix) })
        if (consent(LifeSource.LOCAL_AGENDA)?.enabled != true) return@withTransaction 0
        val scoped = dao.agendaEvents(profile, prefix)
        val current = (scoped + events.map(LifeEvent::eventId).chunked(500)
            .flatMap { dao.eventsById(profile, it) }).associateBy(LifeEventRow::id)
        val incoming = events.associateBy(LifeEvent::eventId)
        val retired = scoped.filter { row ->
            row.payload != null && !row.corrected && row.id !in incoming
        }
        removeRows(retired, tombstone = false)
        val updated = incoming.values.mapNotNull { event ->
            val row = current[event.eventId] ?: return@mapNotNull event.row()
            if (row.payload == null || row.corrected || row.source != event.sourceType.wire ||
                row.reference != event.sourceReference
            ) return@mapNotNull null
            val previous = JSONObject(row.payload).toEvent()
            if (previous.copy(observedAt = event.observedAt) == event) null else event.row()
        }
        dao.saveEvents(updated)
        clearDerived(updated.filter { it.id in current }.mapTo(hashSetOf(), LifeEventRow::id), removeLinks = false)
        if (updated.isNotEmpty()) changed(updated.mapNotNull { it.payload?.let(::JSONObject)?.toEvent()?.domain })
        updated.size
    }

    suspend fun selectedAssistantReferences(): Set<String> =
        dao.agendaEvents(profile, "assistant:").filter { it.payload != null }.mapTo(hashSetOf(), LifeEventRow::reference)

    suspend fun deleteEvent(eventId: String): Boolean = database.withTransaction {
        val current = dao.event(profile, eventId)?.takeIf { it.payload != null } ?: return@withTransaction false
        removeRows(listOf(current), tombstone = true)
        true
    }

    suspend fun deleteSource(source: LifeSource): Int = database.withTransaction {
        val rows = dao.events(profile).filter { it.source == source.wire && it.payload != null }
        removeRows(rows, tombstone = true)
        rows.size
    }

    suspend fun saveState(state: LifeState): Boolean = saveLinked("state", state.id, state.encode(), state.evidenceIds)
    suspend fun savePreference(preference: LifePreference): Boolean =
        saveLinked("preference", preference.id, preference.encode(), preference.evidenceIds)
    suspend fun saveDependency(dependency: LifeDependency): Boolean =
        saveLinked("dependency", dependency.id, dependency.encode(), dependency.evidenceIds)
    suspend fun saveKnowledge(knowledge: LifeKnowledge): Boolean =
        saveLinked("knowledge", knowledge.id, knowledge.encode(), knowledge.evidenceIds)

    suspend fun deleteState(id: String) = deleteInput("state", id)
    suspend fun deletePreference(id: String) = deleteInput("preference", id)
    suspend fun deleteDependency(id: String) = deleteInput("dependency", id)
    suspend fun deleteKnowledge(id: String) = deleteInput("knowledge", id)

    private suspend fun deleteInput(type: String, id: String) = database.withTransaction {
        if (dao.record(profile, type, id) == null) return@withTransaction
        dao.removeRecord(profile, type, id)
        changed(emptyList())
    }

    suspend fun recordCoverage(source: LifeSource, windows: List<ObservationCoverage>, now: Instant) = database.withTransaction {
        if (consent(source)?.enabled != true) return@withTransaction
        val stale = now.minus(LIFE_HISTORY_DAYS + 1, ChronoUnit.DAYS)
        dao.recordsByType(profile, "coverage").filter { it.json().instant("checked_at") < stale }
            .forEach { dao.removeRecord(profile, "coverage", it.id) }
        val changedWindows = windows.map { saveCoverage(it) }.any { it }
        if (changedWindows) changed(when (source) {
            LifeSource.APP_USAGE -> listOf(LifeDomain.DIGITAL)
            LifeSource.LOCAL_AGENDA -> listOf(LifeDomain.SCHEDULE, LifeDomain.WORK)
            else -> emptyList()
        })
    }

    private suspend fun saveCoverage(coverage: ObservationCoverage): Boolean {
        val id = "${coverage.source.wire}:${coverage.status}:${coverage.start}:${coverage.end}"
        if (dao.record(profile, "coverage", id) != null) return false
        save("coverage", id, coverage.encode())
        return true
    }

    suspend fun savePrediction(prediction: LifePrediction): Boolean = database.withTransaction {
        val existing = dao.record(profile, "prediction", prediction.id)
        if (existing != null) return@withTransaction true
        saveLinked("prediction", prediction.id, prediction.encode(), prediction.evidenceIds)
    }

    suspend fun labelPrediction(predictionId: String, outcome: LifeOutcome): Boolean = database.withTransaction {
        require(outcome.label.isNotBlank() && outcome.evidenceIds.isNotEmpty()) { "请提供实际结果和对应证据。" }
        val record = dao.record(profile, "prediction", predictionId)?.json()?.toPrediction() ?: return@withTransaction false
        require(outcome.at >= record.evaluatedAt) { "结果时间须晚于预测时间。" }
        val events = outcome.evidenceIds.mapNotNull { dao.event(profile, it)?.payload?.let { data -> JSONObject(data).toEvent() } }
        if (events.size != outcome.evidenceIds.size || events.any {
                (it.evidenceKind != LifeEvidence.OUTCOME && it.evidenceKind != LifeEvidence.DIRECT_OBSERVATION) ||
                    it.occurredAt < record.evaluatedAt || it.occurredAt > outcome.at
            }
        ) return@withTransaction false
        save("prediction", predictionId, record.copy(outcome = outcome).encode())
        markPrediction(predictionId, LifePredictionStage.EXECUTED, outcome.at)
        changed(emptyList())
        true
    }

    suspend fun addFeedback(feedback: LifeFeedback): Boolean = database.withTransaction {
        if (dao.record(profile, "prediction", feedback.predictionId) == null) return@withTransaction false
        save("feedback", feedback.id, feedback.encode())
        when (feedback.kind) {
            LifeFeedbackKind.ACCEPTED -> markPrediction(feedback.predictionId, LifePredictionStage.AUTHORIZED, feedback.at)
            LifeFeedbackKind.DECLINED, LifeFeedbackKind.NOT_APPLICABLE, LifeFeedbackKind.BAD_TIMING ->
                markPrediction(feedback.predictionId, LifePredictionStage.DECLINED, feedback.at, feedback.kind.lifeWire)
            else -> Unit
        }
        changed(emptyList())
        true
    }

    suspend fun viewPrediction(id: String, now: Instant = Instant.now()) = database.withTransaction {
        val row = dao.record(profile, "prediction_lifecycle", id)?.json()?.toLifecycle()
        if (row?.stage == LifePredictionStage.PENDING) markPrediction(id, LifePredictionStage.SEEN, now)
    }

    private suspend fun markPrediction(id: String, stage: LifePredictionStage, now: Instant, reason: String? = null) =
        save("prediction_lifecycle", id, LifePredictionLifecycle(id, stage, now, reason).encode())

    internal suspend fun fabricPlanBlock(findingId: String, approving: Boolean): FabricActionPhase? {
        val prediction = dao.record(profile, "prediction", findingId)?.json()?.toPrediction()
            ?: return FabricActionPhase.PLAN_CHANGED
        val lifecycle = dao.record(profile, "prediction_lifecycle", findingId)?.json()?.toLifecycle()
        if (lifecycle?.stage == LifePredictionStage.DECLINED) return FabricActionPhase.CANCELLED
        if (approving && lifecycle?.stage == LifePredictionStage.EXPIRED) return FabricActionPhase.EXPIRED
        if (approving && lifecycle?.stage == LifePredictionStage.INVALIDATED) return FabricActionPhase.PLAN_CHANGED
        val settings = dao.record(profile, "interventions", "settings")?.json()?.toInterventions()
        if (settings?.disabled?.contains(prediction.kind) == true) return FabricActionPhase.CANCELLED
        if (approving && (settings?.paused == true || dao.recordsByType(profile, "preference").any {
                val preference = it.json().toPreference()
                preference.key == LifePreferenceKeys.PAUSE_SUGGESTIONS && preference.enabled
            })) return FabricActionPhase.CANCELLED
        return null
    }

    suspend fun saveInterventions(settings: LifeInterventionSettings) = database.withTransaction {
        require(settings.dailyBudget in 0..5)
        save("interventions", "settings", settings.encode())
        changed(emptyList())
    }

    suspend fun interventionSettings(): LifeInterventionSettings =
        dao.record(profile, "interventions", "settings")?.json()?.toInterventions() ?: LifeInterventionSettings()

    suspend fun relations(): List<LifeRelationCandidate> =
        dao.recordsByType(profile, "relation").map { it.json().toRelation() }

    private suspend fun reconcileRelations(candidates: List<LifeRelationCandidate>) {
        val byId = relations().associateBy(LifeRelationCandidate::id)
        for (candidate in candidates) {
            val existing = byId[candidate.id]
            if (existing == null) {
                save("relation", candidate.id, candidate.encode())
                continue
            }
            if (existing.evidenceIds == candidate.evidenceIds && existing.explanation == candidate.explanation &&
                existing.validUntil == candidate.validUntil && existing.status != LifeRelationStatus.REVOKED) continue
            val status = if (existing.status == LifeRelationStatus.REJECTED) existing.status else LifeRelationStatus.PROPOSED
            save("relation", candidate.id, candidate.copy(discoveredAt = existing.discoveredAt,
                status = status, version = existing.version + 1).encode())
        }
        val active = candidates.mapTo(hashSetOf(), LifeRelationCandidate::id)
        for (previous in byId.values) {
            if (previous.id in active || previous.status in setOf(LifeRelationStatus.REVOKED, LifeRelationStatus.REJECTED)) continue
            save("relation", previous.id, previous.copy(status = LifeRelationStatus.REVOKED,
                version = previous.version + 1).encode())
        }
    }

    suspend fun reviewRelation(id: String, version: Int, confirm: Boolean, now: Instant = Instant.now()): Boolean =
        database.withTransaction {
            val row = dao.record(profile, "relation", id)?.json()?.toRelation() ?: return@withTransaction false
            if (row.version != version || row.status != LifeRelationStatus.PROPOSED || row.validUntil <= now)
                return@withTransaction false
            if (row.evidenceIds.any { dao.event(profile, it)?.payload == null }) return@withTransaction false
            save("relation", id, row.copy(status = if (confirm) LifeRelationStatus.CONFIRMED else LifeRelationStatus.REJECTED,
                version = version + 1).encode())
            changed(emptyList())
            true
        }

    suspend fun publishNotice(
        prediction: LifePrediction, now: Instant, zone: ZoneId, publish: () -> Unit,
    ) = database.withTransaction {
        val stamp = currentStamp()
        if (stamp.completedGeneration != stamp.generation || prediction.id !in stringList(JSONArray(stamp.activeIds)))
            return@withTransaction
        val settings = interventionSettings()
        if (!settings.notificationOptIn) return@withTransaction
        val notices = dao.recordsByType(profile, "notice").map { it.json().toNotice() }
        val decision = InterventionPolicyEngine.decide(prediction, settings, now, zone, notices)
        if (decision != LifeInterventionDecision.SUGGEST && decision != LifeInterventionDecision.REQUEST_CONFIRMATION)
            return@withTransaction
        publish()
        save("notice", prediction.id, LifeNotice(prediction.id, prediction.kind, now).encode())
    }

    suspend fun presentBehaviorNotice(id: String, evidence: List<String>, now: Instant, zone: ZoneId): Boolean =
        database.withTransaction {
            val kind = LifeFindingKind.TREND_CHANGE
            val notices = dao.recordsByType(profile, "notice").map { it.json().toNotice() }
            val hasEvidence = evidence.isNotEmpty() && evidence.all { dao.event(profile, it)?.payload != null }
            val decision = InterventionPolicyEngine.decideNotice(kind, id, hasEvidence, false,
                interventionSettings(), now, zone, notices, reopening = true)
            if (decision != LifeInterventionDecision.SUGGEST) return@withTransaction false
            if (notices.none { it.predictionId == id }) save("notice", id, LifeNotice(id, kind, now).encode())
            true
        }

    suspend fun snapshot(now: Instant = Instant.now()): LifeSnapshot = database.withTransaction {
        val rows = dao.events(profile)
        val expired = mutableListOf<LifeEventRow>()
        val events = rows.mapNotNull { row ->
            val event = row.payload?.let(::JSONObject)?.toEvent() ?: return@mapNotNull null
            if (event.retentionUntil?.let { it <= now } == true) {
                expired += row
                null
            } else event
        }.sortedByDescending { it.occurredAt }
        removeRows(expired, tombstone = true)
        val records = dao.records(profile).groupBy(LifeRecordRow::type)
        val current = records.rows("state").map { it.toState() }.filter {
            it.validFrom <= now && (it.validUntil == null || it.validUntil > now)
        }
        val states = current + currentEventStates(events, now).filter { state -> current.none { it.id == state.id } }
        LifeSnapshot(
            events = events, states = states,
            preferences = records.rows("preference").map { it.toPreference() } +
                linkedPreferences(),
            dependencies = records.rows("dependency").map { it.toDependency() },
            knowledge = records.rows("knowledge").map { it.toKnowledge() }.sortedByDescending(LifeKnowledge::updatedAt),
            predictions = records.rows("prediction").map { it.toPrediction() }.sortedByDescending(LifePrediction::evaluatedAt),
            feedback = records.rows("feedback").map { it.toFeedback() }.sortedByDescending(LifeFeedback::at),
            consents = records.rows("consent").map { it.toConsent() },
            coverage = records.rows("coverage").map { it.toCoverage() },
            interventions = records.rows("interventions").firstOrNull()?.toInterventions() ?: LifeInterventionSettings(),
            notices = records.rows("notice").map { it.toNotice() },
            predictionLifecycle = records.rows("prediction_lifecycle").map { it.toLifecycle() },
            relations = records.rows("relation").map { it.toRelation() },
        )
    }

    suspend fun export(now: Instant = Instant.now()): String {
        val snapshot = snapshot(now)
        return json(
            "schema_version" to 1, "exported_at" to now.toString(),
            "events" to JSONArray(snapshot.events.map { it.encode() }),
            "states" to JSONArray(snapshot.states.map { it.encode() }),
            "preferences" to JSONArray(snapshot.preferences.map { it.encode() }),
            "dependencies" to JSONArray(snapshot.dependencies.map { it.encode() }),
            "knowledge" to JSONArray(snapshot.knowledge.map { it.encode() }),
            "predictions" to JSONArray(snapshot.predictions.map { it.encode() }),
            "feedback" to JSONArray(snapshot.feedback.map { it.encode() }),
            "consents" to JSONArray(snapshot.consents.map { it.encode() }),
            "observation_coverage" to JSONArray(snapshot.coverage.map { it.encode() }),
            "intervention_settings" to snapshot.interventions.encode(),
            "notices" to JSONArray(snapshot.notices.map { it.encode() }),
            "prediction_lifecycle" to JSONArray(snapshot.predictionLifecycle.map { it.encode() }),
            "relation_candidates" to JSONArray(snapshot.relations.map { it.encode() }),
        ).toString(2)
    }

    suspend fun deleteAll() = database.withTransaction {
        database.personalFabricDao().purge(profile)
        dao.clearEvents(profile)
        dao.clearRecords(profile)
        changed()
    }

    private suspend fun grants(): Map<LifeSource, LifeConsent> = dao.recordsByType(profile, "consent")
        .map { it.json().toConsent() }.associateBy(LifeConsent::source)

    private suspend fun save(type: String, id: String, payload: JSONObject) =
        dao.saveRecord(LifeRecordRow(profile, type, id, payload.toString()))

    private suspend fun saveLinked(type: String, id: String, payload: JSONObject, evidenceIds: List<String>): Boolean =
        database.withTransaction {
            if (evidenceIds.any { dao.event(profile, it)?.payload == null }) return@withTransaction false
            save(type, id, payload)
            if (type != "prediction") changed(emptyList())
            true
        }

    private suspend fun removeRows(rows: List<LifeEventRow>, tombstone: Boolean) {
        if (rows.isEmpty()) return
        val ids = rows.map(LifeEventRow::id)
        if (tombstone) {
            dao.saveEvents(rows.map { it.copy(reference = "", payload = null, corrected = false) })
        } else {
            ids.chunked(500).forEach { dao.removeEvents(profile, it) }
        }
        clearDerived(ids.toSet(), removeLinks = true)
        changed(rows.mapNotNull { it.payload?.let(::JSONObject)?.toEvent()?.domain }.distinct())
    }

    private suspend fun clearDerived(eventIds: Set<String>, removeLinks: Boolean) {
        if (eventIds.isEmpty()) return
        val records = dao.records(profile)
        val affected = records.filter { row ->
            val data = row.json()
            val linked = data.strings("evidence_ids").any { it in eventIds }
            when (row.type) {
                "prediction" -> linked || data.optJSONObject("outcome")?.strings("evidence_ids").orEmpty().any { it in eventIds }
                "state" -> linked
                "dependency" -> removeLinks && (linked || data.optString("from_id") in eventIds || data.optString("to_id") in eventIds)
                "preference", "knowledge" -> removeLinks && linked
                else -> false
            }
        }
        val predictions = affected.filter { it.type == "prediction" }.mapTo(hashSetOf(), LifeRecordRow::id)
        predictions.chunked(500).forEach { database.personalFabricDao().invalidate(profile, it) }
        predictions.forEach { markPrediction(it, LifePredictionStage.INVALIDATED, Instant.now(), "evidence_changed") }
        val feedback = records.filter { it.type == "feedback" && it.json().getString("prediction_id") in predictions }
        val notices = if (removeLinks) records.filter { it.type == "notice" && it.id in predictions } else emptyList()
        val related = records.filter { it.type == "relation" && it.json().strings("evidence_ids").any(eventIds::contains) }
        for (record in related) {
            val row = record.json().toRelation()
            val status = if (row.status == LifeRelationStatus.REJECTED) row.status else LifeRelationStatus.REVOKED
            save("relation", row.id, row.copy(status = status, evidenceIds = emptyList(),
                explanation = "", version = row.version + 1).encode())
        }
        (affected + feedback + notices).forEach { dao.removeRecord(profile, it.type, it.id) }
    }

    private fun LifeEvent.row(corrected: Boolean = false) =
        LifeEventRow(profile, eventId, sourceType.wire, sourceReference, encode().toString(), corrected)
}

private fun currentEventStates(events: List<LifeEvent>, now: Instant): List<LifeState> {
    val stateEvents = events.filter { it.shape == LifeEventShape.STATE_CHANGE && it.occurredAt <= now && it.evidenceKind != LifeEvidence.PLANNED }
        .distinctBy { Triple(it.domain, it.eventType, it.category) }
    val upcoming = events.filter { it.evidenceKind == LifeEvidence.PLANNED && it.endedAt?.let { end -> end > now } == true }
    return (stateEvents + upcoming).map { event ->
        LifeState("event:${event.eventId}", event.domain, event.eventType, event.label ?: event.eventType, event.confidence,
            event.occurredAt, event.endedAt ?: event.retentionUntil,
            if (event.shape == LifeEventShape.STATE_CHANGE) LifeStateRule.REPLACE_BY_NEWER else LifeStateRule.EXPIRE,
            listOf(event.eventId))
    }
}

private fun LifeRecordRow.json() = JSONObject(payload)
private fun Map<String, List<LifeRecordRow>>.rows(key: String) = get(key).orEmpty().map { it.json() }
private fun JSONObject.string(key: String): String? = if (isNull(key)) null else getString(key)
private fun JSONObject.number(key: String): Double? = if (isNull(key)) null else getDouble(key)
private fun JSONObject.instant(key: String): Instant = Instant.parse(getString(key))
private fun JSONObject.optionalInstant(key: String): Instant? = string(key)?.let(Instant::parse)
private fun stringList(array: JSONArray): List<String> = List(array.length(), array::getString)
private fun JSONObject.strings(key: String): List<String> = optJSONArray(key)?.let(::stringList).orEmpty()
private inline fun <reified T : Enum<T>> JSONObject.enum(key: String): T = enumValues<T>().first { it.lifeWire == getString(key) }
private fun JSONObject.domain(key: String) = LifeDomain.entries.first { it.code == getString(key) }
private fun JSONObject.source(key: String) = LifeSource.entries.first { it.wire == getString(key) }
private fun nullable(value: Any?): Any = value ?: JSONObject.NULL

private fun LifeEvent.encode() = json(
    "event_id" to eventId, "domain" to domain.code, "event_type" to eventType, "occurred_at" to occurredAt.toString(),
    "observed_at" to observedAt.toString(), "timezone" to timezone.id, "source_type" to sourceType.wire,
    "source_reference" to sourceReference, "data_provenance" to dataProvenance,
    "evidence_kind" to evidenceKind.lifeWire, "shape" to shape.lifeWire,
    "ended_at" to nullable(endedAt?.toString()), "value" to nullable(value), "unit" to nullable(unit),
    "label" to nullable(label), "category" to nullable(category), "confidence" to confidence, "consent_scope" to consentScope,
    "privacy_class" to privacyClass.lifeWire, "retention_until" to nullable(retentionUntil?.toString()), "schema_version" to schemaVersion,
)

private fun JSONObject.toEvent() = LifeEvent(
    getString("event_id"), domain("domain"), getString("event_type"), instant("occurred_at"), instant("observed_at"),
    ZoneId.of(getString("timezone")), source("source_type"), getString("source_reference"), enum("evidence_kind"),
    enum("shape"), optionalInstant("ended_at"), number("value"), string("unit"), string("label"), string("category"),
    getDouble("confidence"), getString("consent_scope"), enum("privacy_class"), optionalInstant("retention_until"), getInt("schema_version"),
)

private fun LifeConsent.encode() = json("source" to source.wire, "enabled" to enabled, "updated_at" to updatedAt.toString())
private fun JSONObject.toConsent() = LifeConsent(source("source"), getBoolean("enabled"), instant("updated_at"))

private fun ObservationCoverage.encode() = json(
    "source" to source.wire, "start" to start.toString(), "end" to end.toString(),
    "status" to status.lifeWire, "checked_at" to checkedAt.toString(),
)
private fun JSONObject.toCoverage() = ObservationCoverage(source("source"), instant("start"), instant("end"),
    enum("status"), instant("checked_at"))

private fun LifeInterventionSettings.encode() = json(
    "paused" to paused, "quiet_from" to quietFrom.toString(), "quiet_until" to quietUntil.toString(),
    "daily_budget" to dailyBudget, "muted_until" to nullable(mutedUntil?.toString()),
    "disabled" to JSONArray(disabled.map { it.lifeWire }), "notification_opt_in" to notificationOptIn,
)
private fun JSONObject.toInterventions() = LifeInterventionSettings(
    getBoolean("paused"), LocalTime.parse(getString("quiet_from")), LocalTime.parse(getString("quiet_until")),
    getInt("daily_budget"), optionalInstant("muted_until"),
    strings("disabled").mapTo(mutableSetOf()) { wire -> LifeFindingKind.entries.first { it.lifeWire == wire } },
    getBoolean("notification_opt_in"),
)
private fun LifeNotice.encode() = json("prediction_id" to predictionId, "kind" to kind.lifeWire, "at" to at.toString())
private fun JSONObject.toNotice() = LifeNotice(getString("prediction_id"), enum("kind"), instant("at"))
private fun LifePredictionLifecycle.encode() = json(
    "prediction_id" to predictionId, "stage" to stage.lifeWire, "at" to at.toString(), "reason" to nullable(reason),
)
private fun JSONObject.toLifecycle() = LifePredictionLifecycle(getString("prediction_id"), enum("stage"), instant("at"), string("reason"))

private fun LifeRelationCandidate.encode() = json(
    "id" to id, "kind" to kind.lifeWire, "from_domain" to fromDomain.code, "to_domain" to toDomain.code,
    "from_type" to fromType, "to_type" to toType, "evidence_ids" to JSONArray(evidenceIds),
    "discovered_at" to discoveredAt.toString(), "valid_until" to validUntil.toString(), "confidence" to confidence,
    "observations" to observations, "explanation" to explanation, "status" to status.lifeWire, "version" to version,
)
private fun JSONObject.toRelation() = LifeRelationCandidate(
    getString("id"), enum("kind"), domain("from_domain"), domain("to_domain"), getString("from_type"), getString("to_type"),
    strings("evidence_ids"), instant("discovered_at"), instant("valid_until"), getDouble("confidence"),
    getInt("observations"), getString("explanation"), enum("status"), getInt("version"),
)

private fun LifeState.encode() = json(
    "id" to id, "domain" to domain.code, "key" to key, "label" to label, "confidence" to confidence,
    "valid_from" to validFrom.toString(), "valid_until" to nullable(validUntil?.toString()), "update_rule" to updateRule.lifeWire,
    "evidence_ids" to JSONArray(evidenceIds),
)
private fun JSONObject.toState() = LifeState(
    getString("id"), domain("domain"), getString("key"), getString("label"), getDouble("confidence"),
    instant("valid_from"), optionalInstant("valid_until"), enum("update_rule"), strings("evidence_ids"),
)

private fun LifePreference.encode() = json(
    "id" to id, "domain" to domain.code, "kind" to kind.lifeWire, "key" to key, "label" to label, "value" to nullable(value),
    "unit" to nullable(unit), "context" to nullable(context), "enabled" to enabled, "evidence_ids" to JSONArray(evidenceIds),
)
private fun JSONObject.toPreference() = LifePreference(
    getString("id"), domain("domain"), enum("kind"), getString("key"), getString("label"), number("value"),
    string("unit"), string("context"), getBoolean("enabled"), strings("evidence_ids"),
)

private fun LifeDependency.encode() = json(
    "id" to id, "from_id" to fromId, "to_id" to toId, "kind" to kind.lifeWire,
    "label" to label, "evidence_ids" to JSONArray(evidenceIds),
)
private fun JSONObject.toDependency() = LifeDependency(
    getString("id"), getString("from_id"), getString("to_id"), enum("kind"), getString("label"), strings("evidence_ids"),
)

private fun LifeKnowledge.encode() = json(
    "id" to id, "topic_id" to topicId, "title" to title, "status" to status.lifeWire,
    "updated_at" to updatedAt.toString(), "evidence_ids" to JSONArray(evidenceIds),
)
private fun JSONObject.toKnowledge() = LifeKnowledge(
    getString("id"), getString("topic_id"), getString("title"), enum("status"), instant("updated_at"), strings("evidence_ids"),
)

private fun LifePredictionOption.encode() = json(
    "id" to id, "title" to title, "cost" to cost, "action" to action.lifeWire,
    "at" to nullable(at?.toString()), "target_id" to nullable(targetId),
)
private fun JSONObject.toOption() = LifePredictionOption(
    getString("id"), getString("title"), getString("cost"), enum("action"), optionalInstant("at"), string("target_id"),
)

private fun LifeOutcome.encode() = json("label" to label, "at" to at.toString(), "evidence_ids" to JSONArray(evidenceIds))
private fun JSONObject.toOutcome() = LifeOutcome(getString("label"), instant("at"), strings("evidence_ids"))

private fun LifePrediction.encode() = json(
    "id" to id, "kind" to kind.lifeWire, "domains" to JSONArray(domains.map(LifeDomain::code)), "title" to title,
    "explanation" to explanation, "evidence_ids" to JSONArray(evidenceIds), "sample_count" to sampleCount,
    "uncertainty" to uncertainty, "evaluated_at" to evaluatedAt.toString(), "window_start" to windowStart.toString(),
    "window_end" to windowEnd.toString(), "options" to JSONArray(options.map { it.encode() }), "baseline_id" to nullable(baselineId),
    "conditions" to JSONArray(conditions), "needs_confirmation" to needsConfirmation, "model_version" to modelVersion,
    "outcome" to nullable(outcome?.encode()), "classification" to classification.lifeWire,
)
private fun JSONObject.toPrediction() = LifePrediction(
    getString("id"), enum("kind"), strings("domains").mapTo(linkedSetOf()) { code -> LifeDomain.entries.first { it.code == code } },
    getString("title"), getString("explanation"), strings("evidence_ids"), getInt("sample_count"), getString("uncertainty"),
    instant("evaluated_at"), instant("window_start"), instant("window_end"),
    getJSONArray("options").let { array -> List(array.length()) { array.getJSONObject(it).toOption() } },
    string("baseline_id"), strings("conditions"), getBoolean("needs_confirmation"), getString("model_version"),
    optJSONObject("outcome")?.toOutcome(),
    string("classification")?.let { value -> LifePredictionClass.entries.single { it.lifeWire == value } }
        ?: enum<LifeFindingKind>("kind").classification(),
)

private fun LifeFeedback.encode() = json(
    "id" to id, "prediction_id" to predictionId, "kind" to kind.lifeWire, "at" to at.toString(), "note" to nullable(note),
)
private fun JSONObject.toFeedback() =
    LifeFeedback(getString("id"), getString("prediction_id"), enum("kind"), instant("at"), string("note"))

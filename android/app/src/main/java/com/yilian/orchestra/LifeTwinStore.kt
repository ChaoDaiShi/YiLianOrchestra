package com.yilian.orchestra

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Upsert
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import java.time.Instant
import java.time.ZoneId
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

@Dao
interface LifeTwinDao {
    @Query("SELECT * FROM life_twin_events WHERE profile = :profile")
    suspend fun events(profile: String): List<LifeEventRow>

    @Query("SELECT * FROM life_twin_events WHERE profile = :profile AND id = :id")
    suspend fun event(profile: String, id: String): LifeEventRow?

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
    private val profile: String,
    private val personalModel: (() -> PersonalModel)? = null,
) {
    private val dao = database.lifeTwinDao()

    suspend fun consent(source: LifeSource): LifeConsent? =
        dao.record(profile, "consent", source.wire)?.json()?.toConsent()

    suspend fun setConsent(source: LifeSource, enabled: Boolean, at: Instant = Instant.now()) = database.withTransaction {
        save("consent", source.wire, LifeConsent(source, enabled, at).encode())
        if (!enabled) {
            val sourceRows = dao.events(profile).filter { it.source == source.wire }
            removeRows(sourceRows, tombstone = false)
        }
    }

    suspend fun record(event: LifeEvent): Boolean = recordAll(listOf(event)) == 1

    suspend fun recordAll(events: List<LifeEvent>): Int = database.withTransaction {
        val existing = dao.events(profile).mapTo(hashSetOf(), LifeEventRow::id)
        val grants = grants()
        val rows = events.filter { event ->
            canRecordLifeEvent(event, grants[event.sourceType]) && existing.add(event.eventId)
        }.map { it.row() }
        dao.saveEvents(rows)
        rows.size
    }

    suspend fun correct(event: LifeEvent): Boolean = database.withTransaction {
        val current = dao.event(profile, event.eventId) ?: return@withTransaction false
        if (current.payload == null || current.source != event.sourceType.wire || current.reference != event.sourceReference ||
            !canRecordLifeEvent(event, consent(event.sourceType))
        ) return@withTransaction false
        dao.saveEvents(listOf(event.row(corrected = true)))
        clearDerived(setOf(event.eventId), removeLinks = false)
        true
    }

    suspend fun reconcileAgenda(prefix: String, events: List<LifeEvent>): Int = database.withTransaction {
        require(prefix.isNotBlank() && events.all { it.sourceType == LifeSource.LOCAL_AGENDA && it.sourceReference.startsWith(prefix) })
        if (consent(LifeSource.LOCAL_AGENDA)?.enabled != true) return@withTransaction 0
        val current = dao.events(profile).associateBy(LifeEventRow::id)
        val incoming = events.associateBy(LifeEvent::eventId)
        val retired = current.values.filter { row ->
            row.source == LifeSource.LOCAL_AGENDA.wire && row.reference.startsWith(prefix) &&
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
        updated.size
    }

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

    suspend fun deleteState(id: String) = dao.removeRecord(profile, "state", id)
    suspend fun deletePreference(id: String) = dao.removeRecord(profile, "preference", id)
    suspend fun deleteDependency(id: String) = dao.removeRecord(profile, "dependency", id)
    suspend fun deleteKnowledge(id: String) = dao.removeRecord(profile, "knowledge", id)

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
        true
    }

    suspend fun addFeedback(feedback: LifeFeedback): Boolean = database.withTransaction {
        if (dao.record(profile, "prediction", feedback.predictionId) == null) return@withTransaction false
        save("feedback", feedback.id, feedback.encode())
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
                personalModel?.invoke()?.let(::compatibilityPreferences).orEmpty(),
            dependencies = records.rows("dependency").map { it.toDependency() },
            knowledge = records.rows("knowledge").map { it.toKnowledge() }.sortedByDescending(LifeKnowledge::updatedAt),
            predictions = records.rows("prediction").map { it.toPrediction() }.sortedByDescending(LifePrediction::evaluatedAt),
            feedback = records.rows("feedback").map { it.toFeedback() }.sortedByDescending(LifeFeedback::at),
            consents = records.rows("consent").map { it.toConsent() },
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
        ).toString(2)
    }

    suspend fun deleteAll() = database.withTransaction {
        database.personalFabricDao().purge(profile)
        dao.clearEvents(profile)
        dao.clearRecords(profile)
    }

    private suspend fun grants(): Map<LifeSource, LifeConsent> = dao.records(profile)
        .filter { it.type == "consent" }.map { it.json().toConsent() }.associateBy(LifeConsent::source)

    private suspend fun save(type: String, id: String, payload: JSONObject) =
        dao.saveRecord(LifeRecordRow(profile, type, id, payload.toString()))

    private suspend fun saveLinked(type: String, id: String, payload: JSONObject, evidenceIds: List<String>): Boolean =
        database.withTransaction {
            if (evidenceIds.any { dao.event(profile, it)?.payload == null }) return@withTransaction false
            save(type, id, payload)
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
        val feedback = records.filter { it.type == "feedback" && it.json().getString("prediction_id") in predictions }
        (affected + feedback).forEach { dao.removeRecord(profile, it.type, it.id) }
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
private fun JSONObject.strings(key: String): List<String> = optJSONArray(key)?.let { List(it.length(), it::getString) }.orEmpty()
private inline fun <reified T : Enum<T>> JSONObject.enum(key: String): T = enumValues<T>().first { it.lifeWire == getString(key) }
private fun JSONObject.domain(key: String) = LifeDomain.entries.first { it.code == getString(key) }
private fun JSONObject.source(key: String) = LifeSource.entries.first { it.wire == getString(key) }
private fun nullable(value: Any?): Any = value ?: JSONObject.NULL

private fun LifeEvent.encode() = json(
    "event_id" to eventId, "domain" to domain.code, "event_type" to eventType, "occurred_at" to occurredAt.toString(),
    "observed_at" to observedAt.toString(), "timezone" to timezone.id, "source_type" to sourceType.wire,
    "source_reference" to sourceReference, "evidence_kind" to evidenceKind.lifeWire, "shape" to shape.lifeWire,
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
    "outcome" to nullable(outcome?.encode()),
)
private fun JSONObject.toPrediction() = LifePrediction(
    getString("id"), enum("kind"), strings("domains").mapTo(linkedSetOf()) { code -> LifeDomain.entries.first { it.code == code } },
    getString("title"), getString("explanation"), strings("evidence_ids"), getInt("sample_count"), getString("uncertainty"),
    instant("evaluated_at"), instant("window_start"), instant("window_end"),
    getJSONArray("options").let { array -> List(array.length()) { array.getJSONObject(it).toOption() } },
    string("baseline_id"), strings("conditions"), getBoolean("needs_confirmation"), getString("model_version"),
    optJSONObject("outcome")?.toOutcome(),
)

private fun LifeFeedback.encode() = json(
    "id" to id, "prediction_id" to predictionId, "kind" to kind.lifeWire, "at" to at.toString(), "note" to nullable(note),
)
private fun JSONObject.toFeedback() =
    LifeFeedback(getString("id"), getString("prediction_id"), enum("kind"), instant("at"), string("note"))

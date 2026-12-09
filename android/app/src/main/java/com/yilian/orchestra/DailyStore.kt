package com.yilian.orchestra

import android.content.Context
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import androidx.room.withTransaction
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

@Entity(tableName = "daily_sources", primaryKeys = ["profile", "sourcePackage"])
internal data class DailySource(
    val profile: String, val sourcePackage: String, val label: String, val enabledAt: Long?, val retentionDays: Int,
)

@Entity(tableName = "daily_intake", indices = [
    Index(value = ["profile", "sourcePackage", "sourceReference"]),
    Index(value = ["profile", "candidateKey"]), Index(value = ["profile", "entryId"]),
])
internal data class DailyIntake(
    @PrimaryKey val id: String, val profile: String,
    val sourceApp: String, val sourcePackage: String, val notificationKey: String?,
    val receivedAt: Long?, val capturedAt: Long, val expiresAt: Long,
    val contentAvailable: Boolean, val title: String, val body: String,
    val sourceReference: String, val contentDigest: String,
    val privacyScope: String, val provenance: String, val processingStatus: String, val sourceStatus: String,
    val payload: String, val revision: Int, val entryId: String?, val candidateKey: String, val updatedAt: Long,
) {
    fun fields() = JSONObject(payload)
}

@Dao
internal interface DailyDao {
    @Query("SELECT * FROM daily_sources WHERE profile = :profile ORDER BY label, sourcePackage")
    fun sources(profile: String): Flow<List<DailySource>>
    @Query("SELECT * FROM daily_sources WHERE profile = :profile AND sourcePackage = :pkg")
    suspend fun source(profile: String, pkg: String): DailySource?
    @Upsert suspend fun saveSource(source: DailySource)
    @Query("SELECT * FROM daily_intake WHERE profile = :profile ORDER BY capturedAt DESC, id")
    fun items(profile: String): Flow<List<DailyIntake>>
    @Query("SELECT * FROM daily_intake WHERE profile = :profile AND sourcePackage = :pkg")
    suspend fun sourceItems(profile: String, pkg: String): List<DailyIntake>
    @Query("SELECT * FROM daily_intake WHERE profile = :profile AND id = :id")
    suspend fun item(profile: String, id: String): DailyIntake?
    @Query("SELECT * FROM daily_intake WHERE profile = :profile AND candidateKey = :key AND entryId IS NOT NULL ORDER BY updatedAt DESC, revision DESC LIMIT 1")
    suspend fun confirmed(profile: String, key: String): DailyIntake?
    @Query("SELECT * FROM daily_intake WHERE profile = :profile AND entryId = :entryId ORDER BY updatedAt DESC, revision DESC")
    suspend fun linked(profile: String, entryId: String): List<DailyIntake>
    @Query("SELECT * FROM daily_intake WHERE profile = :profile AND entryId = :entryId ORDER BY updatedAt DESC, revision DESC")
    fun evidence(profile: String, entryId: String): Flow<List<DailyIntake>>
    @Query("SELECT * FROM daily_intake WHERE profile = :profile AND sourcePackage = :pkg AND sourceReference = :reference ORDER BY capturedAt DESC")
    suspend fun versions(profile: String, pkg: String, reference: String): List<DailyIntake>
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(item: DailyIntake): Long
    @Upsert suspend fun update(item: DailyIntake)
    @Query("UPDATE daily_intake SET sourceStatus = :state WHERE profile = :profile AND sourcePackage = :pkg AND notificationKey = :key AND sourceStatus != 'EXPIRED'")
    suspend fun notificationState(profile: String, pkg: String, key: String, state: String)
    @Query("UPDATE daily_intake SET title = '', body = '', contentAvailable = 0, sourceStatus = 'EXPIRED', payload = CASE WHEN entryId IS NULL THEN '{}' ELSE payload END, processingStatus = CASE WHEN entryId IS NULL THEN 'REVOKED' ELSE processingStatus END WHERE profile = :profile AND expiresAt <= :now AND sourceStatus != 'EXPIRED'")
    suspend fun expire(profile: String, now: Long)
    @Query("UPDATE daily_intake SET title = '', body = '', contentAvailable = 0, sourceStatus = 'EXPIRED', payload = CASE WHEN entryId IS NULL THEN '{}' ELSE payload END, processingStatus = CASE WHEN entryId IS NULL THEN 'REVOKED' ELSE processingStatus END WHERE expiresAt <= :now AND sourceStatus != 'EXPIRED'")
    suspend fun expireAll(now: Long)
    @Query("DELETE FROM daily_intake WHERE profile = :profile AND id = :id")
    suspend fun delete(profile: String, id: String)
}

internal fun digestText(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
internal fun JSONObject.dailyText(name: String): String? = optString(name).takeIf { !isNull(name) && it.isNotBlank() }

internal fun ObligationDraft.encode(): JSONObject = JSONObject().apply {
    put("title", title); put("action", action); put("day", day?.toString()); put("deadline_at", deadline?.toString())
    put("deadline_precision", precision); put("location", location); put("required_materials", materials)
    put("assignee_scope", assignee); put("window_start", windowStart?.toString())
    put("submission_method", submissionMethod)
    put("verification_policy", "USER_REPORT")
}

internal data class IntakeText(
    val sourceApp: String, val sourcePackage: String, val ref: String, val title: String, val body: String,
    val receivedAt: Instant?, val provenance: String, val notificationKey: String? = null,
    val zone: ZoneId = ZoneId.systemDefault(),
    val messageTime: Instant? = receivedAt,
)
internal data class IntakeReview(
    val title: String, val deadline: OffsetDateTime?, val location: String, val materials: String,
    val reminderLead: Long?, val targetId: String? = null,
    val startsAt: OffsetDateTime? = null, val endsAt: OffsetDateTime? = null,
    val splitNew: Boolean = false, val expectedTarget: AssistantEntry? = null, val submissionMethod: String? = null,
)

internal class DailyStore(context: Context) {
    private val app = context.applicationContext
    private val sync = OrchestraSync.get(app)
    private val db = sync.privateDatabase
    val dao get() = db.dailyDao()
    private val entries get() = sync.assistantDao

    fun currentProfile() = assistantProfile(sync.sessions.load())
    private fun checkProfile(profile: String) = check(currentProfile() == profile) { "档案已切换，请重新打开事务收件箱。" }

    suspend fun source(profile: String, pkg: String, label: String, enabled: Boolean, retentionDays: Int, now: Instant = Instant.now()) {
        require(retentionDays in 1..30 && pkg != app.packageName)
        db.withTransaction {
            checkProfile(profile)
            val before = dao.source(profile, pkg)
            dao.saveSource(DailySource(profile, pkg, label, if (enabled) before?.enabledAt ?: now.toEpochMilli() else null, retentionDays))
        }
    }

    suspend fun importText(profile: String, input: IntakeText, now: Instant = Instant.now()): DailyIntake? = db.withTransaction {
        checkProfile(profile)
        val grant = input.notificationKey?.let { dao.source(profile, input.sourcePackage) }
        if (input.notificationKey != null && (grant?.enabledAt == null || input.receivedAt == null ||
                input.receivedAt.toEpochMilli() < grant.enabledAt || !app.hasDailyNotificationAccess())) return@withTransaction null
        dao.expire(profile, now.toEpochMilli())
        val visible = input.body.isNotBlank()
        val extracted = if (visible) PersonalTaskIngestion.extract(input.body, input.messageTime?.atZone(input.zone)) else ObligationDraft()
        val proposed = if (input.notificationKey == null && extracted.status == "DISMISSED") ObligationDraft() else extracted
        if (proposed.status == "DISMISSED" && input.notificationKey != null) return@withTransaction null
        val digest = digestText(input.title.trim() + "\n" + input.body.trim())
        val draftFields = proposed.encode().put("message_time", input.messageTime?.toString()).put("source_timezone", input.zone.id)
        val evidence = JSONObject()
        for (field in listOf("title", "day", "deadline_at", "location", "required_materials", "assignee_scope", "submission_method")) {
            val value = draftFields.dailyText(field) ?: continue
            val quote = value.takeIf { it in input.body }
            evidence.put(field, json("source_reference" to input.ref, "content_digest" to digest,
                "origin" to "RULE_EXTRACTED", "quote" to quote))
        }
        draftFields.put("field_evidence", evidence)
            .put("confidence", if (proposed.status == "NEEDS_REVIEW") "RULE_CANDIDATE" else "INSUFFICIENT_EVIDENCE")
        val key = proposed.title?.let(::taskKey).orEmpty()
        val recordId = lifeStableId("$profile:" + input.sourcePackage + ":" + input.ref + ":$digest")
        val previous = dao.versions(profile, input.sourcePackage, input.ref)
        val record = DailyIntake(recordId, profile, input.sourceApp, input.sourcePackage, input.notificationKey,
            input.receivedAt?.toEpochMilli(), now.toEpochMilli(), now.plus(Duration.ofDays((grant?.retentionDays ?: 7).toLong())).toEpochMilli(),
            visible, input.title.takeIf { visible }.orEmpty().take(180), input.body.takeIf { visible }.orEmpty().take(8000),
            input.ref, digest, "LOCAL_PRIVATE", input.provenance, proposed.status,
            if (visible) "AVAILABLE" else "CONTENT_UNAVAILABLE", draftFields.toString(),
            (previous.maxOfOrNull(DailyIntake::revision) ?: 0) + 1, null, key, now.toEpochMilli())
        if (dao.insert(record) == -1L) return@withTransaction null
        if (input.notificationKey != null) {
            previous.filter { it.processingStatus in reviewable }.forEach {
                dao.update(it.copy(processingStatus = "SUPERSEDED", updatedAt = now.toEpochMilli()))
            }
        }
        record
    }

    suspend fun importSchedule(profile: String, name: String, series: String, records: List<ScheduleCandidate>, now: Instant = Instant.now()): Int =
        db.withTransaction {
            checkProfile(profile)
            require(series.isNotBlank()) { "请填写日程来源名称，以便以后关联同一份安排。" }
            var added = 0
            for (row in records) {
                val key = "schedule:$series:" + row.key
                val payload = json("title" to row.title, "action" to (if (row.state == "CANCELLED") "CANCEL" else row.state),
                    "starts_at" to row.startsAt.toString(), "ends_at" to row.endsAt.toString(), "schedule_kind" to row.kind,
                    "location" to row.location, "required_materials" to row.details, "schedule_state" to row.state)
                val digest = digestText(payload.toString())
                val id = lifeStableId("$profile:$key:$digest")
                val prior = dao.versions(profile, "local.document", key)
                val record = DailyIntake(id, profile, name, "local.document", null, null, now.toEpochMilli(),
                    now.plus(Duration.ofDays(7)).toEpochMilli(), true, name, row.details, key, digest, "LOCAL_PRIVATE",
                    "USER_IMPORTED_SCHEDULE", "NEEDS_REVIEW", "AVAILABLE", payload.put("field_evidence", JSONObject().apply {
                        for (field in listOf("title", "starts_at", "ends_at", "location", "required_materials")) {
                            if (payload.dailyText(field) != null) put(field, json("source_reference" to key,
                                "content_digest" to digest, "origin" to "DOCUMENT_PARSED"))
                        }
                    }).toString(),
                    (prior.maxOfOrNull(DailyIntake::revision) ?: 0) + 1, null, key, now.toEpochMilli())
                if (dao.insert(record) != -1L) {
                    added++
                    prior.filter { it.processingStatus in reviewable }.forEach {
                        dao.update(it.copy(processingStatus = "SUPERSEDED", updatedAt = now.toEpochMilli()))
                    }
                }
            }
            added
        }

    suspend fun confirm(profile: String, id: String, revision: Int, review: IntakeReview, now: Instant = Instant.now()): AssistantEntry {
        val pending = db.withTransaction { confirmLocked(profile, id, revision, review, now) }
        pending.second.forEach(::schedule)
        refreshLife(profile)
        return pending.first
    }

    private suspend fun confirmLocked(profile: String, id: String, revision: Int, review: IntakeReview, now: Instant): Pair<AssistantEntry, List<AssistantEntry>> {
        checkProfile(profile)
        val row = checkNotNull(dao.item(profile, id)) { "该条来源已经移除。" }
        check(row.revision == revision && row.processingStatus in reviewable) { "这条信息已变化，请重新核对。" }
        require(review.title.isNotBlank() && review.title.length <= 120) { "请填写 1–120 字的名称。" }
        require(review.reminderLead == null || review.reminderLead in 0..10_080) { "提醒提前量最多为 7 天。" }
        val data = row.fields()
        val isSchedule = data.has("schedule_kind")
        val proposedAction = data.optString("action")
        val action = if (review.splitNew && proposedAction == "CHANGE") "CREATE" else proposedAction
        val previous = dao.confirmed(profile, row.candidateKey)
        val target = if (review.splitNew) null else review.targetId?.takeIf(String::isNotBlank) ?: previous?.entryId?.takeIf { isSchedule }
        val original = target?.let { entries.find(it)?.takeIf { entry -> entry.profile == profile } }
        check(target == null || original != null) { "关联的任务已经移除。" }
        check(review.expectedTarget == null || original == review.expectedTarget) { "关联任务已变化，请重新核对差异。" }
        check(action !in setOf("CANCEL", "CHANGE") || original != null) { "请先选择需要更新的任务或安排。" }
        check(original == null || original.type == if (isSchedule) "agenda" else "task") { "来源与所选记录类型不一致。" }
        if (original != null && isSchedule && original.status == "canceled" && action != "CANCEL")
            error("该安排已取消，请先核对并明确恢复。")
        val start = if (isSchedule) review.startsAt?.toString() ?: data.dailyText("starts_at") else review.deadline?.toString() ?: original?.startAt
        val end = if (isSchedule) review.endsAt?.toString() ?: data.dailyText("ends_at") else null
        if (isSchedule && action != "CANCEL") require(start != null && end != null && OffsetDateTime.parse(end) > OffsetDateTime.parse(start)) {
            "请核对日程的开始和结束时间。"
        }
        val ledger = db.obligationDao()
        val priorFields = original?.let { ledger.latest(it.id)?.let { last -> JSONObject(last.after) }
            ?: dao.linked(profile, it.id).firstOrNull()?.fields() }
        val place = review.location.trim().ifBlank { priorFields?.dailyText("location").orEmpty() }
        val materials = review.materials.trim().ifBlank { priorFields?.dailyText("required_materials").orEmpty() }
        val submission = review.submissionMethod?.trim() ?: data.dailyText("submission_method")
            ?: priorFields?.dailyText("submission_method").orEmpty()
        val entry = AssistantEntry(original?.id ?: lifeStableId("$profile:entry:$id"), if (isSchedule) "agenda" else "task",
            review.title.trim(), if (action == "CANCEL") original?.startAt else start,
            if (action == "CANCEL") original?.endAt else end,
            listOf(place, materials).filter(String::isNotBlank).joinToString("\n").ifBlank { original?.details.orEmpty() },
            if (action == "CANCEL") "canceled" else original?.status ?: "active", profile, "USER_CONFIRMED_IMPORT")
        entries.save(entry)
        data.put("confidence", "USER_CONFIRMED")
        data.put("linked_obligation_id", entry.id)
        val citations = data.optJSONObject("field_evidence") ?: JSONObject()
        for ((field, reviewed) in mapOf("title" to entry.title, "deadline_at" to entry.startAt.takeUnless { isSchedule },
            "starts_at" to entry.startAt.takeIf { isSchedule }, "ends_at" to entry.endAt, "location" to place,
            "required_materials" to materials, "submission_method" to submission)) {
            if (reviewed.isNullOrBlank() || data.dailyText(field) == reviewed) continue
            val inherited = priorFields?.takeIf { it.dailyText(field) == reviewed }?.optJSONObject("field_evidence")?.optJSONObject(field)
            citations.put(field, inherited ?: json("origin" to "USER_CORRECTION", "reviewed_at" to now.toString()))
        }
        data.put("field_evidence", citations)
        data.put("title", entry.title).put("location", place).put("required_materials", materials).put("submission_method", submission)
            .put("deadline_at", if (isSchedule) null else entry.startAt).put("linked_schedule_id", if (isSchedule) entry.id else null)
        if (isSchedule && action != "CANCEL") data.put("starts_at", entry.startAt).put("ends_at", entry.endAt)
        if (review.deadline != null && review.deadline.toString() != row.fields().dailyText("deadline_at")) data.put("deadline_precision", "USER_CONFIRMED")
        val existingLead = if (original != null && review.reminderLead == null) {
            val old = entries.find(reminderId(entry.id))?.takeIf { it.status in setOf("active", "permission") }
            val oldStart = original.startAt?.let(OffsetDateTime::parse)
            if (oldStart != null && old?.startAt != null) Duration.between(OffsetDateTime.parse(old.startAt), oldStart).toMinutes() else null
        } else null
        val reminder = if (entry.status !in obligationActionableStates) cancelReminder(entry)
            else setReminder(entry, review.reminderLead ?: existingLead, now, required = review.reminderLead != null)
        dao.update(row.copy(entryId = entry.id, payload = data.toString(), processingStatus = "CONFIRMED", updatedAt = now.toEpochMilli()))
        ledger.recordChange(original, entry, when {
            review.splitNew -> "USER_SPLIT_CONFIRMATION"
            original != null -> "USER_LINKED_SOURCE"
            else -> "USER_CONFIRMED_SOURCE"
        }, now, row, data)
        val changedRoute = if (original != null && (original.startAt != entry.startAt || original.details != entry.details ||
                entry.status != "active")) cancelDeparture(entry) else emptyList()
        return entry to (listOfNotNull(reminder) + changedRoute + ObligationStore(app).invalidateForAgenda(entry, now))
    }

    suspend fun confirmScheduleBatch(profile: String, series: String, lead: Long?): Int {
        val now = Instant.now()
        val changes = db.withTransaction {
            checkProfile(profile)
            val rows = dao.items(profile).first().filter {
                it.sourceReference.startsWith("schedule:$series:") && it.processingStatus == "NEEDS_REVIEW"
            }
            rows.map { row ->
                val data = row.fields()
                val starts = data.dailyText("starts_at")?.let(OffsetDateTime::parse)
                val futureLead = lead?.takeIf { starts != null && starts.minusMinutes(it).toInstant() > now }
                confirmLocked(profile, row.id, row.revision, IntakeReview(data.getString("title"), null,
                    data.optString("location"), data.optString("required_materials"), futureLead), now)
            }
        }
        changes.forEach { (_, reminders) -> reminders.forEach(::schedule) }
        refreshLife(profile)
        return changes.size
    }

    suspend fun dismiss(profile: String, id: String) = db.withTransaction {
        checkProfile(profile)
        val row = dao.item(profile, id)
        if (row != null && row.processingStatus in reviewable) dao.update(row.copy(processingStatus = "DISMISSED"))
    }

    suspend fun finish(profile: String, entryId: String, state: String, note: String = "") {
        require(state in obligationOpenStates - "active" + setOf("reported_done", "canceled", "archived")) { "无法确认这个履约状态。" }
        val reminders = db.withTransaction {
            checkProfile(profile)
            val current = entries.find(entryId)?.takeIf { it.profile == profile } ?: return@withTransaction emptyList()
            check(current.type != "reminder")
            check(current.status !in setOf("canceled", "archived") || state == "archived") { "已取消或归档的记录不能直接重新执行。" }
            if (current.status == state && note.isBlank()) return@withTransaction emptyList()
            val updated = current.copy(status = state)
            val recordedAt = Instant.now()
            entries.save(updated)
            val ledger = db.obligationDao()
            ledger.recordChange(current, updated, "USER_PROGRESS_REPORT", recordedAt)
            ledger.addProof(ObligationProof(java.util.UUID.randomUUID().toString(), entryId,
                note.ifBlank { assistantEntryStatus(updated) }, null, "USER_REPORT", recordedAt.toEpochMilli(), state))
            if (state in setOf("submitted", "reported_done", "canceled", "archived")) listOfNotNull(cancelReminder(current)) + cancelDeparture(current)
            else emptyList()
        }
        reminders.forEach(::schedule)
        refreshLife(profile)
    }

    suspend fun changeReminder(profile: String, entryId: String, lead: Long?) {
        require(lead == null || lead in 0..10_080)
        val reminder = db.withTransaction {
            checkProfile(profile)
            val current = checkNotNull(entries.find(entryId)?.takeIf { it.profile == profile && it.status in obligationActionableStates })
            setReminder(current, lead, Instant.now())
        }
        schedule(reminder)
    }

    suspend fun respondToReminder(profile: String, id: String, snooze: Boolean, now: Instant = Instant.now()) {
        val changed = db.withTransaction {
            checkProfile(profile)
            val current = checkNotNull(entries.find(id)?.takeIf { it.profile == profile && it.status == "system_accepted" })
            val target = checkNotNull(current.dailyTarget())
            check(entries.find(target)?.status in obligationActionableStates) { "相关事务已结束。" }
            val details = JSONObject(current.details)
            val update = if (snooze) {
                val history = details.optJSONArray("earlier_acceptances") ?: JSONArray()
                details.dailyText("system_accepted_at")?.let { history.put(it) }
                details.put("earlier_acceptances", history).remove("system_accepted_at")
                current.copy(startAt = now.plusSeconds(600).atZone(ZoneId.systemDefault()).toOffsetDateTime().toString(),
                    status = "active", details = details.toString())
            } else current.copy(details = details.put("user_acknowledged_at", now.toString()).toString())
            entries.save(update)
            update
        }
        app.getSystemService(android.app.NotificationManager::class.java).cancel(changed.id.hashCode())
        if (snooze) schedule(changed)
    }

    suspend fun editConfirmed(profile: String, original: AssistantEntry, updated: AssistantEntry) {
        val reminders = db.withTransaction {
            checkProfile(profile)
            check(entries.find(original.id) == original && original.profile == profile && updated.id == original.id &&
                updated.profile == profile) { "原事务已变化，请重新核对。" }
            val prior = original.startAt?.let(OffsetDateTime::parse)
            val alarm = entries.find(reminderId(original.id))?.takeIf { it.status in setOf("active","permission") }
            val lead = if (prior != null && alarm?.startAt != null) Duration.between(OffsetDateTime.parse(alarm.startAt), prior).toMinutes() else null
            val now = Instant.now()
            entries.save(updated)
            db.obligationDao().recordChange(original, updated, "USER_EDIT", now)
            listOfNotNull(setReminder(updated, lead, now, required = false)) + cancelDeparture(updated) +
                ObligationStore(app).invalidateForAgenda(updated, now)
        }
        reminders.forEach(::schedule)
        refreshLife(profile)
    }

    suspend fun saveManual(profile: String, item: AssistantEntry) {
        val canceled = db.withTransaction {
            checkProfile(profile)
            require(item.profile == profile)
            entries.save(item)
            val now = Instant.now()
            db.obligationDao().recordChange(null, item, "USER_CREATED", now)
            ObligationStore(app).invalidateForAgenda(item, now)
        }
        canceled.forEach(::schedule)
        refreshLife(profile)
    }

    suspend fun deleteSource(profile: String, pkg: String, deleteDerived: Boolean) {
        val reminders = db.withTransaction {
            checkProfile(profile)
            dao.source(profile, pkg)?.let { dao.saveSource(it.copy(enabledAt = null)) }
            val all = dao.sourceItems(profile, pkg)
            val affected = all.mapNotNull { it.entryId }.distinct()
            all.forEach { dao.delete(profile, it.id) }
            if (!deleteDerived) emptyList() else affected.flatMap { id ->
                if (dao.linked(profile, id).isNotEmpty()) emptyList() else {
                    val row = entries.find(id) ?: return@flatMap emptyList()
                    entries.delete(profile, id)
                    listOfNotNull(cancelReminder(row)) + cancelDeparture(row)
                }
            }
        }
        reminders.forEach(::schedule)
        refreshLife(profile)
    }

    suspend fun deleteHistory(profile: String, id: String) = db.withTransaction {
        checkProfile(profile)
        dao.delete(profile, id)
    }

    private suspend fun setReminder(entry: AssistantEntry, lead: Long?, now: Instant, required: Boolean = true): AssistantEntry? {
        if (lead == null) return cancelReminder(entry)
        val time = entry.startAt?.let(OffsetDateTime::parse)?.minusMinutes(lead)
        if (!required && (time == null || time.toInstant() <= now)) return cancelReminder(entry)
        require(time != null && time.toInstant() > now) { "提醒时间应在当前时间之后，且任务需要明确时间。" }
        val data = json("daily_entry_id" to entry.id)
        return AssistantEntry(reminderId(entry.id), "reminder", entry.title, time.toString(), details = data.toString(),
            profile = entry.profile, provenance = "USER_CONFIRMED_IMPORT").also { entries.save(it) }
    }

    private suspend fun cancelReminder(entry: AssistantEntry): AssistantEntry? =
        entries.find(reminderId(entry.id))?.copy(status = "canceled")?.also { entries.save(it) }

    private suspend fun cancelDeparture(entry: AssistantEntry): List<AssistantEntry> =
        listOf("prepare", "depart", "start").mapNotNull { role ->
            entries.find(departureId(entry.id, role))?.copy(status = "canceled")?.also { entries.save(it) }
        }

    internal suspend fun replacePlanReminders(
        entry: AssistantEntry, times: Map<String, Instant>, route: ObligationRoute?, now: Instant,
    ): List<AssistantEntry> {
        val canceled = cancelDeparture(entry).filter { it.id !in times.keys.map { role -> departureId(entry.id, role) } }
        val created = times.map { (role, instant) ->
            val title = when (role) { "prepare" -> "准备出门"; "depart" -> "计划出发"; else -> "开始履约步骤" }
            AssistantEntry(departureId(entry.id, role), "reminder", "$title · ${entry.title}",
                instant.atZone(ZoneId.systemDefault()).toOffsetDateTime().toString(),
                details = json("daily_entry_id" to entry.id, "daily_role" to role, "plan_saved_at" to now.toString(),
                    "route_mode" to route?.mode, "navigation" to route?.navigation).toString(),
                profile = entry.profile, provenance = "USER_CONFIRMED_PLAN").also { entries.save(it) }
        }
        return canceled + created
    }

    suspend fun planDeparture(profile: String, reviewed: AssistantEntry, route: DailyRoute, decision: DepartureDecision, now: Instant = Instant.now()) {
        require(Duration.between(route.fetchedAt, now) in Duration.ZERO..Duration.ofMinutes(15)) { "路线已过期，请重新查询。" }
        require(decision.leaveAt.toInstant() > now) { "计划出发点已经过去，请先重新核对行程。" }
        val reminders = db.withTransaction {
            checkProfile(profile)
            val entry = entries.find(reviewed.id)
            check(entry == reviewed && reviewed.profile == profile && reviewed.status == "active") { "原事务已变化，请重新核对。" }
            cancelDeparture(reviewed)
            listOf("prepare" to decision.prepareAt, "depart" to decision.leaveAt).map { (role, time) ->
                val details = json("daily_entry_id" to reviewed.id, "daily_role" to role,
                    "route_mode" to route.mode, "route_checked_at" to route.fetchedAt.toString(), "navigation" to route.navigation)
                AssistantEntry(departureId(reviewed.id, role), "reminder",
                    (if (role == "prepare") "准备出门" else "计划出发") + " · " + reviewed.title,
                    time.toString(), details = details.toString(), status = if (time.toInstant() > now) "active" else "expired",
                    profile = profile, provenance = "USER_CONFIRMED_IMPORT").also { entries.save(it) }
            }
        }
        reminders.forEach(::schedule)
    }
    private fun schedule(reminder: AssistantEntry?) { reminder?.let { AssistantReminder.update(app, it) } }

    private suspend fun refreshLife(profile: String) {
        val session = sync.sessions.load()
        if (profile == assistantProfile(session)) refreshSelectedAssistantEntries(sync.lifeTwin(lifeTwinProfile(session), session), entries.entries(profile).first())
    }

    suspend fun export(profile: String): String {
        checkProfile(profile)
        val intake = dao.items(profile).first()
        val linked = entries.entries(profile).first().filter { entry -> intake.any { it.entryId == entry.id } }
        return json("schema_version" to 1, "privacy_scope" to "LOCAL_PRIVATE", "intake" to JSONArray(intake.map {
            JSONObject().put("id", it.id).put("source_app", it.sourceApp).put("source_package", it.sourcePackage)
                .put("notification_key", it.notificationKey).put("received_at", it.receivedAt).put("captured_at", it.capturedAt).put("expires_at", it.expiresAt)
                .put("source_reference", it.sourceReference).put("content_digest", it.contentDigest)
                .put("content_available", it.contentAvailable).put("title", it.title).put("body", it.body)
                .put("provenance", it.provenance).put("processing_status", it.processingStatus).put("source_status", it.sourceStatus)
                .put("revision", it.revision).put("entry_id", it.entryId).put("candidate_key", it.candidateKey).put("fields", it.fields())
        }), "entries" to JSONArray(linked.map {
            JSONObject().put("id", it.id).put("title", it.title).put("type", it.type).put("start_at", it.startAt)
                .put("end_at", it.endAt).put("status", it.status).put("details", it.details)
        })).toString()
    }

    suspend fun restore(profile: String, payload: JSONObject, now: Instant = Instant.now()): Int = db.withTransaction {
        checkProfile(profile)
        require(payload.getInt("schema_version") == 1 && payload.getString("privacy_scope") == "LOCAL_PRIVATE") { "这不是万象序事务备份。" }
        val backedEntries = payload.getJSONArray("entries")
        val intake = payload.getJSONArray("intake")
        require(backedEntries.length() <= 1500 && intake.length() <= 3000) { "备份行数超出本次恢复范围。" }
        val mapping = mutableMapOf<String, String>()
        for (index in 0 until backedEntries.length()) {
            val row = backedEntries.getJSONObject(index)
            val originalId = row.getString("id")
            val existing = entries.find(originalId)?.takeIf { it.profile == profile }
            val id = existing?.id ?: lifeStableId("$profile:restore:$originalId")
            mapping[originalId] = id
            if (existing != null || entries.find(id) != null) continue
            val type = row.getString("type")
            val status = row.getString("status")
            val title = row.getString("title")
            require(type in setOf("task","agenda") && status in setOf("active","reported_done","canceled","archived") && title.length in 1..120)
            val start = row.dailyText("start_at")?.let(OffsetDateTime::parse)
            val end = row.dailyText("end_at")?.let(OffsetDateTime::parse)
            require(type != "agenda" || (start != null && end != null && end > start))
            entries.save(AssistantEntry(id,type,title,start?.toString(),end?.toString(),row.optString("details").take(8000),status,
                profile, "USER_CONFIRMED_IMPORT"))
        }
        var added = 0
        for (index in 0 until intake.length()) {
            val row = intake.getJSONObject(index)
            val id = row.getString("id")
            val restored = lifeStableId("$profile:restore:$id")
            if (dao.item(profile, id) != null) continue
            val expires = row.optLong("expires_at")
            val entryId = row.dailyText("entry_id")?.let(mapping::get)
            val visible = expires > now.toEpochMilli() && row.optBoolean("content_available")
            val fields = row.getJSONObject("fields")
            val record = DailyIntake(restored, profile, row.getString("source_app").take(180), row.getString("source_package").take(180),
                null, row.optLong("received_at").takeIf { it > 0 }, row.getLong("captured_at"), expires, visible,
                if (visible) row.optString("title").take(180) else "", if (visible) row.optString("body").take(8000) else "",
                row.getString("source_reference").take(512), row.getString("content_digest").take(64), "LOCAL_PRIVATE",
                "USER_RESTORED", if (entryId != null) "CONFIRMED" else if (visible) "NEEDS_REVIEW" else "REVOKED",
                if (visible) "AVAILABLE" else "EXPIRED", if (visible || entryId != null) fields.toString() else "{}",
                row.optInt("revision",1), entryId, row.optString("candidate_key").take(512), now.toEpochMilli())
            if (dao.insert(record) != -1L) added++
        }
        added
    }

    companion object {
        val reviewable = setOf("NEEDS_REVIEW", "INSUFFICIENT_EVIDENCE")
        fun taskKey(title: String) = "task:" + title.lowercase(Locale.ROOT).replace(Regex("[\\p{P}\\s]+"), "")
        fun reminderId(id: String) = lifeStableId("daily-reminder:$id")
        fun departureId(id: String, role: String) = lifeStableId("daily-departure:$id:$role")
    }
}

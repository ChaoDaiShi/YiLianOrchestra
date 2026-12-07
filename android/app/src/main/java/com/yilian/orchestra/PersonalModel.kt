package com.yilian.orchestra

import android.content.Context
import java.time.LocalDate
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal enum class PersonalRecordKind(val wire: String, val label: String) {
    Goal("goal", "目标"), Rule("rule", "准则"), Preference("preference", "偏好"),
    Observation("observation", "观察"), Memory("memory", "私有记忆");

    val allowsTarget: Boolean get() = this in listOf(Goal, Rule, Preference)
}

internal enum class PersonalTarget(val wire: String, val label: String) {
    All("all", "全部"), LifeAtlas("lifeatlas", "知涟"), TaskBridge("taskbridge", "涟桥"), SocialMirror("socialmirror", "言涟")
}

internal enum class PersonalCinemaWeight(val wire: String, val label: String) {
    Cost("cost", "价格优先"), Frame("frame", "画面优先"), Sound("sound", "声音优先")
}

internal data class PersonalRecord(
    val id: String,
    val kind: PersonalRecordKind,
    val content: String,
    val target: PersonalTarget? = null,
    val keywords: List<String> = emptyList(),
    val active: Boolean = true,
)

internal data class PersonalCinema(
    val enabled: Boolean = false,
    val budget: String = "",
    val preference: PersonalCinemaWeight? = null,
)

internal data class PersonalModel(
    val records: List<PersonalRecord> = emptyList(),
    val cinema: PersonalCinema = PersonalCinema(),
) {
    fun merge(remote: PersonalModel, takeRemoteCinema: Boolean): PersonalModel {
        val localIds = records.mapTo(mutableSetOf(), PersonalRecord::id)
        return copy(records = records + remote.records.filter { it.id !in localIds },
            cinema = if (takeRemoteCinema) remote.cinema else cinema)
    }

    fun encode(): JSONObject = json(
        "records" to JSONArray(records.map { item ->
            json("id" to item.id, "kind" to item.kind.wire, "content" to item.content,
                "target" to (item.target?.wire ?: JSONObject.NULL), "keywords" to JSONArray(item.keywords),
                "active" to item.active)
        }),
        "cinema" to json("enabled" to cinema.enabled, "budget" to cinema.budget,
            "preference" to (cinema.preference?.wire ?: JSONObject.NULL)),
    )

    companion object {
        fun decode(data: JSONObject): PersonalModel {
            val rows = data.getJSONArray("records")
            val settings = data.getJSONObject("cinema")
            return PersonalModel(
                records = List(rows.length()) { index ->
                    val row = rows.getJSONObject(index)
                    val keywords = row.getJSONArray("keywords")
                    PersonalRecord(
                        id = row.getString("id"),
                        kind = PersonalRecordKind.entries.first { it.wire == row.getString("kind") },
                        content = row.getString("content"),
                        target = if (row.isNull("target")) null else PersonalTarget.entries.first { it.wire == row.getString("target") },
                        keywords = List(keywords.length(), keywords::getString),
                        active = row.getBoolean("active"),
                    )
                },
                cinema = PersonalCinema(
                    enabled = settings.getBoolean("enabled"),
                    budget = settings.getString("budget"),
                    preference = if (settings.isNull("preference")) null
                    else PersonalCinemaWeight.entries.first { it.wire == settings.getString("preference") },
                ),
            )
        }
    }
}

internal class PersonalModelStore(context: Context, profile: String) {
    private val prefs = context.getSharedPreferences(
        "personal-model-${UUID.nameUUIDFromBytes(profile.toByteArray(Charsets.UTF_8))}",
        Context.MODE_PRIVATE,
    )

    fun load(): PersonalModel = prefs.getString("model", null)?.let { PersonalModel.decode(JSONObject(it)) } ?: PersonalModel()

    fun save(model: PersonalModel) {
        val retained = model.records.filter { it.kind == PersonalRecordKind.Memory }.mapTo(mutableSetOf(), PersonalRecord::id)
        val editor = prefs.edit().putString("model", model.encode().toString())
        memoryExpirations().keys.filter { it !in retained }.forEach { editor.remove("expiry/$it") }
        editor.apply()
    }

    fun memoryExpirations(): Map<String, LocalDate> = prefs.all.entries.mapNotNull { (key, value) ->
        if (key.startsWith("expiry/") && value is String) key.removePrefix("expiry/") to LocalDate.parse(value)
        else null
    }.toMap()

    fun setMemoryExpiry(id: String, date: LocalDate?) {
        prefs.edit().putString("expiry/$id", date?.toString()).apply()
    }

    fun semanticSearchEnabled(): Boolean = prefs.getBoolean("semantic-search", false)
    fun setSemanticSearchEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("semantic-search", enabled).apply()
    }

    fun evidenceSuggestionsEnabled(): Boolean = prefs.getBoolean("evidence-suggestions", false)
    fun setEvidenceSuggestionsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("evidence-suggestions", enabled).apply()
    }
}

internal data class PersonalModelSnapshot(val revision: Long, val envelope: PersonalModelEnvelope?, val updatedAt: String?)

internal fun JSONObject.toPersonalModelSnapshot(): PersonalModelSnapshot = PersonalModelSnapshot(
    revision = getLong("revision"),
    envelope = optJSONObject("envelope")?.let {
        PersonalModelEnvelope(it.getString("alg"), it.getString("salt"), it.getString("nonce"), it.getString("ciphertext"))
    },
    updatedAt = if (isNull("updated_at")) null else getString("updated_at"),
)

internal fun PersonalModelEnvelope.encode(): JSONObject =
    json("alg" to alg, "salt" to salt, "nonce" to nonce, "ciphertext" to ciphertext)

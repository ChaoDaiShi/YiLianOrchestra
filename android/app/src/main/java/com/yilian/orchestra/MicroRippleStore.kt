package com.yilian.orchestra

import android.content.Context
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

internal class MicroRippleStore(context: Context, partition: String) {
    private val preferences = context.getSharedPreferences(partition, Context.MODE_PRIVATE)

    fun load(): MicroRippleModel {
        val saved = preferences.getString("model", null) ?: return MicroRippleModel()
        return MicroRippleModel(JSONArray(saved).microRows().map { it.toMicroGoal() })
    }

    fun update(change: (MicroRippleModel) -> MicroRippleModel): MicroRippleModel = synchronized(preferences) {
        val current = load()
        val updated = change(current)
        if (current != updated) {
            val data = JSONArray(updated.goals.map { it.toMicroJson() }).toString()
            if (!preferences.edit().putString("model", data).commit()) throw IOException("无法保存微涟本机记录。")
        }
        updated
    }
}

private fun JSONArray.microRows(): List<JSONObject> = List(length(), ::getJSONObject)
private fun JSONArray.microStrings(): List<String> = List(length(), ::getString)

private fun JSONObject.toMicroGoal(): MicroGoal = MicroGoal(
    id = getString("id"),
    settings = MicroGoalSettings(
        title = getString("title"),
        sources = getJSONArray("sources").microStrings().mapTo(linkedSetOf()) { value -> MicroSource.entries.first { it.wire == value } },
        prompts = getBoolean("prompts"), cooldownHours = getInt("cooldown_hours"), paused = getBoolean("paused"),
        linkedGoalId = if (isNull("linked_goal_id")) null else getString("linked_goal_id"),
    ),
    events = getJSONArray("events").microRows().map { event ->
        MicroEvent(event.getString("id"), MicroSource.entries.first { it.wire == event.getString("source") },
            event.getLong("at"), MicroFeedback.entries.find { it.wire == event.optString("feedback") })
    },
    prompts = getJSONArray("reminders").microRows().map { prompt ->
        MicroPrompt(prompt.getString("id"), MicroSource.entries.first { it.wire == prompt.getString("source") },
            prompt.getJSONArray("event_ids").microStrings(), prompt.getLong("shown_at"),
            MicroPromptStatus.entries.first { it.wire == prompt.getString("status") })
    },
)

private fun MicroGoal.toMicroJson(): JSONObject = json(
    "id" to id, "title" to settings.title, "sources" to JSONArray(settings.sources.map(MicroSource::wire)),
    "prompts" to settings.prompts, "cooldown_hours" to settings.cooldownHours, "paused" to settings.paused,
    "linked_goal_id" to (settings.linkedGoalId ?: JSONObject.NULL),
    "events" to JSONArray(events.map { event ->
        json("id" to event.id, "source" to event.source.wire, "at" to event.at).apply {
            event.feedback?.let { put("feedback", it.wire) }
        }
    }),
    "reminders" to JSONArray(prompts.map { prompt ->
        json("id" to prompt.id, "source" to prompt.source.wire, "event_ids" to JSONArray(prompt.eventIds),
            "shown_at" to prompt.shownAt, "status" to prompt.status.wire)
    }),
)

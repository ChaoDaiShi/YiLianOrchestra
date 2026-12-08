package com.yilian.orchestra

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

@Composable
internal fun DailyDepartureCard(task: AssistantEntry, destination: String, kind: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sync = remember(context) { OrchestraSync.get(context) }
    val store = remember(context) { DailyStore(context) }
    val profile = task.profile
    val preferences = remember(profile) { context.dailyReminderSettings(profile) }
    val eta = task.startAt?.let(OffsetDateTime::parse) ?: return
    var open by rememberSaveable(task.id) { mutableStateOf(false) }
    var origin by rememberSaveable(task.id) { mutableStateOf(preferences.getString("origin", "").orEmpty()) }
    var city by rememberSaveable(task.id) { mutableStateOf("") }
    var cityCode by rememberSaveable(task.id) { mutableStateOf("") }
    var buffer by rememberSaveable(task.id) { mutableStateOf("") }
    var prep by rememberSaveable(task.id) { mutableStateOf("") }
    var walk by rememberSaveable(task.id) { mutableStateOf("") }
    var selected by remember(task.id, task.startAt, destination) { mutableStateOf<DailyRoute?>(null) }
    var results by remember(task.id, task.startAt, destination) { mutableStateOf<List<JSONObject>>(emptyList()) }
    var modes by remember(task.id) { mutableStateOf(setOf("walking", "bicycling", "driving")) }
    var queried by remember(task.id) { mutableStateOf<Instant?>(null) }
    var busy by remember { mutableStateOf(false) }
    var info by remember(task.id) { mutableStateOf("") }
    var observed by rememberSaveable(task.id) { mutableStateOf("") }
    var baseline by remember(task.id) { mutableStateOf<RoutineBaseline?>(null) }
    val habits = remember(profile) { sync.sessions.load().let { sync.lifeTwin(lifeTwinProfile(it), it) } }
    val modesText = mapOf("walking" to "步行", "bicycling" to "骑行", "transit" to "公交", "driving" to "驾车")

    fun work(block: suspend () -> String) {
        if (busy) return
        busy = true
        info = ""
        scope.launch {
            try {
                check(store.currentProfile() == profile) { "档案已切换，请重新打开事务。" }
                info = block()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { info = failure.message ?: "本次未能完成。请稍后重试。" }
            finally { busy = false }
        }
    }
    LaunchedEffect(open, profile, kind) { if (open) baseline = preparationBaseline(habits, kind) }
    TextButton(onClick = { open = !open }) { Text(if (open) "收起出发计划" else "计算出发时间") }
    if (!open) return
    if (info.isNotBlank()) Hint(info)
    Hint("目的地 $destination · 需在 " + formatTime(eta) + " 前到达。按下查询后只发送填写的地点和所选交通方式。")
    OutlinedTextField(origin, { origin = it; results = emptyList(); selected = null }, Modifier.fillMaxWidth(), label = { Text("出发地") })
    TextButton(enabled = origin.isNotBlank(), onClick = {
        preferences.edit().putString("origin", origin.trim()).apply()
        info = "已将出发地保存到本机。"
    }) { Text("保存为常用出发地") }
    OutlinedTextField(city, { city = it; results = emptyList(); selected = null }, Modifier.fillMaxWidth(), label = { Text("城市（选填）") })
    for ((mode, label) in modesText) {
        FilterChip(selected = mode in modes, onClick = {
            modes = if (mode in modes) modes - mode else modes + mode
            results = emptyList(); selected = null
        }, label = { Text(label) })
    }
    if ("transit" in modes) OutlinedTextField(cityCode, { cityCode = it; results = emptyList(); selected = null }, Modifier.fillMaxWidth(),
        label = { Text("公交城市代码（同城）") })
    OutlinedButton(enabled = !busy && origin.isNotBlank() && modes.isNotEmpty(), onClick = {
        work {
            val actor = checkNotNull(sync.sessions.load()) { "请登录后再查询高德路线。" }
            check(queried?.plusSeconds(20)?.isAfter(Instant.now()) != true) { "请至少间隔 20 秒再刷新路线。" }
            val args = json("origin" to origin.trim(), "destination" to destination, "city" to city.trim(), "modes" to JSONArray(modes.toList()))
            cityCode.trim().takeIf(String::isNotBlank)?.let { args.put("transit_city_code", it) }
            queried = Instant.now()
            selected = null
            results = emptyList()
            val reply = JSONObject(sync.remote.fabricPost(actor, "/daily/routes", args, UUID.randomUUID().toString()))
            val routes = reply.getJSONArray("routes")
            results = List(routes.length(), routes::getJSONObject)
            ""
        }
    }) { Text("授权查询高德路线") }

    for (row in results) {
        val label = modesText[row.getString("mode")].orEmpty()
        if (row.optString("status") != "available") Hint("$label · " + row.optString("reason"))
        else {
            val route = DailyRoute.from(row)
            val fare = route.fare?.let { " · ¥$it" }.orEmpty()
            FilterChip(selected = selected?.mode == route.mode, onClick = { selected = route },
                label = { Text("$label · " + route.minutes + " 分钟 · " + route.meters + " 米" + fare) })
            Hint(row.optString("provider") + " · " + route.fetchedAt.atZone(java.time.ZoneId.systemDefault()).toLocalTime().withSecond(0).withNano(0))
        }
    }
    OutlinedTextField(buffer, { buffer = it }, Modifier.fillMaxWidth(), label = { Text("到达缓冲分钟（选填）") })
    OutlinedTextField(walk, { walk = it }, Modifier.fillMaxWidth(), label = { Text("到入口步行分钟（选填）") })
    OutlinedTextField(prep, { prep = it }, Modifier.fillMaxWidth(), label = { Text("准备分钟（选填）") })
    val observedMedian = baseline?.takeIf { it.maturity.ordinal >= LifeMaturity.EARLY_BASELINE.ordinal }?.value?.median
    if (observedMedian != null) {
        TextButton(onClick = { prep = kotlin.math.ceil(observedMedian).toLong().toString() }) {
            Text("使用本人观察的准备时长 · " + kotlin.math.ceil(observedMedian).toLong() + " 分钟")
        }
        Hint("依据 " + baseline!!.observedDays + " 个独立观察日。可修改本次填写的时间。")
    } else Hint("同类事项的准备时间证据不足。可以填写本次预计值。")
    val route = selected
    if (route != null) {
        val calc = runCatching { evaluateDeparture(eta, route.minutes, optionalMinutes(buffer), optionalMinutes(prep), optionalMinutes(walk)) }.getOrNull()
        if (calc != null) {
            Text("准备 " + formatTime(calc.prepareAt))
            Text("最晚计划出发 " + formatTime(calc.leaveAt))
            if (calc.leaveAt <= OffsetDateTime.now()) Hint("计划出发时间已过，按当前路线可能迟到。")
            else OutlinedButton(enabled = !busy, onClick = {
                work { store.planDeparture(profile, task, route, calc); "已建立本机准备和出发提醒。" }
            }) { Text("确认出发提醒") }
        } else Hint("请填写 0–360 范围内的整数分钟。")
        TextButton(onClick = {
            val link = Uri.parse(route.navigation)
            if (link.scheme == "https" && link.host == "uri.amap.com") {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, link)) }
                    .onFailure { info = "设备未找到可以打开高德路线的应用。" }
            }
        }) { Text("打开这条路线") }
    }
    if (eta <= OffsetDateTime.now() || task.status == "reported_done") {
        OutlinedTextField(observed, { observed = it }, Modifier.fillMaxWidth(), label = { Text("本人实际准备了多少分钟") })
        TextButton(enabled = observed.toLongOrNull()?.let { it in 1..360 } == true && !busy, onClick = {
            work {
                val added = recordPreparation(habits, task.id, kind, observed.toLong())
                baseline = preparationBaseline(habits, kind)
                if (added) "已记录本人报告的准备时间。" else "该事项已记录，或手动记录来源未授权。"
            }
        }) { Text("登记实际准备时间") }
    }
    if (baseline != null) TextButton(enabled = !busy, onClick = {
        work { forgetPreparation(habits, kind); baseline = null; "已清除同类事项的准备时间样本。" }
    }) { Text("清除准备时间样本") }
}

private fun optionalMinutes(value: String): Long = if (value.isBlank()) 0 else value.trim().toLong()

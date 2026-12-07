package com.yilian.orchestra

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.OffsetDateTime
import java.time.YearMonth
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

private class CinemaSnapshot(val data: JSONObject) {
    val items = data.getJSONArray("items").let { rows -> List(rows.length(), rows::getJSONObject) }
    val validUntil = data.timestamp("valid_until")
    val status: String = data.getString("status")

    fun fresh(now: OffsetDateTime) = status == "fresh" && validUntil?.isAfter(now) == true
}

private fun JSONObject.timestamp(key: String): OffsetDateTime? =
    if (isNull(key)) null else OffsetDateTime.parse(getString(key))

@Composable
internal fun CinemaLivePane(session: Session?, fromLifeTwin: Boolean, openKnowledge: () -> Unit) {
    val context = LocalContext.current
    val sync = remember(context) { OrchestraSync.get(context) }
    val scope = rememberCoroutineScope()
    var city by rememberSaveable { mutableStateOf("") }
    var film by rememberSaveable { mutableStateOf("") }
    var budgetText by rememberSaveable { mutableStateOf("") }
    var directory by remember { mutableStateOf<CinemaSnapshot?>(null) }
    var selected by remember { mutableStateOf<JSONObject?>(null) }
    var schedule by remember { mutableStateOf<CinemaSnapshot?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var now by remember { mutableStateOf(OffsetDateTime.now()) }
    var remaining by remember(session?.userId, fromLifeTwin) { mutableStateOf<BigDecimal?>(null) }
    var personalLimit by remember(session?.userId, fromLifeTwin) { mutableStateOf<BigDecimal?>(null) }
    val budget = cinemaAmount(budgetText)

    LaunchedEffect(session?.userId, fromLifeTwin) {
        if (!fromLifeTwin) return@LaunchedEffect
        val zone = ZoneId.systemDefault()
        val events = sync.lifeTwin(lifeTwinProfile(session), session).snapshot().events
        val month = YearMonth.now(zone)
        val cinemaCategories = setOf("影院", "电影", "观影")
        val budgeted = events.filter {
            it.eventType == LifeEventTypes.MONTHLY_BUDGET && it.unit == "CNY" && it.category in cinemaCategories
        }.maxByOrNull { it.occurredAt }
        val spent = events.filter {
            it.eventType == LifeEventTypes.EXPENSE && it.unit == "CNY" && it.category == budgeted?.category &&
                YearMonth.from(it.occurredAt.atZone(zone)) == month
        }.sumOf { it.value ?: 0.0 }
        remaining = budgeted?.value?.let { BigDecimal.valueOf((it - spent).coerceAtLeast(0.0)).setScale(2, RoundingMode.DOWN) }
        personalLimit = session?.let { actor ->
            PersonalModelStore(context, sync.profile(actor)).load().cinema.takeIf(PersonalCinema::enabled)?.budget?.let(::cinemaAmount)
        }
    }

    fun load(path: String, apply: (CinemaSnapshot) -> Unit) {
        busy = true
        error = ""
        scope.launch {
            try {
                val session = sync.sessions.load()?.takeIf(Session::isAccount)
                apply(CinemaSnapshot(sync.remote.publicGet(path, session)))
            } catch (error: CancellationException) {
                throw error
            } catch (expired: SessionExpired) {
                error = expired.message.orEmpty()
            } catch (failure: ApiException) {
                error = failure.detail.ifBlank { "暂时无法查询影院数据。" }
            } catch (_: Exception) {
                error = "暂时无法查询影院数据。"
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(directory?.validUntil, schedule?.validUntil) {
        now = OffsetDateTime.now()
        for (until in listOfNotNull(directory?.validUntil, schedule?.validUntil).sorted()) {
            delay(Duration.between(OffsetDateTime.now(), until).toMillis().coerceAtLeast(0) + 1)
            now = OffsetDateTime.now()
        }
    }

    LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Panel {
                SectionTitle("查找影院")
                if (fromLifeTwin) {
                    remaining?.let { Hint("生活孪生中当前观影类别月度余额 " + it.toPlainString() + " 元。") }
                    if (personalLimit != null) TextButton(onClick = {
                        budgetText = personalLimit?.let { if (remaining == null) it else it.min(remaining) }?.toPlainString().orEmpty()
                    }) { Text("采用本人票价偏好与当前预算") }
                    TextButton(onClick = openKnowledge) { Text("在知涟查看影厅与场次说明") }
                }
                OutlinedTextField(city, {
                    city = it.take(40)
                    directory = null
                    selected = null
                    schedule = null
                    error = ""
                }, Modifier.fillMaxWidth(), label = { Text("城市") },
                    enabled = !busy, singleLine = true)
                Button(enabled = !busy && city.isNotBlank(), onClick = {
                    selected = null
                    schedule = null
                    directory = null
                    load("/cinema-live/cinemas?city=" + apiQueryParam(city.trim())) { directory = it }
                }) { Text("查询影院") }
                directory?.let { CinemaSource(it, now, "该城市暂无匹配影院。") }
                if (error.isNotBlank()) Hint(error)
                if (busy) Hint("正在查询影乐星。")
            }
        }
        val cinemas = directory?.takeIf { it.fresh(now) }?.items.orEmpty()
        if (cinemas.isNotEmpty() && selected == null) {
            item { SectionTitle("选择影院") }
            items(cinemas, key = { it.getString("cinema_id") }) { cinema ->
                Panel {
                    TextButton(enabled = !busy, onClick = { selected = cinema; schedule = null; error = "" }) {
                        Text(cinema.getString("name"))
                    }
                    if (!cinema.isNull("address")) Hint(cinema.getString("address"))
                }
            }
        }
        selected?.let { cinema ->
            item {
                Panel {
                    SectionTitle(cinema.getString("name"))
                    if (cinemas.isNotEmpty()) TextButton(enabled = !busy, onClick = {
                        selected = null
                        schedule = null
                        error = ""
                    }) { Text("更换影院") }
                    OutlinedTextField(film, { film = it.take(120); schedule = null }, Modifier.fillMaxWidth(),
                        label = { Text("影片名称（选填）") }, enabled = !busy, singleLine = true)
                    OutlinedTextField(budgetText, { budgetText = it }, Modifier.fillMaxWidth(),
                        label = { Text("每张票预算（元，选填）") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        isError = budgetText.isNotBlank() && budget == null)
                    Button(enabled = !busy, onClick = {
                        val id = apiQueryParam(cinema.getString("cinema_id"))
                        schedule = null
                        load("/cinema-live/showtimes?cinema_id=$id&film=" + apiQueryParam(film.trim())) { schedule = it }
                    }) { Text("查询场次") }
                    Hint("预算在本机与网售参考原价比较。")
                    schedule?.let { CinemaSource(it, now, "暂无符合条件的场次。") }
                }
            }
        }
        val showtimes = schedule?.takeIf { it.fresh(now) }?.items.orEmpty()
        if (showtimes.isNotEmpty()) item { Hint("暂无已核验购票入口。") }
        items(showtimes, key = { it.getString("showtime_id") }) { showtime ->
            Panel {
                SectionTitle(showtime.getString("film"))
                val format = if (showtime.isNull("format")) null else showtime.getString("format")
                val time = showtime.timestamp("starts_at")?.let(::formatTime)
                Text(listOfNotNull(time, showtime.getString("hall_name"), format).joinToString(" · "))
                if (showtime.isNull("price_minor")) {
                    Hint("暂无网售参考原价。")
                } else {
                    val amount = BigDecimal.valueOf(showtime.getLong("price_minor"), 2)
                    Text("网售参考原价 ¥${amount.toPlainString()}")
                    budget?.let { Hint(if (amount <= it) "参考原价在预算内" else "参考原价超过预算") }
                }
            }
        }
    }
}

@Composable
private fun CinemaSource(snapshot: CinemaSnapshot, now: OffsetDateTime, noMatches: String) {
    val uri = LocalUriHandler.current
    val source = snapshot.data
    TextButton(onClick = { uri.openUri(source.getString("source_url")) }) {
        Text("数据来源 · ${source.getString("provider_name")}")
    }
    source.timestamp("updated_at")?.let { Hint("更新于 ${formatTime(it)}") }
    snapshot.validUntil?.let { Hint("有效至 ${formatTime(it)}") }
    when {
        snapshot.status == "unconfigured" -> Hint("当前服务尚未配置影乐星合作凭据。")
        snapshot.status == "unavailable" -> Hint(source.optString("message", "暂无可用数据。"))
        snapshot.validUntil?.isAfter(now) == false -> Hint("已超过数据有效时间，请重新查询。")
        snapshot.status == "no_matches" -> Hint(noMatches)
    }
}

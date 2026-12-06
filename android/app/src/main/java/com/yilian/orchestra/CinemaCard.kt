package com.yilian.orchestra

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import org.json.JSONObject

internal data class CinemaInput(
    val prices: Map<String, String> = emptyMap(),
    val budget: String = "",
    val preference: CinemaPreference = CinemaPreference.Price,
) {
    fun encode(): JSONObject = json("prices" to JSONObject(prices), "budget" to budget, "preference" to preference.name)

    companion object {
        fun decode(data: JSONObject): CinemaInput {
            val prices = data.getJSONObject("prices")
            return CinemaInput(
                prices.keys().asSequence().associateWith(prices::getString),
                data.getString("budget"),
                CinemaPreference.valueOf(data.getString("preference")),
            )
        }
    }
}

@Composable
internal fun CinemaCard(catalog: JSONObject, input: CinemaInput, today: LocalDate, onInput: (CinemaInput) -> Unit) {
    val typography = MaterialTheme.typography
    Text("知涟 · 观影比较", style = typography.titleMedium)
    val entries = catalog.getJSONArray("options")
    val options = List(entries.length(), entries::getJSONObject).filter { option ->
        cinemaClaimCurrent(option.getJSONObject("claim").getString("review_due"), today)
    }
    if (options.size < entries.length()) {
        Text("历史卡片含已超过复核日期的资料。重新询问可获取当前可用资料。")
    }
    if (options.isEmpty()) return

    val prices = options.mapNotNull { option ->
        val id = option.getString("id")
        cinemaAmount(input.prices[id].orEmpty())?.let { id to it }
    }.toMap()
    val budget = cinemaAmount(input.budget)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("暂无实时票价。请录入每人票价与交通费的合计，留空表示未知。费用和偏好仅保存在本机。",
            style = typography.bodySmall)
        for (option in options) {
            val id = option.getString("id")
            CinemaAmountField(option.getString("label") + "每人总价（元）", input.prices[id].orEmpty()) { price ->
                onInput(input.copy(prices = input.prices + (id to price)))
            }
        }
        CinemaAmountField("每人预算（元，选填）", input.budget) { budgetText ->
            onInput(input.copy(budget = budgetText))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (preference in CinemaPreference.entries) {
                FilterChip(
                    selected = input.preference == preference,
                    onClick = { onInput(input.copy(preference = preference)) },
                    label = { Text(preference.label) },
                )
            }
        }
        if (input.budget.isBlank() || budget != null) {
            when (val decision = recommendCinema(prices, budget, input.preference)) {
                CinemaDecision.NoQuote -> Text("还没有有效报价。填写至少一个每人总价后可查看推荐。")
                CinemaDecision.OverBudget -> Text("已填写的报价全部超过每人预算。")
                is CinemaDecision.Recommended -> {
                    val label = options.first { it.getString("id") == decision.id }.getString("label")
                    val price = prices.getValue(decision.id).stripTrailingZeros().toPlainString()
                    Text("推荐 $label · ¥$price / 人", fontWeight = FontWeight.SemiBold)
                    val eligible = if (budget == null) "已报价选项" else "预算内的已报价选项"
                    val reason = when {
                        !decision.matchesPreference -> "${eligible}中暂无匹配「${input.preference.label}」的影厅，推荐其中价格最低的选项。"
                        input.preference == CinemaPreference.Price -> "在${eligible}中总价最低。"
                        input.preference == CinemaPreference.Screen -> "在${eligible}中优先核对扩展画幅。"
                        else -> "在${eligible}中优先核对 Dolby Atmos 音轨。"
                    }
                    Text(reason, style = typography.bodySmall)
                }
            }
        }
        for (option in options) {
            HorizontalDivider()
            CinemaClaim(option.getString("label"), option.getJSONObject("claim"))
        }
    }
}

@Composable
private fun CinemaAmountField(label: String, input: String, change: (String) -> Unit) {
    val invalid = input.isNotBlank() && cinemaAmount(input) == null
    OutlinedTextField(
        value = input,
        onValueChange = change,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        isError = invalid,
        supportingText = if (invalid) { { Text("请输入非负金额，最多两位小数。") } } else null,
    )
}

@Composable
private fun CinemaClaim(label: String, claim: JSONObject) {
    val typography = MaterialTheme.typography
    val reviewDue = claim.getString("review_due")
    Text(label, style = typography.titleSmall)
    Text(claim.getString("summary"), fontWeight = FontWeight.Medium)
    Text(claim.getString("details"), style = typography.bodySmall)
    Text("适用条件 · " + claim.getString("applies_when"), style = typography.bodySmall)
    Text("版本 ${claim.getInt("version")} · 复核截止 $reviewDue", style = typography.labelMedium)
    LifeAtlasSources(claim.getJSONArray("sources"))
}

package com.yilian.orchestra

import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale

data class TimeWindow(val start: OffsetDateTime, val end: OffsetDateTime)

fun isLocallyAvailable(candidate: TimeWindow, busy: TimeWindow?): Boolean =
    busy == null || !candidate.start.isBefore(busy.end) || !busy.start.isBefore(candidate.end)

private val inputTime = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(ResolverStyle.STRICT)
private val displayTime = DateTimeFormatter.ofPattern("M月d日 EEE HH:mm", Locale.SIMPLIFIED_CHINESE)

fun parseLocalTime(input: String): OffsetDateTime {
    val value = input.trim()
    return try {
        OffsetDateTime.parse(value)
    } catch (_: DateTimeParseException) {
        LocalDateTime.parse(value, inputTime).atZone(ZoneId.systemDefault()).toOffsetDateTime()
    }
}

fun formatInputTime(value: OffsetDateTime): String =
    inputTime.format(value.atZoneSameInstant(ZoneId.systemDefault()))

fun formatTime(value: OffsetDateTime): String =
    displayTime.format(value.atZoneSameInstant(ZoneId.systemDefault()))

fun formatWindow(window: TimeWindow): String = "${formatTime(window.start)} 至 ${formatTime(window.end)}"

fun apiTime(value: OffsetDateTime): String = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(value)

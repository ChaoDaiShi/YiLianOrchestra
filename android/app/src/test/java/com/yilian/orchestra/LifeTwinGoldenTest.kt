package com.yilian.orchestra

import java.io.File
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class LifeTwinGoldenTest {
    @Test fun obeysSharedModelCases() {
        val relative = "contracts/life-twin/golden-v1.1.tsv"
        val fixture = listOf(File("../$relative"), File("../../$relative"), File(relative)).first { it.isFile }
        var name = ""
        var now = Instant.EPOCH
        var zone = ZoneId.of("UTC")
        val events = mutableListOf<LifeEvent>()
        var assertions = 0
        for (line in fixture.readLines().filter { it.isNotBlank() && !it.startsWith("#") }) {
            val fields = line.split('\t')
            fun get(index: Int) = fields[index]
            fun optional(index: Int) = get(index).takeUnless { it == "-" }
            fun domain(code: String) = LifeDomain.entries.single { it.code == code }
            when (val row = get(0)) {
                "case" -> {
                    name = get(1)
                    now = Instant.parse(get(2))
                    zone = ZoneId.of(get(3))
                    events.clear()
                }
                "event" -> events += LifeEvent(
                    get(1), domain(get(2)), get(3), Instant.parse(get(4)), Instant.parse(get(5)), ZoneId.of(get(6)),
                    LifeSource.entries.single { it.wire == get(7) }, get(8),
                    LifeEvidence.entries.single { it.lifeWire == get(9) },
                    LifeEventShape.entries.single { it.lifeWire == get(11) }, optional(12)?.let(Instant::parse),
                    optional(13)?.toDouble(), optional(14), category = optional(15), confidence = get(10).toDouble(),
                )
                "correct" -> {
                    val index = events.indexOfFirst { it.eventId == get(1) }
                    events[index] = events[index].copy(value = get(2).toDouble(), observedAt = Instant.parse(get(3)))
                }
                "revoke" -> events.removeAll { it.sourceType.wire == get(1) }
                "budget" -> {
                    val starts = now.atZone(zone).toLocalDate().withDayOfMonth(1).atStartOfDay(zone).toInstant()
                    events += LifeEvent("golden-budget", LifeDomain.SPENDING, LifeEventTypes.MONTHLY_BUDGET, starts, now,
                        zone, LifeSource.MANUAL, "golden-budget", LifeEvidence.USER_REPORTED, LifeEventShape.STATE_CHANGE,
                        value = get(1).toDouble(), unit = "CNY")
                }
                "baseline" -> {
                    val sourceIds = events.filter { it.sourceType.wire == get(3) }.mapTo(hashSetOf(), LifeEvent::eventId)
                    val baseline = TemporalFeatureEngine.analyze(events, now).singleOrNull {
                        it.domain.code == get(1) && it.eventType == get(2) && it.group == get(4) &&
                            it.evidenceIds.all { id -> id in sourceIds }
                    }
                    assertEquals(name, get(11), baseline?.maturity?.lifeWire ?: "no_evidence")
                    assertEquals(name, get(5).toInt(), baseline?.sampleCount ?: 0)
                    assertEquals(name, get(6).toInt(), baseline?.observedDays ?: 0)
                    assertEquals(name, get(7).toDouble(), baseline?.effectiveSamples ?: 0.0, 1e-6)
                    assertEquals(name, get(10).toBooleanStrict(), baseline?.coverageKnown ?: false)
                    optional(8)?.toDouble()?.let { assertEquals(name, it, baseline!!.durationMinutes!!.median, 1e-6) }
                    optional(9)?.toDouble()?.let {
                        val difference = (baseline!!.typicalMinute!!.median - it + 2160) % 1440 - 720
                        assertTrue(name, abs(difference) < 1e-6)
                    }
                    assertions++
                }
                "finding" -> {
                    val domains = get(2).split(',').map(::domain).toSet()
                    val evidence = get(3).split(',')
                    assertTrue(name, LifeForecastEngine.evaluate(LifeSnapshot(events = events), now, zone).any {
                        it.kind == LifeFindingKind.GOAL_CONFLICT && it.domains == domains && it.evidenceIds.containsAll(evidence)
                    })
                    assertions++
                }
                else -> error("Unsupported golden row: $row")
            }
        }
        assertTrue(assertions >= 11)
    }
}

package com.yilian.orchestra

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class MicroRippleTest {
    private val day = 24 * 60 * 60 * 1000L
    private val now = 1796619300000L
    private val settings = MicroGoalSettings("讨论前整理问题", setOf(MicroSource.Manual), prompts = true, cooldownHours = 48)

    @Test fun oneSourceNeedsThreeRecentDistinctEventsAcrossAtLeastOneDay() {
        val goal = MicroRippleModel().add(settings).goals.single()
        val two = goal.recordManual(now - 8 * day, now).recordManual(now - day, now).recordManual(now, now)
        assertEquals(two, two.recordManual(now - day, now))
        assertNull(two.offer(now).visiblePrompt(now))
        val repeated = two.recordManual(now - day / 2, now).offer(now)
        assertEquals(3, repeated.visiblePrompt(now)?.eventIds?.size)
        assertEquals(repeated, repeated.offer(now))
        assertEquals(4, repeated.summary().manual)
    }

    @Test fun ignoredPromptAndCooldownRequireNewEvidenceForAnotherPrompt() {
        val initial = listOf(now - 2 * day, now - day, now).fold(MicroRippleModel().add(settings).goals.single()) { item, at ->
            item.recordManual(at, now)
        }.offer(now)
        val first = requireNotNull(initial.visiblePrompt(now))
        val ignored = initial.respond(first.id, MicroPromptStatus.Ignored)
        assertNull(ignored.offer(now + 2 * day).visiblePrompt(now + 2 * day))
        val newEvidence = listOf(now + day / 20, now + day, now + day + day / 4).fold(ignored) { item, at ->
            item.recordManual(at, now + day + day / 4)
        }
        assertNull(newEvidence.offer(now + day + day / 4).visiblePrompt(now + day + day / 4))
        val nextPrompt = newEvidence.offer(now + 2 * day)
        val second = requireNotNull(nextPrompt.visiblePrompt(now + 2 * day))
        assertNotEquals(first.id, second.id)
        assertEquals(1, nextPrompt.summary().ignored)
        assertEquals(0, nextPrompt.summary().notHelpful)
        assertEquals(1, nextPrompt.respond(second.id, MicroPromptStatus.NotHelpful).summary().notHelpful)
    }

    @Test fun recordOnlyAndPauseAreSeparateAndClosingIsNotFeedback() {
        val recorded = listOf(now - 2 * day, now - day, now).fold(MicroRippleModel().add(settings.copy(prompts = false)).goals.single()) { item, at ->
            item.recordManual(at, now)
        }
        assertNull(recorded.offer(now).visiblePrompt(now))
        val paused = recorded.configure(settings.copy(paused = true))
        assertThrows(IllegalArgumentException::class.java) { paused.recordManual(now, now) }
        assertNull(paused.offer(now).visiblePrompt(now))
        val resumed = paused.configure(settings.copy(paused = false)).offer(now)
        assertNotNull(resumed.visiblePrompt(now))
        val disabled = resumed.configure(settings.copy(sources = setOf(MicroSource.SocialFeedback)))
        assertNull(disabled.offer(now).visiblePrompt(now))
        assertEquals(0, disabled.summary().ignored)
        assertThrows(IllegalArgumentException::class.java) { disabled.recordManual(now, now) }
    }

    @Test fun optionalSocialFeedbackNeedsAuthorizationAndCountsOneResponseOnce() {
        val model = MicroRippleModel().add(settings.copy(sources = setOf(MicroSource.SocialFeedback))).add(settings)
        val (manual, social) = model.goals
        assertThrows(IllegalArgumentException::class.java) { model.recordSocial(manual.id, "response", MicroFeedback.Helpful, now) }
        val recorded = model.recordSocial(social.id, "response", MicroFeedback.Helpful, now)
        assertEquals(listOf(MicroEvent("response", MicroSource.SocialFeedback, now, MicroFeedback.Helpful)), recorded.goals.last().events)
        assertEquals(recorded, recorded.recordSocial(social.id, "response", MicroFeedback.NotHelpful, now + day))
        assertEquals(listOf(manual), recorded.delete(social.id).goals)
    }

    @Test fun storageScopeSeparatesAccountsDevicesAndApiEndpoints() {
        val first = microRipplePartition("https://api-a.example", "first")
        assertEquals(first, microRipplePartition("https://api-a.example/", "first"))
        assertNotEquals(first, microRipplePartition("https://api-a.example", "second"))
        assertNotEquals(first, microRipplePartition("https://api-b.example", "first"))
        assertNotEquals(first, microRipplePartition("https://api-a.example", null))
        assertNotEquals(microRipplePartition("https://api-b.example", null), microRipplePartition("https://api-a.example", null))
    }
}

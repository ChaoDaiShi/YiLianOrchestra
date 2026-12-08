package com.yilian.orchestra

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AccountInputTest {
    @Test fun registrationMatchesThePublicAccountContract() {
        assertEquals("handle", validateAccountInput("register", "刘世超", "at-least-12-chars", "刘世超", "")?.field)
        assertEquals("password", validateAccountInput("register", "orch_2026", "short", "刘世超", "")?.field)
        assertEquals("password", validateAccountInput("register", "orch_2026", "🍃".repeat(6), "刘世超", "")?.field)
        assertEquals("display_name", validateAccountInput("register", "orch_2026", "at-least-12-chars", "  ", "")?.field)
        assertNull(validateAccountInput("register", "  orch_2026  ", "at-least-12-chars", "刘世超", ""))
        assertNull(validateAccountInput("login", "orch_2026", "legacy", "", ""))
    }
}

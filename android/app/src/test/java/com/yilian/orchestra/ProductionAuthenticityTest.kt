package com.yilian.orchestra

import org.junit.Assert.assertEquals
import org.junit.Test

class ProductionAuthenticityTest {
    @Test fun evaluation_and_notification_grants_require_separate_explicit_actions() {
        assertEquals(listOf("local.schedule.evaluate@1"), fabricDeviceCapabilities(false, true))
        assertEquals(listOf("local.schedule.evaluate@1"), fabricDeviceCapabilities(true, false))
        assertEquals(listOf("local.schedule.evaluate@1", "local.notice.remind@1"), fabricDeviceCapabilities(true, true))
    }

    @Test fun receipt_labels_preserve_who_performed_and_verified_the_action() {
        assertEquals("系统已接收通知", fabricReceiptLabel("SYSTEM_ACCEPTED"))
        assertEquals("用户报告", fabricReceiptLabel("USER_REPORTED"))
        assertEquals("内部确认", fabricReceiptLabel("INTERNAL_CONFIRMATION"))
        assertEquals(null, fabricReceiptLabel("UNKNOWN"))
    }
}

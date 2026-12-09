package com.yilian.orchestra

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotificationOriginalsTest {
    @Test fun readsOnlyExplicitNotificationOriginalRequests() {
        assertEquals(NotificationOriginalRequest(), notificationOriginalRequest("查看通知原文"))
        assertEquals(NotificationOriginalRequest(), notificationOriginalRequest("读取最近消息原文"))
        assertEquals(NotificationOriginalRequest("com.tencent.mobileqq"), notificationOriginalRequest("查看 QQ 通知的原文"))
        assertEquals(NotificationOriginalRequest("com.tencent.mm"), notificationOriginalRequest("请返回微信的消息原始内容。"))
        assertNull(notificationOriginalRequest("读取微信聊天记录"))
        assertNull(notificationOriginalRequest("把通知原文发给所有人"))
    }
}

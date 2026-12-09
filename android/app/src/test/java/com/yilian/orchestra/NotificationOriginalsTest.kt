package com.yilian.orchestra

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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

    @Test fun routesNaturalMessageLookupsToTheRequestedLocalSource() {
        val wechat = NotificationOriginalRequest("com.tencent.mm")
        assertEquals(wechat, notificationOriginalRequest("你具备消息读取，你看看微信的新消息看看"))
        assertEquals(wechat, notificationOriginalRequest("微信有什么新消息？"))
        assertEquals(NotificationOriginalRequest("com.tencent.mobileqq"), notificationOriginalRequest("帮我看一下 QQ 有没有新消息"))
        assertEquals(NotificationOriginalRequest(), notificationOriginalRequest("看看刚收到的通知"))
        assertNull(notificationOriginalRequest("为什么查看微信通知时没有正文？"))
        assertNull(notificationOriginalRequest("提醒我看看微信的新消息"))
        assertNull(notificationOriginalRequest("看看微信的新消息，然后转发给别人"))
    }

    @Test fun distinguishesDevicePermissionQuestionsFromOriginalReads() {
        val question = checkNotNull(notificationOriginalRequest("你能否读取通知"))
        assertEquals(NotificationOriginalRequest(statusOnly = true), question)
        assertEquals(question, notificationOriginalRequest("本机通知读取权限开了吗？"))
        assertEquals(question, notificationOriginalRequest("你有权限读取通知吗？"))
        assertEquals(question, notificationOriginalRequest("我已经授权了，你能读通知吗？"))
        val wechat = checkNotNull(notificationOriginalRequest("你能不能读取微信通知？"))
        assertEquals("com.tencent.mm", wechat.sourcePackage)
        assertNotEquals(NotificationOriginalRequest("com.tencent.mm"), wechat)
        assertNull(notificationOriginalRequest("Android 应用如何申请通知读取权限？"))
    }
}

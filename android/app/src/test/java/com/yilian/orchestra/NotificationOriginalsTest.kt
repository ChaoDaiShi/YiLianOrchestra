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
        assertEquals(wechat, notificationOriginalRequest("为什么查看微信通知时没有正文？"))
        assertNull(notificationOriginalRequest("提醒我看看微信的新消息"))
        assertNull(notificationOriginalRequest("看看微信的新消息，然后转发给别人"))
    }

    @Test fun routesQuestionsAboutWhatWasReadToLocalNotificationOriginals() {
        assertEquals(NotificationOriginalRequest(), notificationOriginalRequest("你读取到了什么样的通知"))
        assertEquals(NotificationOriginalRequest(), notificationOriginalRequest("你刚才读到了哪些通知？"))
        assertEquals(NotificationOriginalRequest("com.tencent.mobileqq"), notificationOriginalRequest("你看到哪些 QQ 新消息？"))
        assertEquals(NotificationOriginalRequest(statusOnly = true), notificationOriginalRequest("为什么读不到通知？"))
        assertNull(notificationOriginalRequest("什么样的通知可以关闭？"))
    }

    @Test fun routesNotificationShadeAndBodyQueries() {
        assertEquals(NotificationOriginalRequest(), notificationOriginalRequest("通知栏里有什么新通知？"))
        assertEquals(NotificationOriginalRequest(), notificationOriginalRequest("打开通知原文"))
        assertEquals(NotificationOriginalRequest("com.tencent.mobileqq"), notificationOriginalRequest("查看 QQ 通知正文"))
        assertEquals(NotificationOriginalRequest(statusOnly = true), notificationOriginalRequest("通知读取状态"))
        assertNull(notificationOriginalRequest("通知栏里为什么会有广告？"))
        assertNull(notificationOriginalRequest("去 QQ 搜索历史消息"))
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

    @Test fun checksDeviceStateForCommonTroubleshootingQuestions() {
        assertEquals(NotificationOriginalRequest(statusOnly = true), notificationOriginalRequest("你能看到我手机上的通知吗？"))
        assertEquals(NotificationOriginalRequest("com.tencent.mm", statusOnly = true),
            notificationOriginalRequest("我已经开了权限，为什么还是读不到微信通知？"))
        assertEquals(NotificationOriginalRequest("com.tencent.mobileqq"),
            notificationOriginalRequest("为什么 QQ 通知不显示正文？"))
        assertEquals(NotificationOriginalRequest("com.tencent.mobileqq"), notificationOriginalRequest("帮我看看 QQ 的通知内容"))
        assertNull(notificationOriginalRequest("为什么安卓有通知权限？"))
        assertNull(notificationOriginalRequest("把微信消息原文转发给我"))
    }
}

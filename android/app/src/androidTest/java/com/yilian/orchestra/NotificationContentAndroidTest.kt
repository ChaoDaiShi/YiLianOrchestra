package com.yilian.orchestra

import android.app.Notification
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotificationContentAndroidTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val postedAt = 2_000L

    private fun notification() = NotificationCompat.Builder(context, "notification-content-test")
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setContentTitle("验收标题")

    @Test fun readsExpandedInboxLinesInsteadOfCollapsedPlaceholder() {
        val notification = notification().setContentText("收到2条新消息")
            .setStyle(NotificationCompat.InboxStyle().addLine("第一条正文").addLine("第二条正文"))
            .build()
        assertEquals("第一条正文\n第二条正文", notification.content(postedAt)?.text)
        notification.extras.putCharSequenceArray(Notification.EXTRA_TEXT_LINES, arrayOf("第一条正文", null, "第二条正文"))
        assertEquals("第一条正文\n第二条正文", notification.content(postedAt)?.text)
    }

    @Test fun readsBigTextAndFallsBackFromAnEmptyExpandedField() {
        val expanded = notification().setContentText("简短预览")
            .setStyle(NotificationCompat.BigTextStyle().bigText("展开后的完整正文"))
            .build()
        assertEquals("展开后的完整正文", expanded.content(postedAt)?.text)
        expanded.extras.putCharSequence(Notification.EXTRA_BIG_TEXT, " ")
        assertEquals("简短预览", expanded.content(postedAt)?.text)
        assertEquals(" 第一行\n  第二行 ", notification().setContentText(" 第一行\n  第二行 ").build().content(postedAt)?.text)
    }

    @Test fun readsLatestMessagingTextAndItsOriginalTime() {
        val sender = Person.Builder().setName("测试发送人").build()
        val notification = notification().setStyle(
            NotificationCompat.MessagingStyle(Person.Builder().setName("本机用户").build())
                .setConversationTitle("测试群聊")
                .setGroupConversation(true)
                .addMessage("较新的正文", 1_800L, sender)
                .addMessage("较早的正文", 1_200L, sender),
        ).build()
        val content = checkNotNull(notification.content(postedAt))
        assertEquals("测试群聊", content.title)
        assertEquals("较新的正文", content.text)
        assertEquals(1_800L, content.time)
        assertEquals("测试发送人", content.sender)
    }

    @Test fun distinguishesPlaceholderFromARealTextDescriptionAndSkipsGroupSummaries() {
        val placeholder = checkNotNull(notification().setContentText("你收到 3 条新消息").build().content(postedAt))
        assertEquals("", placeholder.text)
        assertEquals("这条通知只提供了提示，正文未公开。", placeholder.bodyNote)
        assertEquals(placeholder.bodyNote, notification().setContentText("收到一条新消息").build().content(postedAt)?.bodyNote)
        assertEquals("这条通知没有提供正文。", notification().build().content(postedAt)?.bodyNote)
        assertEquals("[动画表情]", notification().setContentText("[动画表情]").build().content(postedAt)?.text)
        assertNull(notification().setGroup("qa").setGroupSummary(true).build().content(postedAt))
    }

    @Test fun keepsTheAppsTextDescriptionForAMediaMessage() {
        val message = NotificationCompat.MessagingStyle.Message("[动画表情]", 1_800L, null as Person?)
            .setData("image/gif", Uri.parse("content://test-notification/animation"))
        val content = checkNotNull(notification().setStyle(
            NotificationCompat.MessagingStyle(Person.Builder().setName("本机用户").build()).addMessage(message),
        ).build().content(postedAt))
        assertEquals("[动画表情]", content.text)
        assertEquals("附件可在原应用中查看。", content.bodyNote)
    }
}

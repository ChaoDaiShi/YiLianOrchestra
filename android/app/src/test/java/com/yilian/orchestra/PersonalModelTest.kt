package com.yilian.orchestra

import org.junit.Assert.assertEquals
import org.junit.Test

class PersonalModelTest {
    @Test fun mergeKeepsTheReviewedLocalRecordAndAddsCloudOnlyRecords() {
        val localRecord = PersonalRecord("same", PersonalRecordKind.Goal, "本机记录", active = false)
        val cloudRecord = localRecord.copy(content = "另一端改过的记录", active = true)
        val addition = PersonalRecord("new", PersonalRecordKind.Memory, "另一端新增记录", keywords = listOf("关键词"))
        val local = PersonalModel(listOf(localRecord), PersonalCinema(budget = "38"))
        val cloud = PersonalModel(listOf(cloudRecord, addition), PersonalCinema(true, "52", PersonalCinemaWeight.Sound))

        assertEquals(listOf(localRecord, addition), local.merge(cloud, false).records)
        assertEquals(local.cinema, local.merge(cloud, false).cinema)
        assertEquals(cloud.cinema, local.merge(cloud, true).cinema)
    }
}

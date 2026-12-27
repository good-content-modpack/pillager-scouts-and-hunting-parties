package com.goodcontent.pillagerscouts.system

import kotlin.test.Test
import kotlin.test.assertEquals

class CampaignRouteSlotsTest {
    @Test fun `retained completed routes do not consume search slots and expire without polling`() {
        data class Job(val id: String, val completion: Long? = null)
        val paused = listOf(Job("one", 5), Job("two", 18), Job("three", 20))
        assertEquals(0, activeSearchCount(paused) { it.completion != null })
        val withFourth = paused + Job("fourth")
        assertEquals(1, activeSearchCount(withFourth) { it.completion != null })
        assertEquals(listOf("one"), excessCompletedSearches(paused, 3) { 35 - it.completion!! >= 30 }.map(Job::id))
        val fourthCompleted = paused + Job("fourth", 25)
        assertEquals(listOf("one"), excessCompletedSearches(fourthCompleted, 3) { false }.map(Job::id))
        assertEquals(listOf("one", "two", "three", "fourth"),
            excessCompletedSearches(fourthCompleted, 3) { 60 - it.completion!! >= 30 }.map(Job::id))
    }
}

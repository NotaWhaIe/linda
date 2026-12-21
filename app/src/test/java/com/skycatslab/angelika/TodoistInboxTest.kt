package com.skycatslab.angelika

import org.junit.Assert.*
import org.junit.Test

class TodoistInboxTest {
    private val a = InboxChange("1", "Тест")
    private val b = InboxChange("2", "Тест")
    private val old = mapOf(a.id to a)
    @Test fun fullReplacesOld() {
        assertEquals(mapOf(b.id to b), mergeInbox(old, true, listOf(b)))
    }
    @Test fun changesUseIdsAndDoNotDuplicate() {
        val edited = a.copy(title = "Проверка")
        assertEquals(mapOf(a.id to edited, b.id to b),
            mergeInbox(old, false, listOf(b, b, edited)))
    }
    @Test fun completedDeletedOrMovedDisappear() {
        assertTrue(mergeInbox(old, false, listOf(a.copy(title = null))).isEmpty())
        assertEquals(old, mergeInbox(old, false, emptyList()))
    }
}

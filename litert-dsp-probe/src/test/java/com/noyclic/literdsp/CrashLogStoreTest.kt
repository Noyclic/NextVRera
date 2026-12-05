package com.noyclic.literdsp

import org.junit.Assert.assertEquals
import org.junit.Test

class CrashLogStoreTest {
    @Test
    fun firstRecordDoesNotStartWithAnArtificialBlankLine() {
        assertEquals("first", CrashLogStore.joinRecords("", "first"))
    }

    @Test
    fun recordsAreSeparatedByActualNewlineCharacters() {
        assertEquals("first\nsecond", CrashLogStore.joinRecords("first", "second"))
    }

    @Test
    fun existingTrailingNewlineIsNotDuplicated() {
        assertEquals("first\nsecond", CrashLogStore.joinRecords("first\n", "second"))
    }
}

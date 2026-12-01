package com.setholson.journal

import com.setholson.journal.model.JournalEntry
import com.setholson.journal.ui.HomeSlotSeeMoreKind
import com.setholson.journal.ui.buildHomeEntrySlots
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HomeSlotLayoutTest {

    private fun entry(id: Long, year: Int, title: String = "Entry $id") = JournalEntry(
        id = id,
        title = title,
        body = "Body $id",
        year = year,
        month = 12,
        dayOfMonth = 1,
        createdAtEpochMs = id * 1000L,
        updatedAtEpochMs = id * 1000L,
    )

    @Test
    fun zeroPreviousYearsShowsFourRecentAndBottomSeeMore() {
        val recent = listOf(entry(10, 2026), entry(9, 2026), entry(8, 2026), entry(7, 2026), entry(6, 2026))
        val slots = buildHomeEntrySlots(allEntries = recent, onThisDay = emptyList())

        assertEquals(4, slots.size)
        assertEquals(listOf(10L, 9L, 8L, 7L), slots.map { it.entry?.id })
        assertTrue(slots.none { it.isPreviousYear })
        assertEquals(HomeSlotSeeMoreKind.NONE, slots[0].seeMoreKind)
        assertEquals(HomeSlotSeeMoreKind.NONE, slots[1].seeMoreKind)
        assertEquals(HomeSlotSeeMoreKind.NONE, slots[2].seeMoreKind)
        assertEquals(HomeSlotSeeMoreKind.ALL_ENTRIES, slots[3].seeMoreKind)
        assertEquals(5, slots[3].totalCountForSeeMore)
    }

    @Test
    fun onePreviousYearBumpsRecentDownByOne() {
        val prev1 = entry(100, 2025)
        val recent = listOf(entry(10, 2026), entry(9, 2026), entry(8, 2026), prev1)
        val slots = buildHomeEntrySlots(allEntries = recent, onThisDay = listOf(prev1))

        assertEquals(4, slots.size)
        assertEquals(listOf(100L, 10L, 9L, 8L), slots.map { it.entry?.id })
        assertTrue(slots[0].isPreviousYear)
        assertFalse(slots[1].isPreviousYear)
        assertEquals(HomeSlotSeeMoreKind.NONE, slots[1].seeMoreKind)
        assertEquals(HomeSlotSeeMoreKind.ALL_ENTRIES, slots[3].seeMoreKind)
    }

    @Test
    fun twoPreviousYearsTakeFirstTwoSlotsWithoutPrevOverflow() {
        val prev1 = entry(101, 2025)
        val prev2 = entry(102, 2024)
        val recent = listOf(entry(10, 2026), entry(9, 2026), entry(8, 2026), prev1, prev2)
        val slots = buildHomeEntrySlots(allEntries = recent, onThisDay = listOf(prev1, prev2))

        assertEquals(4, slots.size)
        assertEquals(listOf(101L, 102L, 10L, 9L), slots.map { it.entry?.id })
        assertTrue(slots[0].isPreviousYear)
        assertTrue(slots[1].isPreviousYear)
        assertEquals(HomeSlotSeeMoreKind.NONE, slots[1].seeMoreKind)
        assertFalse(slots[2].isPreviousYear)
        assertEquals(HomeSlotSeeMoreKind.ALL_ENTRIES, slots[3].seeMoreKind)
    }

    @Test
    fun threeOrMorePreviousYearsAddsSeeMorePreviousYearsOnSecondSlot() {
        val prev1 = entry(101, 2025)
        val prev2 = entry(102, 2024)
        val prev3 = entry(103, 2023)
        val recent = listOf(entry(10, 2026), entry(9, 2026), entry(8, 2026), prev1, prev2, prev3)
        val slots = buildHomeEntrySlots(allEntries = recent, onThisDay = listOf(prev1, prev2, prev3))

        assertEquals(4, slots.size)
        assertEquals(listOf(101L, 102L, 10L, 9L), slots.map { it.entry?.id })
        assertTrue(slots[0].isPreviousYear)
        assertTrue(slots[1].isPreviousYear)
        assertEquals(HomeSlotSeeMoreKind.PREVIOUS_YEARS, slots[1].seeMoreKind)
        assertEquals(3, slots[1].totalCountForSeeMore)
        assertFalse(slots[2].isPreviousYear)
        assertEquals(HomeSlotSeeMoreKind.ALL_ENTRIES, slots[3].seeMoreKind)
        assertEquals(6, slots[3].totalCountForSeeMore)
    }

    @Test
    fun fewerThanFourEntriesKeepsBottomSeeMoreSlot() {
        val recent = listOf(entry(10, 2026), entry(9, 2026))
        val slots = buildHomeEntrySlots(allEntries = recent, onThisDay = emptyList())

        assertEquals(4, slots.size)
        assertEquals(10L, slots[0].entry?.id)
        assertEquals(9L, slots[1].entry?.id)
        assertNull(slots[2].entry)
        assertNull(slots[3].entry)
        assertEquals(HomeSlotSeeMoreKind.ALL_ENTRIES, slots[3].seeMoreKind)
        assertEquals(2, slots[3].totalCountForSeeMore)
    }
}

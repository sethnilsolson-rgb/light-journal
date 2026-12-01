package com.setholson.journal

import com.setholson.journal.data.AutoTagAnalyzer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoTagAnalyzerTest {

    @Test
    fun detectsMultipleSpecificTagsFromEntryText() {
        val text = "Went for a long hike in the mountains with family today. So grateful for peaceful moments and reading Alma afterwards."
        val tags = AutoTagAnalyzer.detectTags(text)
        assertTrue("Expected Outdoors in $tags", "Outdoors" in tags)
        assertTrue("Expected Family in $tags", "Family" in tags)
        assertTrue("Expected Grateful in $tags", "Grateful" in tags)
        assertTrue("Expected Scripture in $tags", "Scripture" in tags)
    }

    @Test
    fun detectsUserCustomTagsCaseInsensitively() {
        val text = "Practiced piano for an hour and finished my sourdough starter."
        val tags = AutoTagAnalyzer.detectTags(
            text = text,
            customTags = listOf("Sourdough", "Woodworking"),
        )
        assertTrue("Expected custom tag Sourdough in $tags", "Sourdough" in tags)
        assertTrue("Expected Music in $tags", "Music" in tags)
        assertFalse("Did not expect Woodworking in $tags", "Woodworking" in tags)
    }

    @Test
    fun respectsMaxTagCapAndShortTextGuard() {
        assertTrue(AutoTagAnalyzer.detectTags("hi").isEmpty())
        val longText = "Work school gym run hike family friends prayer church scripture grateful anxious tired music travel money budget"
        val tags = AutoTagAnalyzer.detectTags(longText, maxTags = 5)
        assertTrue(tags.size <= 5)
    }
}

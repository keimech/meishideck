package com.businesscard.scanner.util

import org.junit.Assert.assertEquals
import org.junit.Test

class TagUtilsTest {

    @Test
    fun `parse trims whitespace removes blanks and deduplicates preserving order`() {
        assertEquals(
            listOf("tech", "sales", "Tokyo"),
            TagUtils.parse(" tech , , sales, tech , Tokyo ")
        )
    }

    @Test
    fun `parse returns empty list for blank input`() {
        assertEquals(emptyList<String>(), TagUtils.parse("   , , "))
    }

    @Test
    fun `parseAllSorted flattens deduplicates and sorts tags`() {
        val result = TagUtils.parseAllSorted(listOf("sales, tech", "design, tech", ""))
        assertEquals(listOf("design", "sales", "tech"), result)
    }

    @Test
    fun `add appends new tag without duplicates`() {
        assertEquals("tech,sales", TagUtils.add("tech", " sales "))
        assertEquals("tech,sales", TagUtils.add("tech,sales", "tech"))
        assertEquals("tech", TagUtils.add("tech", "   "))
    }

    @Test
    fun `remove deletes matching tag cleanly`() {
        assertEquals("tech,Tokyo", TagUtils.remove("tech, sales, Tokyo", "sales"))
        assertEquals("", TagUtils.remove("sales", "sales"))
    }

    @Test
    fun `merge combines existing and suggested tags without duplicates`() {
        assertEquals("VIP,tech,sales", TagUtils.merge("VIP, tech", listOf("tech", "sales")))
    }

    @Test
    fun `cloud parsed tag detection and marking is idempotent`() {
        assertEquals(false, TagUtils.isCloudParsed("tech,sales"))
        val marked = TagUtils.markCloudParsed("tech, sales")
        assertEquals(true, TagUtils.isCloudParsed(marked))
        assertEquals("tech,sales,${TagUtils.TAG_CLOUD_PARSED}", marked)
        // 二重付与されないこと
        assertEquals(marked, TagUtils.markCloudParsed(marked))
    }
}

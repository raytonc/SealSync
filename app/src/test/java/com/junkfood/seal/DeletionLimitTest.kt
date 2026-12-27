package com.junkfood.seal

import org.junit.Assert.assertEquals
import org.junit.Test

class DeletionLimitTest {

    private fun ids(range: IntRange) = range.mapTo(mutableSetOf()) { "video$it" }

    @Test
    fun `ten deletions go ahead and eleven are held`() {
        assertEquals(emptySet<String>(), DeletionLimit.needsApproval(ids(1..10), emptySet()))
        assertEquals(ids(1..11), DeletionLimit.needsApproval(ids(1..11), emptySet()))
    }

    @Test
    fun `approved tracks are not asked about again`() {
        assertEquals(emptySet<String>(), DeletionLimit.needsApproval(ids(1..300), ids(1..300)))
        assertEquals(emptySet<String>(), DeletionLimit.needsApproval(ids(1..310), ids(1..300)))
    }

    @Test
    fun `approving one batch does not cover a later large one`() {
        assertEquals(ids(301..320), DeletionLimit.needsApproval(ids(1..320), ids(1..300)))
    }
}

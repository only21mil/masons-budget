package com.sats21m.vogelvault.data

import kotlin.test.Test
import kotlin.test.assertTrue

class NaturalCompareTest {
    @Test
    fun `numeric ID chunks sort naturally`() {
        assertTrue(naturalCompare("buy-9", "buy-10") < 0)
        assertTrue(naturalCompare("buy-10", "buy-2") > 0)
        assertTrue(naturalCompare("buy-10", "buy-10") == 0)
    }
}

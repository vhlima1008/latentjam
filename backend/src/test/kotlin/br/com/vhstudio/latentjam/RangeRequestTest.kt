/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class RangeRequestTest {
    @Test
    fun parsesOpenEndedSuffixAndBoundedRanges() {
        assertNull(parseRange(null, 100))
        assertEquals(ByteRange(0, 0), parseRange("bytes=0-0", 100))
        assertEquals(ByteRange(40, 99), parseRange("bytes=40-", 100))
        assertEquals(ByteRange(96, 99), parseRange("bytes=-4", 100))
        assertEquals(ByteRange(95, 99), parseRange("bytes=95-200", 100))
    }

    @Test
    fun rejectsMalformedAndUnsatisfiableRanges() {
        listOf("items=0-1", "bytes=0-1,4-5", "bytes=-0", "bytes=100-", "bytes=8-7", "bytes=abc").forEach {
            assertFailsWith<RangeNotSatisfiableException> { parseRange(it, 100) }
        }
        assertFailsWith<RangeNotSatisfiableException> { parseRange("bytes=0-", 0) }
    }
}

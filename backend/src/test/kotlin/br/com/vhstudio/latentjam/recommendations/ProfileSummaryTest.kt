/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.recommendations

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProfileSummaryTest {
    @Test
    fun `personalization flag parses PostgreSQL jsonb formatting`() {
        assertTrue(profileSummaryPersonalized("{\"personalized\": true, \"learningEnabled\": true}"))
        assertFalse(profileSummaryPersonalized("{\"personalized\": false, \"learningEnabled\": true}"))
        assertFalse(profileSummaryPersonalized("{}"))
        assertFalse(profileSummaryPersonalized("not-json"))
    }
}

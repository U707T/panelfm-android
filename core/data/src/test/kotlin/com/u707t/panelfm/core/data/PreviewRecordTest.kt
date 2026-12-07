package com.u707t.panelfm.core.data

import org.junit.Assert.*
import org.junit.Test

class PreviewRecordTest {
    private val uri = "local:///pictures/a.png"

    @Test fun `startup cleanup matches the exact saved record`() {
        assertTrue(previewRecordMatches("AUTO|$uri|100", uri, expectedAt = 100))
    }

    @Test fun `late cleanup preserves a newly reopened copy of the same file`() {
        assertFalse(previewRecordMatches("AUTO|$uri|200", uri, expectedAt = 100))
    }

    @Test fun `existing URI only cleanup still matches without requiring a timestamp`() {
        assertTrue(previewRecordMatches("IMAGE|$uri|200", uri))
        assertFalse(previewRecordMatches("AUTO|local:///other.png|200", uri))
    }

    @Test fun `URI may contain separators and trailing whitespace`() {
        val path = "local:///a|b.png \n"
        assertTrue(previewRecordMatches("AUTO|$path|100", path, expectedAt = 100))
        assertFalse(previewRecordMatches("AUTO|$path|100", path.trim(), expectedAt = 100))
    }

    @Test fun `malformed records cannot match a startup cleanup`() {
        for (raw in listOf("", "AUTO", "AUTO|$uri", "|$uri|100", "AUTO|$uri|bad")) {
            assertFalse(previewRecordMatches(raw, uri, expectedAt = 100))
        }
    }
}

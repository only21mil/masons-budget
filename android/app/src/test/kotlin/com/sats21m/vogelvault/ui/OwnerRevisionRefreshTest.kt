package com.sats21m.vogelvault.ui

import com.sats21m.vogelvault.data.OwnerRevision
import com.sats21m.vogelvault.data.OwnerRevisions
import com.sats21m.vogelvault.domain.FamilyMember
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OwnerRevisionRefreshTest {
    @Test
    fun `changed owner or domain revision triggers refresh`() {
        val before = revisions(1.0, mapOf("transactions" to 4.0))
        assertTrue(ownerRevisionsAdvanced(before, revisions(2.0, mapOf("transactions" to 4.0))))
        assertTrue(ownerRevisionsAdvanced(before, revisions(1.0, mapOf("transactions" to 5.0))))
    }

    @Test
    fun `unchanged revisions skip refetch`() {
        val before = revisions(1.0, mapOf("transactions" to 4.0))
        assertFalse(ownerRevisionsAdvanced(before, revisions(1.0, mapOf("transactions" to 4.0))))
    }

    @Test
    fun `tracker skips its baseline and refreshes only after an advance`() {
        val tracker = OwnerRevisionTracker()
        val before = revisions(1.0, mapOf("transactions" to 4.0))
        assertFalse(tracker.update(before))
        assertFalse(tracker.update(before))
        assertTrue(tracker.update(revisions(1.0, mapOf("transactions" to 5.0))))
    }

    private fun revisions(revision: Double, domains: Map<String, Double>) = OwnerRevisions(
        contractVersion = 1,
        viewer = FamilyMember.VICTOR,
        owners = listOf(OwnerRevision(FamilyMember.VICTOR, revision, domains, 10.0)),
    )
}

package com.agenticfocus.data.sync

import com.agenticfocus.data.entity.DayTaskEntity
import com.agenticfocus.data.entity.SyncQueueEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncRulesTest {

    private fun entry(id: String, op: String, at: Long, table: String = "day_tasks", payload: String = "p$at") =
        SyncQueueEntity(entityType = table, entityId = id, operation = op, payload = payload, createdAt = at)

    private val none = pendingMutations(emptyList(), "day_tasks")

    @Test
    fun `une tache jamais confirmee par le serveur n'est jamais supprimee`() {
        // « locale » n'est pas dans les confirmees : le serveur ne l'a jamais recue.
        assertEquals(listOf("supprimee-ailleurs"), taskIdsToDelete(listOf("a", "supprimee-ailleurs"), setOf("a"), none))
    }

    @Test
    fun `une reponse vide ne supprime rien`() {
        assertEquals(emptyList<String>(), taskIdsToDelete(listOf("a", "b"), emptySet(), none))
    }

    @Test
    fun `une tache modifiee localement et en attente n'est pas supprimee`() {
        val pending = pendingMutations(listOf(entry("b", "UPSERT", 1)), "day_tasks")
        assertEquals(emptyList<String>(), taskIdsToDelete(listOf("a", "b"), setOf("a"), pending))
    }

    @Test
    fun `seule la derniere operation d'une ligne compte, par table`() {
        val p = pendingMutations(
            listOf(entry("x", "DELETE", 3), entry("x", "UPSERT", 1), entry("y", "UPSERT", 2), entry("z", "UPSERT", 4, "domains")),
            "day_tasks"
        )
        assertEquals(setOf("x"), p.deletes)
        assertEquals(mapOf("y" to "p2"), p.upserts)
        assertFalse(p.isPending("z"))
    }

    @Test
    fun `doublon de routine - la tache du serveur garde l'avancement local`() {
        val remote = DayTaskEntity(id = "r", date = "2026-12-25", name = "Lire", plannedPomodoros = 2, completedPomodoros = 0, position = 0)
        val merged = mergeRoutineDuplicate(remote, remote.copy(id = "l", completedPomodoros = 1, isCompleted = true))
        assertEquals("r", merged.id)
        assertEquals(1, merged.completedPomodoros)
        assertTrue(merged.isCompleted)
    }

    @Test
    fun `les essais s'espacent de 30 s a 10 min`() {
        assertEquals(listOf(0L, 30_000L, 60_000L, 120_000L, 240_000L, 480_000L, 600_000L), (0..6).map { retryDelayMs(it) })
        assertEquals(600_000L, retryDelayMs(5_000))
    }
}

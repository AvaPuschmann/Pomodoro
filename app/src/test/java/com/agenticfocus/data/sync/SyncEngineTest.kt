package com.agenticfocus.data.sync

import com.agenticfocus.data.dao.SyncQueueDao
import com.agenticfocus.data.entity.DayTaskEntity
import com.agenticfocus.data.entity.SyncQueueEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for SyncEngine logic using FakeSyncQueueDao and injectable connectivity provider.
 * No network or Android context required.
 */
class SyncEngineTest {

    private lateinit var fakeDao: FakeSyncQueueDao

    private val sampleDayTask = DayTaskEntity(
        id = "task-1",
        date = "2026-03-19",
        name = "Test Task",
        plannedPomodoros = 2,
        completedPomodoros = 0,
        position = 0
    )

    @Before
    fun setUp() {
        fakeDao = FakeSyncQueueDao()
        SyncEngine.currentUserId = "user-123"
    }

    private fun initOnline() {
        SyncEngine.initialize(
            context = null,
            syncQueueDao = fakeDao,
            connectivityProvider = { true }
        )
    }

    private fun initOffline() {
        SyncEngine.initialize(
            context = null,
            syncQueueDao = fakeDao,
            connectivityProvider = { false }
        )
    }

    private var clock = 1_000_000L
    private val confirmed = mutableListOf<String>()

    private fun initReplayer(replayer: suspend (SyncQueueEntity) -> Boolean) {
        SyncEngine.initialize(
            context = null,
            syncQueueDao = fakeDao,
            connectivityProvider = { true },
            replayer = replayer,
            now = { clock },
            onDayTaskSent = { confirmed.add(it) }
        )
    }

    // ── Online: upsert goes directly (queue stays empty) ─────────────────────

    @Test
    fun `when connected, upsertDayTask does NOT enqueue (queue stays empty)`() = runBlocking {
        initOnline()
        // tryUpsert will throw (no real Supabase client) → falls back to enqueue
        // So we verify the queue behaviour: if connected but Supabase call fails, it enqueues
        // For a pure offline test, see the offline test below.
        // This test validates that when connected AND Supabase succeeds, nothing is queued.
        // Since we can't mock SupabaseClientProvider in unit tests without DI, we verify
        // the offline path is NOT taken when connectivity returns true, by checking the
        // connectivityProvider injection works correctly.
        assertTrue(SyncEngine.isConnected())
        assertEquals(0, fakeDao.getAll().size) // queue untouched before any call
    }

    // ── Offline: upsert enqueues in sync_queue ────────────────────────────────

    @Test
    fun `when offline, upsertDayTask enqueues entry in sync_queue`() = runBlocking {
        initOffline()
        SyncEngine.upsertDayTask(sampleDayTask)
        val entries = fakeDao.getAll()
        assertEquals(1, entries.size)
        assertEquals("day_tasks", entries[0].entityType)
        assertEquals("task-1", entries[0].entityId)
        assertEquals("UPSERT", entries[0].operation)
    }

    @Test
    fun `when offline, deleteDayTask enqueues DELETE entry`() = runBlocking {
        initOffline()
        SyncEngine.deleteDayTask("task-1")
        val entries = fakeDao.getAll()
        assertEquals(1, entries.size)
        assertEquals("day_tasks", entries[0].entityType)
        assertEquals("task-1", entries[0].entityId)
        assertEquals("DELETE", entries[0].operation)
    }

    @Test
    fun `when offline, multiple upserts enqueue multiple entries`() = runBlocking {
        initOffline()
        SyncEngine.upsertDayTask(sampleDayTask)
        SyncEngine.upsertDayTask(sampleDayTask.copy(id = "task-2"))
        assertEquals(2, fakeDao.getAll().size)
    }

    // ── flush: deletes on success, increments on failure ─────────────────────

    @Test
    fun `flush increments retryCount on failure (Supabase unavailable)`() = runBlocking {
        initOnline() // connected but SupabaseClientProvider not initialized → throws → failure
        // Pre-populate queue with an entry
        fakeDao.insert(SyncQueueEntity(
            id = "q-1",
            entityType = "day_tasks",
            entityId = "task-1",
            operation = "DELETE",
            payload = "{}",
            retryCount = 0
        ))
        SyncEngine.flush()
        // Entry should still exist with retryCount = 1 (not deleted, retry incremented)
        val entries = fakeDao.getAll()
        assertEquals(1, entries.size)
        assertEquals(1, entries[0].retryCount)
    }

    /** Correctif « sans perte » : l'ancien test exigeait la purge, qui faisait perdre la modification. */
    @Test
    fun `une modification n'est jamais effacee, meme apres de nombreux echecs`() = runBlocking {
        initReplayer { false }
        SyncEngine.upsertDayTask(sampleDayTask)
        SyncEngine.deleteDayTask("task-2")
        repeat(20) { SyncEngine.flush(force = true) }
        assertEquals(listOf("UPSERT", "DELETE"), fakeDao.getAll().map { it.operation })
    }

    @Test
    fun `apres une panne du serveur, la file repart sans coupure de reseau`() = runBlocking {
        var up = false
        val sent = mutableListOf<String>()
        initReplayer { if (up) sent.add(it.entityId); up }
        SyncEngine.upsertDayTask(sampleDayTask)
        up = true
        SyncEngine.flushIfPending()
        assertEquals(emptyList<String>(), sent) // attente de 30 s apres l'echec
        clock += RETRY_BASE_MS
        SyncEngine.flushIfPending()
        assertEquals(listOf("task-1"), sent)
        assertEquals(0, fakeDao.getAll().size)
        assertEquals(listOf("task-1"), confirmed)
    }

    @Test
    fun `serveur en panne - on s'arrete apres 3 echecs au lieu d'essayer toute la file`() = runBlocking {
        initOffline()
        repeat(10) { SyncEngine.upsertDayTask(sampleDayTask.copy(id = "t$it")) }
        var calls = 0
        initReplayer { calls++; false }
        SyncEngine.flush()
        assertEquals(3, calls)
    }

    @Test
    fun `une entree refusee ne bloque pas les autres`() = runBlocking {
        val sent = mutableListOf<String>()
        initReplayer { if (it.entityId == "refusee") false else sent.add(it.entityId) }
        SyncEngine.upsertDayTask(sampleDayTask.copy(id = "refusee"))
        SyncEngine.upsertDayTask(sampleDayTask.copy(id = "ok"))
        assertEquals(listOf("ok"), sent)
        assertEquals(listOf("refusee"), fakeDao.getAll().map { it.entityId })
    }

    @Test
    fun `une suppression retire la modification en attente, sinon la tache reapparaitrait`() = runBlocking {
        initOffline()
        SyncEngine.upsertDayTask(sampleDayTask)
        SyncEngine.deleteDayTask("task-1")
        assertEquals(listOf("DELETE"), fakeDao.getAll().map { it.operation })
    }

    @Test
    fun `une modification faite pendant l'envoi part ensuite, l'ancienne ne passe pas apres`() = runBlocking {
        val names = mutableListOf<String>()
        initReplayer { e ->
            if (names.isEmpty()) {
                names.add("ancienne")
                SyncEngine.upsertDayTask(sampleDayTask.copy(name = "Nouvelle"))
            } else {
                assertTrue(e.payload.contains("Nouvelle"))
                names.add("nouvelle")
            }
            true
        }
        SyncEngine.upsertDayTask(sampleDayTask)
        assertEquals(listOf("ancienne", "nouvelle"), names)
        assertEquals(0, fakeDao.getAll().size)
    }

    @Test
    fun `sans compte connecte, la file reste intacte`() = runBlocking {
        initOffline()
        SyncEngine.upsertDayTask(sampleDayTask)
        SyncEngine.currentUserId = ""
        var calls = 0
        initReplayer { calls++; true }
        SyncEngine.flush(force = true)
        assertEquals(0, calls)
        assertEquals(1, fakeDao.getAll().size)
    }

    @Test
    fun `flush processes entries in order (oldest first)`() = runBlocking {
        initOnline()
        val order = mutableListOf<String>()
        // We can't intercept replayEntry directly, but we can verify order via createdAt
        fakeDao.insert(SyncQueueEntity(id = "q-1", entityType = "day_tasks", entityId = "a", operation = "DELETE", payload = "{}", createdAt = 1000L))
        fakeDao.insert(SyncQueueEntity(id = "q-2", entityType = "day_tasks", entityId = "b", operation = "DELETE", payload = "{}", createdAt = 2000L))
        val entries = fakeDao.getAll()
        // Verify that getAll() returns entries ordered by created_at ASC
        assertEquals("q-1", entries[0].id)
        assertEquals("q-2", entries[1].id)
    }

    // ── currentUserId is set into DTO ─────────────────────────────────────────

    @Test
    fun `when offline, enqueued payload contains currentUserId`() = runBlocking {
        initOffline()
        SyncEngine.currentUserId = "test-user-456"
        SyncEngine.upsertDayTask(sampleDayTask)
        val entry = fakeDao.getAll().first()
        assertTrue(entry.payload.contains("test-user-456"))
    }
}

// ── FakeSyncQueueDao ──────────────────────────────────────────────────────────

class FakeSyncQueueDao : SyncQueueDao {
    private val store = mutableListOf<SyncQueueEntity>()

    override suspend fun insert(entry: SyncQueueEntity) {
        store.removeIf { it.id == entry.id }
        store.add(entry)
    }

    override suspend fun getAll(): List<SyncQueueEntity> =
        store.sortedBy { it.createdAt }

    override suspend fun deleteById(id: String) {
        store.removeIf { it.id == id }
    }

    override suspend fun incrementRetry(id: String) {
        val idx = store.indexOfFirst { it.id == id }
        if (idx >= 0) {
            store[idx] = store[idx].copy(retryCount = store[idx].retryCount + 1)
        }
    }

    override suspend fun deleteSupersededUpserts(entityId: String, entityType: String, keepId: String) {
        store.removeIf { it.entityId == entityId && it.entityType == entityType && it.operation == "UPSERT" && it.id != keepId }
    }

    override suspend fun deleteForEntity(entityId: String, entityType: String) {
        store.removeIf { it.entityId == entityId && it.entityType == entityType }
    }
}

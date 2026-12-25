package com.agenticfocus.data.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.agenticfocus.data.dao.SyncQueueDao
import com.agenticfocus.data.entity.DailyReflectionEntity
import com.agenticfocus.data.entity.DayTaskEntity
import com.agenticfocus.data.entity.DomainEntity
import com.agenticfocus.data.entity.GoalEntity
import com.agenticfocus.data.entity.PomodoroSessionEntity
import com.agenticfocus.data.entity.ProjectEntity
import com.agenticfocus.data.entity.RoutineEntity
import com.agenticfocus.data.entity.RoutineItemEntity
import com.agenticfocus.data.entity.SubtaskEntity
import com.agenticfocus.data.entity.SyncQueueEntity
import com.agenticfocus.data.entity.TagEntity
import com.agenticfocus.data.entity.TaskTemplateEntity
import com.agenticfocus.data.supabase.SupabaseClientProvider
import com.agenticfocus.data.supabase.dto.toDto
import io.github.jan.supabase.postgrest.from
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

object SyncEngine {

    private var syncQueueDao: SyncQueueDao? = null
    private var connectivityProvider: () -> Boolean = { isConnectedDefault() }
    private var context: Context? = null
    @Volatile
    var currentUserId: String = ""

    private val flushMutex = Mutex()
    @Volatile
    private var runAgain = false
    private val nextAttemptAt = ConcurrentHashMap<String, Long>()
    private var replayer: suspend (SyncQueueEntity) -> Boolean = { replayEntry(it) }
    private var onDayTaskSent: suspend (String) -> Unit = {}
    private var now: () -> Long = { System.currentTimeMillis() }

    fun initialize(
        context: Context?,
        syncQueueDao: SyncQueueDao,
        connectivityProvider: (() -> Boolean)? = null,
        replayer: (suspend (SyncQueueEntity) -> Boolean)? = null,
        now: () -> Long = { System.currentTimeMillis() },
        onDayTaskSent: suspend (String) -> Unit = {}
    ) {
        this.replayer = replayer ?: { replayEntry(it) }
        this.now = now
        this.onDayTaskSent = onDayTaskSent
        nextAttemptAt.clear()
        this.context = context?.applicationContext
        this.syncQueueDao = syncQueueDao
        this.connectivityProvider = connectivityProvider ?: { isConnectedDefault() }
    }

    fun isConnected(): Boolean = connectivityProvider()

    private fun isConnectedDefault(): Boolean {
        val ctx = context ?: return false
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    // ── Écritures : toujours dans la file D'ABORD, puis envoi ──────────────────
    // Avant, l'envoi direct précédait la file : une ancienne entrée pouvait repartir après une modification
    // plus récente, et une fermeture de l'app pendant l'envoi perdait la modification.

    suspend fun upsertDayTask(entity: DayTaskEntity) =
        enqueueAndSend("day_tasks", entity.id, "UPSERT", Json.encodeToString(entity.toDto(currentUserId)))

    suspend fun deleteDayTask(id: String) = enqueueAndSend("day_tasks", id, "DELETE", "{}")

    suspend fun upsertPomodoroSession(entity: PomodoroSessionEntity) =
        enqueueAndSend("pomodoro_sessions", entity.id, "UPSERT", Json.encodeToString(entity.toDto(currentUserId)))

    suspend fun upsertDomain(entity: DomainEntity) =
        enqueueAndSend("domains", entity.id, "UPSERT", Json.encodeToString(entity.toDto(currentUserId)))

    suspend fun deleteDomain(id: String) = enqueueAndSend("domains", id, "DELETE", "{}")

    suspend fun upsertTemplate(entity: TaskTemplateEntity) =
        enqueueAndSend("task_templates", entity.id, "UPSERT", Json.encodeToString(entity.toDto(currentUserId)))

    suspend fun deleteTemplate(id: String) = enqueueAndSend("task_templates", id, "DELETE", "{}")

    suspend fun upsertSubtask(entity: SubtaskEntity) =
        enqueueAndSend("subtasks", entity.id, "UPSERT", Json.encodeToString(entity.toDto(currentUserId)))

    suspend fun deleteSubtask(id: String) = enqueueAndSend("subtasks", id, "DELETE", "{}")

    suspend fun upsertGoal(entity: GoalEntity) =
        enqueueAndSend("goals", entity.id, "UPSERT", Json.encodeToString(entity.toDto(currentUserId)))

    suspend fun deleteGoal(id: String) = enqueueAndSend("goals", id, "DELETE", "{}")

    suspend fun upsertDailyReflection(entity: DailyReflectionEntity) =
        enqueueAndSend("daily_reflections", entity.id, "UPSERT", Json.encodeToString(entity.toDto()))

    suspend fun deleteDailyReflection(id: String) = enqueueAndSend("daily_reflections", id, "DELETE", "{}")

    suspend fun upsertRoutine(entity: RoutineEntity) =
        enqueueAndSend("routines", entity.id, "UPSERT", Json.encodeToString(entity.toDto()))

    suspend fun deleteRoutine(id: String) = enqueueAndSend("routines", id, "DELETE", "{}")

    suspend fun upsertRoutineItem(entity: RoutineItemEntity) =
        enqueueAndSend("routine_items", entity.id, "UPSERT", Json.encodeToString(entity.toDto()))

    suspend fun deleteRoutineItem(id: String) = enqueueAndSend("routine_items", id, "DELETE", "{}")

    suspend fun upsertProject(entity: ProjectEntity) =
        enqueueAndSend("projects", entity.id, "UPSERT", Json.encodeToString(entity.toDto()))

    suspend fun deleteProject(id: String) = enqueueAndSend("projects", id, "DELETE", "{}")

    suspend fun upsertTag(entity: TagEntity) =
        enqueueAndSend("tags", entity.id, "UPSERT", Json.encodeToString(entity.toDto()))

    suspend fun deleteTag(id: String) = enqueueAndSend("tags", id, "DELETE", "{}")

    // ── Flush (process offline queue) ─────────────────────────────────────────

    /**
     * Envoie la file. Une entrée n'est JAMAIS effacée sans confirmation du serveur : avant, une création ou
     * modification était purgée après 5 échecs, puis la relecture suivante supprimait la tâche du téléphone.
     *
     * Un échec espace les essais de cette entrée (30 s à 10 min) sans bloquer les autres. Après
     * [MAX_CONSECUTIVE_FAILURES] échecs d'affilée, le serveur est considéré en panne : on s'arrête là.
     *
     * @param force ignore l'attente entre deux essais (retour du réseau ou au premier plan).
     */
    suspend fun flush(force: Boolean = false) {
        // Mode local : ne JAMAIS flusher, les entrées attendent le prochain vrai signIn.
        // Repositionner OFFLINE est indispensable : AgenticFocusApp.onAvailable appelle
        // setSyncing() AVANT flush(). Un simple `return` laisserait le statut coincé sur
        // SYNCING et l'indicateur tournerait indéfiniment.
        if (com.agenticfocus.data.auth.StandaloneMode.isActive) {
            SyncStatusManager.setOffline()
            return
        }
        val dao = syncQueueDao ?: return
        // Pas encore connecté à un compte : le serveur refuserait tout, on garde la file intacte.
        if (currentUserId.isBlank()) {
            SyncStatusManager.setSynced()
            return
        }
        runAgain = true
        // Un seul envoi à la fois. Si un envoi est en cours, il refera un passage grâce à runAgain.
        while (runAgain && flushMutex.tryLock()) {
            try {
                runAgain = false
                drain(dao, force)
            } finally {
                flushMutex.unlock()
            }
        }
    }

    private suspend fun drain(dao: SyncQueueDao, force: Boolean) {
        if (dao.getAll().isEmpty()) {
            SyncStatusManager.setSynced()
            return
        }
        SyncStatusManager.setSyncing()
        // Lignes dont une entrée a échoué ou attend : les entrées suivantes de la même ligne ne doivent pas la doubler.
        val blocked = HashSet<String>()
        var consecutiveFailures = 0
        while (consecutiveFailures < MAX_CONSECUTIVE_FAILURES) {
            // Relue à chaque tour : une modification faite pendant l'envoi remplace l'ancienne.
            val entry = nextEntry(dao.getAll(), blocked, force) ?: break
            if (replayer(entry)) {
                if (entry.entityType == "day_tasks" && entry.operation == "UPSERT") onDayTaskSent(entry.entityId)
                dao.deleteById(entry.id)
                nextAttemptAt.remove(entry.id)
                consecutiveFailures = 0
            } else {
                dao.incrementRetry(entry.id)
                nextAttemptAt[entry.id] = now() + retryDelayMs(entry.retryCount + 1)
                blocked.add(entry.rowKey())
                consecutiveFailures++
            }
        }
        if (dao.getAll().isEmpty()) SyncStatusManager.setSynced() else SyncStatusManager.setError()
    }

    private fun nextEntry(entries: List<SyncQueueEntity>, blocked: MutableSet<String>, force: Boolean): SyncQueueEntity? {
        for (e in entries) {
            if (e.rowKey() in blocked) continue
            if (!force && now() < (nextAttemptAt[e.id] ?: 0L)) {
                blocked.add(e.rowKey())
                continue
            }
            return e
        }
        return null
    }

    private fun SyncQueueEntity.rowKey() = "$entityType/$entityId"

    /** Passage périodique : ne fait rien, et ne change pas le statut affiché, si la file est vide. */
    suspend fun flushIfPending() {
        val dao = syncQueueDao ?: return
        if (isConnected() && dao.getAll().isNotEmpty()) flush()
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private suspend fun tryDelete(table: String, id: String): Boolean {
        return try {
            SupabaseClientProvider.client.from(table).delete {
                filter { eq("id", id) }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun enqueueAndSend(entityType: String, entityId: String, operation: String, payload: String) {
        enqueue(entityType, entityId, operation, payload)
        if (isConnected()) flush()
    }

    private suspend fun enqueue(entityType: String, entityId: String, operation: String, payload: String) {
        val dao = syncQueueDao ?: return
        val entry = SyncQueueEntity(
            entityType = entityType,
            entityId = entityId,
            operation = operation,
            payload = payload
        )
        // Insérer AVANT de retirer les anciennes : une interruption entre les deux ne perd rien.
        // Une suppression retire aussi les modifications en attente, sinon elles recréeraient la ligne.
        dao.insert(entry)
        dao.deleteSupersededUpserts(entityId, entityType, entry.id)
    }

    private suspend fun replayEntry(entry: SyncQueueEntity): Boolean {
        return when (entry.operation) {
            "DELETE" -> tryDelete(entry.entityType, entry.entityId)
            "UPSERT" -> replayUpsert(entry)
            else -> true // unknown operation — discard
        }
    }

    private suspend fun replayUpsert(entry: SyncQueueEntity): Boolean {
        return try {
            when (entry.entityType) {
                "day_tasks" -> {
                    val dto = Json.decodeFromString<com.agenticfocus.data.supabase.dto.DayTaskDto>(entry.payload)
                    SupabaseClientProvider.client.from("day_tasks").upsert(dto)
                }
                "pomodoro_sessions" -> {
                    val dto = Json.decodeFromString<com.agenticfocus.data.supabase.dto.PomodoroSessionDto>(entry.payload)
                    SupabaseClientProvider.client.from("pomodoro_sessions").upsert(dto)
                }
                "domains" -> {
                    val dto = Json.decodeFromString<com.agenticfocus.data.supabase.dto.DomainDto>(entry.payload)
                    SupabaseClientProvider.client.from("domains").upsert(dto)
                }
                "task_templates" -> {
                    val dto = Json.decodeFromString<com.agenticfocus.data.supabase.dto.TaskTemplateDto>(entry.payload)
                    SupabaseClientProvider.client.from("task_templates").upsert(dto)
                }
                "subtasks" -> {
                    val dto = Json.decodeFromString<com.agenticfocus.data.supabase.dto.SubtaskDto>(entry.payload)
                    SupabaseClientProvider.client.from("subtasks").upsert(dto)
                }
                "goals" -> {
                    val dto = Json.decodeFromString<com.agenticfocus.data.supabase.dto.GoalDto>(entry.payload)
                    SupabaseClientProvider.client.from("goals").upsert(dto)
                }
                "routines" -> {
                    val dto = Json.decodeFromString<com.agenticfocus.data.supabase.dto.RoutineDto>(entry.payload)
                    SupabaseClientProvider.client.from("routines").upsert(dto)
                }
                "routine_items" -> {
                    val dto = Json.decodeFromString<com.agenticfocus.data.supabase.dto.RoutineItemDto>(entry.payload)
                    SupabaseClientProvider.client.from("routine_items").upsert(dto)
                }
                "projects" -> {
                    val dto = Json.decodeFromString<com.agenticfocus.data.supabase.dto.ProjectDto>(entry.payload)
                    SupabaseClientProvider.client.from("projects").upsert(dto)
                }
                "tags" -> {
                    val dto = Json.decodeFromString<com.agenticfocus.data.supabase.dto.TagDto>(entry.payload)
                    SupabaseClientProvider.client.from("tags").upsert(dto)
                }
                "daily_reflections" -> {
                    val dto = Json.decodeFromString<com.agenticfocus.data.supabase.dto.DailyReflectionDto>(entry.payload)
                    SupabaseClientProvider.client.from("daily_reflections").upsert(dto)
                }
                else -> { /* unknown table — discard */ }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    const val MAX_CONSECUTIVE_FAILURES = 3
}

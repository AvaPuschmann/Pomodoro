package com.agenticfocus.data.sync

import android.util.Log
import androidx.room.withTransaction
import com.agenticfocus.BuildConfig
import com.agenticfocus.data.db.AppDatabase
import com.agenticfocus.data.entity.DayTaskEntity
import com.agenticfocus.data.supabase.SupabaseClientProvider
import com.agenticfocus.data.supabase.dto.DailyReflectionDto
import com.agenticfocus.data.supabase.dto.DayTaskDto
import com.agenticfocus.data.supabase.dto.DomainDto
import com.agenticfocus.data.supabase.dto.GoalDto
import com.agenticfocus.data.supabase.dto.PomodoroSessionDto
import com.agenticfocus.data.supabase.dto.ProjectDto
import com.agenticfocus.data.supabase.dto.RoutineDto
import com.agenticfocus.data.supabase.dto.RoutineItemDto
import com.agenticfocus.data.supabase.dto.SubtaskDto
import com.agenticfocus.data.supabase.dto.TagDto
import com.agenticfocus.data.supabase.dto.TaskTemplateDto
import com.agenticfocus.data.supabase.dto.toEntity
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.filter.FilterOperator
import io.github.jan.supabase.realtime.PostgresAction
import io.github.jan.supabase.realtime.RealtimeChannel
import io.github.jan.supabase.realtime.Realtime
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.decodeOldRecord
import io.github.jan.supabase.realtime.decodeRecord
import io.github.jan.supabase.realtime.postgresChangeFlow
import io.github.jan.supabase.realtime.realtime
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull

object RealtimeSyncManager {

    private const val TAG = "RealtimeSyncManager"
    private const val PAGE_SIZE = 1000
    // Filet de secours si le realtime rate des events.
    //
    // 2026-08-06 : porté de 2 min à 5 min. Chaque tick déclenche un pullSync() complet
    // (toutes les tables, sans filtre updated_at) ; à 2 min cela représentait ~3,2 GB/mois
    // d'egress Supabase, principal contributeur au dépassement du quota gratuit après le
    // desktop (voir _bmad-output/implementation-artifacts/quick-spec-egress-reduction.md).
    //
    // Sûr car trois autres chemins déclenchent déjà un pull complet et ne changent pas :
    // le pull de démarrage dans startSync(), monitorReconnect() sur toute reconnexion
    // Realtime, et surtout triggerPull() depuis MainActivity.onResume — c'est-à-dire à
    // chaque retour de l'utilisateur dans l'app, le moment où la fraîcheur compte vraiment.
    private const val PERIODIC_INTERVAL_MS = 300_000L // 5 minutes

    /**
     * True tant que l'utilisateur a l'app à l'écran (MainActivity : onResume / onPause).
     *
     * En arrière-plan : le pull périodique est suspendu tout de suite, et le temps réel est fermé après
     * [BACKGROUND_GRACE_MS]. Le garder ouvert n'est PAS gratuit : tant qu'un appareil est abonné, Supabase
     * relit le journal de la base environ une fois par seconde (10,4 millions de lectures en 125 jours,
     * relevé du 20/12/2026). Au retour, on se réabonne et une relecture rattrape ce qui a changé.
     *
     * Le minuteur n'en dépend pas : il tourne dans TimerService et écrit par l'API.
     */
    @Volatile
    var isForeground: Boolean = true
        private set

    private const val BACKGROUND_GRACE_MS = 30_000L
    /** Une reconnexion ne relance pas une relecture complète si la dernière a moins de 2 min : elle la reporte. */
    private const val MIN_RECONNECT_PULL_MS = 120_000L

    private val lifecycleScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + CoroutineExceptionHandler { _, e ->
        Log.w(TAG, "Lifecycle error swallowed: ${e.message}")
    })
    /** Fermeture et réouverture ne se chevauchent jamais. */
    private val lifecycleMutex = Mutex()
    private var closeJob: Job? = null
    private var pausedUserId: String? = null
    @Volatile
    private var lastPullStartedAt = 0L

    fun onForeground() {
        isForeground = true
        closeJob?.cancel()
        closeJob = null
        lifecycleScope.launch {
            lifecycleMutex.withLock {
                val userId = pausedUserId
                if (userId != null && isForeground) {
                    Log.d(TAG, "Retour au premier plan : réouverture du temps réel")
                    startSync(userId, resuming = true)
                } else {
                    SyncEngine.flushIfPending()
                }
            }
        }
    }

    fun onBackground() {
        isForeground = false
        closeJob?.cancel()
        closeJob = lifecycleScope.launch {
            delay(BACKGROUND_GRACE_MS)
            // Une fois commencée, la fermeture va au bout : une réouverture attend le verrou.
            withContext(NonCancellable) {
                lifecycleMutex.withLock { if (!isForeground) closeForBackground() }
            }
        }
    }

    private suspend fun closeForBackground() {
        val userId = currentSyncUserId ?: return
        Log.d(TAG, "Arrière-plan : fermeture du temps réel")
        val scope = syncScope
        // Même ordre que stopSync (A2.5) : désabonner AVANT d'annuler le scope.
        try { realtimeChannel?.unsubscribe() } catch (e: Exception) { Log.w(TAG, "unsubscribe: ${e.message}") }
        scope?.cancel()
        syncScope = null
        realtimeChannel = null
        currentSyncUserId = null
        pausedUserId = userId
        try { SupabaseClientProvider.client.realtime.disconnect() } catch (e: Exception) { Log.w(TAG, "disconnect: ${e.message}") }
    }

    // A2.5 — Swallows uncaught exceptions from Realtime subscription cleanup.
    // supabase-kt 2.6.1 has a race condition in CallbackManagerImpl.removeCallbackById
    // (AtomicMutableList not thread-safe for concurrent removes). Without this handler,
    // an IndexOutOfBoundsException during awaitClose of any postgresChangeFlow propagates
    // as FATAL EXCEPTION and kills the process — observed historically across April 2026.
    // SupervisorJob isolates failures but does NOT catch them ; we need this handler.
    private val swallowRealtimeRaces = CoroutineExceptionHandler { _, e ->
        Log.w(TAG, "Realtime subscription cleanup error swallowed: ${e.message}")
    }

    private var db: AppDatabase? = null
    private var syncScope: CoroutineScope? = null
    private var realtimeChannel: RealtimeChannel? = null
    private var currentSyncUserId: String? = null

    fun initialize(db: AppDatabase) {
        this.db = db
    }

    /** @param resuming retour d'arrière-plan : l'état « première relecture faite » est conservé. */
    fun startSync(userId: String, resuming: Boolean = false) {
        // Idempotent guard: AuthViewModel calls startSync from both restoreSession()
        // and sessionStatusFlow.collect — they can fire within milliseconds of each
        // other during app cold-start. Without this guard, the 2nd call's internal
        // stopSync() cancels the 1st run's in-flight subscriptions+pullSync (Job was
        // cancelled cascade), leaving the channel in an inconsistent state on the
        // server (Realtime events stop arriving on mobile even though the websocket
        // is connected). Skipping the duplicate call preserves the stable subscription.
        if (currentSyncUserId == userId && syncScope?.isActive == true) {
            Log.d(TAG, "startSync($userId) skipped — already running with same user")
            return
        }
        if (!resuming) stopSync()
        pausedUserId = null
        currentSyncUserId = userId
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob() + swallowRealtimeRaces)
        syncScope = scope
        scope.launch {
            try {
                val ch = SupabaseClientProvider.client.channel("android-sync-$userId")
                realtimeChannel = ch

                subscribeToTable<DayTaskDto>(ch, "day_tasks", userId, scope,
                    onUpsert = { dto -> db?.let { applyRemoteDayTask(it, dto) }?.let { SyncEngine.upsertDayTask(it) } },
                    onDeleteById = { id -> db?.dayTaskDao()?.deleteById(id) }
                )
                subscribeToTable<PomodoroSessionDto>(ch, "pomodoro_sessions", userId, scope,
                    onUpsert = { dto -> db?.pomodoroSessionDao()?.upsert(dto.toEntity()) },
                    onDeleteById = { id -> db?.pomodoroSessionDao()?.deleteById(id) }
                )
                subscribeToTable<DomainDto>(ch, "domains", userId, scope,
                    onUpsert = { dto -> db?.domainDao()?.insert(dto.toEntity()) },
                    onDeleteById = { id -> db?.domainDao()?.deleteById(id) }
                )
                subscribeToTable<TaskTemplateDto>(ch, "task_templates", userId, scope,
                    onUpsert = { dto -> db?.taskTemplateDao()?.insert(dto.toEntity()) },
                    onDeleteById = { id -> db?.taskTemplateDao()?.deleteById(id) }
                )
                subscribeToTable<SubtaskDto>(ch, "subtasks", userId, scope,
                    onUpsert = { dto -> db?.subtaskDao()?.upsert(dto.toEntity()) },
                    onDeleteById = { id -> db?.subtaskDao()?.deleteById(id) }
                )
                subscribeToTable<GoalDto>(ch, "goals", userId, scope,
                    onUpsert = { dto -> db?.goalDao()?.upsert(dto.toEntity()) },
                    onDeleteById = { id -> db?.goalDao()?.deleteById(id) }
                )
                // A1 — Realtime subscriptions for routines + routine_items
                subscribeToTable<RoutineDto>(ch, "routines", userId, scope,
                    onUpsert = { dto -> db?.routineDao()?.upsertRoutine(dto.toEntity()) },
                    onDeleteById = { id -> db?.routineDao()?.deleteRoutine(id) }
                )
                subscribeToTable<RoutineItemDto>(ch, "routine_items", userId, scope,
                    onUpsert = { dto -> db?.routineDao()?.upsertRoutineItem(dto.toEntity()) },
                    onDeleteById = { id -> db?.routineDao()?.deleteRoutineItem(id) }
                )
                // Story 24-1 Sprint 22 Epic 24 — daily_reflections (Bilan du Jour)
                // Party Mode 2026-05-21 décision Q2 : applyRemoteUpsert avec getByPeriodKey BEFORE upsert
                // pour gérer collision index unique (user_id, period_key) avec id différents (race cross-device).
                subscribeToTable<DailyReflectionDto>(ch, "daily_reflections", userId, scope,
                    onUpsert = { dto ->
                        val dao = db?.dailyReflectionDao() ?: return@subscribeToTable
                        val entity = dto.toEntity()
                        val existing = dao.getByPeriodKey(entity.userId, entity.periodKey)
                        if (existing != null && existing.id != entity.id) {
                            dao.deleteById(existing.id)
                        }
                        dao.upsertFromRemote(entity)
                    },
                    onDeleteById = { id -> db?.dailyReflectionDao()?.deleteById(id) }
                )
                // Mode Projet — Story 17-9. Gated FEATURE_PROJECTS (16-1).
                // Listener registered BEFORE channel.subscribe() per supabase-kt pitfall #4.
                if (BuildConfig.FEATURE_PROJECTS) {
                    subscribeToTable<ProjectDto>(ch, "projects", userId, scope,
                        onUpsert = { dto -> db?.projectDao()?.upsert(dto.toEntity()) },
                        onDeleteById = { id -> db?.projectDao()?.deleteById(id) }
                    )
                    // Story 22-2 / Sprint 20 — Tags subscription (shared with Library Desktop).
                    subscribeToTable<TagDto>(ch, "tags", userId, scope,
                        onUpsert = { dto -> db?.tagDao()?.upsert(dto.toEntity()) },
                        onDeleteById = { id -> db?.tagDao()?.deleteById(id) }
                    )
                }

                // Belt-and-suspenders: even though subscribeToTable now suspends until
                // its onStart fires, the upstream callbackFlow producer (which calls
                // addPostgresChange to register the filter on the channel) runs slightly
                // after onStart due to Kotlin Flow operator ordering. A short delay gives
                // the producer block time to finish registration before SUBSCRIBE is sent.
                delay(300)
                val subCount = if (BuildConfig.FEATURE_PROJECTS) 10 else 8
                Log.d(TAG, "All $subCount Realtime subscriptions registered, calling channel.subscribe()")
                ch.subscribe()

                // Envoyer avant de relire. (L'ancien nettoyage effaçait ici, à chaque démarrage, les
                // modifications de routines pas encore envoyées.)
                SyncEngine.flush(force = true)
                pullSync(userId)
                monitorReconnect(userId, scope)
                startPeriodicSync(userId, scope)
            } catch (e: Exception) {
                Log.w(TAG, "startSync failed: ${e.message}")
            }
        }
    }

    fun stopSync() {
        val scope = syncScope
        val ch = realtimeChannel
        // A2.5 — Unsubscribe BEFORE cancelling scope. If we cancel the scope first,
        // all 8 subscription flows' awaitClose handlers race to call removeCallbackById
        // concurrently and the underlying AtomicMutableList in supabase-kt 2.6.1 trips
        // an IndexOutOfBoundsException. Sequencing the unsubscribe first lets the
        // channel close cleanly before the flow scope is torn down.
        if (ch != null) {
            try {
                // Fire-and-forget on a temporary scope outside the cancelled one,
                // so the unsubscribe survives the scope teardown.
                CoroutineScope(Dispatchers.IO + swallowRealtimeRaces).launch {
                    try { ch.unsubscribe() } catch (_: Exception) {}
                }
            } catch (_: Exception) {}
        }
        scope?.cancel()
        syncScope = null
        realtimeChannel = null
        currentSyncUserId = null
        pausedUserId = null
        SyncStatusManager.resetFirstPullCompleted()
    }

    /** A1 (F8) — Manual pull trigger, called from MainActivity.onResume to catch up
     *  on Realtime events potentially missed while the app was in background. */
    fun triggerPull(userId: String) {
        val scope = syncScope ?: return
        scope.launch {
            if (SyncStatusManager.status.value != SyncStatusManager.SyncStatus.OFFLINE) {
                pullSync(userId)
            }
        }
    }

    // ── Paginated fetch helper ────────────────────────────────────────────────
    // A1 (F3) — CRITICAL: rethrow on error. NEVER return a partial dataset.
    // The caller pullSync() must skip reconciliation if this throws, otherwise
    // a truncated fetch silently deletes local rows beyond the truncation point
    // (the bug pagination was meant to prevent — see desktop feedback_desktop_sync_pagination).
    private suspend inline fun <reified T : Any> fetchAllUserRows(
        table: String,
        userId: String
    ): List<T> {
        val all = mutableListOf<T>()
        var from = 0
        while (true) {
            val page = try {
                SupabaseClientProvider.client.from(table)
                    .select {
                        filter { eq("user_id", userId) }
                        range(from.toLong(), (from + PAGE_SIZE - 1).toLong())
                    }
                    .decodeList<T>()
            } catch (e: Exception) {
                Log.e(TAG, "fetchAllUserRows failed for $table at offset $from: ${e.message}")
                throw e
            }
            if (page.isEmpty()) break
            all.addAll(page)
            if (page.size < PAGE_SIZE) break
            from += PAGE_SIZE
        }
        return all
    }

    // ── Pull sync (catch-up on startup, reconnect, onResume, and periodic) ────

    private suspend fun pullSync(userId: String) {
        lastPullStartedAt = System.currentTimeMillis()
        SyncStatusManager.setSyncing()
        val db = db ?: return
        try {
            // ── Domains: clear-then-replace (preserve invariant for orphan cleanup, F5) ─
            // C1 follow-up : wrap in withTransaction so Room Flow observers don't see
            // an intermediate empty state between deleteAll() and the inserts (was
            // causing Library tab + EditTaskForm domain dropdown to flash empty for
            // hundreds of ms after every pullSync — every 5 min, onResume, reconnect).
            // Bug "Library souvent vide" 2026-05-27 : skip clear-then-replace si Supabase
            // renvoie une liste vide → évite data loss permanent si fetch retourne 0 lignes
            // (RLS misfire, session juste restaurée, hiccup serveur). Parité avec
            // PullSync.ts desktop ligne 49 (if domains.length > 0). Suppression utilisateur
            // explicite reste géré via Realtime onDelete (delete par id, pas wipe global).
            val tDomains = System.currentTimeMillis()
            val domains = fetchAllUserRows<DomainDto>("domains", userId)
            if (domains.isNotEmpty()) {
                db.withTransaction {
                    val pending = pendingFor(db, "domains")
                    db.domainDao().deleteAll()
                    domains.filterNot { pending.isPending(it.id) }.forEach { db.domainDao().insert(it.toEntity()) }
                    pending.upserts.values.forEach { json -> decodePending<DomainDto>(json)?.let { db.domainDao().insert(it.toEntity()) } }
                }
                Log.d(TAG, "Pulled ${domains.size} domains in ${System.currentTimeMillis() - tDomains}ms")
            } else {
                Log.w(TAG, "domains fetch returned 0 rows — skipping clear-then-replace to preserve local data")
            }

            // ── Task templates: clear-then-replace (referential integrity with domains, F5) ─
            // Same withTransaction guarantee as domains (atomic visibility).
            // Même guard que domains (cf. commentaire ci-dessus) — parité PullSync.ts ligne 61.
            val tTemplates = System.currentTimeMillis()
            val templates = fetchAllUserRows<TaskTemplateDto>("task_templates", userId)
            if (templates.isNotEmpty()) {
                db.withTransaction {
                    val pending = pendingFor(db, "task_templates")
                    db.taskTemplateDao().deleteAll()
                    templates.filterNot { pending.isPending(it.id) }.forEach { db.taskTemplateDao().insert(it.toEntity()) }
                    pending.upserts.values.forEach { json -> decodePending<TaskTemplateDto>(json)?.let { db.taskTemplateDao().insert(it.toEntity()) } }
                }
                Log.d(TAG, "Pulled ${templates.size} task_templates in ${System.currentTimeMillis() - tTemplates}ms")
            } else {
                Log.w(TAG, "task_templates fetch returned 0 rows — skipping clear-then-replace to preserve local data")
            }

            // ── Pomodoro sessions: upsert-only ─────────────────────────────────
            val tSessions = System.currentTimeMillis()
            val sessions = fetchAllUserRows<PomodoroSessionDto>("pomodoro_sessions", userId)
            val pendingSessions = pendingFor(db, "pomodoro_sessions")
            sessions.filterNot { pendingSessions.isPending(it.id) }.forEach { db.pomodoroSessionDao().upsert(it.toEntity()) }
            Log.d(TAG, "Pulled ${sessions.size} pomodoro_sessions in ${System.currentTimeMillis() - tSessions}ms")

            // ── Subtasks: upsert-only ──────────────────────────────────────────
            val tSubtasks = System.currentTimeMillis()
            val subtasks = fetchAllUserRows<SubtaskDto>("subtasks", userId)
            val pendingSubtasks = pendingFor(db, "subtasks")
            subtasks.filterNot { pendingSubtasks.isPending(it.id) }.forEach { db.subtaskDao().upsert(it.toEntity()) }
            Log.d(TAG, "Pulled ${subtasks.size} subtasks in ${System.currentTimeMillis() - tSubtasks}ms")

            // ── Goals: upsert-only ─────────────────────────────────────────────
            val tGoals = System.currentTimeMillis()
            val goals = fetchAllUserRows<GoalDto>("goals", userId)
            val pendingGoals = pendingFor(db, "goals")
            goals.filterNot { pendingGoals.isPending(it.id) }.forEach { db.goalDao().upsert(it.toEntity()) }
            Log.d(TAG, "Pulled ${goals.size} goals in ${System.currentTimeMillis() - tGoals}ms")

            // ── Daily reflections: upsert-with-collision-check (Story 24-1 Sprint 22 Epic 24) ─
            // Party Mode 2026-05-21 décision Q2 : getByPeriodKey AVANT upsert
            // pour éviter SQLiteConstraintException sur l'index unique (user_id, period_key)
            // si race cross-device génère un id différent côté serveur.
            val tReflections = System.currentTimeMillis()
            val reflections = fetchAllUserRows<DailyReflectionDto>("daily_reflections", userId)
            val pendingReflections = pendingFor(db, "daily_reflections")
            for (dto in reflections) {
                if (pendingReflections.isPending(dto.id)) continue
                val entity = dto.toEntity()
                val existing = db.dailyReflectionDao().getByPeriodKey(entity.userId, entity.periodKey)
                if (existing != null && existing.id != entity.id) {
                    db.dailyReflectionDao().deleteById(existing.id)
                }
                db.dailyReflectionDao().upsertFromRemote(entity)
            }
            Log.d(TAG, "Pulled ${reflections.size} daily_reflections in ${System.currentTimeMillis() - tReflections}ms")

            // ── Routines: clear-then-replace per id (forces NULL overwrite for
            //    fields that were null on Supabase but non-null locally — pattern
            //    inherited from former RoutineRepository.pullRoutinesFromSupabase).
            //    Wrapped in withTransaction so Flow observers see only the final state.
            val tRoutines = System.currentTimeMillis()
            val routines = fetchAllUserRows<RoutineDto>("routines", userId)
            db.withTransaction {
                val pending = pendingFor(db, "routines")
                val received = routines.filterNot { pending.isPending(it.id) }
                for (dto in received) db.routineDao().deleteRoutine(dto.id)
                for (dto in received) db.routineDao().upsertRoutine(dto.toEntity())
            }
            Log.d(TAG, "Pulled ${routines.size} routines in ${System.currentTimeMillis() - tRoutines}ms")

            // ── Routine items: upsert-only ─────────────────────────────────────
            val tRoutineItems = System.currentTimeMillis()
            val routineItems = fetchAllUserRows<RoutineItemDto>("routine_items", userId)
            val pendingRoutineItems = pendingFor(db, "routine_items")
            routineItems.filterNot { pendingRoutineItems.isPending(it.id) }.forEach { db.routineDao().upsertRoutineItem(it.toEntity()) }
            Log.d(TAG, "Pulled ${routineItems.size} routine_items in ${System.currentTimeMillis() - tRoutineItems}ms")

            // ── Projects: clear-then-replace (referential integrity with day_tasks.project_id)
            // Story 17-9 / Sprint 17. Must be pulled BEFORE day_tasks so no transient
            // orphan project_id in UI [D28/F7/F-B]. Gated FEATURE_PROJECTS (16-1).
            if (BuildConfig.FEATURE_PROJECTS) {
                // Même guard data-loss que domains/templates — cf. bug "Library souvent vide" 2026-05-27.
                val tProjects = System.currentTimeMillis()
                val projects = fetchAllUserRows<ProjectDto>("projects", userId)
                if (projects.isNotEmpty()) {
                    db.withTransaction {
                        val pending = pendingFor(db, "projects")
                        db.projectDao().deleteAll()
                        projects.filterNot { pending.isPending(it.id) }.forEach { db.projectDao().upsert(it.toEntity()) }
                        pending.upserts.values.forEach { json -> decodePending<ProjectDto>(json)?.let { db.projectDao().upsert(it.toEntity()) } }
                    }
                    Log.d(TAG, "Pulled ${projects.size} projects in ${System.currentTimeMillis() - tProjects}ms")
                } else {
                    Log.w(TAG, "projects fetch returned 0 rows — skipping clear-then-replace to preserve local data")
                }

                // Story 22-2 / Sprint 20 — Pull tags after projects (project.tag_ids reference Tag.id).
                val tTags = System.currentTimeMillis()
                val tags = fetchAllUserRows<TagDto>("tags", userId)
                if (tags.isNotEmpty()) {
                    db.withTransaction {
                        val pending = pendingFor(db, "tags")
                        db.tagDao().deleteAll()
                        tags.filterNot { pending.isPending(it.id) }.forEach { db.tagDao().upsert(it.toEntity()) }
                        pending.upserts.values.forEach { json -> decodePending<TagDto>(json)?.let { db.tagDao().upsert(it.toEntity()) } }
                    }
                    Log.d(TAG, "Pulled ${tags.size} tags in ${System.currentTimeMillis() - tTags}ms")
                } else {
                    Log.w(TAG, "tags fetch returned 0 rows — skipping clear-then-replace to preserve local data")
                }
            }

            // ── Day tasks: reconciliation (atomic, sync_queue protected, F1+F2+F3) ─
            val tTasks = System.currentTimeMillis()
            val tasks = fetchAllUserRows<DayTaskDto>("day_tasks", userId)
            val remoteIds = tasks.map { it.id }.toSet()
            val toSendBack = mutableListOf<DayTaskEntity>()

            db.withTransaction {
                val pending = pendingFor(db, "day_tasks")
                val confirmed = db.dayTaskDao().getServerConfirmedIds(userId)
                taskIdsToDelete(confirmed, remoteIds, pending).forEach { db.dayTaskDao().deleteById(it) }
                for (dto in tasks) {
                    if (pending.isPending(dto.id)) continue
                    applyRemoteDayTask(db, dto)?.let { toSendBack.add(it) }
                }
            }
            toSendBack.forEach { SyncEngine.upsertDayTask(it) }
            Log.d(TAG, "Pulled ${tasks.size} day_tasks in ${System.currentTimeMillis() - tTasks}ms (reconciled)")

            SyncStatusManager.setSynced()
            // F7 — Signal first successful pull completion so MainActivity can gate
            //      its second routine injection deterministically.
            SyncStatusManager.markFirstPullCompleted()
        } catch (e: Exception) {
            // F3 — On any fetch error: NO partial reconciliation, NO firstPullCompleted.
            Log.e(TAG, "pullSync failed: ${e.message}", e)
            SyncStatusManager.setError()
        }
    }

    // ── Reconnection monitoring ────────────────────────────────────────────────

    private fun monitorReconnect(userId: String, scope: CoroutineScope) {
        scope.launch {
            var wasConnected = false
            var catchUp: Job? = null
            SupabaseClientProvider.client.realtime.status.collect { status ->
                val isNowConnected = status == Realtime.Status.CONNECTED
                if (!isNowConnected && wasConnected) {
                    SyncStatusManager.setOffline()
                }
                // Vrai reconnect = on passe de déconnecté à connecté → pull de rattrapage
                // (récupère les events manqués pendant la coupure). Avant : `&& wasConnected`
                // qui ne se déclenchait jamais sur une reconnexion réelle.
                // Un canal qui oscille ne relance pas une relecture à chaque fois : elle est reportée, jamais perdue.
                if (isNowConnected && !wasConnected && catchUp?.isActive != true) {
                    catchUp = scope.launch {
                        delay((lastPullStartedAt + MIN_RECONNECT_PULL_MS - System.currentTimeMillis()).coerceAtLeast(0L))
                        pullSync(userId)
                    }
                }
                wasConnected = isNowConnected
            }
        }
    }

    // ── Conflict message builder ───────────────────────────────────────────────

    internal fun buildConflictMessage(deltaMs: Long): String {
        val twentyFourHoursMs = 24L * 60 * 60 * 1000
        return if (deltaMs > twentyFourHoursMs) {
            val totalHours = deltaMs / (60 * 60 * 1000)
            val days = totalHours / 24
            val remainingHours = totalHours % 24
            val deltaStr = if (days > 0) "${days}j ${remainingHours}h" else "${totalHours}h"
            "Conflit résolu : version plus récente conservée (ancienne version +$deltaStr)"
        } else {
            "Conflit résolu : version la plus récente conservée"
        }
    }

    // ── Periodic pull sync (fallback for missed Realtime events) ─────────────

    private fun startPeriodicSync(userId: String, scope: CoroutineScope) {
        scope.launch {
            while (true) {
                delay(PERIODIC_INTERVAL_MS)
                if (!isForeground) continue // app en arrière-plan — voir isForeground
                if (SyncStatusManager.status.value != SyncStatusManager.SyncStatus.OFFLINE) {
                    pullSync(userId)
                }
            }
        }
    }

    /** Une modification locale attend d'être envoyée : la copie locale fait foi, on n'écrase pas. */
    private suspend fun hasPendingMutation(table: String, id: String?): Boolean =
        id != null && db?.let { pendingFor(it, table).isPending(id) } == true

    private suspend fun pendingFor(db: AppDatabase, table: String): PendingMutations =
        pendingMutations(db.syncQueueDao().getAll(), table)

    /** Un contenu illisible ne doit pas faire échouer toute la relecture. */
    private inline fun <reified T> decodePending(json: String): T? = try {
        Json.decodeFromString<T>(json)
    } catch (e: Exception) {
        Log.e(TAG, "Entrée de file illisible : ${e.message}")
        null
    }

    /**
     * Applique une tâche venue du serveur. Renvoie la tâche à renvoyer au serveur si un doublon de routine
     * local a été fusionné, sinon null.
     */
    private suspend fun applyRemoteDayTask(db: AppDatabase, dto: DayTaskDto): DayTaskEntity? {
        val remote = dto.toEntity()
        val routineItemId = remote.routineItemId
        val date = remote.date
        val duplicate = if (routineItemId != null && date != null) {
            db.dayTaskDao().findRoutineDuplicate(routineItemId, date, remote.id)
        } else null
        if (duplicate == null) {
            db.dayTaskDao().upsert(remote)
            return null
        }
        // Le serveur refuserait toujours la copie locale (une seule tâche par routine et par jour).
        val merged = mergeRoutineDuplicate(remote, duplicate)
        db.dayTaskDao().deleteById(duplicate.id)
        db.syncQueueDao().deleteForEntity(duplicate.id, "day_tasks")
        db.dayTaskDao().upsert(merged)
        return merged.takeIf { it != remote }
    }

    // ── Per-table subscription helper ─────────────────────────────────────────

    /**
     * Sets up a Realtime postgresChangeFlow listener and AWAITS its registration
     * before returning. This is critical: supabase-kt requires all postgresChange
     * listeners to be registered BEFORE channel.subscribe() is called (the docs
     * say so, and registration after subscribe() throws). The previous version
     * launched the collect inside scope.launch { }, which started async — so
     * ch.subscribe() ran before listeners were registered → SUBSCRIBE message
     * sent with no filters → mobile received no Realtime events from the server
     * (especially desktop → mobile direction was broken).
     *
     * Uses .onSubscription { signal.complete() } to detect when the inner
     * callbackFlow producer has started (i.e. addPostgresChange has been called),
     * then suspends caller until that signal fires.
     */
    /**
     * `onDelete` takes only the row ID (String) instead of the decoded DTO.
     *
     * Why: Supabase Realtime DELETE events only carry the row's primary key
     * (REPLICA IDENTITY DEFAULT). Trying to decode the partial JSON into a DTO
     * with required non-null fields (e.g. DayTaskDto.name, plannedPomodoros)
     * throws SerializationException → caught silently → DELETE never applied.
     * Extracting the ID directly from action.oldRecord["id"] avoids this and
     * is sufficient since DAO deletes only need the ID.
     *
     * Setting `ALTER TABLE … REPLICA IDENTITY FULL` on Supabase would also
     * fix it server-side, but this client-side fix is more robust.
     */
    private suspend inline fun <reified Dto> subscribeToTable(
        channel: RealtimeChannel,
        table: String,
        userId: String,
        scope: CoroutineScope,
        crossinline onUpsert: suspend (Dto) -> Unit,
        crossinline onDeleteById: suspend (String) -> Unit
    ) {
        val ready = CompletableDeferred<Unit>()
        scope.launch {
            try {
                channel.postgresChangeFlow<PostgresAction>("public") {
                    this.table = table
                    filter("user_id", FilterOperator.EQ, userId)
                }
                    .onStart { ready.complete(Unit) }
                    .catch { e ->
                        Log.w(TAG, "Realtime flow error on $table: ${e.message}")
                    }
                    .collect { action ->
                        try {
                            when (action) {
                                is PostgresAction.Insert -> {
                                    if (hasPendingMutation(table, action.record["id"]?.jsonPrimitive?.contentOrNull)) return@collect
                                    Log.d(TAG, "Realtime INSERT on $table")
                                    onUpsert(action.decodeRecord())
                                }
                                is PostgresAction.Update -> {
                                    if (hasPendingMutation(table, action.record["id"]?.jsonPrimitive?.contentOrNull)) return@collect
                                    Log.d(TAG, "Realtime UPDATE on $table")
                                    onUpsert(action.decodeRecord())
                                }
                                is PostgresAction.Delete -> {
                                    val id = action.oldRecord["id"]?.jsonPrimitive?.contentOrNull
                                    Log.d(TAG, "Realtime DELETE on $table id=$id")
                                    if (hasPendingMutation(table, id)) return@collect
                                    if (id != null) onDeleteById(id)
                                    else Log.w(TAG, "DELETE on $table missing id in oldRecord: ${action.oldRecord}")
                                }
                                else -> {}
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to apply Realtime action on $table: ${e.message}")
                        }
                    }
            } catch (e: Exception) {
                Log.w(TAG, "Subscription to $table errored: ${e.message}")
                // Unblock caller even on errors so startSync doesn't hang forever.
                ready.complete(Unit)
            }
        }
        ready.await()
    }
}

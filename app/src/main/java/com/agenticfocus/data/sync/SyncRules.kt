package com.agenticfocus.data.sync

import com.agenticfocus.data.entity.DayTaskEntity
import com.agenticfocus.data.entity.SyncQueueEntity

/** Règles de synchronisation sans dépendance Android, testables en JVM (correctif « sans perte », 25/12/2026). */

/** Modifications locales d'une table pas encore reçues par le serveur. La copie locale fait foi pour ces lignes. */
class PendingMutations(
    /** id → contenu JSON de la dernière modification en attente. */
    val upserts: Map<String, String>,
    val deletes: Set<String>,
) {
    fun isPending(id: String): Boolean = id in upserts || id in deletes
}

fun pendingMutations(entries: List<SyncQueueEntity>, table: String): PendingMutations {
    val upserts = LinkedHashMap<String, String>()
    val deletes = LinkedHashSet<String>()
    for (e in entries.sortedBy { it.createdAt }) {
        if (e.entityType != table) continue
        if (e.operation == "DELETE") {
            upserts.remove(e.entityId)
            deletes.add(e.entityId)
        } else {
            deletes.remove(e.entityId)
            upserts[e.entityId] = e.payload
        }
    }
    return PendingMutations(upserts, deletes)
}

/**
 * Tâches locales à supprimer après une relecture complète.
 * « Absente du serveur » a deux causes : supprimée ailleurs, ou jamais arrivée. On ne supprime que si le
 * serveur a déjà confirmé la tâche (même règle que le desktop, story 31-8, après la perte de 683 tâches).
 * Une réponse vide ne supprime jamais rien (story 31-6).
 */
fun taskIdsToDelete(
    confirmedLocalIds: Collection<String>,
    remoteIds: Set<String>,
    pending: PendingMutations,
): List<String> =
    if (remoteIds.isEmpty()) emptyList()
    else confirmedLocalIds.filter { it !in remoteIds && !pending.isPending(it) }

/**
 * Le serveur n'accepte qu'une tâche par élément de routine et par jour. Si deux appareils l'ont créée chacun
 * de leur côté, on garde celle du serveur en y reportant l'avancement local.
 */
fun mergeRoutineDuplicate(remote: DayTaskEntity, local: DayTaskEntity): DayTaskEntity = remote.copy(
    completedPomodoros = maxOf(remote.completedPomodoros, local.completedPomodoros),
    isCompleted = remote.isCompleted || local.isCompleted,
)

/** Attente avant de réessayer une entrée qui a échoué : 30 s, 1 min, 2 min… jusqu'à 10 min. */
fun retryDelayMs(failures: Int): Long =
    if (failures <= 0) 0L
    else (RETRY_BASE_MS shl (failures - 1).coerceAtMost(10)).coerceAtMost(RETRY_MAX_MS)

const val RETRY_BASE_MS = 30_000L
const val RETRY_MAX_MS = 600_000L

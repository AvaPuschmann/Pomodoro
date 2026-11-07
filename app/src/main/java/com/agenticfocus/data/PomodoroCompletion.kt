package com.agenticfocus.data

import com.agenticfocus.data.entity.DayTaskEntity

/**
 * Applique un pomodoro terminé à une tâche et dit si la tâche est désormais terminée.
 *
 * Le minuteur est la référence pour le nombre de pomodoros prévus (c'est lui que l'utilisateur voit) :
 * une tâche du backlog ou d'un projet a souvent 0 pomodoro prévu en base, alors que le minuteur en
 * affiche au moins 1. Se fier à la valeur de la base laissait ces tâches « non terminées » à jamais.
 *
 * @param timerPlanned pomodoros prévus tels que le minuteur les connaît (0 si inconnu)
 */
fun applyCompletedPomodoro(task: DayTaskEntity, timerPlanned: Int, now: Long): DayTaskEntity {
    val newCompleted = task.completedPomodoros + 1
    val planned = if (timerPlanned > 0) timerPlanned else task.plannedPomodoros
    val allDone = planned > 0 && newCompleted >= planned
    return task.copy(
        completedPomodoros = newCompleted,
        // jamais moins de pomodoros prévus que de pomodoros faits
        plannedPomodoros = if (planned > 0) maxOf(planned, newCompleted) else task.plannedPomodoros,
        isCompleted = task.isCompleted || allDone,
        updatedAt = now,
    )
}

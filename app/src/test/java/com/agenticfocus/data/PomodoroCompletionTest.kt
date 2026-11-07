package com.agenticfocus.data

import com.agenticfocus.data.entity.DayTaskEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PomodoroCompletionTest {

    private fun task(planned: Int, completed: Int = 0, done: Boolean = false) = DayTaskEntity(
        id = "t1", date = null, name = "Tâche", plannedPomodoros = planned,
        completedPomodoros = completed, position = 0, isCompleted = done,
    )

    @Test
    fun `tache du backlog a 0 prevu - un pomodoro suffit car le minuteur en affiche 1`() {
        val r = applyCompletedPomodoro(task(planned = 0), timerPlanned = 1, now = 10L)
        assertTrue("la tâche doit passer en terminée", r.isCompleted)
        assertEquals(1, r.completedPomodoros)
        assertEquals(1, r.plannedPomodoros)
        assertEquals(10L, r.updatedAt)
    }

    @Test
    fun `tache a 3 prevus - terminee seulement au 3e pomodoro`() {
        val first = applyCompletedPomodoro(task(planned = 3), timerPlanned = 3, now = 1L)
        assertFalse(first.isCompleted)
        val second = applyCompletedPomodoro(first, timerPlanned = 3, now = 2L)
        assertFalse(second.isCompleted)
        val third = applyCompletedPomodoro(second, timerPlanned = 3, now = 3L)
        assertTrue(third.isCompleted)
        assertEquals(3, third.completedPomodoros)
    }

    @Test
    fun `le minuteur fait foi quand le nombre prevu a ete change dans le minuteur`() {
        // 2 prévus en base, mais l'utilisateur a mis 1 dans le minuteur (tâche hors du jour affiché : non synchronisée)
        val r = applyCompletedPomodoro(task(planned = 2), timerPlanned = 1, now = 1L)
        assertTrue(r.isCompleted)
        assertEquals(1, r.plannedPomodoros)
    }

    @Test
    fun `minuteur inconnu (0) - on se rabat sur la valeur de la base`() {
        assertTrue(applyCompletedPomodoro(task(planned = 1), timerPlanned = 0, now = 1L).isCompleted)
        assertFalse(applyCompletedPomodoro(task(planned = 2), timerPlanned = 0, now = 1L).isCompleted)
    }

    @Test
    fun `rien de prevu nulle part - le compteur avance mais la tache n'est pas terminee`() {
        val r = applyCompletedPomodoro(task(planned = 0), timerPlanned = 0, now = 1L)
        assertFalse(r.isCompleted)
        assertEquals(1, r.completedPomodoros)
        assertEquals(0, r.plannedPomodoros)
    }

    @Test
    fun `une tache deja terminee le reste`() {
        val r = applyCompletedPomodoro(task(planned = 5, completed = 1, done = true), timerPlanned = 5, now = 1L)
        assertTrue(r.isCompleted)
        assertEquals(2, r.completedPomodoros)
    }

    @Test
    fun `prevu jamais inferieur au fait`() {
        val r = applyCompletedPomodoro(task(planned = 1, completed = 3), timerPlanned = 1, now = 1L)
        assertEquals(4, r.completedPomodoros)
        assertEquals(4, r.plannedPomodoros)
        assertTrue(r.isCompleted)
    }
}

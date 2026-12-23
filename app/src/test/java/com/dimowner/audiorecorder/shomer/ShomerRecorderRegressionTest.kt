package com.dimowner.audiorecorder.shomer

import com.dimowner.audiorecorder.v2.audio.RecordingStorageReserve
import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShomerRecorderRegressionTest {
    @Test
    fun callTransitionsOnlyNotifyOnceUntilIdle() {
        val gate = CallInterruptionGate()
        assertFalse(gate.update(false))
        assertTrue(gate.update(true)) // ringing while recording
        assertTrue(gate.shouldPause(isRecording = true, isPaused = false))
        assertFalse(gate.update(true)) // ring became an active call
        assertFalse(gate.shouldPause(isRecording = true, isPaused = true))
        assertFalse(gate.update(false)) // ending a call must not resume a recording
        assertFalse(gate.shouldPause(isRecording = true, isPaused = false))
        assertTrue(gate.update(true)) // a different interruption
    }

    @Test
    fun callThatStartsBeforeTheRecorderIsReadyStillPausesAtStart() {
        val gate = CallInterruptionGate()
        assertTrue(gate.update(true))
        assertFalse(gate.shouldPause(isRecording = false, isPaused = false))
        assertTrue(gate.shouldPause(isRecording = true, isPaused = false))
    }

    @Test
    fun diskReserveIsTenSecondsNotTenThousandSeconds() {
        val reserveMs = 10_000L
        assertTrue(RecordingStorageReserve.mayStart(120, reserveMs))
        assertTrue(RecordingStorageReserve.mayStart(11, reserveMs))
        assertFalse(RecordingStorageReserve.mayStart(10, reserveMs))
        assertFalse(RecordingStorageReserve.mayStart(0, reserveMs))
        assertFalse(RecordingStorageReserve.shouldStop(10, reserveMs))
        assertTrue(RecordingStorageReserve.shouldStop(9, reserveMs))
        assertTrue(RecordingStorageReserve.shouldStop(0, reserveMs))
    }

    @Test
    fun onlySuccessfulMovesAreEligibleForUndo() = runBlocking {
        val trash = mutableSetOf(8L) // already in Trash, not selected
        val moved = moveSelectedToTrash(listOf(2L, 5L, 5L), { ids ->
            assertEquals(listOf(2L, 5L), ids)
            trash.add(5L)
            1
        }, { trash })
        assertEquals(listOf(5L), moved)

        val restored = restoreSelectedFromTrash(moved) { trash.remove(it) }
        assertEquals(listOf(5L), restored)
        assertEquals(setOf(8L), trash)
    }

    @Test
    fun failedMoveDoesNotCreateAnUndoAction() = runBlocking {
        val moved = moveSelectedToTrash(listOf(2L), { 0 }, {
            error("Trash should not be queried when nothing moved")
        })
        assertTrue(moved.isEmpty())
    }

    @Test
    fun undoReportsSuccessfulIdsEvenWhenOneRecordThrows() = runBlocking {
        val restored = restoreSelectedFromTrash(listOf(2L, 3L, 4L, 4L)) {
            when (it) {
                2L -> false
                3L -> throw IllegalStateException("record was removed")
                else -> true
            }
        }
        assertEquals(listOf(4L), restored)
    }

    @Test(expected = CancellationException::class)
    fun trashBackendDoesNotSwallowCancellation() {
        runBlocking {
            attemptTrashChange<Unit> { throw CancellationException("cancelled") }
        }
    }

    @Test
    fun softKeyLabelsNameWhatTheKeysDo() {
        val idle = ShomerState()
        assertEquals("Menu", softLeft(idle))
        assertEquals("", softRight(idle))
        assertEquals("Pause", softRight(idle.copy(isRecording = true)))
        assertEquals("Resume", softRight(idle.copy(isRecording = true, recordingPaused = true)))
        val menu = idle.copy(overlays = listOf(Overlay.Menu("Menu", listOf(MenuItem("Settings") {}))))
        // Left closes every menu, right steps back one.
        assertEquals("Close", softLeft(menu))
        assertEquals("Back", softRight(menu))
        val trash = idle.copy(overlays = listOf(Overlay.Trash(emptyList())))
        assertEquals("Menu", softLeft(trash))
        assertEquals("Back", softRight(trash))
    }
}

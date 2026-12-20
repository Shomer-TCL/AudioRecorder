package com.dimowner.audiorecorder.shomer

import java.util.concurrent.CancellationException

internal suspend fun moveSelectedToTrash(
    ids: List<Long>,
    moveBatch: suspend (List<Long>) -> Int,
    trashIds: suspend () -> Collection<Long>,
): List<Long> {
    val selected = ids.distinct()
    if (selected.isEmpty()) return emptyList()
    val moved = attemptTrashChange { moveBatch(selected) } ?: return emptyList()
    if (moved <= 0) return emptyList()
    if (moved == selected.size) return selected
    // A partial result does not identify which rows changed. Don't offer Undo
    // for files that are still in the main list or for unrelated Trash entries.
    val present = attemptTrashChange { trashIds().toHashSet() } ?: return emptyList()
    return selected.filter { it in present }
}

internal suspend fun restoreSelectedFromTrash(
    ids: List<Long>,
    restore: suspend (Long) -> Boolean,
): List<Long> = ids.distinct().filter { id -> attemptTrashChange { restore(id) } == true }

internal suspend fun <T> attemptTrashChange(action: suspend () -> T): T? = try {
    action()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

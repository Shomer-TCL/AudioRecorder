package com.dimowner.audiorecorder.v2.audio

/** The recording length estimate is in seconds; the configured reserve is in milliseconds. */
internal object RecordingStorageReserve {
    fun mayStart(availableSeconds: Long, reserveMillis: Long): Boolean =
        availableSeconds > reserveMillis / 1_000L

    fun shouldStop(availableSeconds: Long, reserveMillis: Long): Boolean =
        availableSeconds < reserveMillis / 1_000L
}

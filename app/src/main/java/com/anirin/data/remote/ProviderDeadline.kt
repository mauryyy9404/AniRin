package com.anirin.data.remote

import android.os.SystemClock

/** Bounds a blocking provider lookup even when a request clears the interrupt flag. */
internal class ProviderDeadline(budgetMs: Long, private val now: () -> Long = SystemClock::elapsedRealtime) {
    private val expiresAt = now() + budgetMs

    fun expired(): Boolean = Thread.currentThread().isInterrupted || now() >= expiresAt
}

package com.phlox.tvwebbrowser.activity.main

import android.content.Context

/**
 * The parental PIN of TV Akhi is in its closed-source core and isn't part of this build: nothing is locked.
 */
object ParentalLock {
    val isSet: Boolean get() = false

    fun unlock(context: Context, onUnlocked: () -> Unit) = onUnlocked()

    fun setUp(context: Context, onDone: () -> Unit) = onDone()

    fun remove() {}
}

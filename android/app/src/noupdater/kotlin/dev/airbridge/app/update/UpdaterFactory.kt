package dev.airbridge.app.update

import android.content.Context

/** This build does not install updates; `update_offer` is ignored. */
@Suppress("UNUSED_PARAMETER")
internal fun createUpdater(context: Context): AppUpdater? = null

package dev.airbridge.app.update

import android.content.Context

internal fun createUpdater(context: Context): AppUpdater? = PackageUpdater(context)

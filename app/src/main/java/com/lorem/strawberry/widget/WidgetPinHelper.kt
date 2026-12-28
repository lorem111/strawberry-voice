package com.lorem.strawberry.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.annotation.RequiresApi

/**
 * 1-tap helper for pinning Strawberry's Home Screen widget via Android O+ [AppWidgetManager].
 */
object WidgetPinHelper {

    fun hasPinnedWidgets(context: Context): Boolean {
        return runCatching {
            val manager = AppWidgetManager.getInstance(context)
            val provider = ComponentName(context, StrawberryWidgetProvider::class.java)
            manager.getAppWidgetIds(provider).isNotEmpty()
        }.getOrDefault(false)
    }

    /**
     * Request the launcher to pin [StrawberryWidgetProvider].
     * Returns true if the system pin dialog was requested, or false (with a helpful toast) if unsupported.
     */
    fun requestPinWidget(context: Context, onPinRequested: () -> Unit = {}): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val requested = requestPinApi26(context)
            if (requested) {
                onPinRequested()
                return true
            }
        }
        Toast.makeText(
            context,
            "Long-press your Home screen → Widgets → Strawberry",
            Toast.LENGTH_LONG
        ).show()
        return false
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun requestPinApi26(context: Context): Boolean {
        return runCatching {
            val manager = AppWidgetManager.getInstance(context)
            if (!manager.isRequestPinAppWidgetSupported) return false
            val provider = ComponentName(context, StrawberryWidgetProvider::class.java)
            manager.requestPinAppWidget(provider, null, null)
        }.getOrDefault(false)
    }
}

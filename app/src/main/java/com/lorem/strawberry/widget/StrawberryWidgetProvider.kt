package com.lorem.strawberry.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.lorem.strawberry.MainActivity
import com.lorem.strawberry.R

/**
 * Dual-action sleek OLED pill Home Screen widget:
 * - Left/center tap ("Ask Strawberry"): launches Strawberry straight into voice listening.
 * - Right "Note" pill button: launches Voice Brain Dump recording in 1 tap.
 */
class StrawberryWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_START_VOICE_NOTE = "com.lorem.strawberry.action.START_VOICE_NOTE"
        const val EXTRA_START_VOICE_NOTE = "START_VOICE_NOTE"
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val askIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_ASSIST
            putExtra("AUTO_START_LISTENING", true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val askPendingIntent = PendingIntent.getActivity(
            context,
            1001,
            askIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val noteIntent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_START_VOICE_NOTE
            putExtra(EXTRA_START_VOICE_NOTE, true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val notePendingIntent = PendingIntent.getActivity(
            context,
            1002,
            noteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        for (widgetId in appWidgetIds) {
            val views = RemoteViews(context.packageName, R.layout.widget_strawberry).apply {
                setOnClickPendingIntent(R.id.widget_root, askPendingIntent)
                setOnClickPendingIntent(R.id.widget_ask_area, askPendingIntent)
                setOnClickPendingIntent(R.id.widget_note_btn, notePendingIntent)
            }
            appWidgetManager.updateAppWidget(widgetId, views)
        }
    }
}

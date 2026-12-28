package com.camx.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.view.View
import android.widget.RemoteViews
import com.camx.app.CamXApp
import com.camx.app.CamXState
import com.camx.app.MainActivity
import com.camx.app.R
import com.camx.app.RecordingPhase
import com.camx.app.SessionPhase
import com.camx.app.ZoomLevels
import com.camx.app.service.StreamingService

class CamXWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        val state = (context.applicationContext as? CamXApp)?.streamStateStore?.state?.value ?: CamXState()
        for (widgetId in appWidgetIds) {
            appWidgetManager.updateAppWidget(widgetId, buildRemoteViews(context, state))
        }
    }

    companion object {
        fun requestUpdate(context: Context) {
            val appContext = context.applicationContext
            val manager = AppWidgetManager.getInstance(appContext)
            val component = ComponentName(appContext, CamXWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isEmpty()) return
            val state = (appContext as? CamXApp)?.streamStateStore?.state?.value ?: CamXState()
            val views = buildRemoteViews(appContext, state)
            for (id in ids) {
                manager.updateAppWidget(id, views)
            }
        }

        private fun buildRemoteViews(context: Context, state: CamXState): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_camx)
            views.setOnClickPendingIntent(R.id.widgetRoot, openAppIntent(context))

            when {
                state.recording == RecordingPhase.RECORDING -> {
                    views.setTextViewText(R.id.widgetStatus, "Grabando")
                    views.setTextColor(R.id.widgetStatus, Color.parseColor("#35D0BA"))

                    views.setTextViewText(R.id.widgetPrimaryBtn, "Detener")
                    views.setInt(R.id.widgetPrimaryBtn, "setBackgroundResource", R.drawable.widget_btn_danger)
                    views.setTextColor(R.id.widgetPrimaryBtn, Color.parseColor("#FFD9D9"))
                    views.setOnClickPendingIntent(
                        R.id.widgetPrimaryBtn,
                        serviceIntent(context, StreamingService.ACTION_RECORD_STOP, 201, foreground = false),
                    )

                    views.setTextViewText(R.id.widgetSecondaryBtn, "Pausar")
                    views.setOnClickPendingIntent(
                        R.id.widgetSecondaryBtn,
                        serviceIntent(context, StreamingService.ACTION_RECORD_PAUSE, 202, foreground = false),
                    )
                }

                state.recording == RecordingPhase.PAUSED -> {
                    views.setTextViewText(R.id.widgetStatus, "En pausa")
                    views.setTextColor(R.id.widgetStatus, Color.parseColor("#FFB454"))

                    views.setTextViewText(R.id.widgetPrimaryBtn, "Detener")
                    views.setInt(R.id.widgetPrimaryBtn, "setBackgroundResource", R.drawable.widget_btn_danger)
                    views.setTextColor(R.id.widgetPrimaryBtn, Color.parseColor("#FFD9D9"))
                    views.setOnClickPendingIntent(
                        R.id.widgetPrimaryBtn,
                        serviceIntent(context, StreamingService.ACTION_RECORD_STOP, 203, foreground = false),
                    )

                    views.setTextViewText(R.id.widgetSecondaryBtn, "Reanudar")
                    views.setOnClickPendingIntent(
                        R.id.widgetSecondaryBtn,
                        serviceIntent(context, StreamingService.ACTION_RECORD_RESUME, 204, foreground = false),
                    )
                }

                state.session == SessionPhase.STARTING ||
                    state.recording == RecordingPhase.STARTING ||
                    state.recording == RecordingPhase.STOPPING -> {
                    val label = if (state.recording == RecordingPhase.STOPPING) "Finalizando…" else "Iniciando…"
                    views.setTextViewText(R.id.widgetStatus, label)
                    views.setTextColor(R.id.widgetStatus, Color.parseColor("#FFB454"))

                    views.setTextViewText(R.id.widgetPrimaryBtn, "Detener")
                    views.setInt(R.id.widgetPrimaryBtn, "setBackgroundResource", R.drawable.widget_btn_danger)
                    views.setTextColor(R.id.widgetPrimaryBtn, Color.parseColor("#FFD9D9"))
                    views.setOnClickPendingIntent(
                        R.id.widgetPrimaryBtn,
                        serviceIntent(context, StreamingService.ACTION_STOP, 205, foreground = false),
                    )

                    views.setTextViewText(R.id.widgetSecondaryBtn, "Abrir")
                    views.setOnClickPendingIntent(R.id.widgetSecondaryBtn, openAppIntent(context))
                }

                state.session == SessionPhase.ACTIVE -> {
                    views.setTextViewText(R.id.widgetStatus, "Cámara lista")
                    views.setTextColor(R.id.widgetStatus, Color.parseColor("#35D0BA"))

                    views.setTextViewText(R.id.widgetPrimaryBtn, "Grabar")
                    views.setInt(R.id.widgetPrimaryBtn, "setBackgroundResource", R.drawable.widget_btn_primary)
                    views.setTextColor(R.id.widgetPrimaryBtn, Color.parseColor("#00201C"))
                    views.setOnClickPendingIntent(
                        R.id.widgetPrimaryBtn,
                        serviceIntent(context, StreamingService.ACTION_QUICK_RECORD_START, 206, foreground = true),
                    )

                    views.setTextViewText(R.id.widgetSecondaryBtn, "Apagar")
                    views.setOnClickPendingIntent(
                        R.id.widgetSecondaryBtn,
                        serviceIntent(context, StreamingService.ACTION_STOP, 207, foreground = false),
                    )
                }

                else -> {
                    val isError = state.session == SessionPhase.ERROR
                    views.setTextViewText(R.id.widgetStatus, if (isError) "Error" else "Inactiva")
                    views.setTextColor(
                        R.id.widgetStatus,
                        Color.parseColor(if (isError) "#FF6B6B" else "#8D98A8"),
                    )

                    views.setTextViewText(R.id.widgetPrimaryBtn, "Grabar")
                    views.setInt(R.id.widgetPrimaryBtn, "setBackgroundResource", R.drawable.widget_btn_primary)
                    views.setTextColor(R.id.widgetPrimaryBtn, Color.parseColor("#00201C"))
                    views.setOnClickPendingIntent(
                        R.id.widgetPrimaryBtn,
                        serviceIntent(context, StreamingService.ACTION_QUICK_RECORD_START, 208, foreground = true),
                    )

                    views.setTextViewText(R.id.widgetSecondaryBtn, "Abrir")
                    views.setOnClickPendingIntent(R.id.widgetSecondaryBtn, openAppIntent(context))
                }
            }

            views.setTextViewText(R.id.widgetThirdBtn, if (state.photoInProgress) "…" else "Foto")
            views.setOnClickPendingIntent(
                R.id.widgetThirdBtn,
                serviceIntent(context, StreamingService.ACTION_TAKE_PHOTO, 209, foreground = true),
            )

            applyZoomControls(context, views, state)

            return views
        }

        private fun applyZoomControls(context: Context, views: RemoteViews, state: CamXState) {
            views.setOnClickPendingIntent(R.id.widgetZoomLabel, openAppIntent(context))
            val zoomButtonsVisibility = if (state.hasZoom) View.VISIBLE else View.INVISIBLE
            views.setViewVisibility(R.id.widgetZoomOutBtn, zoomButtonsVisibility)
            views.setViewVisibility(R.id.widgetZoomInBtn, zoomButtonsVisibility)

            if (state.hasZoom) {
                views.setTextViewText(
                    R.id.widgetZoomLabel,
                    "Zoom ${ZoomLevels.format(state.zoomRatio)}",
                )
                val canZoomOut = ZoomLevels.step(
                    state.zoomRatio,
                    state.minZoomRatio,
                    state.maxZoomRatio,
                    increase = false,
                ) != null
                val canZoomIn = ZoomLevels.step(
                    state.zoomRatio,
                    state.minZoomRatio,
                    state.maxZoomRatio,
                    increase = true,
                ) != null

                views.setBoolean(R.id.widgetZoomOutBtn, "setEnabled", canZoomOut)
                views.setFloat(R.id.widgetZoomOutBtn, "setAlpha", if (canZoomOut) 1f else 0.35f)
                views.setOnClickPendingIntent(
                    R.id.widgetZoomOutBtn,
                    serviceIntent(context, StreamingService.ACTION_ZOOM_OUT, 210, foreground = false),
                )

                views.setBoolean(R.id.widgetZoomInBtn, "setEnabled", canZoomIn)
                views.setFloat(R.id.widgetZoomInBtn, "setAlpha", if (canZoomIn) 1f else 0.35f)
                views.setOnClickPendingIntent(
                    R.id.widgetZoomInBtn,
                    serviceIntent(context, StreamingService.ACTION_ZOOM_IN, 211, foreground = false),
                )
            } else {
                val label = if (state.session == SessionPhase.ACTIVE) {
                    "Zoom no disponible"
                } else {
                    "Zoom al iniciar cámara"
                }
                views.setTextViewText(R.id.widgetZoomLabel, label)
            }
        }

        private fun openAppIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(
                context,
                200,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun serviceIntent(
            context: Context,
            action: String,
            requestCode: Int,
            foreground: Boolean,
        ): PendingIntent {
            val intent = Intent(context, StreamingService::class.java).setAction(action)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return if (foreground) {
                PendingIntent.getForegroundService(context, requestCode, intent, flags)
            } else {
                PendingIntent.getService(context, requestCode, intent, flags)
            }
        }
    }
}

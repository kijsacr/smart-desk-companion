package com.smartdesk.companion.phone.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Bundle
import android.text.TextPaint
import android.text.TextUtils
import android.widget.RemoteViews
import com.smartdesk.companion.phone.MainActivity
import com.smartdesk.companion.phone.R
import com.smartdesk.companion.phone.hub.HubPreferences

/**
 * Home-screen widget for Share Hub (frosted glass style matching PerformanceModeWidgetProvider).
 *
 * Shows:
 * - Status dot (connected / unreachable / unpaired)
 * - Count of new files since Share Hub screen was last opened
 * - Latest file name
 * - Tap main body -> opens Share Hub screen directly (including from cold start)
 * - Secondary '+' button on the right -> opens Share Hub file picker to send files
 *
 * Zero periodic updates (`updatePeriodMillis = 0`); refreshed on hub changes & screen open.
 */
class ShareHubWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (widgetId in appWidgetIds) {
            val options = appWidgetManager.getAppWidgetOptions(widgetId)
            updateSingleWidget(context, appWidgetManager, widgetId, options)
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        updateSingleWidget(context, appWidgetManager, appWidgetId, newOptions)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            updateAllWidgets(context)
        }
    }

    companion object {
        fun updateAllWidgets(context: Context) {
            val appCtx = context.applicationContext
            val manager = AppWidgetManager.getInstance(appCtx)
            val component = ComponentName(appCtx, ShareHubWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            for (id in ids) {
                val options = manager.getAppWidgetOptions(id)
                updateSingleWidget(appCtx, manager, id, options)
            }
        }

        private fun updateSingleWidget(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int,
            options: Bundle?
        ) {
            val prefs = HubPreferences(context)
            val isPaired = prefs.isPaired()
            val isConnected = isPaired && prefs.getLastConnected()
            val unreadCount = prefs.getUnreadNewFileCount()
            val latestName = prefs.getLatestFileName()

            val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
            val minWidthDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 180)
                ?.takeIf { it > 0 } ?: 180
            val minHeightDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 72)
                ?.takeIf { it > 0 } ?: 72

            val widthPx = (minWidthDp * density).toInt().coerceIn(300, 960)
            val heightPx = (minHeightDp * density).toInt().coerceIn(130, 480)

            val bitmap = renderWidgetBitmap(
                widthPx = widthPx,
                heightPx = heightPx,
                density = density,
                isPaired = isPaired,
                isConnected = isConnected,
                unreadCount = unreadCount,
                latestName = latestName
            )

            val views = RemoteViews(context.packageName, R.layout.widget_share_hub)
            views.setImageViewBitmap(R.id.widget_share_hub_canvas, bitmap)

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_DESTINATION, MainActivity.DEST_SHARE_HUB)
            }
            val pendingOpen = PendingIntent.getActivity(
                context,
                4001,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_share_hub_root, pendingOpen)
            views.setOnClickPendingIntent(R.id.widget_share_hub_canvas, pendingOpen)

            val addIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_DESTINATION, MainActivity.DEST_SHARE_HUB)
                putExtra(MainActivity.EXTRA_TRIGGER_FILE_PICKER, true)
            }
            val pendingAdd = PendingIntent.getActivity(
                context,
                4002,
                addIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_share_hub_add_button, pendingAdd)

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }

        private fun renderWidgetBitmap(
            widthPx: Int,
            heightPx: Int,
            density: Float,
            isPaired: Boolean,
            isConnected: Boolean,
            unreadCount: Int,
            latestName: String
        ): Bitmap {
            val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val w = widthPx.toFloat()
            val h = heightPx.toFloat()
            val cornerRadius = (26f * density).coerceAtMost(h * 0.46f)
            val inset = 1.5f * density
            val cardRect = RectF(inset, inset, w - inset, h - inset)

            // Frosted dark glass base
            val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = if (isConnected) Color.argb(195, 0x10, 0x1E, 0x32) else Color.argb(170, 0x1C, 0x1C, 0x22)
            }
            canvas.drawRoundRect(cardRect, cornerRadius, cornerRadius, basePaint)

            val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                shader = LinearGradient(
                    0f, 0f, 0f, h,
                    intArrayOf(Color.argb(36, 255, 255, 255), Color.argb(5, 255, 255, 255)),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRoundRect(cardRect, cornerRadius, cornerRadius, sheenPaint)

            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.4f * density
                color = if (isConnected) Color.argb(190, 99, 184, 255) else Color.argb(55, 255, 255, 255)
            }
            canvas.drawRoundRect(cardRect, cornerRadius, cornerRadius, borderPaint)

            // Secondary '+' circle on right side
            val plusRadius = (h * 0.28f).coerceIn(18f * density, 26f * density)
            val plusCx = w - (16f * density) - plusRadius
            val plusCy = h / 2f
            val plusBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(215, 30, 136, 229)
            }
            canvas.drawCircle(plusCx, plusCy, plusRadius, plusBgPaint)

            val plusStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                strokeWidth = 2.6f * density
                strokeCap = Paint.Cap.ROUND
            }
            val arm = plusRadius * 0.46f
            canvas.drawLine(plusCx - arm, plusCy, plusCx + arm, plusCy, plusStroke)
            canvas.drawLine(plusCx, plusCy - arm, plusCx, plusCy + arm, plusStroke)

            // Status dot on left
            val dotRadius = 5.5f * density
            val leftPad = 16f * density
            val dotCx = leftPad + dotRadius
            val titleY = h * 0.42f
            val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = when {
                    isConnected -> Color.rgb(52, 211, 153)
                    isPaired -> Color.rgb(245, 158, 11)
                    else -> Color.rgb(120, 125, 135)
                }
            }
            canvas.drawCircle(dotCx, titleY - (5f * density), dotRadius, dotPaint)

            // Title + optional unread count pill
            val titleTextX = dotCx + dotRadius + (8f * density)
            val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = (h * 0.22f).coerceIn(13f * density, 19f * density)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            }
            val titleText = if (unreadCount > 0) "Share Hub • $unreadCount new" else "Share Hub"
            val maxTextWidth = (plusCx - plusRadius - (12f * density) - titleTextX).coerceAtLeast(40f)
            val ellipsizedTitle = TextUtils.ellipsize(titleText, titlePaint, maxTextWidth, TextUtils.TruncateAt.END).toString()
            canvas.drawText(ellipsizedTitle, titleTextX, titleY, titlePaint)

            // Subtitle: latest file name or status
            val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(180, 186, 198)
                textSize = (h * 0.17f).coerceIn(11f * density, 15f * density)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            }
            val subRaw = when {
                !isPaired -> "Tap to pair with laptop"
                latestName.isNotBlank() -> latestName
                isConnected -> "No shared files yet"
                else -> "Hub unreachable"
            }
            val ellipsizedSub = TextUtils.ellipsize(subRaw, subPaint, maxTextWidth + (14f * density), TextUtils.TruncateAt.MIDDLE).toString()
            canvas.drawText(ellipsizedSub, leftPad, titleY + (h * 0.28f), subPaint)

            return bitmap
        }
    }
}

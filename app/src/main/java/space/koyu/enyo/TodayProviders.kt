package space.koyu.enyo

import android.Manifest
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Bundle
import android.provider.CalendarContract
import android.text.format.DateUtils
import android.view.View
import android.util.TypedValue
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Date
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

abstract class TodayProvider : AppWidgetProvider() {
    internal abstract val kind: TodayWidget

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        if (kind == TodayWidget.News) {
            val result = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    NewsStore.load(context)
                    ids.forEach { renderTodayWidget(context, manager, it, kind) }
                    runCatching { NewsStore.refresh(context) }
                } finally {
                    result.finish()
                }
            }
        } else if (kind != TodayWidget.Calendar) {
            ids.forEach { renderTodayWidget(context, manager, it, kind) }
        } else {
            val result = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val event = nextTodayEvent(context, System.currentTimeMillis())
                    ids.forEach { renderTodayWidget(context, manager, it, kind, event) }
                } finally {
                    result.finish()
                }
            }
        }
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        onUpdate(context, manager, intArrayOf(id))
    }
}

class ClockWidget : TodayProvider() { override val kind get() = TodayWidget.Clock }
class CalendarWidget : TodayProvider() { override val kind get() = TodayWidget.Calendar }
class WeatherAppWidget : TodayProvider() { override val kind get() = TodayWidget.Weather }
class BatteryWidget : TodayProvider() { override val kind get() = TodayWidget.Battery }
class InternetWidget : TodayProvider() { override val kind get() = TodayWidget.Network }
class NewsWidget : TodayProvider() { override val kind get() = TodayWidget.News }

internal data class BatteryReading(val level: Float, val charging: Boolean)

internal fun Intent.batteryReading(): BatteryReading? {
    val level = getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
    val scale = getIntExtra(BatteryManager.EXTRA_SCALE, -1)
    if (level < 0 || scale <= 0) return null
    val power = getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
    return BatteryReading((level.toFloat() / scale).coerceIn(0f, 1f),
        power == BatteryManager.BATTERY_STATUS_CHARGING || power == BatteryManager.BATTERY_STATUS_FULL)
}

internal fun readBattery(context: Context): BatteryReading? =
    context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.batteryReading()

internal data class TodayEvent(val id: Long, val title: String, val begin: Long, val end: Long, val allDay: Boolean)

/**
 * The event the Today calendar shows. Timed events beginning within two hours (or already running) come first;
 * an all-day event of the current day is shown only between 8 and 12 o'clock; otherwise the next timed event.
 */
internal fun upcomingTodayEvent(context: Context, now: Long): TodayEvent? {
    if (context.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return null
    return runCatching<TodayEvent?> {
        val events: List<TodayEvent> = CalendarContract.Instances.query(
            context.contentResolver,
            arrayOf(CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY),
            now - DateUtils.DAY_IN_MILLIS, now + 30L * DateUtils.DAY_IN_MILLIS
        )?.use { cursor ->
            buildList<TodayEvent> {
                while (cursor.moveToNext()) add(TodayEvent(cursor.getLong(0), cursor.getString(1).orEmpty(),
                    cursor.getLong(2), cursor.getLong(3), cursor.getInt(4) != 0))
            }
        } ?: return@runCatching null
        val timed = events.filter { !it.allDay && it.end > now }.minByOrNull { it.begin }
        if (timed != null && timed.begin <= now + 2 * DateUtils.HOUR_IN_MILLIS) return@runCatching timed
        val local = ZonedDateTime.ofInstant(Instant.ofEpochMilli(now), ZoneId.systemDefault())
        // All-day instances span UTC midnights, so the local date is compared in UTC.
        val today = local.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val allDay = if (local.hour in 8 until 12) events.filter { it.allDay && it.begin <= today && it.end > today }.minByOrNull { it.begin } else null
        allDay ?: timed
    }.getOrNull()
}

internal fun nextTodayEvent(context: Context, start: Long): String? = upcomingTodayEvent(context, start)?.title

internal fun publishTodayWidget(context: Context, kind: TodayWidget, calendarEvent: String? = null) {
    val manager = AppWidgetManager.getInstance(context)
    manager.getAppWidgetIds(kind.component(context)).forEach {
        renderTodayWidget(context, manager, it, kind, calendarEvent)
    }
}

private fun renderTodayWidget(
    context: Context,
    manager: AppWidgetManager,
    id: Int,
    kind: TodayWidget,
    event: String? = null
) {
    if (kind == TodayWidget.News) {
        manager.updateAppWidget(id, newsWidgetViews(context, id))
        return
    }
    val options = manager.getAppWidgetOptions(id)
    val width = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
    val expandedBattery = kind == TodayWidget.Battery && width >= 250
    val label = context.getString(kind.title)
    val locale = context.resources.configuration.locales[0]
    val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    val views = RemoteViews(context.packageName, if (kind == TodayWidget.Clock) R.layout.today_widget_clock else R.layout.today_widget)
    val tokens = Tokens(dark, CardSize.CompactHeight, systemPalette(context, dark))
    views.setColorStateList(R.id.widget_content, "setBackgroundTintList", ColorStateList.valueOf(tokens.widgetSurface.toArgb()))
    views.setTextColor(R.id.widget_value, tokens.onAccentContainer.toArgb())
    if (kind != TodayWidget.Clock) {
        views.setTextViewText(R.id.widget_title, label)
        views.setViewVisibility(R.id.widget_detail, View.GONE)
        views.setViewVisibility(R.id.widget_icon, View.GONE)
        fun value(text: CharSequence) = views.setTextViewText(R.id.widget_value, text)
        fun detail(text: CharSequence) {
            views.setTextViewText(R.id.widget_detail, text)
            views.setViewVisibility(R.id.widget_detail, View.VISIBLE)
        }
        fun icon(glyph: Glyph, description: Int? = null) {
            views.setImageViewResource(R.id.widget_icon, glyph.drawable)
            views.setViewVisibility(R.id.widget_icon, View.VISIBLE)
            views.setContentDescription(R.id.widget_icon, description?.let(context::getString))
        }
        when (kind) {
            TodayWidget.Clock, TodayWidget.News -> Unit
            TodayWidget.Calendar -> value(event ?: context.getString(
                if (context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED)
                    R.string.calendar_empty else R.string.widget_calendar_unavailable
            ))
            TodayWidget.Battery -> {
                views.setTextViewTextSize(R.id.widget_value, TypedValue.COMPLEX_UNIT_SP, 28f)
                val reading = readBattery(context)
                if (reading != null) {
                    value(NumberFormat.getPercentInstance(locale).format(reading.level.toDouble()))
                    if (reading.charging) detail(context.getString(R.string.widget_charging))
                    if (expandedBattery) {
                        icon(Glyph.Battery)
                        views.setColorStateList(R.id.widget_icon, "setImageTintList", null)
                        views.setImageViewBitmap(R.id.widget_icon, batteryWidgetImage(context, tokens, reading.level))
                        views.setViewLayoutWidth(R.id.widget_icon, 92f, android.util.TypedValue.COMPLEX_UNIT_DIP)
                        views.setViewLayoutHeight(R.id.widget_icon, 46f, android.util.TypedValue.COMPLEX_UNIT_DIP)
                    }
                } else value(context.getString(R.string.torch_unavailable))
            }
            TodayWidget.Network -> {
                val network = context.getSystemService(ConnectivityManager::class.java)
                val capabilities = network.getNetworkCapabilities(network.activeNetwork)
                value(context.getString(when {
                    capabilities == null -> R.string.disconnected
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> R.string.wifi_connected
                    else -> R.string.connected
                }))
            }
            TodayWidget.Weather -> {
                val hasAccess = context.weatherAccess() != WeatherAccess.None
                val reading = latestWeather.takeIf { hasAccess }
                icon(if (hasAccess) Glyph.Location else Glyph.LocationOff,
                    if (hasAccess) R.string.weather_location_on else R.string.weather_location_off)
                views.setColorStateList(R.id.widget_icon, "setImageTintList", ColorStateList.valueOf(tokens.accent.toArgb()))
                if (reading == null) {
                    views.setTextViewTextSize(R.id.widget_value, TypedValue.COMPLEX_UNIT_SP, 12f)
                    value(context.getString(if (hasAccess) latestWeatherStatus else R.string.weather_location_prompt))
                } else {
                    // With the conditions below it, the temperature still fits a one row widget.
                    views.setTextViewTextSize(R.id.widget_value, TypedValue.COMPLEX_UNIT_SP, 26f)
                    value(context.getString(R.string.weather_celsius, reading.celsius))
                    detail(context.getString(if (reading.estimated) R.string.weather_estimated_conditions else reading.conditions.label))
                }
                val open = PendingIntent.getActivity(
                    context, id, context.weatherWidgetIntent(),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                views.setOnClickPendingIntent(R.id.widget_icon, open)
                views.setOnClickPendingIntent(R.id.widget_content, null)
            }
        }
    }
    if (kind != TodayWidget.Weather) views.setOnClickPendingIntent(R.id.widget_content, context.todayActionPendingIntent(id, kind))
    manager.updateAppWidget(id, views)
}

private fun batteryWidgetImage(context: Context, tokens: Tokens, level: Float): android.graphics.Bitmap {
    val density = context.resources.displayMetrics.density
    val bitmap = android.graphics.Bitmap.createBitmap(
        (92 * density).toInt(), (46 * density).toInt(), android.graphics.Bitmap.Config.ARGB_8888
    )
    val canvas = android.graphics.Canvas(bitmap)
    val w = bitmap.width / 24f
    val h = bitmap.height / 12f
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = tokens.widgetTrack.toArgb()
    }
    canvas.drawRoundRect(6 * w, 3 * h, (6 + 11 * level.coerceIn(0f, 1f)) * w, 9 * h, h, h, paint)
    context.getDrawable(Glyph.Battery.drawable)?.apply {
        setTint(tokens.accent.toArgb())
        setBounds(0, 0, bitmap.width, bitmap.height)
        draw(canvas)
    }
    return bitmap
}

/** The headline list: the newest articles across feeds, each opening in Enyo's reader. */
private fun newsWidgetViews(context: Context, id: Int): RemoteViews {
    val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    val tokens = Tokens(dark, CardSize.CompactHeight, systemPalette(context, dark))
    val views = RemoteViews(context.packageName, R.layout.today_widget_news)
    views.setColorStateList(R.id.widget_content, "setBackgroundTintList", ColorStateList.valueOf(tokens.widgetSurface.toArgb()))
    views.setColorStateList(R.id.news_icon, "setImageTintList", ColorStateList.valueOf(tokens.accent.toArgb()))
    val articles = NewsStore.articles.value.take(newsWidgetItems)
    val feeds = NewsStore.feeds.value
    views.setTextViewText(R.id.widget_title, feeds.joinToString(" · ") { it.title.ifBlank { android.net.Uri.parse(it.url).host.orEmpty() } }
        .ifBlank { context.getString(R.string.widget_news) })
    views.setOnClickPendingIntent(R.id.news_header, context.newsPendingIntent(id, null))
    if (articles.isEmpty()) {
        views.setViewVisibility(R.id.news_list, View.GONE)
        views.setViewVisibility(R.id.news_empty, View.VISIBLE)
        views.setTextViewText(R.id.news_empty, context.getString(
            if (feeds.isEmpty()) R.string.news_no_feeds else if (NewsStore.failed.value) R.string.news_failed else R.string.news_loading
        ))
        views.setOnClickPendingIntent(R.id.news_empty, context.newsPendingIntent(id, null))
        return views
    }
    views.setViewVisibility(R.id.news_list, View.VISIBLE)
    views.setViewVisibility(R.id.news_empty, View.GONE)
    val now = System.currentTimeMillis()
    val items = RemoteViews.RemoteCollectionItems.Builder().setHasStableIds(true).setViewTypeCount(1).apply {
        articles.forEach { article ->
            val row = RemoteViews(context.packageName, R.layout.today_widget_news_item)
            row.setTextViewText(R.id.news_item_title, article.title)
            row.setTextColor(R.id.news_item_title, tokens.onAccentContainer.toArgb())
            val time = if (article.publishedAt > 0) android.text.format.DateUtils.getRelativeTimeSpanString(
                article.publishedAt, now, android.text.format.DateUtils.MINUTE_IN_MILLIS, android.text.format.DateUtils.FORMAT_ABBREV_RELATIVE
            ) else null
            row.setTextViewText(R.id.news_item_meta, listOfNotNull(article.source, time).joinToString(" · "))
            row.setOnClickFillInIntent(R.id.news_item, Intent().putExtra(newsArticleExtra, article.id))
            addItem(article.id.hashCode().toLong(), row)
        }
    }.build()
    views.setRemoteAdapter(R.id.news_list, items)
    views.setPendingIntentTemplate(R.id.news_list, context.newsTemplateIntent(id))
    return views
}

private const val newsWidgetItems = 20

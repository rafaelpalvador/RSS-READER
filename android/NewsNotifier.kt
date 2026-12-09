package __PACKAGE__

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Notificações nativas ao estilo Google Notícias:
 * - Cabeçalho com jornal + motivo do alerta (interesse, assunto, palavra-chave ou canal)
 * - Miniatura arredondada à direita (fechada) e imagem de capa em largura total (expandida)
 * - Toque abre o artigo diretamente no Leitura + ações rápidas (Partilhar / Abrir no site)
 */
object NewsNotifier {
    const val CHANNEL_ID = "leitura_news"
    const val GROUP_KEY = "leitura_news_group"
    const val EXTRA_ARTICLE = "leitura_notif_article"
    private const val SUMMARY_ID = 900001
    private val io = Executors.newSingleThreadExecutor()

    @Volatile
    var pendingArticleJson: String? = null

    fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Notícias · Leitura",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Alertas de notícias por interesses, canais, assuntos e palavras-chave"
                    enableLights(true)
                    lightColor = 0xFFFF5B36.toInt()
                    enableVibration(true)
                }
                mgr.createNotificationChannel(ch)
            }
        }
    }

    fun hasPermission(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33) {
            val ok = ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!ok) return false
        }
        return NotificationManagerCompat.from(ctx).areNotificationsEnabled()
    }

    fun requestPermission(activity: Activity) {
        ensureChannel(activity)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                activity,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                7401
            )
        }
    }

    fun findDataDir(ctx: Context): File {
        for (name in listOf("notify_config.json", "widget.json")) {
            listOf(File(ctx.dataDir, name), File(ctx.filesDir, name))
                .firstOrNull { it.exists() }?.parentFile?.let { return it }
            ctx.dataDir.walkTopDown().maxDepth(4).firstOrNull { it.name == name }?.parentFile?.let { return it }
        }
        return ctx.filesDir
    }

    fun showFromJson(ctx: Context, jsonStr: String) {
        try {
            val o = JSONObject(jsonStr)
            showNews(
                ctx = ctx.applicationContext,
                articleId = o.optString("id", ""),
                title = o.optString("title", ""),
                snippet = o.optString("snippet", ""),
                source = o.optString("source", "Leitura"),
                reason = o.optString("reason", ""),
                imageUrl = o.optString("image", ""),
                articleUrl = o.optString("url", ""),
                content = o.optString("content", ""),
                sourceId = o.optString("sourceId", ""),
                timestamp = o.optLong("date", System.currentTimeMillis())
            )
        } catch (_: Exception) { }
    }

    @android.annotation.SuppressLint("MissingPermission")
    fun showNews(
        ctx: Context,
        articleId: String,
        title: String,
        snippet: String,
        source: String,
        reason: String,
        imageUrl: String,
        articleUrl: String,
        content: String = "",
        sourceId: String = "",
        timestamp: Long = System.currentTimeMillis()
    ) {
        if (title.isBlank() || !hasPermission(ctx)) return
        ensureChannel(ctx)
        val appCtx = ctx.applicationContext
        io.execute {
            try {
                val hero = if (imageUrl.startsWith("http")) downloadBitmap(imageUrl) else null
                val thumb = hero?.let { roundedSquareThumb(it, 192, 26f) }

                val notifId = ((articleUrl.ifBlank { articleId.ifBlank { title } }).hashCode() and 0x7FFFFFFF)
                    .let { if (it == SUMMARY_ID) it + 1 else it }

                val payload = JSONObject().apply {
                    put("id", articleId)
                    put("title", title)
                    put("source", source)
                    put("sourceId", sourceId)
                    put("url", articleUrl)
                    put("image", imageUrl)
                    put("content", if (content.isNotBlank()) content else snippet)
                    put("date", timestamp)
                }.toString()

                val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                    putExtra(EXTRA_ARTICLE, payload)
                }
                val openPi = PendingIntent.getActivity(
                    appCtx,
                    notifId,
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                val subText = if (reason.isNotBlank()) "$source · $reason" else source
                val cleanSnippet = snippet.trim().ifBlank { subText }

                val builder = NotificationCompat.Builder(appCtx, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_notif_news)
                    .setColor(0xFFFF5B36.toInt())
                    .setSubText(subText)
                    .setContentTitle(title)
                    .setContentText(cleanSnippet)
                    .setWhen(if (timestamp > 0) timestamp else System.currentTimeMillis())
                    .setShowWhen(true)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
                    .setGroup(GROUP_KEY)
                    .setContentIntent(openPi)

                if (thumb != null) builder.setLargeIcon(thumb)

                if (hero != null) {
                    builder.setStyle(
                        NotificationCompat.BigPictureStyle()
                            .bigPicture(hero)
                            .bigLargeIcon(null as Bitmap?)
                            .setBigContentTitle(title)
                            .setSummaryText(cleanSnippet)
                    )
                } else {
                    builder.setStyle(
                        NotificationCompat.BigTextStyle()
                            .bigText(cleanSnippet)
                            .setBigContentTitle(title)
                            .setSummaryText(subText)
                    )
                }

                // Ações rápidas ao estilo Google Notícias
                if (articleUrl.startsWith("http")) {
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, title)
                        putExtra(Intent.EXTRA_TEXT, "$title\n$articleUrl")
                    }
                    val shareChooser = Intent.createChooser(shareIntent, "Partilhar notícia").apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    val sharePi = PendingIntent.getActivity(
                        appCtx,
                        notifId xor 0x55AA,
                        shareChooser,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    builder.addAction(0, "Partilhar", sharePi)

                    val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse(articleUrl)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    val webPi = PendingIntent.getActivity(
                        appCtx,
                        notifId xor 0x33CC,
                        webIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    builder.addAction(0, "Abrir no site", webPi)
                }

                val mgr = NotificationManagerCompat.from(appCtx)
                mgr.notify(notifId, builder.build())

                // Agrupamento limpo quando há 2+ notificações ativas
                val sysMgr = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val activeCount = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    sysMgr.activeNotifications.count { it.notification.group == GROUP_KEY && it.id != SUMMARY_ID }
                } else 1
                if (activeCount >= 2) {
                    val launchIntent = appCtx.packageManager.getLaunchIntentForPackage(appCtx.packageName)
                    val sumPi = if (launchIntent != null) PendingIntent.getActivity(
                        appCtx, SUMMARY_ID, launchIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    ) else null
                    val summary = NotificationCompat.Builder(appCtx, CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_notif_news)
                        .setColor(0xFFFF5B36.toInt())
                        .setContentTitle("Leitura")
                        .setContentText("$activeCount notícias novas para ti")
                        .setGroup(GROUP_KEY)
                        .setGroupSummary(true)
                        .setAutoCancel(true)
                        .apply { if (sumPi != null) setContentIntent(sumPi) }
                        .build()
                    mgr.notify(SUMMARY_ID, summary)
                }
            } catch (_: Exception) { }
        }
    }

    private fun downloadBitmap(urlStr: String): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Leitura-RSS/1.0")
            }
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { inp ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > 4 * 1024 * 1024) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > 1024 || bounds.outHeight / sample > 1024) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun roundedSquareThumb(src: Bitmap, size: Int, radius: Float): Bitmap {
        val minSide = minOf(src.width, src.height)
        val x0 = (src.width - minSide) / 2
        val y0 = (src.height - minSide) / 2
        val cropped = Bitmap.createBitmap(src, x0, y0, minSide, minSide)
        val scaled = Bitmap.createScaledBitmap(cropped, size, size, true)
        if (cropped != src && cropped != scaled) cropped.recycle()
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val rect = Rect(0, 0, size, size)
        canvas.drawRoundRect(RectF(rect), radius, radius, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        canvas.drawBitmap(scaled, rect, rect, paint)
        if (scaled != src) scaled.recycle()
        return out
    }
}

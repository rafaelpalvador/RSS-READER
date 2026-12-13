package __PACKAGE__

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Verifica os feeds RSS em segundo plano e envia notificações ao estilo Google Notícias
 * para novos artigos que correspondam a interesses, canais, assuntos ou palavras-chave.
 */
class NewsCheckJobService : JobService() {
    companion object {
        private const val JOB_ID = 4201
        private val worker = Executors.newSingleThreadExecutor()
        private val IMG_RE = Regex("""<img[^>]+(?:data-src|data-lazy-src|src)=["'](https?://[^"']+)""", RegexOption.IGNORE_CASE)
        private val AMP_RE = Regex("""&(?:amp|#38|#x26);""", RegexOption.IGNORE_CASE)
        private val TAG_RE = Regex("""<[^>]+>""")
        private val SPACE_RE = Regex("""\s+""")
        private val DIACRITICS_RE = Regex("""[\u0300-\u036f]""")
        private val NON_ALNUM_RE = Regex("""[^a-z0-9]+""")

        fun schedule(ctx: Context, intervalMin: Int, enabled: Boolean) {
            try {
                val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                if (!enabled) {
                    js.cancel(JOB_ID)
                    return
                }
                val periodMs = maxOf(15, intervalMin).toLong() * 60_000L
                val existing = js.allPendingJobs.firstOrNull { it.id == JOB_ID }
                if (existing != null && existing.intervalMillis == periodMs) return
                val info = JobInfo.Builder(JOB_ID, ComponentName(ctx, NewsCheckJobService::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(periodMs)
                    .setPersisted(true)
                    .build()
                js.schedule(info)
            } catch (_: Exception) { }
        }

        fun syncFromDisk(ctx: Context) {
            try {
                val dir = NewsNotifier.findDataDir(ctx)
                val cfgFile = File(dir, "notify_config.json")
                if (!cfgFile.exists()) return
                val cfg = JSONObject(cfgFile.readText())
                val enabled = cfg.optBoolean("enabled", false)
                val interval = cfg.optInt("interval", 30)
                schedule(ctx, interval, enabled)
            } catch (_: Exception) { }
        }

        private fun norm(s: String): String {
            val nfd = Normalizer.normalize(s.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            return DIACRITICS_RE.replace(nfd, "")
        }

        private fun stem(w: String): String {
            if (w.length < 5) return w
            return when {
                w.endsWith("coes") -> w.dropLast(4) + "cao"
                w.endsWith("oes") -> w.dropLast(3) + "ao"
                w.endsWith("eis") -> w.dropLast(3) + "el"
                w.endsWith("ais") -> w.dropLast(3) + "al"
                w.endsWith("s") -> w.dropLast(1)
                else -> w
            }
        }

        private fun stems(text: String): List<String> =
            NON_ALNUM_RE.split(norm(text)).filter { it.isNotEmpty() }.map { stem(it) }

        private fun stripHtml(raw: String): String =
            SPACE_RE.replace(
                TAG_RE.replace(raw, " ")
                    .replace("&amp;", "&")
                    .replace("&quot;", "\"")
                    .replace("&#39;", "'")
                    .replace("&apos;", "'")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&nbsp;", " "),
                " "
            ).trim()

        private fun parseDate(raw: String): Long {
            if (raw.isBlank()) return System.currentTimeMillis()
            val formats = arrayOf(
                "EEE, dd MMM yyyy HH:mm:ss Z",
                "EEE, dd MMM yyyy HH:mm:ss zzz",
                "yyyy-MM-dd'T'HH:mm:ssXXX",
                "yyyy-MM-dd'T'HH:mm:ss'Z'",
                "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"
            )
            for (fmt in formats) {
                try {
                    val d = SimpleDateFormat(fmt, Locale.US).parse(raw.trim())
                    if (d != null) return d.time
                } catch (_: Exception) { }
            }
            return System.currentTimeMillis()
        }
    }

    @Volatile
    private var cancelled = false

    override fun onStartJob(params: JobParameters): Boolean {
        cancelled = false
        val appCtx = applicationContext
        worker.execute {
            try {
                runCheck(appCtx)
            } catch (_: Exception) {
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        cancelled = true
        return false
    }

    private data class FeedItem(
        val title: String,
        val url: String,
        val snippet: String,
        val image: String,
        val date: Long
    )

    private fun runCheck(ctx: Context) {
        if (!NewsNotifier.hasPermission(ctx)) return
        val dir = NewsNotifier.findDataDir(ctx)
        val cfgFile = File(dir, "notify_config.json")
        if (!cfgFile.exists()) return
        val cfg = JSONObject(cfgFile.readText())
        if (!cfg.optBoolean("enabled", false)) return

        // Modo silencioso (23h–07h)
        if (cfg.optBoolean("quiet", true)) {
            val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            if (h >= 23 || h < 7) return
        }

        val sources = cfg.optJSONArray("sources") ?: return
        val interests = cfg.optJSONArray("interests") ?: JSONArray()
        val themes = cfg.optJSONArray("themes") ?: JSONArray()
        val themeKws = cfg.optJSONObject("themeKws") ?: JSONObject()
        val themeNames = cfg.optJSONObject("themeNames") ?: JSONObject()
        val keywords = cfg.optJSONArray("keywords") ?: JSONArray()
        val muted = cfg.optJSONArray("muted") ?: JSONArray()

        val activeThemes = mutableSetOf<String>()
        for (i in 0 until themes.length()) activeThemes.add(themes.getString(i))

        val activeKeywords = mutableListOf<Pair<String, String>>()
        for (i in 0 until keywords.length()) {
            val kw = keywords.getString(i).trim()
            if (kw.isNotEmpty()) activeKeywords.add(kw to norm(kw))
        }

        val activeInts = mutableListOf<Pair<String, List<String>>>()
        for (i in 0 until interests.length()) {
            val o = interests.getJSONObject(i)
            val arr = o.optJSONArray("kws") ?: continue
            val kws = mutableListOf<String>()
            for (k in 0 until arr.length()) kws.add(arr.getString(k))
            if (kws.isNotEmpty()) activeInts.add(o.optString("text", "") to kws)
        }

        val mutedNorms = mutableListOf<String>()
        for (i in 0 until muted.length()) {
            val m = norm(muted.getString(i))
            if (m.isNotEmpty()) mutedNorms.add(m)
        }

        val themeStemMap = mutableMapOf<String, Set<String>>()
        val tKeys = themeKws.keys()
        while (tKeys.hasNext()) {
            val k = tKeys.next()
            val arr = themeKws.optJSONArray(k) ?: continue
            val s = mutableSetOf<String>()
            for (i in 0 until arr.length()) s.add(arr.getString(i))
            themeStemMap[k] = s
        }

        val hasGlobalRule = activeThemes.isNotEmpty() || activeKeywords.isNotEmpty() || activeInts.isNotEmpty()

        // Carregar URLs/títulos já notificados
        val seenFile = File(dir, "notified_bg.json")
        val isFirstBg = !seenFile.exists()
        val seen = LinkedHashSet<String>()
        cfg.optJSONArray("seen")?.let { arr ->
            for (i in 0 until arr.length()) seen.add(arr.getString(i))
        }
        if (seenFile.exists()) {
            try {
                val arr = JSONArray(seenFile.readText())
                for (i in 0 until arr.length()) seen.add(arr.getString(i))
            } catch (_: Exception) { }
        }

        val now = System.currentTimeMillis()
        val maxAge = 12L * 3600_000L
        var sent = 0
        val maxPerRun = 3

        for (i in 0 until sources.length()) {
            if (cancelled) break
            val srcObj = sources.getJSONObject(i)
            val srcNotify = srcObj.optBoolean("notify", false)
            if (!hasGlobalRule && !srcNotify) continue
            val srcUrl = srcObj.optString("url", "")
            val srcName = srcObj.optString("name", "Leitura")
            val srcId = srcObj.optString("id", "")
            val srcCats = mutableListOf<String>()
            srcObj.optJSONArray("cats")?.let { c ->
                for (j in 0 until c.length()) srcCats.add(c.getString(j))
            }
            if (!srcUrl.startsWith("http")) continue

            val items = fetchAndParse(srcUrl)
            for (it in items) {
                if (cancelled) break
                val key = it.url.ifBlank { it.title }
                if (seen.contains(key) || seen.contains(it.title)) continue
                if (now - it.date > maxAge) continue

                val fullNorm = norm(it.title + " " + it.snippet)
                if (mutedNorms.any { fullNorm.contains(it) }) continue

                // Se é o 1.º arranque em background e ainda não havia base, marca como visto sem fazer flood
                if (isFirstBg && seen.size < 200) {
                    seen.add(key)
                    continue
                }

                val reason = matchReason(
                    item = it,
                    fullNorm = fullNorm,
                    srcNotify = srcNotify,
                    srcCats = srcCats,
                    activeKeywords = activeKeywords,
                    activeInts = activeInts,
                    activeThemes = activeThemes,
                    themeStemMap = themeStemMap,
                    themeNames = themeNames
                ) ?: continue

                seen.add(key)
                if (sent < maxPerRun) {
                    NewsNotifier.showNews(
                        ctx = ctx,
                        articleId = "",
                        title = it.title,
                        snippet = it.snippet,
                        source = srcName,
                        reason = reason,
                        imageUrl = it.image,
                        articleUrl = it.url,
                        content = it.snippet,
                        sourceId = srcId,
                        timestamp = it.date
                    )
                    sent++
                }
            }
        }

        // Guardar últimos 600 artigos vistos
        val trimmed = seen.toList().takeLast(600)
        val outArr = JSONArray()
        for (k in trimmed) outArr.put(k)
        val tmp = File(dir, "notified_bg.json.tmp")
        tmp.writeText(outArr.toString())
        tmp.renameTo(seenFile)
    }

    private fun matchReason(
        item: FeedItem,
        fullNorm: String,
        srcNotify: Boolean,
        srcCats: List<String>,
        activeKeywords: List<Pair<String, String>>,
        activeInts: List<Pair<String, List<String>>>,
        activeThemes: Set<String>,
        themeStemMap: Map<String, Set<String>>,
        themeNames: JSONObject
    ): String? {
        // 1) Palavra-chave exata
        for ((orig, n) in activeKeywords) {
            if (fullNorm.contains(n)) return "🔑 $orig"
        }
        // 2) Interesses marcados com sino
        if (activeInts.isNotEmpty()) {
            val ws = stems(item.title + " " + item.snippet)
            for ((label, kws) in activeInts) {
                if (kws.any { k -> ws.any { w -> w.startsWith(k) } }) {
                    val shortLabel = if (label.length > 26) label.take(24).trim() + "…" else label
                    return "✦ $shortLabel"
                }
            }
        }
        // 3) Assuntos / Temas marcados
        if (activeThemes.isNotEmpty()) {
            val th = classifyTheme(item, srcCats, themeStemMap)
            if (activeThemes.contains(th)) {
                return themeNames.optString(th, th)
            }
        }
        // 4) Canal marcado com sino
        if (srcNotify) return "🔔 Canal"
        return null
    }

    private fun classifyTheme(
        item: FeedItem,
        srcCats: List<String>,
        themeStemMap: Map<String, Set<String>>
    ): String {
        if (srcCats.size == 1 && srcCats[0] != "geral") return srcCats[0]
        val tw = stems(item.title)
        val cw = stems(item.snippet.take(1500))
        var best = "geral"
        var bv = 0
        for ((k, set) in themeStemMap) {
            var v = 0
            for (w in tw) if (set.contains(w)) v += 3
            for (w in cw) if (set.contains(w)) v += 1
            if (srcCats.contains(k)) v += 1
            if (v > bv) {
                bv = v
                best = k
            }
        }
        return if (bv >= 3) best else (srcCats.firstOrNull { it != "geral" }?.takeIf { bv >= 1 } ?: "geral")
    }

    private fun fetchAndParse(feedUrl: String): List<FeedItem> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(feedUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 9000
                readTimeout = 9000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Leitura-RSS/1.0")
            }
            if (conn.responseCode !in 200..299) return emptyList()
            val xml = conn.inputStream.bufferedReader().use { it.readText() }
            parseXml(xml)
        } catch (_: Exception) {
            emptyList()
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseXml(xml: String): List<FeedItem> {
        val out = mutableListOf<FeedItem>()
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val p = factory.newPullParser()
        p.setInput(StringReader(xml))
        var inItem = false
        var title = ""; var link = ""; var rawDesc = ""; var img = ""; var dateStr = ""
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT && out.size < 12) {
            when (ev) {
                XmlPullParser.START_TAG -> {
                    val name = p.name.lowercase(Locale.ROOT)
                    if (name == "item" || name == "entry") {
                        inItem = true; title = ""; link = ""; rawDesc = ""; img = ""; dateStr = ""
                    } else if (inItem) {
                        when (name) {
                            "title" -> if (title.isEmpty()) title = safeText(p)
                            "link" -> {
                                val rel = p.getAttributeValue(null, "rel") ?: "alternate"
                                val href = p.getAttributeValue(null, "href")
                                if (href != null && (rel == "alternate" || link.isEmpty())) link = href.trim()
                                else if (href == null && link.isEmpty()) link = safeText(p).trim()
                            }
                            "content" -> {
                                val u = p.getAttributeValue(null, "url") ?: ""
                                if (u.startsWith("http")) {
                                    if (img.isEmpty()) img = u
                                } else {
                                    val t = safeText(p)
                                    if (t.length > rawDesc.length) rawDesc = t
                                }
                            }
                            "encoded", "description", "summary" -> {
                                val t = safeText(p)
                                if (t.length > rawDesc.length) rawDesc = t
                            }
                            "enclosure" -> {
                                val tp = p.getAttributeValue(null, "type") ?: ""
                                val u = p.getAttributeValue(null, "url") ?: ""
                                if (img.isEmpty() && (tp.startsWith("image/") || (tp.isEmpty() && u.matches(Regex(".*\\.(jpe?g|png|webp|gif)(\\?.*)?$", RegexOption.IGNORE_CASE))))) {
                                    img = u
                                }
                            }
                            "thumbnail" -> {
                                val u = p.getAttributeValue(null, "url") ?: ""
                                if (img.isEmpty() && u.startsWith("http")) img = u
                            }
                            "pubdate", "updated", "published", "date" -> {
                                if (dateStr.isEmpty()) dateStr = safeText(p)
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val name = p.name.lowercase(Locale.ROOT)
                    if (inItem && (name == "item" || name == "entry")) {
                        inItem = false
                        val cleanTitle = stripHtml(title)
                        if (cleanTitle.isNotEmpty()) {
                            if (img.isEmpty()) {
                                img = IMG_RE.find(rawDesc)?.groupValues?.getOrNull(1) ?: ""
                            }
                            if (img.isNotEmpty()) img = AMP_RE.replace(img, "&").trim()
                            val snip = stripHtml(rawDesc).take(220)
                            out.add(FeedItem(cleanTitle, link, snip, img, parseDate(dateStr)))
                        }
                    }
                }
            }
            ev = p.next()
        }
        return out
    }

    private fun safeText(p: XmlPullParser): String {
        return try { p.nextText() } catch (_: Exception) { "" }
    }
}

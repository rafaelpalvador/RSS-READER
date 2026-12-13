# Junta o widget "Leitura · Para ti", as notificações ao estilo Google Notícias
# e a verificação em segundo plano ao projeto Android gerado pelo Tauri.
import glob, os, re, shutil

base = 'src-tauri/gen/android/app/src/main'
act = glob.glob(f'{base}/java/**/MainActivity.kt', recursive=True)[0]
pkg = re.search(r'^package\s+([\w.]+)', open(act).read(), re.M).group(1)
pkg_dir = os.path.dirname(act)

# 1) código Kotlin (widget + notificações + verificador em segundo plano)
for kt in glob.glob('android/*.kt'):
    src = open(kt).read().replace('__PACKAGE__', pkg)
    open(os.path.join(pkg_dir, os.path.basename(kt)), 'w').write(src)

# 2) recursos (layout, fundo, ícones, configuração)
for f in glob.glob('android/res/**/*.xml', recursive=True):
    dst = os.path.join(base, 'res', os.path.relpath(f, 'android/res'))
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    shutil.copy(f, dst)

strings = f'{base}/res/values/strings.xml'
s = open(strings).read()
if 'widget_description' not in s:
    s = s.replace('</resources>', '    <string name="widget_description">As notícias mais relevantes para ti</string>\n</resources>')
    open(strings, 'w').write(s)

# 3) AndroidManifest: permissões + widget + JobService em segundo plano
man = f'{base}/AndroidManifest.xml'
m = open(man).read()
for perm in ('android.permission.POST_NOTIFICATIONS', 'android.permission.RECEIVE_BOOT_COMPLETED'):
    if perm not in m:
        m = m.replace('<application', f'    <uses-permission android:name="{perm}" />\n\n    <application', 1)

if 'HeadlinesWidget' not in m:
    rec = '''        <receiver android:name=".HeadlinesWidget" android:exported="false" android:label="Leitura">
            <intent-filter><action android:name="android.appwidget.action.APPWIDGET_UPDATE" /></intent-filter>
            <meta-data android:name="android.appwidget.provider" android:resource="@xml/headlines_widget_info" />
        </receiver>
    </application>'''
    m = m.replace('</application>', rec, 1)

if 'NewsCheckJobService' not in m:
    svc = '''        <service android:name=".NewsCheckJobService"
            android:permission="android.permission.BIND_JOB_SERVICE"
            android:exported="false" />
    </application>'''
    m = m.replace('</application>', svc, 1)

open(man, 'w').write(m)

# 4) MainActivity: ponte JS (notificações ricas + abrir artigo ao tocar + agenda background) e widget no onPause
a = open(act).read()
imports = [
    'import android.content.Intent',
    'import android.webkit.JavascriptInterface',
    'import android.webkit.WebSettings',
    'import android.webkit.WebView',
]
pkg_line = re.search(r'^package\s+[\w.]+\s*$', a, re.M)
if pkg_line:
    missing = [imp for imp in imports if imp not in a]
    if missing:
        idx = pkg_line.end()
        a = a[:idx] + '\n\n' + '\n'.join(missing) + a[idx:]

if 'LeituraBridge' not in a:
    methods = '''
    private var webViewRef: WebView? = null

    private fun handleNotifIntent(intent: Intent?) {
        val payload = intent?.getStringExtra(NewsNotifier.EXTRA_ARTICLE) ?: return
        if (payload.isBlank()) return
        intent.removeExtra(NewsNotifier.EXTRA_ARTICLE)
        NewsNotifier.pendingArticleJson = payload
        webViewRef?.post {
            try {
                webViewRef?.evaluateJavascript("window.__leituraCheckNotifOpen && window.__leituraCheckNotifOpen()", null)
            } catch (_: Exception) { }
        }
    }

    override fun onWebViewCreate(webView: WebView) {
        super.onWebViewCreate(webView)
        webViewRef = webView
        webView.settings.apply {
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            loadsImagesAutomatically = true
        }
        webView.addJavascriptInterface(LeituraBridge(), "LeituraAndroid")
        NewsNotifier.ensureChannel(this)
        NewsCheckJobService.syncFromDisk(this)
        handleNotifIntent(intent)
        try {
            addOnNewIntentListener { newIntent -> handleNotifIntent(newIntent) }
        } catch (_: Exception) { }
    }

    override fun onPause() {
        super.onPause()
        try { HeadlinesWidget.refresh(this) } catch (_: Exception) { }
        try { NewsCheckJobService.syncFromDisk(this) } catch (_: Exception) { }
    }

    inner class LeituraBridge {
        @JavascriptInterface
        fun hasPermission(): Boolean = NewsNotifier.hasPermission(this@MainActivity)

        @JavascriptInterface
        fun requestPermission() {
            runOnUiThread { NewsNotifier.requestPermission(this@MainActivity) }
        }

        @JavascriptInterface
        fun sendNews(json: String) {
            NewsNotifier.showFromJson(this@MainActivity, json)
        }

        @JavascriptInterface
        fun syncSchedule(intervalMin: Int, enabled: Boolean) {
            NewsCheckJobService.schedule(this@MainActivity, intervalMin, enabled)
        }

        @JavascriptInterface
        fun consumePendingOpen(): String {
            val v = NewsNotifier.pendingArticleJson ?: ""
            NewsNotifier.pendingArticleJson = null
            return v
        }
    }
'''
    if re.search(r'class MainActivity\s*:\s*TauriActivity\(\)\s*\{', a):
        a = a[:a.rstrip().rfind('}')] + methods + '}\n'
    else:
        a = re.sub(r'class MainActivity\s*:\s*TauriActivity\(\)\s*$', 'class MainActivity : TauriActivity() {' + methods + '}', a, flags=re.M)
    open(act, 'w').write(a)

print('Widget e notificações adicionados ao pacote', pkg)
print(open(act).read())

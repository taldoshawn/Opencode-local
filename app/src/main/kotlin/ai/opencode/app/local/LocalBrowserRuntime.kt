package ai.opencode.app.local

import ai.opencode.app.R
import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.strings.localized
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.*
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class LocalBrowserRuntime(private val context: Context) {
    data class Tab(val id: String, val url: String, val title: String, val desktop: Boolean = false, val owner: String = "")
    data class Approval(val id: String, val name: String, val bytes: Long, val origin: String, val sha256: String)
    data class Transfer(val id: String, val stage: String, val bytes: Long = 0, val total: Long = -1, val file: String = "", val error: String = "", val owner: String = "")
    data class State(val tabs: List<Tab> = emptyList(), val active: String = "", val url: String = "", val title: String = "", val progress: Int = 100, val manual: Boolean = false, val notice: String = "", val scriptAllowed: Boolean = false, val approval: Approval? = null, val permissionOrigin: String = "", val permissionResources: List<String> = emptyList(), val transfers: List<Transfer> = emptyList())
    internal val workbench = BrowserWorkbench(context)
    private val messages = MutableStateFlow<List<String>>(emptyList())
    val console = messages.asStateFlow()
    private var navigation = 0L
    private var debug = false
    fun clearConsole() { messages.value = emptyList() }
    fun debugging(enabled: Boolean) {
        check(!enabled || (visible && activity != null && view != null))
        if (enabled == debug) return
        WebView.setWebContentsDebuggingEnabled(enabled)
        debug = enabled
    }

    internal suspend fun inspect(site: String, panel: String, input: String = "", agent: Boolean = false): String {
        val token = navigation
        val page = mutable.value
        require(site.isNotBlank() && site == origin(page.url) && site == origin(view?.url.orEmpty()))
        if (agent) check(!page.manual && scriptAllowed(page.url)) { "Authorize AI JavaScript for this site in DevTools." }
        else manual(true)
        val result = evaluate(BrowserWorkbench.guarded(site, panel, input))
        check(token == navigation && origin(view?.url.orEmpty()) == site && (!agent || (!mutable.value.manual && scriptAllowed(mutable.value.url))))
        val response = JSONObject(result)
        check(!response.has("error")) { response.getString("error") }
        return response.getString("result").take(24001)
    }

    private val preferences = context.getSharedPreferences("agent-browser-v1", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(State())
    val state = mutable.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var view: WebView? = null
    private var preview: PreviewServer? = null
    private var previewAllowed = false
    private var currentRequest: String? = null
    private data class Parked(val view: WebView, val log: List<String>)
    private val parked = linkedMapOf<String,Parked>()

    private fun deactivate(keep: Boolean) {
        val old = view ?: return
        view = null
        navigation++
        workbench.resetAccess()
        pendingPermission?.deny(); pendingPermission = null
        pendingChooser?.onReceiveValue(null); pendingChooser = null
        pendingGrant?.let { grants.remove(it)?.delete() }; pendingGrant = null
        (old.parent as? ViewGroup)?.removeView(old)
        if (keep && mutable.value.active.isNotEmpty()) {
            old.onPause()
            (old.context as? android.content.MutableContextWrapper)?.baseContext = context
            parked[mutable.value.active] = Parked(old, messages.value)
        } else old.destroy()
        currentRequest = null
        clearConsole()
        ready = CompletableDeferred()
    }

    private fun activate(tab: Tab, keep: Boolean = true) {
        if (tab.id == mutable.value.active && view != null) return
        val cached = parked.remove(tab.id)
        deactivate(keep)
        while (parked.size > (if (lowMemory) 1 else 3)) parked.remove(parked.keys.first())?.view?.destroy()
        mutable.value = mutable.value.copy(active = tab.id, url = tab.url, title = tab.title,
            progress = if (cached == null) 0 else cached.view.progress, notice = "", approval = null,
            permissionOrigin = "", permissionResources = emptyList(), scriptAllowed = scriptAllowed(tab.url))
        if (cached != null) {
            view = cached.view
            (cached.view.context as? android.content.MutableContextWrapper)?.baseContext = activity ?: context
            cached.view.onResume()
            messages.value = cached.log
            ready.complete(cached.view)
        } else ensureBrowser(activity)
        onViewChanged?.invoke(view)
        saveTabs()
    }

    fun closeByUser() {
        check(downloads == 0) { "Wait for transfers to finish." }
        release()
    }

    private suspend fun openPreview(args: JSONObject) {
        val page = withContext(Dispatchers.IO) { PreviewPage.read(context, args) }
        val owner=args.optString("directory","")
        val previous = preview
        if (previous != null && previous.page == page) {
            val existing = mutable.value.tabs.firstOrNull { it.url == previous.url && it.owner == owner }
            if (existing != null) { activate(existing); return }
        }
        val prior = mutable.value.tabs.firstOrNull { it.url == previous?.url }
        require(prior != null || mutable.value.tabs.size < 32)
        val server = withContext(Dispatchers.IO) { PreviewServer(page) }
        previewAllowed = false
        preview = server
        val tab = Tab(UUID.randomUUID().toString(), server.url, "OpenCode", owner=owner)
        val old = mutable.value
        mutable.value = old.copy(tabs = old.tabs.filterNot { it.id == prior?.id || (it.id == old.active && it.url == "about:blank") } + tab)
        parked.remove(prior?.id)?.view?.destroy()
        activate(tab, keep = old.active != prior?.id && old.url != "about:blank")
        previous?.close()
    }
    private var activity: Activity? = null
    private var ready = CompletableDeferred<WebView>()
    private var idle: Job? = null
    private var pendingChooser: android.webkit.ValueCallback<Array<Uri>>? = null
    private var pendingPermission: PermissionRequest? = null
    private val grants = java.util.concurrent.ConcurrentHashMap<String, File>()
    private val grantNames = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile private var pendingGrant: String? = null
    private var suppressPicker = false
    private var synthetic = false
    private var releasing = false
    private var downloads = 0
    private var operations = 0
    private var visible = false
    private var lastAction = SystemClock.elapsedRealtime()
    var onRelease: (() -> Unit)? = null
    var onPicker: ((Array<String>) -> Unit)? = null
    var onViewChanged: ((WebView?) -> Unit)? = null
    private var rendererFailures = 0
    private var lastRendererFailure = 0L
    private var lowMemory = context.getSharedPreferences("standalone-performance", 0).getBoolean("low-memory", true)
    private val policyReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { if (intent?.action == LocalPerformance.POLICY_CHANGED) lowMemory = intent.getBooleanExtra("low-memory", true) }
    }
    init {
        androidx.core.content.ContextCompat.registerReceiver(context, policyReceiver, android.content.IntentFilter(LocalPerformance.POLICY_CHANGED), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        val tabs = runCatching { val a = JSONArray(preferences.getString("tabs", "[]")); (0 until a.length()).map { a.getJSONObject(it) }.map { Tab(it.getString("id"), checkedUrl(it.getString("url"), true), it.optString("title"), it.optBoolean("desktop"), it.optString("owner","")) }.take(32) }.getOrDefault(emptyList())
        val current = tabs.firstOrNull()
        val transfers = runCatching { val a = JSONArray(preferences.getString("transfers", "[]")); (0 until a.length()).map { a.getJSONObject(it) }.map { Transfer(it.getString("id"), if (it.getString("stage") in setOf("done", "failed")) it.getString("stage") else "interrupted", it.optLong("bytes"), it.optLong("total", -1), it.optString("file"), it.optString("error").ifEmpty { if (it.optString("stage") == "downloading") localized(R.string.local_browser_transfer_restored_error) else "" }, it.optString("owner","")) } }.getOrDefault(emptyList())
        mutable.value = State(tabs = tabs, active = current?.id.orEmpty(), url = current?.url.orEmpty(), title = current?.title.orEmpty(), transfers = transfers)
    }
    fun attach(host: Activity): WebView = ensureBrowser(host)

    private fun ensureBrowser(host: Activity? = null): WebView {
        activity = host; releasing = false; touch()
        view?.let {
            (it.context as? android.content.MutableContextWrapper)?.baseContext = host ?: context
            return it
        }
        val browser = WebView(android.content.MutableContextWrapper(host ?: context))
        if (host == null) {
            val metrics = context.resources.displayMetrics
            val width = metrics.widthPixels.coerceIn(360,1080)
            val height = metrics.heightPixels.coerceIn(480,1920)
            browser.measure(android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(height, android.view.View.MeasureSpec.EXACTLY))
            browser.layout(0,0,width,height)
        }
        view = browser
        browser.settings.apply { javaScriptEnabled = true; domStorageEnabled = true; allowFileAccess = false; allowContentAccess = false; mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW; setSupportMultipleWindows(false); builtInZoomControls = true; displayZoomControls = false; useWideViewPort = true; loadWithOverviewMode = true; safeBrowsingEnabled = true; mediaPlaybackRequiresUserGesture = true }
        if (mutable.value.tabs.any { it.id==mutable.value.active && it.desktop }) setDesktop(browser,true)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(browser, false)
        browser.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean = runCatching { checkedUrl(request.url.toString()); false }.getOrElse { mutable.value = mutable.value.copy(notice = localized(R.string.local_browser_notice_https_only)); true }
            override fun onPageStarted(v: WebView, url: String?, favicon: Bitmap?) {
                if (v !== view) return
                currentRequest = url
                navigation++
                workbench.resetAccess()
                clearConsole()
                pendingChooser?.onReceiveValue(null); pendingChooser = null
                pendingGrant?.let { grants.remove(it)?.delete() }; pendingGrant = null
                mutable.value = mutable.value.copy(url = url.orEmpty(), notice = "", progress = 0, approval = null, scriptAllowed = scriptAllowed(url.orEmpty()))
            }
            override fun onPageFinished(v: WebView, url: String?) {
                if (v !== view || url != v.url) return
                currentRequest = null
                val value = url.orEmpty(); updateTab(value, v.title.orEmpty().take(512)); history(value, v.title.orEmpty().take(512)); CookieManager.getInstance().flush()
                mutable.value = mutable.value.copy(progress = 100, scriptAllowed = scriptAllowed(value))
            }
            override fun onReceivedError(v: WebView, request: WebResourceRequest, error: WebResourceError) { if (v === view) {
                messages.value = (messages.value + "ERROR · " + error.description.toString().take(256)).takeLast(60)
                if (request.isForMainFrame) { currentRequest = null; mutable.value = mutable.value.copy(notice = error.description.toString(), progress = 100) }
            } }
            override fun onReceivedSslError(v: WebView, handler: android.webkit.SslErrorHandler, error: android.net.http.SslError) { handler.cancel(); mutable.value = mutable.value.copy(notice = localized(R.string.local_browser_notice_ssl)) }
            override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (v !== view) { parked.entries.removeAll { it.value.view === v }; v.destroy(); return true }
                (v.parent as? ViewGroup)?.removeView(v); v.destroy(); view = null; ready = CompletableDeferred(); onViewChanged?.invoke(null)
                currentRequest = null
                mutable.value = mutable.value.copy(notice = localized(R.string.local_browser_notice_renderer_gone))
                return true
            }

            override fun shouldInterceptRequest(v: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (request.url.scheme in listOf("file", "content")) return WebResourceResponse("text/plain", "UTF-8", java.io.ByteArrayInputStream(ByteArray(0)))
                return null
            }
        }
        browser.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                if (view === browser && (visible || preview?.url == mutable.value.url || scriptAllowed(mutable.value.url))) {
                    val line = "${message.messageLevel()} · ${message.lineNumber()}  ${message.message().take(640)}"
                    messages.value = (messages.value + line).takeLast(60)
                }
                return true
            }
            override fun onProgressChanged(v: WebView, progress: Int) { if (v !== view) return; mutable.value = mutable.value.copy(progress = progress) }
            override fun onReceivedTitle(v: WebView, title: String?) { if (v !== view) return; mutable.value = mutable.value.copy(title = title.orEmpty().take(512)) }
            override fun onShowFileChooser(v: WebView, callback: android.webkit.ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                pendingChooser?.onReceiveValue(null)
                pendingGrant?.let { grants.remove(it)?.delete(); grantNames.remove(it) }; pendingGrant = null
                mutable.value = mutable.value.copy(approval = null)
                pendingChooser = callback
                if (!suppressPicker) onPicker?.invoke(params.acceptTypes.filter { it.isNotBlank() }.toTypedArray().ifEmpty { arrayOf("*/*") })
                return true
            }
            override fun onPermissionRequest(request: PermissionRequest) {
                pendingPermission?.deny(); pendingPermission = request
                mutable.value = mutable.value.copy(permissionOrigin = request.origin.toString(), permissionResources = request.resources.toList())
            }
            override fun onPermissionRequestCanceled(request: PermissionRequest) { if (pendingPermission === request) { pendingPermission = null; mutable.value = mutable.value.copy(permissionOrigin = "", permissionResources = emptyList()) } }
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) { callback.invoke(origin, false, false); mutable.value = mutable.value.copy(notice = localized(R.string.local_browser_notice_geo_denied)) }
        }
        browser.setOnTouchListener { _, event -> if (!synthetic && event.actionMasked == MotionEvent.ACTION_DOWN) mutable.value = mutable.value.copy(manual = true); false }
        browser.setDownloadListener { url, _, _, _, _ ->
            val snapshot=mutable.value
            val owner=snapshot.tabs.firstOrNull { it.id==snapshot.active }?.owner.orEmpty()
            if (view===browser) scope.launch {
                runCatching {
                    val folder=if (owner.isNotBlank()) owner else
                        File(context.noBackupFilesDir,"standalone/browser-manual").apply { mkdirs() }.canonicalPath
                    download(url,folder)
                }.onFailure { mutable.value=mutable.value.copy(notice=it.message.orEmpty()) }
            }
        }
        ready.complete(browser)
        if (mutable.value.tabs.isEmpty()) {
            val tab = Tab(UUID.randomUUID().toString(), "about:blank", "")
            mutable.value = mutable.value.copy(tabs = listOf(tab), active = tab.id, url = tab.url)
        }
        currentRequest = mutable.value.url.ifEmpty { "about:blank" }
        browser.loadUrl(currentRequest!!)
        return browser
    }
    fun visibility(value: Boolean) {
        if (!value) debugging(false)
        visible = value
        touch()
    }
    private fun touch() {
        lastAction = SystemClock.elapsedRealtime()
        if (idle?.isActive == true) return
        idle = scope.launch {
            while (isActive) {
                delay(5000)
                if (visible || downloads > 0 || operations > 0 || pendingChooser != null || pendingPermission != null || mutable.value.approval != null) continue
                val elapsed = SystemClock.elapsedRealtime() - lastAction
                if (elapsed < IDLE_LIMIT) continue
                val heartbeat = withContext(Dispatchers.IO) {
                    runCatching { File(context.cacheDir, "active-chat-stamp").readText().toLong() }.getOrNull()
                }
                if (heartbeat != null && SystemClock.elapsedRealtime() - heartbeat in 0L..120000L) { touch(); continue }
                if (!visible && downloads == 0 && operations == 0 && SystemClock.elapsedRealtime() - lastAction >= IDLE_LIMIT) { release(); break }
            }
        }
    }
    fun manual(value: Boolean) { touch(); mutable.value = mutable.value.copy(manual = value) }
    fun allowScripts(value: Boolean) {
        val key = origin(mutable.value.url)
        if (key.isBlank() || key != origin(view?.url.orEmpty())) return
        if (key == preview?.url?.let(::origin)) previewAllowed = value
        else preferences.edit().putBoolean("js:$key", value).apply()
        if (!value) workbench.resetAccess()
        mutable.value = mutable.value.copy(scriptAllowed = value)
    }
    private fun scriptAllowed(url: String) = origin(url).let {
        if (it == preview?.url?.let(::origin)) previewAllowed else it.isNotBlank() && preferences.getBoolean("js:$it", false)
    }
    private fun origin(url: String) = BrowserWorkbench.site(url)
    fun navigate(value: String) {
        val url = checkedUrl(value, true)
        val target = view ?: return
        if (url == currentRequest || currentRequest == null && url == target.url) return
        currentRequest = url
        target.loadUrl(url)
    }
    fun goBack() { view?.let { if (it.canGoBack()) it.goBack() } }
    fun goForward() { view?.let { if (it.canGoForward()) it.goForward() } }
    private fun setDesktop(browser: WebView, enabled: Boolean) {
        val mobile = WebSettings.getDefaultUserAgent(context)
        browser.settings.userAgentString = if (enabled) mobile.replaceFirst(Regex("\\([^)]*\\)"), "(X11; Linux x86_64)").replace(" Mobile ", " ") else mobile
        browser.settings.useWideViewPort = true
        browser.settings.loadWithOverviewMode = true
    }
    // Do not reload or navigate when a tool runs. Mode changes require an explicit tap.
    fun requestDesktop(enabled: Boolean) {
        val browser=view ?: return
        val state=mutable.value
        if(state.progress in 1..99) return
        mutable.value=state.copy(tabs=state.tabs.map { if(it.id==state.active) it.copy(desktop=enabled) else it })
        setDesktop(browser,enabled)
        saveTabs()
    }
    fun reload(host: Activity) { if (view == null) attach(host) else view?.reload() }
    fun newTab(url: String = "about:blank", owner: String = ""): String {
        require(mutable.value.tabs.size < 32) { "Close a tab before opening another" }
        val id = UUID.randomUUID().toString(); val tab = Tab(id, checkedUrl(url, true), "", owner=owner)
        mutable.value = mutable.value.copy(tabs = mutable.value.tabs + tab)
        activate(tab)
        return id
    }
    fun select(id: String) { activate(mutable.value.tabs.first { it.id == id }) }
    fun closeTab(id: String) {
        val current = mutable.value
        val closed = current.tabs.firstOrNull { it.id == id } ?: return
        parked.remove(id)?.view?.destroy()
        val tabs = current.tabs.filterNot { it.id == id }.ifEmpty { listOf(Tab(UUID.randomUUID().toString(), "about:blank", "")) }
        mutable.value = current.copy(tabs = tabs)
        if (id == current.active) activate(tabs.first(), keep = false)
        if (closed.url == preview?.url && tabs.none { it.url == closed.url }) { preview?.close(); preview = null; previewAllowed = false }
        saveTabs()
    }
    private fun updateTab(url: String, title: String) { mutable.value = mutable.value.copy(tabs = mutable.value.tabs.map { if (it.id == mutable.value.active) it.copy(url = url, title = title) else it }, url = url, title = title); saveTabs() }
    private fun saveTabs() { preferences.edit().putString("tabs", JSONArray(mutable.value.tabs.filterNot { it.url == preview?.url }.sortedByDescending { it.id == mutable.value.active }.map { JSONObject().put("id", it.id).put("url", it.url).put("title", it.title).put("desktop",it.desktop).put("owner",it.owner) }).toString()).apply() }
    private fun history(url: String, title: String) {
        if (url == "about:blank" || url == preview?.url) return
        val owner=mutable.value.tabs.firstOrNull { it.id==mutable.value.active }?.owner.orEmpty()
        val old = JSONArray(preferences.getString("history", "[]")); val list = (0 until old.length()).map { old.getJSONObject(it) }.filterNot { it.optString("url") == url && it.optString("owner")==owner }.takeLast(127)
        preferences.edit().putString("history", JSONArray(list + JSONObject().put("url", url).put("title", title).put("owner",owner).put("time", System.currentTimeMillis())).toString()).apply()
    }
    fun history(): JSONArray = JSONArray(preferences.getString("history", "[]"))
    fun clearHistory() { preferences.edit().remove("history").apply() }
    fun clearSiteData() {
        workbench.resetAccess()
        clearConsole()
        previewAllowed = false
        val edit = preferences.edit()
        preferences.all.keys.filter { it.startsWith("js:") }.forEach { edit.remove(it) }
        edit.apply()
        mutable.value = mutable.value.copy(scriptAllowed = false)
        CookieManager.getInstance().removeAllCookies(null); CookieManager.getInstance().flush(); WebStorage.getInstance().deleteAllData(); mutable.value = mutable.value.copy(notice = localized(R.string.local_browser_notice_cookies_cleared)) }
    fun permission(granted: Boolean) {
        val request = pendingPermission; pendingPermission = null
        if (granted && request != null && origin(request.origin.toString()) == origin(mutable.value.url)) request.grant(request.resources) else request?.deny()
        mutable.value = mutable.value.copy(permissionOrigin = "", permissionResources = emptyList())
    }
    private suspend fun evaluate(script: String): String = withTimeout(12000) { suspendCancellableCoroutine { continuation ->
        val browser = view ?: error("Browser is not open")
        browser.evaluateJavascript(script) { value -> if (continuation.isActive) continuation.resume(value.orEmpty()) }
    } }
    private suspend fun click(selector: String) {
        val js = """(()=>{const e=document.querySelector(${JSONObject.quote(selector)});if(!e)throw Error('Element not found');e.scrollIntoView({block:'center'});const r=e.getBoundingClientRect();if(r.width<=0||r.height<=0)throw Error('Element not visible');return JSON.stringify({x:r.x+r.width/2,y:r.y+r.height/2,w:innerWidth});})()"""
        val encoded = org.json.JSONTokener(evaluate(js)).nextValue() as? String ?: error("Element not found or off the page")
        val rect = JSONObject(encoded); val v = view!!; val ratio = v.width / rect.getDouble("w")
        val x = (rect.getDouble("x") * ratio).toFloat(); val y = (rect.getDouble("y") * ratio).toFloat()
        require(x >= 0 && x < v.width && y >= 0 && y < v.height) { "Element outside the visible area" }
        synthetic = true
        try {
            val time = SystemClock.uptimeMillis()
            for ((action, offset) in listOf(MotionEvent.ACTION_DOWN to 0L, MotionEvent.ACTION_UP to 30L)) {
                val event = MotionEvent.obtain(time, time + offset, action, x, y, 0)
                try { v.dispatchTouchEvent(event) } finally { event.recycle() }
            }
        } finally { synthetic = false }
    }
    suspend fun execute(method: String, args: JSONObject): JSONObject {
        operations++
        try {
        touch()
        if (method == "local_preview") { openPreview(args); return JSONObject().put("ok", true) }
        val owner=args.getString("project_directory")
        require(owner.startsWith("/"))
        val snapshot=mutable.value
        val own=snapshot.tabs.filter { it.owner == owner }
        val active=own.firstOrNull { it.id==snapshot.active }
        if (method == "browser_status" || method == "browser_tabs") return status(owner)
        if (method == "browser_history") {
            val items=history()
            return JSONObject().put("history",JSONArray((0 until items.length()).map { items.getJSONObject(it) }
                .filter { it.optString("owner")==owner }.map { it.apply { remove("owner") } }))
        }
        check(!snapshot.manual) { "Manual control is active. Return control to the AI in the browser." }
        if (method == "browser_close") {
            check(downloads==0) { "Wait for transfers before closing the browser" }
            if (own.size==snapshot.tabs.size) release()
            else own.sortedBy { it.id==snapshot.active }.forEach { closeTab(it.id) }
            return JSONObject().put("closed",true).put("released",own.size==snapshot.tabs.size)
        }
        if (method!="browser_open" && method!="browser_tab") {
            check(active!=null) { "Open a page or select a tab in this conversation." }
            if (view == null) ensureBrowser(activity)
        }
        when (method) {
            "browser_open" -> {
                val url=checkedUrl(args.getString("url"))
                val existing=own.firstOrNull { it.url==url }
                when {
                    args.optBoolean("new_tab") -> newTab(url,owner)
                    existing!=null -> activate(existing)
                    active==null -> newTab(url,owner)
                    else -> { if (view==null) ensureBrowser(activity); navigate(url) }
                }
            }
            "browser_tab" -> when (args.getString("action")) {
                "select","close" -> {
                    val tab=own.firstOrNull { it.id==args.optString("id") } ?: error("Aba fora desta conversa")
                    if (args.getString("action")=="select") select(tab.id) else closeTab(tab.id)
                }
                "new" -> newTab(args.optString("url","about:blank"),owner)
                else -> error("Invalid tab action")
            }
            "browser_inspect" -> {
                val selector = JSONObject.quote(args.optString("selector", "body"))
                val offset = args.optInt("text_offset", 0).coerceIn(0, 10000000)
                val elementOffset = args.optInt("element_offset", 0).coerceIn(0, 100000)
                val raw = evaluate("""(()=>{const root=document.querySelector($selector);if(!root)throw Error('Element not found');const text=root.innerText||'';const elements=root.querySelectorAll('a,button,input,textarea,select,[role=button]');return JSON.stringify({url:location.href,title:document.title,text:text.slice($offset,$offset+24000),text_offset:$offset,total_text_length:text.length,next_text_offset:$offset+24000<text.length?$offset+24000:null,total_elements:elements.length,element_offset:$elementOffset,elements:Array.prototype.slice.call(elements,$elementOffset,$elementOffset+120).map((e,i)=>({index:i+$elementOffset,tag:e.tagName,text:(e.innerText||e.getAttribute('aria-label')||'').slice(0,160),id:e.id,name:e.getAttribute('name'),type:e.getAttribute('type'),href:e.href||null,selector:e.id?'#'+CSS.escape(e.id):'body '+Array.from((function*(n){while(n&&n!==document.body){yield n;n=n.parentElement}})(e)).reverse().map(n=>n.tagName.toLowerCase()+':nth-of-type('+(Array.from(n.parentElement.children).filter(c=>c.tagName===n.tagName).indexOf(n)+1)+')').join(' > ')}))});})()""")
                val text = org.json.JSONTokener(raw).nextValue() as? String ?: error("The page has not exposed the DOM yet")
                return JSONObject(text)
            }
            "browser_click" -> click(args.getString("selector"))
            "browser_fill" -> { val raw = evaluate("""(()=>{const e=document.querySelector(${JSONObject.quote(args.getString("selector"))});if(!e)return 'Element not found';if(e.type==='file')return 'Use browser_upload';if(e.disabled||e.readOnly||(!['INPUT','TEXTAREA','SELECT'].includes(e.tagName)&&!e.isContentEditable))return 'Element not editable';const value=${JSONObject.quote(args.getString("text"))};const p=e.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:e.tagName==='SELECT'?HTMLSelectElement.prototype:HTMLInputElement.prototype;const setter=Object.getOwnPropertyDescriptor(p,'value')?.set;if(e.isContentEditable)e.textContent=value;else if(setter)setter.call(e,value);else return 'Element not editable';e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));return 'filled';})()"""); check(org.json.JSONTokener(raw).nextValue() == "filled") { "Element not found or invalid; use browser_upload for files" }; return JSONObject().put("result", "filled") }
            "browser_scroll" -> { val x = args.optInt("x", 0).coerceIn(-20000, 20000); val y = args.optInt("y", 600).coerceIn(-20000, 20000); evaluate("window.scrollBy($x,$y); 'scrolled'") }
            "browser_javascript" -> return JSONObject().put("result", inspect(origin(mutable.value.url), "js", args.getString("script"), true))
            "browser_devtools" -> {
                val panel = args.getString("panel")
                if (panel == "console") {
                    val site = origin(mutable.value.url)
                    check(site.isNotEmpty() && site == origin(view?.url.orEmpty()) && scriptAllowed(mutable.value.url)) { "Authorize AI JavaScript for this site in DevTools." }
                    return JSONObject().put("result", JSONArray(messages.value.takeLast(30)))
                }
                require(panel in setOf("page", "dom", "network", "issues"))
                return JSONObject().put("result", inspect(origin(mutable.value.url), panel, args.optString("selector"), true))
            }
            "browser_extension" -> {
                val site = origin(mutable.value.url)
                check(scriptAllowed(mutable.value.url))
                val scripts = workbench.scripts(site).filter { workbench.allowed(it.id) }
                when (args.getString("action")) {
                    "list" -> return JSONObject().put("scripts", JSONArray(scripts.map { JSONObject().put("id", it.id).put("name", it.name) }))
                    "run" -> {
                        val script = scripts.first { it.id == args.getString("id") }
                        return JSONObject().put("result", inspect(site, "js", script.source, true))
                    }
                    else -> error("Use list ou run")
                }
            }
            "browser_screenshot" -> {
                val v = view!!; require(v.width > 0 && v.height > 0)
                val scale = if (lowMemory) minOf(1f, 540f / v.width, 900f / v.height)
                    else minOf(1f, 768f / v.width, 1200f / v.height)
                val bitmap = Bitmap.createBitmap((v.width * scale).toInt().coerceAtLeast(1), (v.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                try {
                    val canvas = android.graphics.Canvas(bitmap); canvas.scale(scale, scale); v.draw(canvas)
                    val file = File(context.cacheDir, "agent-browser-screen-${UUID.randomUUID()}.png")
                    withContext(Dispatchers.IO) { file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) { "Couldn't encode the screenshot" } } }
                    return JSONObject().put("screenshotPath", file.path)
                } finally { bitmap.recycle() }
            }
            "browser_upload" -> {
                val root = File(args.getString("project_directory"))
                val source = ChatTransfer.source(root, args.getString("path"))
                require(source.length() <= (1024L * 1024 * 1024)) { "The file must be at most 1 GiB" }
                pendingChooser?.onReceiveValue(null); pendingChooser = null
                suppressPicker = true
                try {
                    click(args.optString("selector", "input[type=file]"))
                    withTimeout(8000) { while (pendingChooser == null) delay(16) }
                } finally { suppressPicker = false }
                check(pendingChooser != null) { "The site did not open a file picker; inspect the page and try again" }
                prepareUpload(source.name, source.length()) { ChatTransfer.source(root,source.path).inputStream() }
            }
            "browser_download" -> return download(args.getString("url"), args.getString("project_directory"))
            else -> error("Ferramenta de navegador desconhecida")
        }
        return status(owner)
        } finally { operations--; touch() }
    }
    private fun status(owner:String):JSONObject {
        val s=mutable.value
        val tabs=s.tabs.filter { it.owner==owner }
        val active=tabs.any { it.id==s.active }
        return JSONObject().put("javascript_allowed",active && s.scriptAllowed)
            .put("attached", active && visible && view!=null)
            .put("url",if(active) s.url else "").put("title",if(active) s.title else "")
            .put("active_tab",if(active) s.active else "").put("manual_control",s.manual)
            .put("loading_progress",if(active) s.progress else 0).put("pid",android.os.Process.myPid())
            .put("tabs",JSONArray(tabs.map { JSONObject().put("id",it.id).put("url",it.url).put("title",it.title) }))
            .put("upload_authorization_pending",active && s.approval!=null)
            .put("transfers",JSONArray(s.transfers.filter { it.owner==owner }.map {
                JSONObject().put("id",it.id).put("stage",it.stage).put("bytes",it.bytes).put("total",it.total).put("file",it.file).put("error",it.error)
            }))
    }
    suspend fun manualUpload(uri: Uri?) {
        if (uri == null) { pendingChooser?.onReceiveValue(null); pendingChooser = null; return }
        var name = "document"; var size = -1L
        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst()) { name = it.getString(0); size = it.getLong(1) } }
        prepareUpload(name, size) { context.contentResolver.openInputStream(uri) ?: error("Couldn't open the document") }
    }
    private suspend fun prepareUpload(name: String, size: Long, input: () -> java.io.InputStream) {
        val originalOrigin = origin(mutable.value.url)
        val chooser = pendingChooser
        pendingGrant?.let { grants.remove(it)?.delete() }; pendingGrant = null
        require(size <= (1024L * 1024 * 1024))
        val id = UUID.randomUUID().toString(); val file = File(context.cacheDir, "browser-upload-$id.bin")
        val hash = withContext(Dispatchers.IO) {
            val digest = java.security.MessageDigest.getInstance("SHA-256"); var count = 0L
            try {
                input().use { source -> file.outputStream().use { output -> val bytes = ByteArray(65536); while (true) { ensureActive(); val n = source.read(bytes); if (n < 0) break; count += n; require(count <= (1024L * 1024 * 1024) && file.usableSpace > 32L * 1024 * 1024); digest.update(bytes, 0, n); output.write(bytes, 0, n) } } }
            } catch (e: Exception) { file.delete(); throw e }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
        if (pendingChooser !== chooser || chooser == null || originalOrigin != origin(mutable.value.url)) { file.delete(); error("The page changed before authorization; no file was sent") }
        grants[id] = file; grantNames[id] = name; pendingGrant = id
        mutable.value = mutable.value.copy(approval = Approval(id, name, file.length(), originalOrigin, hash))
    }
    fun uploadFile(id: String): File { check(id != pendingGrant) { "The user has not authorized this upload yet" }; return grants[id]?.takeIf { it.isFile } ?: throw java.io.FileNotFoundException("File authorization expired") }
    fun uploadName(id: String): String { uploadFile(id); return grantNames[id].orEmpty().ifBlank { "document" } }
    fun uploadMime(id: String): String = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(uploadName(id).substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
    fun approveUpload(allow: Boolean) {
        val approval = mutable.value.approval ?: return
        val allowed = allow && approval.origin == origin(mutable.value.url)
        pendingGrant = null
        pendingChooser?.onReceiveValue(if (allowed) arrayOf(Uri.parse("content://${context.packageName}.agent.files/${approval.id}")) else null)
        pendingChooser = null; pendingGrant = null
        if (!allowed) grants.remove(approval.id)?.delete()
        mutable.value = mutable.value.copy(approval = null, notice = if (allowed) "Arquivo autorizado para este site" else "Envio recusado")
    }
    private suspend fun download(value: String, directory: String): JSONObject {
        check(downloads < 3) { "There are already 3 downloads running; wait for a transfer to finish" }
        val url = checkedUrl(value)
        // Authorization is performed by the main process. SharedPreferences can be stale in :browser.
        val project = ChatTransfer.directory(File(directory), ".")
        val id = UUID.randomUUID().toString(); val cookie = CookieManager.getInstance().getCookie(url).orEmpty(); val ua = view?.settings?.userAgentString.orEmpty()
        val targetDirectory = File(project, "downloads").apply { mkdirs() }.canonicalFile
        require(targetDirectory == File(project,"downloads") && targetDirectory.isDirectory)
        val name = Uri.parse(url).lastPathSegment?.takeIf { it.matches(Regex("[A-Za-z0-9_.-]{1,120}")) } ?: "download.bin"
        val file = File(targetDirectory, "${id.take(8)}-$name"); val temp = File(targetDirectory, ".${id}.partial")
        mutable.value = mutable.value.copy(transfers = (mutable.value.transfers + Transfer(id, "downloading", file = temp.path,owner=project.path)).takeLast(32)); saveTransfers(); downloads++
        scope.launch(Dispatchers.IO) {
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).connectTimeout(20, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS).build()
            try {
                var target = url
                var response: Response? = null
                for (redirect in 0..8) {
                    val request = Request.Builder().url(target).header("User-Agent", ua.ifBlank { "Mozilla/5.0" }).apply { if (cookie.isNotEmpty() && origin(target) == origin(url)) header("Cookie", cookie) }.build()
                    val candidate = client.newCall(request).execute()
                    if (candidate.code !in listOf(301, 302, 303, 307, 308)) { response = candidate; break }
                    val location = candidate.header("Location"); candidate.close()
                    check(location != null && redirect < 8) { "Invalid or excessive redirect" }
                    target = checkedUrl(java.net.URI(target).resolve(location).toString())
                }
                checkNotNull(response).use { response ->
                    check(response.isSuccessful) { "HTTP ${response.code}" }
                    val total = response.body.contentLength(); var bytes = 0L; var last = 0L
                    response.body.byteStream().use { input -> temp.outputStream().use { output -> val buffer = ByteArray(65536); while (true) { ensureActive(); val n = input.read(buffer); if (n < 0) break; require(temp.usableSpace > 32L * 1024 * 1024); output.write(buffer, 0, n); bytes += n; if (SystemClock.elapsedRealtime() - last > 300) { last = SystemClock.elapsedRealtime(); withContext(Dispatchers.Main) { transfer(Transfer(id, "downloading", bytes, total)) } } } } }
                    check(!file.exists() && temp.renameTo(file)); withContext(Dispatchers.Main) { transfer(Transfer(id, "done", bytes, bytes, file.path)) }
                }
            } catch (e: Exception) { temp.delete(); withContext(Dispatchers.Main + NonCancellable) { transfer(Transfer(id, "failed", error = e.message.orEmpty())) } }
            finally { client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown(); withContext(Dispatchers.Main + NonCancellable) { downloads--; if (activity == null && downloads == 0) touch() } }
        }
        return JSONObject().put("transfer_id", id).put("destination", file.path)
    }
    private fun transfer(value: Transfer) {
        mutable.value = mutable.value.copy(transfers = mutable.value.transfers.map { if (it.id == value.id) value.copy(owner=it.owner) else it })
        if (value.stage != "downloading") saveTransfers()
    }
    private fun saveTransfers() { preferences.edit().putString("transfers", JSONArray(mutable.value.transfers.map { JSONObject().put("id", it.id).put("stage", it.stage).put("bytes", it.bytes).put("total", it.total).put("file", it.file).put("error", it.error).put("owner",it.owner) }).toString()).apply() }
    fun detach(owner: Activity) {
        if (activity !== owner) return
        debugging(false)
        activity = null
        onPicker = null
        onViewChanged = null
        visible = false
        view?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            (it.context as? android.content.MutableContextWrapper)?.baseContext = context
        }
        if (!releasing) touch()
    }
    private fun release() {
        if (releasing) return; releasing = true
        saveTabs(); if (view != null) CookieManager.getInstance().flush()
        activity?.finish(); activity = null
        Handler(Looper.getMainLooper()).postDelayed({ if (releasing) onRelease?.invoke() }, 150)
    }
    fun destroy() { preview?.close(); parked.values.forEach { it.view.destroy() }; parked.clear(); debugging(false); clearConsole(); runCatching { context.unregisterReceiver(policyReceiver) }; idle?.cancel(); pendingPermission?.deny(); pendingPermission = null; pendingChooser?.onReceiveValue(null); pendingChooser = null; view?.let { (it.parent as? ViewGroup)?.removeView(it); it.destroy() }; view = null; grants.values.forEach { it.delete() }; grants.clear(); grantNames.clear(); scope.cancel() }
    companion object Key : DependencyKey<LocalBrowserRuntime> {
        const val IDLE_LIMIT = 30L * 60 * 1000
        override val liveValue get() = LocalBrowserRuntime(dependency(AppContext))
        override val testValue get(): LocalBrowserRuntime = error("WebView runtime is disabled under JVM tests")
        fun checkedUrl(value: String, blank: Boolean = false): String {
            if (blank && value == "about:blank") return value
            require(value.length <= 8192)
            val uri = java.net.URI(value); val host = uri.host.orEmpty().lowercase()
            require(uri.userInfo == null && host.isNotBlank() && (uri.scheme == "https" || (uri.scheme == "http" && host in listOf("localhost", "127.0.0.1", "::1", "[::1]")))) { "Use a valid HTTPS URL" }
            return value
        }
    }
}

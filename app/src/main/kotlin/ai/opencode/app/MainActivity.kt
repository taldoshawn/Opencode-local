package ai.opencode.app

import ai.opencode.app.local.LocalAccessSettings
import ai.opencode.app.local.LocalDeviceBridge
import ai.opencode.app.local.LocalEngineClient
import ai.opencode.app.local.LocalNetworkSettings
import ai.opencode.app.local.LocalWarpManager
import ai.opencode.app.local.isManagedLocalEngine
import ai.opencode.feature.system.LeftToRight
import ai.opencode.feature.system.NotificationDestination
import ai.opencode.feature.system.SystemAction
import ai.opencode.feature.system.share.ShareConversation
import ai.opencode.server.LocalNetworkPermission
import ai.opencode.server.OpenCodePairingLink
import ai.opencode.server.TranscriptCachePersistence
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.diagnostics.PerfFrameSampler
import ai.opencode.core.diagnostics.PerfTimeline
import ai.opencode.core.sharing.shared
import ai.opencode.core.ui.ThemeSharedKeys
import ai.opencode.feature.composer.DictationPermissionClient
import ai.opencode.feature.system.notifications.NotificationPermission
import ai.opencode.feature.system.notifications.NotificationPermissionClient
import ai.opencode.feature.voice.VoiceMicrophonePermission
import android.Manifest
import android.app.AlertDialog
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.CompletableDeferred
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import ai.opencode.devtools.DevTools
import ai.opencode.devtools.DevToolsOverlay
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import ai.opencode.feature.drawer.HomeFeature
import ai.opencode.feature.system.SessionWindowTarget
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The app's window. Its [Store] lives in a retained [RootStore] so configuration changes keep state
 * and in-flight effects. [route] turns intents into [AppFeature.Action]s.
 */
class MainActivity : ComponentActivity() {
    private val root: RootStore by viewModels()
    private val store get() = root.store
    private var pendingStartupAccessPrompt = false

    /** The microphone prompt in flight (one at a time; a second ask joins it). */
    private var microphoneRequest: CompletableDeferred<Boolean>? = null
    private val microphoneLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        microphoneRequest?.complete(granted)
        microphoneRequest = null
    }
    private var localNetworkRequest: CompletableDeferred<Boolean>? = null
    private val localNetworkLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        localNetworkRequest?.complete(granted)
        localNetworkRequest = null
    }
    private var removeRequesters: List<() -> Unit> = emptyList()

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        applyOverrideConfiguration(LeftToRight.configuration())
    }

    private class TouchModeExit(val at: Long, val hadFocus: Boolean)
    private val typedNavigationKeys = setOf(KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)
    private var touchModeLeft: TouchModeExit? = null

    /**
     * A typed key with nothing focused would give key focus to the first control (Home's ☰), so the
     * key that leaves touch mode takes that focus back. Space and Return are consumed on press to
     * leave touch mode, so for those the release does.
     */
    private fun dropsTypedFocus(event: KeyEvent): Boolean {
        val exit = touchModeLeft ?: return false
        val consumedPress = event.action == KeyEvent.ACTION_UP && event.keyCode in typedNavigationKeys
        if (event.action != KeyEvent.ACTION_DOWN && !consumedPress) return false
        touchModeLeft = null
        val focused = currentFocus
        if (event.downTime > exit.at || exit.hadFocus || focused == null) return false
        val content = findViewById<ViewGroup>(android.R.id.content)
        val focusability = content.descendantFocusability
        content.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        focused.clearFocus()
        content.descendantFocusability = focusability
        return true
    }

    private var engineReceiverRegistered = false
    private val engineRecoveredReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) && intent?.action == ai.opencode.app.local.LocalEngineService.RECOVERED && store.state.savedServer.value?.isManagedLocalEngine() == true) {
                store.send(AppFeature.Action.ForegroundChanged(true))
            }
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        // A process started for a backup or restore runs a plain Application, so nothing is installed.
        if (application !is OpenCodeApplication) {
            super.onCreate(savedInstanceState)
            Process.killProcess(Process.myPid())
            return
        }
        // Debug lab hooks run before anything reads the store.
        if (savedInstanceState == null) {
            LabLaunch.apply(intent)
            pendingStartupAccessPrompt = true
        }
        // The transcript cache decodes off the main thread; the store's first read takes it.
        dependency(TranscriptCachePersistence).prefetch()
        // The window's store: the first window's, or a further window's on its own session.
        root.resolve(this, RootStore.target(intent, savedInstanceState))
        val splash = installSplashScreen()
        val intro = savedInstanceState == null && !LaunchBloomController.hasCompletedColdLaunch &&
            intent.action == Intent.ACTION_MAIN && !ai.opencode.core.dependencies.DependencyValues.isProcessTesting
        LaunchBloomController.start()
        splash.setKeepOnScreenCondition { LaunchBloomController.keepsCover(store.state.isColdLaunchContentReady) }
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (!ai.opencode.core.dependencies.DependencyValues.isProcessTesting && dependency(LocalEngineClient).available) {
            androidx.core.content.ContextCompat.registerReceiver(this, engineRecoveredReceiver, android.content.IntentFilter(ai.opencode.app.local.LocalEngineService.RECOVERED), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            engineReceiverRegistered = true
            androidx.core.content.ContextCompat.startForegroundService(this, Intent(this, ai.opencode.app.local.LocalEngineService::class.java))
        }
        lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> store.send(AppFeature.Action.ForegroundChanged(true))
                    // Take what the share sheet left.
                    Lifecycle.Event.ON_RESUME -> {
                        SceneWindows.resumed(root)
                        store.send(AppFeature.Action.PendingSharesRequested)
                        registerPermissionRequesters()
                        if (introView == null) refreshLocalAccess()
                    }
                    Lifecycle.Event.ON_PAUSE -> {
                        removeRequesters.forEach { it() }
                        removeRequesters = emptyList()
                    }
                    Lifecycle.Event.ON_STOP -> if (!isChangingConfigurations) store.send(AppFeature.Action.ForegroundChanged(false))
                    else -> Unit
                }
            },
        )
        // Developer tools (summon gesture, Tuning Panel, perf HUD): inert outside debug builds unless Developer Mode is on.
        if (savedInstanceState == null) {
            DevTools.handleLaunchIntent(intent)
            PerfTimeline.appLaunched()
            PerfFrameSampler.startIfRequested()
        }
        keepCallOnBack()
        setContent { DevToolsOverlay { AppView(store) } }
        if (intro) playIntro()
        window.decorView.viewTreeObserver.addOnTouchModeChangeListener { inTouchMode ->
            touchModeLeft = if (inTouchMode) null else TouchModeExit(SystemClock.uptimeMillis(), currentFocus != null)
        }
        val callback = window.callback
        window.callback = object : Window.Callback by callback {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean = dropsTypedFocus(event) || callback.dispatchKeyEvent(event)
        }
        if (root.follows) followShownSession()
        followAppearanceNightMode()
        // A recreated activity already handled its launch intent.
        if (savedInstanceState == null) handle(intent)
    }

    private var introView: android.widget.VideoView? = null
    private fun playIntro() {
        val view = android.widget.VideoView(this)
        introView = view
        val frame = android.widget.FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            isClickable = true
            addView(view, android.widget.FrameLayout.LayoutParams(-1,-1,android.view.Gravity.CENTER))
        }
        addContentView(frame,android.view.ViewGroup.LayoutParams(-1,-1))
        fun finishIntro() {
            if (introView !== view) return
            introView = null
            view.stopPlayback()
            (frame.parent as? android.view.ViewGroup)?.removeView(frame)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) refreshLocalAccess()
        }
        view.setOnCompletionListener { finishIntro() }
        view.setOnErrorListener { _,_,_ -> finishIntro(); true }
        frame.postDelayed({ finishIntro() }, 5200)
        view.setVideoURI(android.net.Uri.parse("android.resource://$packageName/${R.raw.oc_intro}"))
        view.start()
    }
    private var rootRefresh: kotlinx.coroutines.Job? = null
    private var accessDialog: AlertDialog? = null
    private var warpDialog: AlertDialog? = null
    private var connectingWarp = false
    private var lastRootEnabled = false

    private fun refreshLocalAccess() {
        if (ai.opencode.core.dependencies.DependencyValues.isProcessTesting || !dependency(LocalEngineClient).available || rootRefresh?.isActive == true) return
        rootRefresh = lifecycleScope.launch {
            val bridge = dependency(LocalDeviceBridge)
            bridge.refreshRoot()
            val allowed = bridge.allowRoot
            if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
            val notify = pendingStartupAccessPrompt || (lastRootEnabled && !allowed)
            lastRootEnabled = allowed
            pendingStartupAccessPrompt = false
            if (allowed && accessDialog?.isShowing == true) accessDialog?.dismiss()
            if (notify && accessDialog?.isShowing != true) {
                val files = LocalAccessSettings.needsAllFilesPrompt(this@MainActivity)
                if (files) {
                    showStartupAccessPrompt(files,false)
                    return@launch
                }
            }
            offerWarp()
        }
    }

    private fun showStartupAccessPrompt(files: Boolean, rootOff: Boolean) {
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        val legacy = android.os.Build.VERSION.SDK_INT < 30
        val filesText = if (legacy) R.string.startup_storage_message else R.string.startup_all_files_message
        val filesTitle = if (legacy) R.string.startup_storage_title else R.string.startup_all_files_title
        val filesOpen = if (legacy) R.string.startup_storage_open else R.string.startup_all_files_open
        val message = buildList {
            if (rootOff) add(getString(R.string.startup_root_message))
            if (files) add(getString(filesText))
        }.joinToString("\n\n")
        var navigating = false
        dialog.setTitle(if (rootOff) R.string.startup_root_title else filesTitle)
            .setMessage(message)
            .setNegativeButton(R.string.startup_later,null)
        if (rootOff) {
            dialog.setPositiveButton(R.string.startup_root_open) { _, _ ->
                navigating = true
                LocalAccessSettings.openRootAccess(this)
            }
            if (files) dialog.setNeutralButton(filesOpen) { _, _ ->
                navigating = true
                LocalAccessSettings.openAllFilesSettings(this)
            }
        } else dialog.setPositiveButton(filesOpen) { _, _ ->
            navigating = true
            LocalAccessSettings.openAllFilesSettings(this)
        }
        accessDialog = dialog.setOnDismissListener {
            accessDialog = null
            if (!navigating) offerWarp()
        }.show()
    }

    private fun offerWarp() {
        if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            connectingWarp || accessDialog?.isShowing == true || warpDialog?.isShowing == true ||
            !LocalNetworkSettings.warpSetupPending()) return
        if (LocalNetworkSettings.warpTermsAccepted()) {
            connectDefaultWarp()
            return
        }
        warpDialog = AlertDialog.Builder(this,android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(R.string.local_warp_terms_title)
            .setMessage(R.string.local_warp_terms_note)
            .setPositiveButton(R.string.local_warp_terms_accept) { _, _ ->
                LocalNetworkSettings.acceptWarpTerms()
                connectDefaultWarp()
            }
            .setNeutralButton(R.string.local_warp_terms_link) { _, _ ->
                runCatching { startActivity(Intent(Intent.ACTION_VIEW,android.net.Uri.parse("https://www.cloudflare.com/application/terms/"))) }
            }
            .setNegativeButton(R.string.local_settings_cancel) { _, _ -> LocalNetworkSettings.setWarpEnabled(false) }
            .setOnCancelListener { LocalNetworkSettings.setWarpEnabled(false) }
            .show()
    }

    private fun connectDefaultWarp() {
        connectingWarp = true
        lifecycleScope.launch {
            try {
                dependency(LocalWarpManager).enable()
                val client = dependency(LocalEngineClient)
                val server = client.restartNetwork()
                store.send(AppFeature.Action.LocalEngineReady(server?.let { Result.success(it) } ?: runCatching { client.start() }))
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                android.widget.Toast.makeText(this@MainActivity,R.string.warp_startup_error,android.widget.Toast.LENGTH_LONG).show()
            } finally {
                connectingWarp = false
            }
        }
    }

    /**
     * Back with a call live puts the window behind the others instead of closing it, so the call is
     * still there on coming back. Added before the content, so it runs first.
     */
    private fun keepCallOnBack() {
        val callback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                moveTaskToBack(true)
            }
        }
        onBackPressedDispatcher.addCallback(this, callback)
        lifecycleScope.launch {
            store.states.map { it.hasLiveCall }.distinctUntilChanged().collect { callback.isEnabled = it }
        }
    }

    /**
     * Calls and dictation ask for the microphone as they start; a call's first ask also asks for
     * notifications, for its ongoing notification.
     */
    private fun registerPermissionRequesters() {
        removeRequesters.forEach { it() }
        removeRequesters = listOf(
            dependency(VoiceMicrophonePermission).register {
                val granted = requestMicrophone()
                val notifications = dependency(NotificationPermissionClient)
                if (granted && notifications.status() == NotificationPermission.NotDetermined) notifications.request()
                granted
            },
            dependency(DictationPermissionClient).register { requestMicrophone() },
            dependency(LocalNetworkPermission).register { requestLocalNetwork() },
        )
    }

    private suspend fun requestLocalNetwork(): Boolean {
        val pending = localNetworkRequest ?: CompletableDeferred<Boolean>().also {
            localNetworkRequest = it
            localNetworkLauncher.launch(LocalNetworkPermission.PERMISSION)
        }
        return pending.await()
    }

    private suspend fun requestMicrophone(): Boolean {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return true
        val pending = microphoneRequest ?: CompletableDeferred<Boolean>().also {
            microphoneRequest = it
            microphoneLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        return pending.await()
    }

    /** The splash's day/night colour follows the app's night mode, so that mirrors Appearance. */
    private fun followAppearanceNightMode() {
        if (android.os.Build.VERSION.SDK_INT < 31) return
        val uiModeManager = getSystemService(UiModeManager::class.java)
        lifecycleScope.launch {
            shared(ThemeSharedKeys.appearanceColorScheme).flow.collect { scheme ->
                val mode = when (scheme.isDark) {
                    true -> UiModeManager.MODE_NIGHT_YES
                    false -> UiModeManager.MODE_NIGHT_NO
                    null -> UiModeManager.MODE_NIGHT_AUTO
                }
                uiModeManager.setApplicationNightMode(mode)
            }
        }
    }

    /** On a tablet the window's restorable value follows the session it shows. */
    private fun followShownSession() {
        lifecycleScope.launch {
            store.states.collect { state ->
                val pending = root.pendingTarget ?: return@collect
                val home = state.home ?: return@collect
                if (root.shown?.sessionID == pending.sessionID) {
                    root.pendingTarget = null
                    return@collect
                }
                if (!home.snapshotLoaded || home.server.persistenceID != pending.serverID) return@collect
                root.pendingTarget = null
                store.send(AppFeature.Action.Home(HomeFeature.Action.SessionTapped(pending.sessionID)))
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!root.follows) return
        val shown = root.shown ?: root.pendingTarget ?: return
        outState.putString(SessionWindowTarget.EXTRA_SERVER_ID, shown.serverID)
        outState.putString(SessionWindowTarget.EXTRA_SESSION_ID, shown.sessionID)
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (isTopResumedActivity) SceneWindows.resumed(root)
    }

    override fun onDestroy() {
        if (engineReceiverRegistered) unregisterReceiver(engineRecoveredReceiver)
        if (isFinishing) root.activityFinished()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // A window asked again for its own session shows it.
        if (intent.action == SessionWindowTarget.ACTION && root.follows) {
            val next = RootStore.target(intent, null) ?: return
            if (next != root.shown) store.send(AppFeature.Action.Home(HomeFeature.Action.SessionTapped(next.sessionID)))
            return
        }
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        val action = route(intent) ?: return
        LaunchBloomController.completeColdLaunch()
        if (action is AppFeature.Action.NotificationOpened) {
            // The window showing that session, else the one in use on its server, else the one
            // doing the app-wide work.
            val window = SceneWindows.window(action.destination, receiving = root)
            if (window !== root) SceneWindows.bringToFront(window, this)
            window.store.send(action)
            return
        }
        store.send(action)
    }

    companion object {
        /** A notification tap, an `opencode://` system action link, or a pairing link. */
        fun route(intent: Intent?): AppFeature.Action? {
            intent ?: return null
            if (intent.action == NotificationDestination.ACTION_OPEN) {
                val server = intent.getStringExtra(NotificationDestination.EXTRA_SERVER) ?: return null
                val session = intent.getStringExtra(NotificationDestination.EXTRA_SESSION) ?: return null
                return AppFeature.Action.NotificationOpened(NotificationDestination(server, session))
            }
            if (intent.action != Intent.ACTION_VIEW) return null
            val url = intent.dataString ?: return null
            val host = intent.data?.host?.lowercase()
            if (host == "scrawl" || host == "tether") return null
            // Continue in OpenCode: the share waiting in Shares/ says where to go.
            if (ShareConversation.isContinueURL(url)) return AppFeature.Action.PendingSharesRequested
            SystemAction.fromUrl(url)?.let { return AppFeature.Action.SystemActionReceived(it) }
            if (!OpenCodePairingLink.shouldHandleOpenURL(url)) return null
            return AppFeature.Action.PairingURLOpened(url)
        }
    }
}


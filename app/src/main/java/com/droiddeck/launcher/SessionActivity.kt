package com.droiddeck.launcher

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import android.hardware.input.InputManager
import android.hardware.display.DisplayManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.Display
import android.view.SurfaceHolder
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.core.TextureFiltering
import com.droiddeck.launcher.files.InAppFilePicker
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.agent.AgentGuest
import com.droiddeck.launcher.frontend.LibraryCache
import com.droiddeck.launcher.ui.screenIsOff
import com.droiddeck.launcher.gpu.FrameGen
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import com.droiddeck.launcher.gpu.ScreenEffectLooks
import com.droiddeck.launcher.gpu.ScreenEffects
import com.droiddeck.launcher.gpu.Lossless
import com.droiddeck.launcher.gpu.TurnipDriver
import com.droiddeck.launcher.input.InputSpace
import com.droiddeck.launcher.input.GuestText
import com.droiddeck.launcher.input.KeyboardHost
import com.droiddeck.launcher.input.ControllerPrefs
import com.droiddeck.launcher.input.SessionClipboard
import com.droiddeck.launcher.input.OnScreenControls
import com.droiddeck.launcher.input.InputRouter
import com.droiddeck.launcher.input.InputOutput
import com.droiddeck.launcher.input.InputCommand
import com.droiddeck.launcher.input.quickButton
import com.droiddeck.launcher.input.InputProfiles
import com.droiddeck.launcher.input.InputProfile
import com.droiddeck.launcher.input.InputAction
import com.droiddeck.launcher.input.InputRole
import com.droiddeck.launcher.input.InputControl
import com.droiddeck.launcher.input.InputMotion
import com.droiddeck.launcher.input.HeldInput
import com.droiddeck.launcher.input.DeckControls
import com.droiddeck.launcher.input.PadBridge
import com.droiddeck.launcher.input.PhysicalShortcuts
import com.droiddeck.launcher.input.PhysicalShortcutRouter
import com.droiddeck.launcher.input.SteamControllerBle
import com.droiddeck.launcher.input.DirectTouchHold
import com.droiddeck.launcher.input.GestureTouchStreamGate
import com.droiddeck.launcher.input.PointerGestures
import com.droiddeck.launcher.input.SecondScreenDisplay
import com.droiddeck.launcher.input.SecondScreenDisplays
import com.droiddeck.launcher.input.SecondScreenMode
import com.droiddeck.launcher.input.TouchpadGestures
import com.droiddeck.launcher.input.TouchscreenGestures
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.LoadingState
import com.droiddeck.launcher.hud.DroidDeckHudConfig
import com.droiddeck.launcher.hud.DroidDeckHudHost
import com.droiddeck.launcher.session.PerfMode
import com.droiddeck.launcher.session.SteamRepair
import com.droiddeck.launcher.session.GameEnvironmentStore
import com.droiddeck.launcher.session.GameProfileFollowState
import com.droiddeck.launcher.session.GameProfileInventoryCache
import com.droiddeck.launcher.session.GameProfileRefreshState
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionEvents
import com.droiddeck.launcher.session.SessionArtifacts
import com.droiddeck.launcher.session.SessionLogShare
import com.droiddeck.launcher.session.SessionPhase
import com.droiddeck.launcher.session.SessionPaths
import com.droiddeck.launcher.session.SessionLoadingDecision
import com.droiddeck.launcher.wayland.HdrSupport
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.session.ProtonDefault
import com.droiddeck.launcher.session.SelectedGameProfile
import com.droiddeck.launcher.session.WinComponents
import com.droiddeck.launcher.ui.CursorOverlay
import androidx.compose.ui.graphics.asImageBitmap
import com.droiddeck.launcher.ui.DrawerActions
import com.droiddeck.launcher.ui.HudText
import com.droiddeck.launcher.ui.LoadingOverlay
import com.droiddeck.launcher.ui.SessionDrawer
import com.droiddeck.launcher.ui.SessionPausedOverlay
import com.droiddeck.launcher.ui.SecondScreenPresentation
import com.droiddeck.launcher.ui.BottomDashboard
import com.droiddeck.launcher.ui.BottomPage
import com.droiddeck.launcher.ui.sessionBottomPages
import com.droiddeck.launcher.ui.BottomPageActions
import com.droiddeck.launcher.ui.DroidDeckTheme
import com.droiddeck.launcher.wayland.CompositorHost
import com.droiddeck.launcher.wayland.WaylandCompositor
import java.io.File
import com.droiddeck.launcher.session.ComponentsManager
import com.droiddeck.launcher.session.LatestRequestCoordinator
import com.droiddeck.launcher.ui.SessionDrawerPage
import com.droiddeck.launcher.ui.sessionDrawerPages
import com.droiddeck.launcher.ui.step
import kotlin.math.abs

class SessionActivity : ComponentActivity(), SurfaceHolder.Callback {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(newBase)
        com.droiddeck.launcher.core.AppLanguage.applyTo(this, newBase)
    }

    private lateinit var pip: com.droiddeck.launcher.session.SessionPipController
    private var pipUi by mutableStateOf(false)
    private var pipAutoEnter by mutableStateOf(false)
    private var unfoldedControls by mutableStateOf(false)
    private var unfoldedControlsWithController by mutableStateOf(false)
    private var adaptiveSticks by mutableStateOf<Boolean?>(null)
    private var quickButtons by mutableStateOf<Map<InputCommand, Boolean>>(emptyMap())
    private var picturePosition by mutableStateOf("center")

    private fun applyGameAlignment() {
        if (!CompositorHost.isStarted) return
        val active = SessionState.mode == SessionService.MODE_STEAM &&
            !pipUi && !isInPictureInPictureMode
        val alignment = if (!active) ALIGN_CENTER else when (picturePosition) {
            "top" -> ALIGN_PICTURE_TOP
            "bottom" -> ALIGN_PICTURE_BOTTOM
            "left" -> ALIGN_PICTURE_LEFT
            "right" -> ALIGN_PICTURE_RIGHT
            else -> ALIGN_CENTER
        }
        WaylandCompositor.nativeSetScaleMode(SCALE_FIT, alignment)
    }
    private var unfoldedPanel by mutableStateOf<OnScreenControls?>(null)
    private var unfoldedColumn: android.widget.LinearLayout? = null
    private var unfoldedDeckSurface: com.droiddeck.launcher.ui.InputSurfaceView? = null
    private var unfoldedDeckPanel by mutableStateOf<com.droiddeck.launcher.input.DeckPanel?>(null)
    private var deckPanelLayouts: Map<com.droiddeck.launcher.input.DeckPanel, com.droiddeck.launcher.input.SavedInputLayout?> = emptyMap()
    private lateinit var sessionRoot: FrameLayout
    private var inputRouter: InputRouter? = null
    private var physicalInputBindings: com.droiddeck.launcher.input.PhysicalInputBindings? = null
    private var inputSettingsOpen by mutableStateOf(false)
    @Volatile private var inputUsesLocalActions = false
    private var inputUsesPointer = false
    private var inputProfile = InputProfile.defaults(InputProfile.GAME)
    private val inputMotion = InputMotion { inputRouter }
    private val heldKeys = HeldInput { code, down -> WaylandCompositor.nativeSendKey(code, if (down) 1 else 0) }
    private val heldButtons = HeldInput(::sendSceneButton)
    private val inputOutput = object : InputOutput {
        override fun key(code: Int, down: Boolean) { heldKeys.set(4, code, down) }
        override fun button(code: Int, down: Boolean) { heldButtons.set(4, code, down) }
        override fun pointer(dx: Float, dy: Float) {
            if (Looper.myLooper() == Looper.getMainLooper()) moveInputPointer(dx, dy)
            else uiHandler.post {
                if (resumed && !SessionState.suspended && !pipUi && !drawerOpen && !inputSettingsOpen)
                    moveInputPointer(dx, dy)
            }
        }
        override fun scroll(steps: Int) { sendSceneWheel(steps) }
        override fun scrollHorizontal(steps: Int) { sendSceneWheel(steps, horizontal = true) }
        override fun requestMotion() { inputMotion.request() }
        override fun command(command: InputCommand) = command(command, InputRole.PHYSICAL)
        override fun command(command: InputCommand, role: InputRole) {
            uiHandler.post {
                if (!resumed || isDestroyed || pipUi || SessionState.suspended) return@post
                when (command) {
                    InputCommand.MENU -> { releasePads(); drawerOpen = true }
                    InputCommand.KEYBOARD -> if (role == InputRole.PRIMARY || secondScreenPresentation?.showKeyboard() != true) togglePcKeyboard()
                    InputCommand.STEAM -> tapSteamButton()
                    InputCommand.QUICK_ACCESS -> tapQam()
                }
            }
        }
    }
    private val guestKeysDown = mutableSetOf<Int>()
    private val guestButtonsDown = mutableMapOf<Int, Boolean>()
    private lateinit var surfaceView: SurfaceView
    private lateinit var sessionOverlay: ComposeView
    private lateinit var loading: LoadingState
    private lateinit var hud: DroidDeckHudHost
    private lateinit var memoryHud: com.droiddeck.launcher.session.MemoryHud
    private var padBridge: PadBridge? = null
    private val physicalShortcuts = PhysicalShortcutRouter()
    private var padMotion: com.droiddeck.launcher.input.PadMotion? = null
    private var resumed by mutableStateOf(false)
    private val deckPadListener: () -> Unit = { uiHandler.post { updatePadMotion(); openDeckRing("deck pad changed"); applyUnfoldedControls(); leaveDeckPanel() } }

    private fun openDeckRing(why: String) {
        val deck = SessionState.deckPad
        val opened = if (deck) padBridge?.start() else null
        Log.i(TAG, "deck ring ($why): deck pad $deck" + when (opened) {
            null -> ", left for first input"
            true -> ", ring open"
            false -> ", ring NOT open"
        })
    }

    private fun updatePadMotion() {
        if (resumed && !pipUi && SessionState.deckPad && !SteamControllerBle.connected) padMotion?.start()
        else padMotion?.stop()
    }
    private var steamController: SteamControllerBle? = null
    private var onScreenControls: OnScreenControls? = null
    private var bottomInputControls: OnScreenControls? = null
    private var primaryInputLayout: com.droiddeck.launcher.input.SavedInputLayout? = null
    private var secondaryInputLayout by mutableStateOf<com.droiddeck.launcher.input.SavedInputLayout?>(null)
    private var steamTouchControls: com.droiddeck.launcher.input.SteamTouchControls? = null
    private var steamTouchAvailable by mutableStateOf(false)
    private var steamTouchInUse by mutableStateOf(false)
    private val steamTouchRetry = Runnable { updateOnScreenControls() }
    private val sessionScreenshot = Runnable { takeSessionScreenshot() }
    private var steamTouchOptions: com.droiddeck.launcher.input.SteamTouchConfig.Options? = null
    private var routedTouchMode = SessionPrefs.TOUCH_AUTO
    private var touchRoute: com.droiddeck.launcher.input.TouchRouter.Route? = null
    private var keyboard: KeyboardHost? = null
    private var controllerSettings by mutableStateOf<ControllerPrefs.Settings?>(null)
    private val sessionClipboard by lazy {
        SessionClipboard(this) {
            window.decorView.hasWindowFocus() || secondScreenPresentation?.window?.decorView?.hasWindowFocus() == true
        }
    }
    private var watching = true
    private lateinit var touchpad: TouchpadGestures
    private lateinit var directTouchHold: DirectTouchHold
    private lateinit var threeFingerTap: com.droiddeck.launcher.input.ThreeFingerTap
    private lateinit var touchscreenGestures: TouchscreenGestures
    private var gestureConfig = com.droiddeck.launcher.input.TouchGestureConfig()
    private var gestureGame: String? = null
    private var gameStarts by mutableIntStateOf(0)
    private var gestureSettingsOpen by mutableStateOf(false)
    private var directHoldBehavior by mutableStateOf(com.droiddeck.launcher.input.TouchGestureConfig.MOUSE_BEHAVIOR_CLICK)
    private var relativeMouseMode by mutableIntStateOf(0)
    @Volatile private var appliedRelativeMouseMode: Int? = null
    private val agentReadyListener: () -> Unit = { relativeMouseRetries = 0; requestRelativeMouse() }
    private var recognizedGesture by mutableStateOf<TouchscreenGestures.Gesture?>(null)
    private var gesturePointerX = 0f
    private var gesturePointerY = 0f
    private var gesturePointerReady = false
    private val gestureTouchStreamGate = GestureTouchStreamGate()
    private val clearRecognizedGesture = Runnable { recognizedGesture = null }
    private val gestureKeysDown = mutableSetOf<Int>()
    private var touchMode by mutableStateOf(SessionPrefs.TOUCH_AUTO)
    private var cursorPos by mutableStateOf(androidx.compose.ui.geometry.Offset(-100f, -100f))
    private var cursorVisible by mutableStateOf(false)
    private val cursorHide = Runnable { cursorVisible = false }
    private var lastPadInputMs = 0L
    private val cursorBuf = IntArray(WaylandCompositor.CURSOR_BUF_INTS)
    private val cursorPosBuf = IntArray(2)
    private var cursorSerial = 0
    private var clientHidesCursor = false
    private var mouseOwnsCursor = false
    private var pointerLocked = false
    private val pointerLockListener = WaylandCompositor.PointerLockListener { locked, _, _ ->
        uiHandler.post {
            if (pointerLocked == locked) return@post
            gesturePointerReady = false
            pointerLocked = locked
            Log.i(TAG, "pointer lock " + if (locked) "taken by a program" else "released")
            if (programLocksPointer()) openEvdevMouse() else closeEvdevMouse()
            if (locked && ::touchpad.isInitialized) {
                drawnRect()?.let { touchpad.place(it.centerX(), it.centerY()) }
                cursorVisible = false
            }
            if (!locked && mouseOwnsCursor) {
                uiHandler.removeCallbacks(cursorResync)
                uiHandler.post(cursorResync)
            }
            updatePointerCapture()
        }
    }
    private var cursorImage by mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
    private var cursorHotX by mutableStateOf(0)
    private var cursorHotY by mutableStateOf(0)
    private var cursorImageScale by mutableStateOf(1f)
    private var cursorResyncIdle = 0
    private val cursorResync = object : Runnable {
        override fun run() {
            if (syncClientCursor() && clientHidesCursor) {
                cursorVisible = false
                if (!mouseOwnsCursor) return
            }
            if (mouseOwnsCursor) {
                if (pointerLocked) return
                alignCursorToGuest()
                if (!clientHidesCursor) cursorVisible = true
                uiHandler.postDelayed(this, 60)
                return
            }
            if (touchDrivesPointer()) return
            cursorResyncIdle = if (alignCursorToGuest()) 0 else cursorResyncIdle + 1
            if (!cursorVisible || pointerLocked) return
            if (cursorResyncIdle > CURSOR_RESYNC_IDLE_TICKS) return
            uiHandler.postDelayed(this, 60)
        }
    }

    private fun alignCursorToGuest(): Boolean {
        if (pointerLocked || !CompositorHost.isStarted) return false
        if (!WaylandCompositor.nativeCursorInputPos(cursorPosBuf)) return false
        if (outputView().width <= 0 || outputView().height <= 0) return false
        val x = cursorPosBuf[0] / InputSpace.WIDTH.toFloat() * outputView().width
        val y = cursorPosBuf[1] / InputSpace.HEIGHT.toFloat() * outputView().height
        if (kotlin.math.abs(x - cursorPos.x) < 0.75f && kotlin.math.abs(y - cursorPos.y) < 0.75f) return false
        cursorPos = androidx.compose.ui.geometry.Offset(x, y)
        return true
    }
    private val uiHandler = Handler(Looper.getMainLooper())
    private var pendingBackAction: Runnable? = null
    private val backQamInput = com.droiddeck.launcher.input.BackQamInput(
        setPressed = { padBridge?.setBackQamPressed(it) },
        onTap = { performBackAction(double = it) },
        doubleTapMs = { backDoubleTapMs.toLong() },
        onCancel = { padBridge?.cancelBackQam() },
        holds = { backHold },
    )
    private val mouseBackInput = com.droiddeck.launcher.input.MouseBackInput(
        sendRight = { down -> heldButtons.set(32, PointerGestures.BTN_RIGHT, down) },
        mouseAttached = ::externalMouseAttached,
    )
    private var lastExternalMouse: InputDevice? = null
    private var drawerDirectionKey = KeyEvent.KEYCODE_UNKNOWN
    private var drawerDirectionDownTime = 0L
    private var drawerDirectionDeviceId = -1
    private var drawerDirectionRepeatCount = 0
    private val drawerFirstRepeatDelayMs = ViewConfiguration.getKeyRepeatTimeout().toLong()
    private val drawerSlowRepeatIntervalMs = maxOf(
        ViewConfiguration.getKeyRepeatDelay().toLong(), DRAWER_SLOW_REPEAT_FLOOR_MS,
    )
    private val drawerDirectionRepeat = object : Runnable {
        override fun run() {
            if (drawerDirectionKey == KeyEvent.KEYCODE_UNKNOWN) return

            val now = SystemClock.uptimeMillis()
            val heldMs = now - drawerDirectionDownTime
            val progress = ((heldMs - drawerFirstRepeatDelayMs).toFloat() / DRAWER_REPEAT_ACCELERATION_MS)
                .coerceIn(0f, 1f)
            val intervalMs = (
                drawerSlowRepeatIntervalMs +
                    (DRAWER_FAST_REPEAT_INTERVAL_MS - drawerSlowRepeatIntervalMs) * progress
                ).toLong()

            dispatchDrawerKey(KeyEvent.ACTION_DOWN, ++drawerDirectionRepeatCount, now)
            uiHandler.postDelayed(this, intervalMs)
        }
    }
    private val resumeKeysDown = mutableSetOf<Pair<Int, Int>>()
    private val drawerShortcutKeysDown = mutableSetOf<Pair<Int, Int>>()

    private var drawerOpenState by mutableStateOf(false)
    private var typingReturnMode: SecondScreenMode? = null
    private var drawerDocked by mutableStateOf(false)
    private var drawerPinned by mutableStateOf(false)
    private var drawerLayerOpen = false
    private var drawerBackRequests by mutableIntStateOf(0)
    private var drawerOpen: Boolean
        get() = drawerOpenState
        set(value) {
            if (value == drawerOpenState) {
                if (!value && drawerPinned) {
                    drawerPinned = false
                    if (drawerDocked) closeDockedMenu()
                }
                return
            }
            drawerLayerOpen = false
            drawerPinned = false
            if (value) drawerDocked = dockDrawer() && openDockedMenu()
            drawerOpenState = value
            if (!value && drawerDocked) closeDockedMenu()
        }
    private var closeAtOnce = false
    private var drawerComponents by mutableStateOf<ComponentsManager.Snapshot?>(null)
    private var drawerDefaultProton by mutableStateOf<String?>(null)
    private val drawerComponentMenu by lazy { ComponentsMenu(this, uiHandler) }
    private var drawerGameProfileId by mutableStateOf<Long?>(null)
    private var fpsLimit by mutableStateOf(SessionState.fpsLimit)

    private fun noSteamSession(): Boolean = (SessionState.mode == SessionService.MODE_RUN &&
        SessionState.program == com.droiddeck.launcher.session.NoSteamLaunch.PROTON_RUN)
    private val drawerGameInventory = GameProfileInventoryCache<Library.SteamGame>()
    private var drawerGameInventoryRevision = 0L
    private var drawerGameFexPresetSaving by mutableStateOf(false)
    private var drawerGameNoSteamSaving by mutableStateOf(false)
    private val drawerGameProfileFollowState = GameProfileFollowState()
    private data class DrawerGameProfileRefresh(
        val followsSteam: Boolean,
        val requestedAppId: Long?,
        val inventoryRevision: Long,
    )
    private data class DrawerGameProfileResult(
        val profiles: List<Pair<Long, String>>,
        val selectedAppId: Long?,
        val profile: SelectedGameProfile?,
        val error: Exception? = null,
    )
    private var drawerGameProfileRefresh by mutableStateOf(GameProfileRefreshState<DrawerGameProfileResult>())
    private val drawerGameProfileRefreshes = LatestRequestCoordinator<DrawerGameProfileRefresh>()
    private var drawerPage by mutableStateOf(SessionDrawerPage.CONTROLLER)
    private var drawerControllerActive by mutableStateOf(false)
    private var backHold by mutableStateOf(true)
    private var backActionsInverted by mutableStateOf(false)
    private var backDoubleTapMs by mutableStateOf(500)
    private var lowLatency by mutableStateOf(true)
    private var evdevMouseOn by mutableStateOf(false)
    private var directCursorOn by mutableStateOf(false)
    private var mouseWriter: com.droiddeck.launcher.input.FakeInputWriter? = null
    private var evdevMouseActive = false
    private var lastMouseX = Float.NaN
    private var lastMouseY = Float.NaN
    private var padType by mutableStateOf(SessionPrefs.CONTROLLER_DECK)
    private var pcKeyboardOpen by mutableStateOf(false)
    private var hudOn by mutableStateOf(true)
    private var hudConfig by mutableStateOf<Map<String, String>>(emptyMap())
    private var hudColor by mutableStateOf(SessionPrefs.HUD_COLOR_MINT)
    private var hudOpacity by mutableStateOf(SessionPrefs.HUD_OPACITY_DEFAULT)
    private var upscaler by mutableStateOf(0)
    private var upscaleSharpness by mutableStateOf(75)
    private var effects by mutableStateOf(ScreenEffects.OFF)
    private var bottomGame: com.droiddeck.launcher.ui.BottomGameScreen? = null
    private var bottomOutputActive by mutableStateOf(false)
    private var bottomRecoveries = 0
    private var gameOnBottom by mutableStateOf(SessionState.gameOnBottom)
    private var bottomSwapAvailable by mutableStateOf(false)
    private var pausedFrame by mutableStateOf<com.droiddeck.launcher.ui.PausedFrame?>(null)
    private var pausedFrameWanted = false
    private var ended = false
    private val uiScope = kotlinx.coroutines.MainScope()
    private val shortcutPrefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == PhysicalShortcuts.KEY) {
            physicalShortcuts.bindings = PhysicalShortcuts.read(this)
        }
    }
    private var textureAnisotropy by mutableStateOf(0)
    private var textureLodBias by mutableStateOf(TextureFiltering.LOD_BIAS_OFF)
    private var drawerTextureAnisotropy by mutableStateOf<Int?>(null)
    private var drawerTextureLodBias by mutableStateOf<String?>(null)
    private var lossless by mutableStateOf(Lossless.State.NONE)
    private val pickLossless = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) InAppFilePicker.pickedFile(r.data)?.let { importLossless(it) }
    }
    private var frameGen by mutableStateOf(FrameGen.Mode.OFF)
    private var frameGenPip = false
    private val frameGenRequests = java.util.concurrent.atomic.AtomicInteger()
    private var fexPreset by mutableStateOf("")
    private var suspendPolicy by mutableStateOf(SessionPrefs.SUSPEND_MANUAL)
    private var steamDownloadsInBackground by mutableStateOf(false)
    private var oscMode by mutableStateOf(SessionPrefs.OSC_AUTO)
    private var onScreenButtonsVisible by mutableStateOf(false)
    private var secondScreenMode by mutableStateOf(SessionState.secondScreenMode)
    private var secondScreenDisplays by mutableStateOf<List<SecondScreenDisplay>>(emptyList())
    private var selectedSecondScreenDisplay by mutableStateOf(SessionState.secondScreenDisplay)
    private var started = false
    private var dualControlsProvisional: Boolean
        get() = SessionState.secondScreenProvisional
        set(value) { SessionState.secondScreenProvisional = value }
    private var sessionActivityDisplayId = Display.DEFAULT_DISPLAY
    private lateinit var displayManager: DisplayManager
    private var secondScreenPresentation: SecondScreenPresentation? = null
    private val inputWindowDisplays = mutableListOf<Int>()
    private val bottomScreenListener: () -> Unit = {
        if (secondScreenPresentation?.display?.displayId?.let(com.droiddeck.launcher.input.DualScreen::taken) == true) closeSecondScreen(reset = false)
        updateBottomGame()
        refreshSecondScreenDisplays()
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            notifyActivityDisplayStateChanged(displayId)
            refreshSecondScreenDisplays()
        }
        override fun onDisplayRemoved(displayId: Int) {
            if (refreshActivityDisplayId() && started) {
                SessionService.setActivityDisplay(this@SessionActivity, sessionActivityDisplayId)
            }
            refreshSecondScreenDisplays()
        }
        override fun onDisplayChanged(displayId: Int) {
            notifyActivityDisplayStateChanged(displayId)
            followPanelRefresh(displayId)
            updateBottomGame()
            refreshSecondScreenDisplays()
        }
    }

    @Suppress("DEPRECATION")
    private fun currentActivityDisplayId(): Int = windowManager.defaultDisplay.displayId

    private fun refreshActivityDisplayId(): Boolean {
        val current = if (Build.VERSION.SDK_INT >= 30) display?.displayId ?: currentActivityDisplayId()
            else currentActivityDisplayId()
        val changed = sessionActivityDisplayId != current
        sessionActivityDisplayId = current
        SessionState.activityDisplayId = current
        return changed
    }

    private fun notifyActivityDisplayStateChanged(changedDisplayId: Int) {
        val changed = refreshActivityDisplayId()
        if (started && (changed || changedDisplayId == sessionActivityDisplayId)) {
            SessionService.setActivityDisplay(this, sessionActivityDisplayId)
        }
    }

    private val refreshSettingObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            applyOutputPacing()
        }
    }

    private fun followPanelRefresh(displayId: Int) {
        if (!CompositorHost.isStarted) return
        val output = bottomGame?.takeIf { bottomOutputActive }?.display
            ?: (if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay) ?: return
        if (output.displayId != displayId) return
        applyOutputPacing()
    }

    private val deviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            logInputDevice("connected", deviceId)
            padBridge?.syncConnectedControllers()
            refreshControls()
            updatePointerCapture()
            requestRelativeMouse()
            refreshSecondScreenDisplays()
        }
        override fun onInputDeviceRemoved(deviceId: Int) {
            physicalShortcuts.onDeviceRemoved(deviceId)
            Log.i(TAG, "input device $deviceId disconnected")
            dropMouseCursor()
            backQamInput.onDeviceRemoved(deviceId)
            mouseBackInput.onDeviceRemoved(deviceId)
            physicalInputBindings?.disconnected(deviceId)
            padBridge?.onDeviceRemoved(deviceId)
            refreshControls()
            updatePointerCapture()
            requestRelativeMouse()
            refreshSecondScreenDisplays()
        }
        override fun onInputDeviceChanged(deviceId: Int) {
            refreshControls()
            requestRelativeMouse()
            refreshSecondScreenDisplays()
        }
    }

    private var runtimeRemovalBlocked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AgentGuest.readyListener = agentReadyListener
        if (com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.isRemoving()) {
            runtimeRemovalBlocked = true
            android.widget.Toast.makeText(this, R.string.session_wait_removal, android.widget.Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (savedInstanceState == null && SessionState.installing != null && !SessionState.running) {
            runtimeRemovalBlocked = true
            android.widget.Toast.makeText(this, R.string.main_wait_install, android.widget.Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        SessionState.screenCreated()
        if (!SessionState.running && SessionState.phase in setOf(SessionPhase.IDLE, SessionPhase.FAILED)) {
            com.droiddeck.launcher.session.BridgeDefault.apply(this, "session screen")
            val mode = intent.getStringExtra(SessionService.EXTRA_MODE) ?: SessionService.MODE_STEAM
            SessionState.programArgs = intent.getStringArrayExtra(SessionService.EXTRA_PROGRAM_ARGS)?.toList().orEmpty()
            SessionEvents.begin(this, mode, SessionPaths.label(mode, intent.getStringExtra(SessionService.EXTRA_PROGRAM)))
            SessionState.secondScreenAutoOpened = false
            SessionState.secondScreenProvisional = false
            SessionState.secondScreenAutomatic = false
            SessionState.gameOnBottom = false
            gameOnBottom = false
        }
        if (!SessionState.running && SessionState.phase in setOf(SessionPhase.IDLE, SessionPhase.FAILED)) {
            SessionState.program = intent.getStringExtra(SessionService.EXTRA_PROGRAM)
            SessionState.programArgs = intent.getStringArrayExtra(SessionService.EXTRA_PROGRAM_ARGS)?.toList().orEmpty()
            SessionState.steamUi = intent.getStringExtra(SessionService.EXTRA_STEAM_UI)
            SessionState.steamUrl = intent.getStringExtra(SessionService.EXTRA_STEAM_URL)
        }
        if (intent.action == SessionService.ACTION_AGENT_START) {
            SessionEvents.record("agent.start_requested", mapOf("mode" to SessionState.mode))
            // A signed remote start: the operator can't unlock the phone, so the session shows over the
            // lock screen and turns the screen on, or it renders unseen and screenshots come back empty.
            // Into the small window instead while the person uses another app (RemotePip): no lock-screen show, no screen on.
            remotePipLaunch = intent.getBooleanExtra(com.droiddeck.launcher.agent.AgentRemote.EXTRA_PIP, false) &&
                com.droiddeck.launcher.agent.RemotePip.take()
            if (intent.getBooleanExtra(SessionService.EXTRA_REMOTE, false) && !remotePipLaunch) showOverLockScreen("remote.start")
        }
        if (intent.action == SessionService.ACTION_REMOTE_WAKE) showOverLockScreen("remote.wake")
        intent.getStringExtra(com.droiddeck.launcher.session.AutoTest.EXTRA_ID)?.let { id ->
            // Unattended test run: the phone is charging with the screen off, so wake it, show over the
            // lock screen, and keep it as dim as it goes.
            val manual = intent.getBooleanExtra(com.droiddeck.launcher.session.AutoTest.EXTRA_MANUAL, false)
            SessionEvents.record("autotest.start", mapOf("id" to id, "manual" to manual))
            if (manual) return@let
            showOverLockScreen(null)
            window.attributes = window.attributes.apply { screenBrightness = 0.01f }
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!SessionState.running) {
            SessionState.fpsLimit = 0
            fpsLimit = 0
        }
        applyOutputPacing()
        if (!SessionState.running) {
            SessionState.followScreen = followChoice()
            SessionState.followScale = followScale()
        }
        applyFollowOrientation(resources.configuration)
        goFullscreen()
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        displayManager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        refreshSecondScreenDisplays()

        if (!LinuxRuntime.isInstalled(this)) Log.i(TAG, "the Linux runtime is not installed; the loading screen installs it")

        val root = object : FrameLayout(this) {
            override fun dispatchCapturedPointerEvent(event: MotionEvent): Boolean {
                SessionState.input()
                return onCapturedPointer(event) || super.dispatchCapturedPointerEvent(event)
            }
            override fun dispatchPointerCaptureChanged(hasCapture: Boolean) {
                super.dispatchPointerCaptureChanged(hasCapture)
                Log.i(TAG, "pointer capture " + if (hasCapture) "on" else "off")
                if (!hasCapture) {
                    releaseHeldGuestInput()
                    uiHandler.postDelayed(::updatePointerCapture, 250)
                }
            }
        }
        sessionRoot = root
        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(this)
        root.addView(surfaceView)
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) uiHandler.post { applyUnfoldedControls() }
        }

        val bridge = PadBridge(File(LinuxRuntime.sessionRoot(this), "dev/input"))
        bridge.setStickDeadZone(ControllerPrefs.deadZone(this))
        bridge.setBuiltinPad(SessionState.mode != SessionService.MODE_STEAM || SessionPrefs.builtinPad(this))
        padBridge = bridge
        inputRouter = InputRouter(inputOutput).also { bridge.setInputRouter(it); DeckControls.setRouter(it); physicalInputBindings = com.droiddeck.launcher.input.PhysicalInputBindings(it) }
        refreshInputProfile()
        bridge.setOnChordInput(backQamInput::onChordInput)
        SessionState.padBridge = bridge
        SteamControllerBle.listener = { uiHandler.post { updatePadMotion(); refreshControls() } }
        steamController = SteamControllerBle(this, inputRouter).also { it.start() }
        padMotion = com.droiddeck.launcher.input.PadMotion(this) {
            @Suppress("DEPRECATION")
            (if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay)?.rotation ?: android.view.Surface.ROTATION_0
        }
        SessionState.deckPadListener = deckPadListener
        openDeckRing("activity created")
        bridge.setOnPlayerInput(::onPadInput)
        onScreenControls = OnScreenControls(this, bridge).also { controls ->
            controls.updateLayout(primaryInputLayout)
            controls.onFoldChanged = ::rememberPadFold
            controls.onTouchMiss = miss@{ event ->
                if (!gestureTouchStreamGate.accepts(GestureTouchStreamGate.Source.ON_SCREEN_CONTROLS, event)) return@miss
                event.offsetLocation(controls.left - surfaceView.left.toFloat(), controls.top - surfaceView.top.toFloat())
                onTouchEvent(event)
            }
            root.addView(controls)
        }
        keyboard = KeyboardHost(this).also { root.addView(it) }
        touchpad = TouchpadGestures(PointerGestures.slop(this), pointerListener)
        directTouchHold = DirectTouchHold(PointerGestures.slop(this), pointerListener, directTouchSink)
        touchSlop = PointerGestures.slop(this)
        threeFingerTap = com.droiddeck.launcher.input.ThreeFingerTap(PointerGestures.slop(this) * 2)
        touchscreenGestures = TouchscreenGestures(
            ViewConfiguration.get(this).scaledTouchSlop.toFloat(), gestureOutput,
        )
        refreshGestureConfig()
        root.isMotionEventSplittingEnabled = true
        surfaceView.setOnTouchListener { _, event ->
            if (!event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) {
                false
            } else if (!gestureTouchStreamGate.accepts(GestureTouchStreamGate.Source.SURFACE, event)) {
                false
            } else onTouchEvent(event)
        }
        applyPlatformPointer(appUiOwnsPointer())

        loading = LoadingState(this, steam = loadingMode() == SessionService.MODE_STEAM)
        if (!SessionState.running) {
            val repair = intent.getBooleanExtra(EXTRA_REPAIR_RUNTIME, false)
            intent.removeExtra(EXTRA_REPAIR_RUNTIME)
            val needRuntime = repair || com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.installedVersion(this) == null
            val needResume = !needRuntime && com.droiddeck.launcher.runtime.PackageCatalog.interrupted(this).isNotEmpty()
            val program = intent.getStringExtra(SessionService.EXTRA_PROGRAM)
            val protonUser = (intent.getStringExtra(SessionService.EXTRA_MODE) ?: SessionService.MODE_STEAM) == SessionService.MODE_STEAM ||
                program == com.droiddeck.launcher.session.NoSteamLaunch.PROTON_RUN
            val needProton = protonUser && com.droiddeck.launcher.runtime.PackageCatalog.protonSeedNeeded(this)
            if (needRuntime || needResume || needProton) installThenStart(needRuntime, needProton, needResume)
        }
        hud = DroidDeckHudHost(this)
        hud.onConfigChanged = { hudConfig = DroidDeckHudConfig.load(this) }
        hud.passesTouchAt = ::controlTakesTouchAt
        hud.attach(root, root.childCount)
        memoryHud = com.droiddeck.launcher.session.MemoryHud(this)
        hud.onPresentingWindowChanged = {
            if (FrameGen.engine(this) != FrameGen.ENGINE_OFF) CompositorHost.rearmFrameGen { applyFrameGen() }
        }
        syncLoadingWithSession()
        readPrefs()

        sessionOverlay = createSessionOverlay()
        root.addView(object : FrameLayout(this) {
            override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): android.view.PointerIcon? =
                if (platformPointerShown == true) super.onResolvePointerIcon(event, pointerIndex) else null
        }.apply { addView(sessionOverlay) })
        setContentView(root)
        pip = com.droiddeck.launcher.session.SessionPipController(this, ::pipBounds, ::showPipUi)
        surfaceView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> pip.refresh() }
        pip.refresh()
        if (remotePipLaunch) uiHandler.post { floatForRemote() }

        updateOnScreenControls()
        WaylandCompositor.setFirstFrameListener(firstFrameListener)
        WaylandCompositor.setPointerLockListener(pointerLockListener)
        SessionEvents.markReadyIfPossible()
        SessionState.endListener = endListener
        com.droiddeck.launcher.session.GamePacing.listener = pacingListener
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (pipUi) return
                when {
                    ::loading.isInitialized && loading.ended -> finish()
                    inputSettingsOpen -> inputSettingsOpen = false
                    drawerOpen -> drawerOpen = false
                    pcKeyboardOpen -> pcKeyboardOpen = false
                    else -> routeBackAction()
                }
            }
        })
        watchSession()
    }

    private fun createSessionOverlay(): ComposeView = ComposeView(this).apply {
        isFocusable = true
        isFocusableInTouchMode = true
        defaultFocusHighlightEnabled = false
        setContent {
            val uiPointer = appUiOwnsPointer()
            androidx.compose.runtime.SideEffect { applyPlatformPointer(uiPointer) }
            androidx.compose.runtime.LaunchedEffect(drawerOpen, pcKeyboardOpen, inputSettingsOpen, pipUi, bottomOutputActive) { updatePointerCapture() }
            androidx.compose.runtime.LaunchedEffect(bottomOutputActive) { hud.setHidden(pipUi || bottomOutputActive) }
            androidx.compose.runtime.LaunchedEffect(pipUi) {
                hud.setHidden(pipUi || bottomOutputActive)
                applyOutputPacing()
                if (pipUi != frameGenPip) {
                    frameGenPip = pipUi
                    if (FrameGen.engine(this@SessionActivity) != FrameGen.ENGINE_OFF && ::surfaceView.isInitialized) applyFrameGen()
                }
            }
            androidx.compose.runtime.LaunchedEffect(AgentGuest.steamKeyboard) { updateOnScreenControls() }
            val keyboardRequestsSeen = androidx.compose.runtime.remember { intArrayOf(AgentGuest.keyboardRequests) }
            androidx.compose.runtime.LaunchedEffect(AgentGuest.keyboardRequests) {
                if (AgentGuest.keyboardRequests != keyboardRequestsSeen[0]) {
                    keyboardRequestsSeen[0] = AgentGuest.keyboardRequests
                    openBottomKeyboard()
                }
            }
            val keyboardDismissalsSeen = androidx.compose.runtime.remember { intArrayOf(AgentGuest.keyboardDismissals) }
            androidx.compose.runtime.LaunchedEffect(AgentGuest.keyboardDismissals) {
                if (AgentGuest.keyboardDismissals != keyboardDismissalsSeen[0]) {
                    keyboardDismissalsSeen[0] = AgentGuest.keyboardDismissals
                    secondScreenPresentation?.closeFieldKeyboard()
                }
            }
            androidx.compose.runtime.LaunchedEffect(picturePosition, SessionState.running, pipUi) { applyGameAlignment() }
            DroidDeckTheme {
            if (pipUi) {
                if (SessionState.suspended) androidx.compose.foundation.layout.Box(
                    Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center,
                ) {
                    androidx.compose.material3.Text(getString(R.string.pip_suspended),
                        color = androidx.compose.ui.graphics.Color.White,
                        modifier = Modifier.background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.7f)).padding(6.dp))
                }
            } else {
            com.droiddeck.launcher.ui.FocusGlideHost(androidx.compose.ui.Modifier.fillMaxSize()) {
                CursorOverlay({ cursorPos }, cursorVisible && (!uiPointer || onlyPcKeyboardOpen()) && !bottomOutputActive,
                    resources.displayMetrics.density,
                    cursorImage, cursorHotX, cursorHotY, cursorImageScale)
                if (memoryHud.text.isNotEmpty()) HudText(memoryHud.text, hudColor, hudOpacity)
                if (bottomOutputActive && !loading.visible) SwappedTopPanel()
                if (loading.visible) LoadingOverlay(
                    loading.step, loading.percent, loading.elapsed, "", loading.ended,
                    topic = loading.topic, readable = loading.readable,
                    title = loadingTitle(), steam = loadingMode() == SessionService.MODE_STEAM,
                    onCancel = { SessionService.stop(this@SessionActivity); finish() },
                    endedDetail = loading.endedDetail,
                    onRetry = { retrySession() },
                    onRepair = if (repairOffered) ({ repairRuntime() }) else null,
                    onShareLogs = { shareCurrentSessionLogs() },
                    onClose = { finish() },
                    info = launchLines(loading.step),
                    flavor = launchFlavor,
                )
                if (!loading.visible) com.droiddeck.launcher.ui.LaunchStrip(
                    lines = { com.droiddeck.launcher.session.LaunchInfo.lines(this@SessionActivity) },
                    flavor = launchFlavor,
                    visible = {
                        com.droiddeck.launcher.session.LaunchInfo.cornerVisible(System.currentTimeMillis(),
                            com.droiddeck.launcher.session.GamePacing.plan != null)
                    },
                )
                LaunchedEffect(AgentGuest.focusRevision, secondScreenDisplays.isNotEmpty()) {
                    val nextGame = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        if (SessionState.mode == SessionService.MODE_RUN) SessionState.program?.let { "program:$it" }
                        else {
                            val snapshot = AgentGuest.focus(this@SessionActivity)
                            val focused = snapshot?.optLong("focusedApp")?.takeIf { it > 0 && it != 769L }
                            val windows = snapshot?.optJSONArray("focusableApps")
                            focused?.toString() ?: windows?.let { values ->
                                (0 until values.length()).map { values.optLong(it) }
                                    .filter { it > 0 && it != 769L }.distinct().singleOrNull()?.toString()
                            }
                        }
                    }
                    if (nextGame != gestureGame) {
                        if (nextGame != null) gameStarts++
                        gestureGame = nextGame
                        refreshInputProfile()
                        scheduleSessionScreenshot()
                        refreshGestureConfig()
                    }
                    if (secondScreenDisplays.isNotEmpty()) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { com.droiddeck.launcher.session.TelemetryOutput.applyAutomatic(this@SessionActivity, nextGame) }
                    }
                }
                LaunchedEffect(drawerOpen, pcKeyboardOpen, gestureSettingsOpen, inputSettingsOpen, pipUi, SessionState.suspended, resumed) {
                    updateOnScreenControls()
                    padBridge?.setInputEnabled(resumed && !drawerOpen && !pcKeyboardOpen && !gestureSettingsOpen && !inputSettingsOpen && !pipUi && !SessionState.suspended)
                    if (drawerOpen || pcKeyboardOpen || gestureSettingsOpen || inputSettingsOpen || pipUi || SessionState.suspended) {
                        backQamInput.cancel()
                        cancelTouchGestures()
                    }
                }
                com.droiddeck.launcher.ui.GestureFeedback(recognizedGesture)
                if (inputSettingsOpen) com.droiddeck.launcher.ui.InputSettingsDialog(
                    onBack = { inputSettingsOpen = false; secondScreenPresentation?.refreshControls() },
                    onChanged = {
                        controllerSettings = ControllerPrefs.read(this@SessionActivity)
                        oscMode = SessionPrefs.oscMode(this@SessionActivity)
                        padBridge?.setStickDeadZone(ControllerPrefs.deadZone(this@SessionActivity))
                        onScreenControls?.reload()
                        refreshInputProfile()
                        refreshControls()
                    },
                )
                if (gestureSettingsOpen) com.droiddeck.launcher.ui.TouchGestureDialog(
                    game = gestureGame,
                    onDismiss = { gestureSettingsOpen = false },
                    onSaved = { gestureSettingsOpen = false; refreshGestureConfig() },
                )
                androidx.compose.runtime.LaunchedEffect(drawerOpen) {
                    if (drawerOpen) {
                        syncLossless()
                        releasePads()
                        androidx.compose.runtime.withFrameNanos { }
                        val requested = focusDrawer()
                        Log.i(TAG, "drawer root focus requested=$requested docked=$drawerDocked")
                    } else {
                        releaseDrawerDirection()
                    }
                }
                androidx.compose.runtime.LaunchedEffect(pcKeyboardOpen) { if (pcKeyboardOpen) releasePads(); updateOnScreenControls() }
                if (pcKeyboardOpen) com.droiddeck.launcher.ui.PcKeyboard(
                    sendKey = { code, down -> if (CompositorHost.isStarted) sendGuestKey(code, down, 32) },
                    onAndroidKeyboard = { pcKeyboardOpen = false; keyboard?.toggle() },
                    onClose = { pcKeyboardOpen = false },
                    onPaste = ::pasteIntoSession,
                    onSignIn = ::openSignInSheet,
                )
                if (!drawerDocked) SessionMenu(docked = false)
                val autoResume = suspendPolicy == SessionPrefs.SUSPEND_AUTO || suspendPolicy == SessionPrefs.SUSPEND_NATIVE
                SessionPausedOverlay(
                    suspended = SessionState.suspended && (!autoResume || SessionState.resumeFailed || SessionState.manualPause),
                    engaged = SessionState.resumeRequested || SessionState.resuming,
                    failures = SessionState.resumeFailures,
                    frame = pausedFrame,
                    title = pausedTitle(),
                    onResume = { SessionService.resume(this@SessionActivity) },
                    onFrameNeeded = ::requestPausedFrame,
                    onHidden = {
                        pausedFrame = null
                        pausedFrameWanted = false
                    },
                )
            }
        }
        }
        }
    }

    @androidx.compose.runtime.Composable
    private fun SessionMenu(docked: Boolean) {
        SessionDrawer(drawerOpen || (docked && drawerPinned), drawerPage, drawerControllerActive, onPageChange = { drawerPage = it }, docked = docked,
            backRequest = drawerBackRequests, onLayerChange = { drawerLayerOpen = it }, a = DrawerActions(
            steam = SessionState.mode == SessionService.MODE_STEAM,
            systemPowerVr = com.droiddeck.launcher.gpu.SystemVulkanDriver.usesDefault(
                SessionPrefs.linuxDriver(this@SessionActivity)),
            direct = noSteamSession(),
            title = if (SessionState.mode == SessionService.MODE_RUN)
                com.droiddeck.launcher.frontend.Library.nameForProgram(SessionState.program) ?: getString(R.string.session_title_game) else null,
            hudOn = hudOn,
            hudConfig = hudConfig,
            upscaler = upscaler, upscaleSharpness = upscaleSharpness,
            effects = effects,
            textureAnisotropy = if (drawerGameProfileId == null) textureAnisotropy else drawerTextureAnisotropy,
            textureLodBias = if (drawerGameProfileId == null) textureLodBias else drawerTextureLodBias,
            frameGen = frameGen,
            lossless = lossless,
            oscMode = oscMode, suspendPolicy = suspendPolicy,
            steamDownloadsInBackground = steamDownloadsInBackground, touchMode = touchMode,
            micAvailable = SessionState.micAvailable && !SessionState.suspended,
            micEnabled = SessionState.micEnabled,
            onMicEnabled = { SessionService.setMicEnabled(this@SessionActivity, it) },
            touchAuto = getString(if (usingTouchpad()) R.string.session_touch_auto_touchpad else R.string.session_touch_auto_direct),
            fexPreset = fexPreset,
            secondScreenMode = secondScreenMode,
            secondScreenNone = !bottomOutputActive && !dockDrawer(),
            gameOnBottom = bottomOutputActive,
            gameSwapAvailable = bottomSwapAvailable,
            onGameOnBottom = { on -> drawerOpen = false; putGameOnBottom(on) },
            dashboardAvailable = bottomPages().isNotEmpty(),
            secondScreenDisplays = secondScreenDisplays,
            selectedSecondScreenDisplay = selectedSecondScreenDisplay,
            onHud = { on -> SessionPrefs.setHudEnabled(this@SessionActivity, on); hudOn = on; hud.refresh() },
            onHudSetting = { key, value -> hudConfig = DroidDeckHudConfig.set(this@SessionActivity, key, value); hud.applyConfig() },
            onHudReset = { hudConfig = DroidDeckHudConfig.reset(this@SessionActivity); hud.applyConfig() },
            onHudExport = { exportHudDiagnostics() },
            onUpscaler = { m ->
                SessionPrefs.setUpscaler(this@SessionActivity, m); upscaler = m
                WaylandCompositor.nativeSetUpscaler(m)
                WaylandCompositor.nativeSetLookName(ScreenEffectLooks.match(effects, m)?.name)
            },
            onUpscaleSharpness = { pct ->
                SessionPrefs.setUpscaleSharpness(this@SessionActivity, pct); upscaleSharpness = pct
                WaylandCompositor.nativeSetUpscaleSharpness(pct)
            },
            onEffects = { e ->
                SessionPrefs.setScreenEffects(this@SessionActivity, e); effects = e
                e.push(upscaler)
            },
            onTextureAnisotropy = { value ->
                drawerGameProfileId?.let { appId ->
                    SessionPrefs.setGameTextureAnisotropy(this@SessionActivity, appId.toString(), value)
                    drawerTextureAnisotropy = value
                } ?: value?.let {
                    SessionPrefs.setTextureAnisotropy(this@SessionActivity, it)
                    textureAnisotropy = it
                }
            },
            onTextureLodBias = { value ->
                drawerGameProfileId?.let { appId ->
                    SessionPrefs.setGameTextureLodBias(this@SessionActivity, appId.toString(), value)
                    drawerTextureLodBias = value
                } ?: value?.let {
                    SessionPrefs.setTextureLodBias(this@SessionActivity, it)
                    textureLodBias = it
                }
            },
            fpsLimit = fpsLimit,
            onFpsLimit = { fps ->
                SessionState.fpsLimit = fps
                fpsLimit = fps
                applyOutputPacing()
            },
            onFrameGenPick = { mode ->
                FrameGen.set(this@SessionActivity, mode)
                readPrefs()
                applyFrameGen()
            },
            onImportLossless = {
                pickLossless.launch(InAppFilePicker.buildIntent(
                    this@SessionActivity, listOf("dll"), getString(R.string.lsfg_pick_title)))
            },
            onKeyboard = { drawerOpen = false; pcKeyboardOpen = false; keyboard?.toggle() },
            onHardwareKeyboard = ::togglePcKeyboard,
            controller = controllerSettings,
            onRumble = { on -> updateControllerPrefs { ControllerPrefs.setRumble(this@SessionActivity, on) } },
            onSteamMenu = if (SessionState.mode == SessionService.MODE_STEAM) ({ sendSteamGuide() }) else null,
            onQam = if (SessionState.mode == SessionService.MODE_STEAM) ({ triggerSteamQam() }) else null,
            padType = if (SessionState.mode == SessionService.MODE_STEAM && SessionState.deckPad) padType else null,
            onPadType = { id ->
                SessionPrefs.setSteamController(this@SessionActivity, id)
                com.droiddeck.launcher.session.SteamDeckPad.showPad(SessionPrefs.padType(id))
                com.droiddeck.launcher.input.FakeInputWriter.setPadType(SessionPrefs.padType(id))
                com.droiddeck.launcher.session.InputSysfsComponent.padTypeChanged(SessionPrefs.padType(id))
                padType = id
            },
            backHold = backHold,
            onBackHold = { on ->
                SessionPrefs.setBackHold(this@SessionActivity, on)
                backHold = on
            },
            backActionsInverted = backActionsInverted,
            backDoubleTapMs = backDoubleTapMs,
            onBackDoubleTapMs = { ms ->
                SessionPrefs.setBackDoubleTapMs(this@SessionActivity, ms)
                backDoubleTapMs = ms
            },
            onBackActionsInverted = { inverted ->
                SessionPrefs.setBackActionsInverted(this@SessionActivity, inverted)
                backActionsInverted = inverted
            },
            lowLatency = lowLatency,
            onLowLatency = { on ->
                SessionPrefs.setLowLatency(this@SessionActivity, on)
                lowLatency = on
                applyLowLatency()
            },
            evdevMouse = evdevMouseOn,
            onEvdevMouse = { on ->
                SessionPrefs.setEvdevMouse(this@SessionActivity, on)
                evdevMouseOn = on
                if (on) { if (programLocksPointer()) openEvdevMouse() } else releaseEvdevMouse()
            },
            directCursor = directCursorOn,
            onDirectCursor = { on ->
                SessionPrefs.setDirectCursor(this@SessionActivity, on)
                directCursorOn = on
                if (!on && directTouchCursorHidden()) cursorVisible = false
            },
            onOsc = { v ->
                SessionPrefs.setOscMode(this@SessionActivity, v)
                readPrefs()
                updateOnScreenControls()
                if (v == SessionPrefs.OSC_STEAM_TOUCH && com.droiddeck.launcher.input.SteamTouchDevice.current == null)
                    Toast.makeText(this@SessionActivity, R.string.osc_style_next_session, Toast.LENGTH_LONG).show()
            },
            onEditSteamTouch = if (steamTouchAvailable && oscMode == SessionPrefs.OSC_STEAM_TOUCH && onScreenButtonsVisible) ({
                drawerOpen = false
                steamTouchControls?.startEditing()
            }) else null,
            onSuspendPolicy = { policy ->
                SessionPrefs.setSuspendPolicy(this@SessionActivity, SessionState.mode, policy)
                suspendPolicy = policy
                SessionService.suspendPolicyChanged(this@SessionActivity)
            },
            onSteamDownloadsInBackground = { enabled ->
                SessionPrefs.setSteamDownloadsInBackground(this@SessionActivity, enabled)
                steamDownloadsInBackground = enabled
                SessionService.suspendPolicyChanged(this@SessionActivity)
            },
            onTouch = { v -> SessionPrefs.setTouchMode(this@SessionActivity, v); readPrefs() },
            onInputSettings = { releasePads(); drawerOpen = false; inputSettingsOpen = true },
            onInputSelection = { releasePads(); refreshInputProfile() },
            onGestureSettings = { drawerOpen = false; gestureSettingsOpen = true },
            touchActive = drawerTouchMode(),
            directHoldBehavior = directHoldBehavior,
            onDirectHoldBehavior = { value ->
                val base = com.droiddeck.launcher.input.GesturePrefs.read(this@SessionActivity, gestureGame)
                com.droiddeck.launcher.input.GesturePrefs.save(this@SessionActivity, gestureGame, base.copy(directHoldBehavior = value))
                refreshGestureConfig()
            },
            relativeMouseMode = relativeMouseMode,
            onRelativeMouseMode = { mode ->
                val base = com.droiddeck.launcher.input.GesturePrefs.read(this@SessionActivity, gestureGame)
                com.droiddeck.launcher.input.GesturePrefs.save(this@SessionActivity, gestureGame, base.copy(relativeMouseMode = mode))
                relativeMouseMode = mode
                setRelativeMouse(mode)
            },
            onFexPreset = { v -> SessionPrefs.setFexPreset(this@SessionActivity, v); readPrefs() },
            onSecondScreenMode = { mode ->
                if (docked) drawerOpen = false
                typingReturnMode = null
                automaticPanel = false
                if (mode != SecondScreenMode.NONE) SessionPrefs.setSecondScreenPanel(this@SessionActivity, mode.id)
                selectSecondScreenMode(mode)
            },
            onSecondScreenDisplay = ::selectSecondScreenDisplay,
            pipSupported = com.droiddeck.launcher.session.SessionPipController.supported(this@SessionActivity),
            pipAutoEnter = pipAutoEnter,
            onPip = { pip.enter() },
            onPause = ::pauseNow,
            onPipAutoEnter = { on ->
                SessionPrefs.setPipAutoEnter(this@SessionActivity, on)
                pipAutoEnter = on
                pip.refresh(true)
            },
            unfoldedControls = unfoldedControls,
            onUnfoldedControls = ::chooseUnfoldedControls,
            adaptiveSticks = adaptiveSticks.takeIf {
                unfoldedPanel != null || oscMode != SessionPrefs.OSC_NEVER && oscMode != SessionPrefs.OSC_STEAM_QAM && !steamTouchInUse
            },
            onAdaptiveSticks = { on ->
                primaryInputLayout?.let { com.droiddeck.launcher.input.InputLibraries.setAdaptiveSticks(this@SessionActivity, it.id, on) }
                refreshInputProfile()
            },
            quickButtons = quickButtons.takeIf {
                unfoldedPanel != null || oscMode != SessionPrefs.OSC_NEVER && !steamTouchInUse
            }.orEmpty(),
            onQuickButton = { button, on ->
                primaryInputLayout?.let { com.droiddeck.launcher.input.InputLibraries.setQuickButton(this@SessionActivity, it.id, button, on) }
                refreshInputProfile()
                updateOnScreenControls()
            },
            unfoldedControlsWithController = unfoldedControlsWithController,
            onUnfoldedControlsWithController = ::chooseUnfoldedControlsWithController,
            onBackground = { drawerOpen = false; pip.background(); moveTaskToBack(true) },
            onShareLogs = { drawerOpen = false; shareCurrentSessionLogs() },
            onStop = { drawerOpen = false; SessionService.stop(this@SessionActivity); finish() },
            onStopFrom = { _ ->
                drawerOpen = false
                SessionService.stop(this@SessionActivity)
                finish()
            },
            onClose = { drawerOpen = false },
            onDismissScreen = if (docked) ({ selectSecondScreenMode(SecondScreenMode.NONE) }) else null,
            components = drawerComponents,
            onComponentsRefresh = {
                refreshDrawerComponents()
                drawerComponentMenu.refreshComponentCatalog(force = false)
            },
            componentCatalog = drawerComponentMenu.compCatalog,
            componentCatalogAt = drawerComponentMenu.compCatalogAt,
            componentCatalogChecking = drawerComponentMenu.compChecking,
            componentDownloads = drawerComponentMenu.compDownloads,
            componentDownloadRevision = drawerComponentMenu.compDownloadRevision,
            onComponentCatalogRefresh = { drawerComponentMenu.refreshComponentCatalog() },
            onComponentDownload = drawerComponentMenu::downloadComponent,
            gameProfiles = drawerGameProfileRefresh.data?.profiles.orEmpty(),
            selectedGameProfileId = drawerGameProfileId,
            runningGame = gestureGame,
            selectedGameProfile = drawerGameProfileRefresh.data
                ?.takeIf { it.selectedAppId == drawerGameProfileId }?.profile,
            gameProfilesLoaded = drawerGameProfileRefresh.loaded,
            gameProfileRefreshFailed = drawerGameProfileRefresh.failed,
            onSelectedGameProfile = ::selectDrawerGameProfile,
            onGameProfilesPageOpened = {
                drawerGameProfileFollowState.resumeFollowingSteam()
                drawerGameInventoryRevision++
            },
            onSelectedGameProfileRefresh = ::refreshDrawerGameProfile,
            gameFexPresetSaving = drawerGameFexPresetSaving,
            onGameFexPreset = ::setDrawerGameFexPreset,
            gameNoSteamSaving = drawerGameNoSteamSaving,
            onGameNoSteam = ::setDrawerGameNoSteam,
            onComponentSwap = { pid, comp, value -> swapDrawerComponent(pid, comp, value) },
            onGameComponent = ::setDrawerGameComponent,
            defaultProtonId = drawerDefaultProton,
            onDefaultProton = ::chooseDrawerDefaultProton,
            onGameProton = ::setDrawerGameProton,
        ))
    }

    private fun sendSteamGuide() {
        drawerOpen = false
        padBridge?.triggerSteamMenu()
    }

    private fun triggerSteamQam() {
        drawerOpen = false
        padBridge?.triggerQam()
    }

    private fun pasteIntoSession() {
        if (!CompositorHost.isStarted) return
        val republished = sessionClipboard.refresh()
        Log.i(TAG, "session paste: Ctrl+V into the guest (Android clipboard republished=$republished)")
        val ctrlV = Runnable { GuestText.chord(GuestText.KEY_LEFTCTRL, GuestText.KEY_V) { code, down -> sendGuestKey(code, down, PASTE_OWNER) } }
        // The guest's droiddeck-clipboard takes new text over on an inotify event; a Ctrl+V sent first pastes the old text.
        if (republished) uiHandler.postDelayed(ctrlV, PASTE_SETTLE_MS) else ctrlV.run()
    }

    private fun openSignInSheet() {
        keyboard?.hide()
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val account = android.widget.EditText(this).apply {
            setHint(R.string.signin_sheet_account)
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setAutofillHints(View.AUTOFILL_HINT_USERNAME)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
        }
        val password = android.widget.EditText(this).apply {
            setHint(R.string.signin_sheet_password)
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setAutofillHints(View.AUTOFILL_HINT_PASSWORD)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
        }
        val form = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(android.widget.TextView(this@SessionActivity).apply { setText(R.string.signin_sheet_note) })
            addView(account)
            addView(password)
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle(R.string.signin_sheet_title)
            .setView(form)
            .setPositiveButton(R.string.signin_sheet_type) { _, _ ->
                val typedAccount = CharArray(account.length()).also { account.text.getChars(0, it.size, it, 0) }
                val typedPassword = CharArray(password.length()).also { password.text.getChars(0, it.size, it, 0) }
                account.text.clear()
                password.text.clear()
                // Typed once the session window has focus again, so the keys reach the field Steam had focused.
                uiHandler.postDelayed({ typeSignIn(typedAccount, typedPassword) }, SIGN_IN_TYPE_DELAY_MS)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.window?.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener {
            account.text.clear()
            password.text.clear()
            runCatching { getSystemService(android.view.autofill.AutofillManager::class.java)?.cancel() }
        }
        dialog.show()
        account.requestFocus()
    }

    private fun typeSignIn(account: CharArray, password: CharArray) {
        try {
            if (!CompositorHost.isStarted || pipUi) {
                Log.i(TAG, "sign-in sheet: nothing typed, the session is not showing")
                return
            }
            val skipped = GuestText.signIn(java.nio.CharBuffer.wrap(account), java.nio.CharBuffer.wrap(password)) { code, down ->
                sendGuestKey(code, down, PASTE_OWNER)
            }
            Log.i(TAG, "sign-in sheet: typed account=${account.isNotEmpty()} password=${password.isNotEmpty()} untypable=$skipped")
            if (skipped > 0) Toast.makeText(this, getString(R.string.signin_sheet_skipped, skipped), Toast.LENGTH_LONG).show()
        } finally {
            account.fill('\u0000')
            password.fill('\u0000')
        }
    }

    private fun togglePcKeyboard() {
        drawerOpen = false
        keyboard?.hide()
        onScreenControls?.releaseAll()
        bottomInputControls?.releaseAll()
        pcKeyboardOpen = !pcKeyboardOpen
    }

    private fun updateControllerPrefs(change: () -> Unit) {
        change()
        controllerSettings = ControllerPrefs.read(this)
        onScreenControls?.reload()
    }

    private fun routeBackAction() {
        pendingBackAction?.let { pending ->
            uiHandler.removeCallbacks(pending)
            pendingBackAction = null
            performBackAction(double = true)
            return
        }
        val pending = Runnable {
            pendingBackAction = null
            performBackAction(double = false)
        }
        pendingBackAction = pending
        uiHandler.postDelayed(pending, backDoubleTapMs.toLong())
    }

    private fun performBackAction(double: Boolean) {
        val isSteam = SessionState.mode == SessionService.MODE_STEAM
        val opensQam = isSteam && (double xor backActionsInverted)
        if (opensQam) triggerSteamQam() else drawerOpen = !drawerOpen
    }

    private fun refreshDrawerComponents() {
        Thread({
            val applied = runCatching { ComponentsManager.applyQueued(this) }.getOrDefault(emptyList())
            val snap = runCatching { ComponentsManager.snapshot(this) }.getOrNull()
            val chosen = snap?.let { s -> runCatching { ProtonDefault.selectedId(this, s.protons.map { it.proton }) }.getOrNull() }
            uiHandler.post {
                drawerComponents = snap
                drawerDefaultProton = chosen
                if (applied.isNotEmpty()) android.widget.Toast.makeText(this, getString(R.string.main_applied, applied.joinToString(", ")), android.widget.Toast.LENGTH_LONG).show()
            }
        }, "drawer-components").start()
    }

    private fun selectDrawerGameProfile(appId: Long?) {
        drawerGameProfileFollowState.selectManually()
        drawerGameProfileId = appId
        drawerGameProfileRefresh = drawerGameProfileRefresh.retrying()
        readDrawerTextureFiltering(appId)
        refreshDrawerGameProfile()
    }

    private fun readDrawerTextureFiltering(appId: Long?) {
        val choice = appId?.let { SessionPrefs.gameTextureFiltering(this, it.toString()) }
        drawerTextureAnisotropy = choice?.anisotropy
        drawerTextureLodBias = choice?.lodBias
    }

    private fun refreshDrawerGameProfile() {
        val refresh = DrawerGameProfileRefresh(
            drawerGameProfileFollowState.followsSteam,
            drawerGameProfileId,
            drawerGameInventoryRevision,
        )
        if (!drawerGameProfileRefreshes.submit(refresh)) return
        Thread({
            var request = drawerGameProfileRefreshes.takeLatest()
            while (request != null) {
                val current = request
                val result = resolveDrawerGameProfileRefresh(current.value)
                uiHandler.post {
                    if (!drawerGameProfileRefreshes.isLatest(current)) return@post
                    applyDrawerGameProfileRefresh(current.value, result)
                }
                request = drawerGameProfileRefreshes.takeLatest()
            }
        }, "drawer-game-profile").start()
    }

    private fun resolveDrawerGameProfileRefresh(
        refresh: DrawerGameProfileRefresh,
    ): DrawerGameProfileResult {
        return try {
            val games = drawerGameInventory.get(refresh.inventoryRevision) { Library.launchableGames(this) }
            val options = games.mapNotNull { game ->
                game.profileKey.toLongOrNull()?.let { it to game.name }
            }.sortedBy { it.second.lowercase() }
            val installedAppIds = options.mapTo(mutableSetOf()) { it.first }
            val selectedAppId = if (refresh.followsSteam) {
                val activeAppId = AgentGuest.activeSteamAppId(this, installedAppIds)
                val selectedSteamAppId = runCatching { AgentGuest.selectedSteamAppId(this) }
                AgentGuest.selectedOrActiveInstalledSteamAppId(selectedSteamAppId, activeAppId, installedAppIds)
                    ?: SessionState.gameId?.toLongOrNull()
                    ?: refresh.requestedAppId
            } else {
                refresh.requestedAppId
            }
            val profile = selectedAppId?.let { resolveDrawerGameProfile(it, games) }
            DrawerGameProfileResult(options, selectedAppId, profile)
        } catch (error: Exception) {
            DrawerGameProfileResult(emptyList(), refresh.requestedAppId, null, error)
        }
    }

    private fun applyDrawerGameProfileRefresh(
        refresh: DrawerGameProfileRefresh,
        result: DrawerGameProfileResult,
    ) {
        if (result.error != null) {
            if (!drawerGameProfileRefresh.failed) {
                Log.w(TAG, "Could not refresh the selected game profile", result.error)
            }
            drawerGameProfileRefresh = drawerGameProfileRefresh.failed()
            return
        }
        drawerGameProfileRefresh = drawerGameProfileRefresh.succeeded(result)
        if (refresh.followsSteam) {
            if (drawerGameProfileFollowState.followsSteam) {
                drawerGameProfileId = result.selectedAppId
                readDrawerTextureFiltering(result.selectedAppId)
            }
        }
    }

    private fun resolveDrawerGameProfile(
        selectedAppId: Long,
        games: List<Library.SteamGame>,
    ): SelectedGameProfile? {
        val game = games.firstOrNull { it.profileKey == selectedAppId.toString() } ?: return null
        val snapshot = drawerComponents ?: ComponentsManager.snapshot(this)
        val protons = snapshot.protons.map { it.proton }
        val gameChoice = ProtonDefault.gameChoice(this, game.profileKey)
        return SelectedGameProfile.resolve(
            selectedAppId = selectedAppId,
            games = games,
            generalFexPreset = SessionPrefs.fexPreset(this),
            environment = GameEnvironmentStore.read(this),
            snapshot = snapshot,
            generalProtonId = ProtonDefault.selectedId(this, protons),
            gameProtonChoice = gameChoice,
            gameProtonId = ProtonDefault.gameSelectedId(this, game.profileKey, protons),
            gameComponents = ComponentsManager.gameComponents(this, game.profileKey),
            gameWindowsComponents = WinComponents.picks(this, game.profileKey),
        )
    }

    private fun swapDrawerComponent(protonId: String, comp: String, value: String) {
        Thread({
            val message = runCatching {
                val snap = ComponentsManager.snapshot(this)
                val queued = snap.protons.firstOrNull { it.proton.id == protonId }?.components?.get(comp)?.queued
                val active = snap.protons.firstOrNull { it.proton.id == protonId }?.components?.get(comp)?.activeFile
                val build = snap.protons.firstOrNull { it.proton.id == protonId }?.proton?.version?.let(ComponentsManager::safeName)
                val current = active ?: "orig:$build"
                if (queued != null && value == current) {
                    ComponentsManager.cancelQueued(this, protonId, comp); getString(R.string.comp_swap_cancelled)
                } else if (value.startsWith("orig:")) ComponentsManager.restore(this, protonId, comp, value.removePrefix("orig:"))
                else ComponentsManager.swap(this, protonId, value)
            }.getOrElse { e -> getString(R.string.session_swap_failed, e.message ?: e.javaClass.simpleName) }
            uiHandler.post {
                android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
                refreshDrawerComponents()
            }
        }, "drawer-components-swap").start()
    }

    private fun setDrawerGameComponent(appId: Long, comp: String, file: String?) {
        val name = drawerGameProfileRefresh.data?.profiles?.firstOrNull { it.first == appId }?.second ?: appId.toString()
        Thread({
            val message = runCatching {
                ComponentsManager.setGameComponent(this, appId.toString(), comp, file)
                getString(R.string.comp_game_saved_next, name)
            }.getOrElse { e ->
                getString(R.string.session_profile_save_failed, e.message ?: e.javaClass.simpleName)
            }
            uiHandler.post {
                android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
                refreshDrawerComponents()
                refreshDrawerGameProfile()
            }
        }, "drawer-game-component").start()
    }

    private fun chooseDrawerDefaultProton(protonId: String) {
        val proton = drawerComponents?.protons?.firstOrNull { it.proton.id == protonId }?.proton ?: return
        drawerDefaultProton = protonId
        Thread({
            val message = runCatching {
                when (ProtonDefault.request(this, proton)) {
                    ProtonDefault.Outcome.LIVE -> getString(R.string.comp_default_live, proton.name)
                    ProtonDefault.Outcome.NEXT_START -> getString(R.string.comp_default_next, proton.name)
                    ProtonDefault.Outcome.NOT_RUNNABLE -> getString(R.string.comp_default_not_runnable, proton.name)
                }
            }.getOrElse { e -> getString(R.string.comp_default_failed, e.message ?: e.javaClass.simpleName) }
            uiHandler.post {
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                refreshDrawerComponents()
                refreshDrawerGameProfile()
            }
        }, "drawer-default-proton").start()
    }

    private fun setDrawerGameProton(appId: Long, protonId: String?) {
        val name = drawerGameProfileRefresh.data?.profiles?.firstOrNull { it.first == appId }?.second ?: appId.toString()
        val proton = protonId?.let { id -> drawerComponents?.protons?.firstOrNull { it.proton.id == id }?.proton ?: return }
        Thread({
            val message = runCatching {
                getString(
                    when (ProtonDefault.requestGame(this, appId.toString(), proton)) {
                        ProtonDefault.Outcome.LIVE -> R.string.comp_game_proton_live
                        ProtonDefault.Outcome.NEXT_START -> R.string.comp_game_proton_next
                        ProtonDefault.Outcome.NOT_RUNNABLE -> R.string.comp_game_proton_not_runnable
                    },
                    name,
                )
            }.getOrElse { e -> getString(R.string.session_profile_save_failed, e.message ?: e.javaClass.simpleName) }
            uiHandler.post {
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                refreshDrawerGameProfile()
            }
        }, "drawer-game-proton").start()
    }

    private fun setDrawerGameFexPreset(appId: Long, preset: String?) {
        if (drawerGameFexPresetSaving) return
        drawerGameFexPresetSaving = true
        val name = drawerGameProfileRefresh.data?.profiles?.firstOrNull { it.first == appId }?.second ?: appId.toString()
        Thread({
            val message = try {
                GameEnvironmentStore.setGameFexPreset(this, appId.toString(), preset)
                getString(R.string.comp_game_saved_next, name)
            } catch (error: Exception) {
                Log.w(TAG, "Could not save the game FEX preset for $appId", error)
                getString(R.string.session_profile_save_failed, error.message ?: error.javaClass.simpleName)
            }
            uiHandler.post {
                drawerGameFexPresetSaving = false
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                refreshDrawerGameProfile()
            }
        }, "drawer-game-fex-preset").start()
    }

    private fun setDrawerGameNoSteam(appId: Long, on: Boolean) {
        if (drawerGameNoSteamSaving) return
        drawerGameNoSteamSaving = true
        val name = drawerGameProfileRefresh.data?.profiles?.firstOrNull { it.first == appId }?.second ?: appId.toString()
        Thread({
            val message = try {
                GameEnvironmentStore.setGameNoSteam(this, appId.toString(), on)
                getString(R.string.comp_game_saved_next, name)
            } catch (error: Exception) {
                Log.w(TAG, "Could not save Start without Steam for $appId", error)
                getString(R.string.session_profile_save_failed, error.message ?: error.javaClass.simpleName)
            }
            uiHandler.post {
                drawerGameNoSteamSaving = false
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                refreshDrawerGameProfile()
            }
        }, "drawer-game-no-steam").start()
    }

    private fun loadingMode(): String =
        if (SessionState.running) SessionState.mode
        else intent.getStringExtra(SessionService.EXTRA_MODE) ?: SessionService.MODE_STEAM

    private fun pausedTitle(): String = when (SessionState.mode) {
        SessionService.MODE_RUN -> com.droiddeck.launcher.frontend.Library.nameForProgram(SessionState.program)
            ?.let { getString(R.string.session_named_paused, it) } ?: getString(R.string.session_program_paused)
        else -> getString(R.string.load_steam_paused)
    }

    private fun loadingTitle(): String = when (loadingMode()) {
        SessionService.MODE_RUN -> {
            val program = if (SessionState.running) SessionState.program else intent.getStringExtra(SessionService.EXTRA_PROGRAM)
            com.droiddeck.launcher.frontend.Library.nameForProgram(program)?.let { getString(R.string.session_starting_named, it) }
                ?: getString(R.string.session_starting_program)
        }
        else -> if (com.droiddeck.launcher.session.SessionPrefs.activeSteamClientArch(this) == "x86_64") getString(R.string.load_starting_steam_x64)
            else getString(R.string.load_starting_steam)
    }

    private fun exportHudDiagnostics() {
        uiScope.launch {
            val file = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { hud.exportDiagnostics() }
            android.widget.Toast.makeText(this@SessionActivity,
                if (file != null) getString(R.string.hud_export_done, file.path) else getString(R.string.hud_export_failed),
                android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun shareCurrentSessionLogs() {
        val folder = SessionPaths.current() ?: SessionPaths.lastEnded()
        if (folder == null || !folder.isDirectory) {
            Toast.makeText(this, R.string.session_no_logs, Toast.LENGTH_LONG).show()
            return
        }
        if (com.droiddeck.launcher.session.EnhancedDiagnostics.isActive(this, folder)) {
            SessionLogShare.prepareEnhanced(this, { folder }) { zips ->
                if (zips.isEmpty()) {
                    Toast.makeText(this, R.string.session_logs_archive_failed, Toast.LENGTH_LONG).show()
                } else runCatching { shareEnhancedArchives(zips) }
                    .onFailure {
                        Log.w(TAG, "could not share current session logs", it)
                        Toast.makeText(this, R.string.session_logs_share_failed, Toast.LENGTH_LONG).show()
                    }
            }
        } else SessionLogShare.prepare(this, { folder }) { zip ->
            if (zip == null) {
                Toast.makeText(this, R.string.session_logs_archive_failed, Toast.LENGTH_LONG).show()
            } else {
                runCatching { startActivity(SessionLogShare.shareIntent(this, zip)) }
                    .onFailure {
                        Log.w(TAG, "could not share current session logs", it)
                        Toast.makeText(this, R.string.session_logs_share_failed, Toast.LENGTH_LONG).show()
                    }
            }
        }
    }

    private fun shareEnhancedArchives(zips: List<File>) {
        val choices = zips.map { zip ->
            val label = when {
                zip.name.endsWith("-session.zip") -> getString(R.string.diagnostics_share_session)
                zip.name.endsWith("-graphics.zip") -> getString(R.string.diagnostics_share_graphics)
                else -> getString(R.string.diagnostics_share_games)
            }
            label to listOf(zip)
        } + (getString(R.string.diagnostics_share_all) to zips)
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.diagnostics_share_title)
            .setItems(choices.map { it.first }.toTypedArray()) { _, which ->
                val selected = choices[which].second
                runCatching {
                    startActivity(if (selected.size == 1) SessionLogShare.shareIntent(this, selected.single())
                        else SessionLogShare.shareEnhancedIntent(this, selected))
                }.onFailure {
                    Log.w(TAG, "could not share current session logs", it)
                    Toast.makeText(this, R.string.session_logs_share_failed, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun readPrefs() {
        pipAutoEnter = SessionPrefs.pipAutoEnter(this)
        unfoldedControls = SessionPrefs.unfoldedControls(this)
        unfoldedControlsWithController = SessionPrefs.unfoldedControlsWithController(this)
        picturePosition = SessionPrefs.picturePosition(this)
        hudOn = SessionPrefs.hudEnabled(this)
        hudConfig = DroidDeckHudConfig.load(this)
        hudColor = SessionPrefs.hudColor(this)
        hudOpacity = SessionPrefs.hudOpacity(this)
        upscaler = SessionPrefs.upscaler(this)
        upscaleSharpness = SessionPrefs.upscaleSharpness(this)
        effects = SessionPrefs.screenEffects(this)
        textureAnisotropy = SessionPrefs.textureAnisotropy(this)
        textureLodBias = SessionPrefs.textureLodBias(this)
        val nextTouchMode = SessionPrefs.touchMode(this)
        if (touchMode != nextTouchMode) {
            if (::touchpad.isInitialized) touchpad.cancel()
            if (::directTouchHold.isInitialized) directTouchHold.cancel()
                if (CompositorHost.isStarted) {
                WaylandCompositor.nativeSendTouch(3, -1, 0, 0)
                listOf(PointerGestures.BTN_LEFT, PointerGestures.BTN_RIGHT, PointerGestures.BTN_MIDDLE).forEach {
                    heldButtons.set(1, it, false)
                }
            }
            if (nextTouchMode == SessionPrefs.TOUCH_OFF || !usingTouchpad()) cursorVisible = false
        }
        touchMode = nextTouchMode
        val nextRoutedTouchMode = effectiveTouchMode()
        if (routedTouchMode != nextRoutedTouchMode) gestureTouchStreamGate.reset()
        routedTouchMode = nextRoutedTouchMode
        requestRelativeMouse()
        frameGen = FrameGen.mode(this)
        fexPreset = SessionPrefs.fexPreset(this)
        suspendPolicy = SessionPrefs.suspendPolicy(this, SessionState.mode)
        steamDownloadsInBackground = SessionPrefs.steamDownloadsInBackground(this)
        oscMode = SessionPrefs.oscMode(this)
        backHold = SessionPrefs.backHold(this)
        backActionsInverted = SessionPrefs.backActionsInverted(this)
        physicalShortcuts.bindings = PhysicalShortcuts.read(this)
        backDoubleTapMs = SessionPrefs.backDoubleTapMs(this)
        lowLatency = SessionPrefs.lowLatency(this)
        evdevMouseOn = SessionPrefs.evdevMouse(this)
        if (!evdevMouseOn) releaseEvdevMouse()
        directCursorOn = SessionPrefs.directCursor(this)
        padType = SessionPrefs.steamController(this)
    }


    private var localInstalling = false
    private val installingRuntime get() = localInstalling || SessionState.installing != null
    private var repairOffered by mutableStateOf(false)

    private fun installThenStart(runtime: Boolean, proton: Boolean = false, resume: Boolean = false) {
        if (SessionState.stopRequested) return
        val worker = Any()
        activeInstallWorker = worker
        localInstalling = true
        SessionState.installing = if (runtime) "runtime" else if (resume) "package" else "proton"
        SessionEvents.transition(
            SessionPhase.INSTALLING_RUNTIME,
            "${SessionState.installing}.installing",
            mapOf("component" to SessionState.installing),
        )
        val first = if (runtime || resume) RUNTIME_LINES else PROTON_LINES
        loading.say(getString(first.downloading), first.topic, readable = true)
        loading.percent = -1
        Thread({
            var failedComponent: String? = null
            var problem: String? = null
            if (runtime) {
                problem = installRuntime()
                if (problem == null) SessionEvents.record("runtime.ready") else failedComponent = "runtime"
            }
            if (problem == null && resume && !SessionState.stopRequested) {
                if (activeInstallWorker === worker) SessionState.installing = "package"
                SessionEvents.transition(SessionPhase.INSTALLING_RUNTIME, "package.resuming", mapOf("component" to "package"))
                val cancellation = com.droiddeck.launcher.core.Downloader.Cancellation { SessionState.stopRequested }
                SessionState.installCancellation = cancellation
                problem = try {
                    com.droiddeck.launcher.runtime.PackageCatalog.resumeInterrupted(this, cancellation, progressAsIs())
                        ?.let { getString(R.string.session_package_resume_failed, it) }
                } finally {
                    if (SessionState.installCancellation === cancellation) SessionState.installCancellation = null
                }
                if (problem == null) SessionEvents.record("package.ready") else failedComponent = "package"
            }
            if (problem == null && proton && !SessionState.stopRequested) {
                if (activeInstallWorker === worker) SessionState.installing = "proton"
                SessionEvents.transition(SessionPhase.INSTALLING_RUNTIME, "proton.installing", mapOf("component" to "proton"))
                val protonProblem = installProton()
                if (protonProblem == null) SessionEvents.record("proton.ready")
                else SessionEvents.record("proton.skipped", mapOf("reason" to protonProblem))
            }
            uiHandler.post {
                localInstalling = false
                if (activeInstallWorker === worker) {
                    activeInstallWorker = null
                    SessionState.installing = null
                }
                if (SessionState.stopRequested) {
                    if (activeInstallWorker == null) SessionState.stopRequested = false
                    SessionEvents.transition(SessionPhase.IDLE, "session.cancelled")
                    collectStartArtifacts("session start cancelled")
                    finish()
                    return@post
                }
                if (problem != null) {
                    val code = if (failedComponent == "runtime") "RUNTIME_INSTALL_FAILED" else "PACKAGE_RESUME_FAILED"
                    SessionEvents.fail(code, problem)
                    collectStartArtifacts("session start failed")
                    loading.showEnded(problem)
                    focusEndedScreen()
                    return@post
                }
                loading.percent = -1
                loading.say(getString(R.string.session_starting_session), LoadingState.Topic.SESSION, readable = false)
                outputHolder().let { if (it.surface?.isValid == true) surfaceCreated(it) }
            }
        }, "runtime-install").start()
    }

    private fun collectStartArtifacts(reason: String) {
        val dir = SessionPaths.take() ?: return
        val appContext = applicationContext
        Thread({
            SessionArtifacts.collect(appContext, dir, reason)
            SessionPaths.release(appContext, dir)
        }, "session-failure-artifacts").start()
    }

    private class PackageLines(
        val downloading: Int, val downloadingMb: Int, val checking: Int, val unpacking: Int,
        val topic: LoadingState.Topic, val checkingReadable: Boolean,
    )

    private fun progressFor(what: PackageLines, mb: Long) = object : com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.ProgressListener {
        override fun onProgress(stage: String, percent: Int) =
            onProgress(com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.Step.OTHER, stage, percent)

        override fun onProgress(step: com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.Step, stage: String, percent: Int) {
            uiHandler.post {
                loading.percent = percent
                when (step) {
                    com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.Step.DOWNLOADING -> loading.say(
                        if (percent >= 0 && mb > 0) getString(what.downloadingMb, percent * mb / 100, mb) else getString(what.downloading),
                        what.topic, readable = true,
                    )
                    com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.Step.VERIFYING ->
                        loading.say(getString(what.checking), what.topic, what.checkingReadable)
                    else -> loading.say(getString(what.unpacking), what.topic, readable = true)
                }
            }
        }
    }

    private fun progressAsIs() = com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.ProgressListener { stage, percent ->
        uiHandler.post {
            loading.percent = percent
            loading.say(stage, LoadingState.Topic.RUNTIME, readable = true)
        }
    }

    private fun installRuntime(): String? {
        val release = com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.fetchRelease()
            ?: return getString(R.string.session_runtime_catalog_unreachable)
        runCatching { com.droiddeck.launcher.runtime.RuntimeInstallService.start(this, release) }
        val ok = com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.install(this, release,
            progressFor(RUNTIME_LINES, release.size / 1_000_000))
        return if (ok) null else getString(R.string.session_runtime_install_failed)
    }

    private fun installProton(): String? {
        uiHandler.post { loading.percent = -1; loading.say(getString(PROTON_LINES.downloading), PROTON_LINES.topic, readable = true) }
        val catalog = com.droiddeck.launcher.runtime.PackageCatalog
        val cancellation = com.droiddeck.launcher.core.Downloader.Cancellation { SessionState.stopRequested }
        SessionState.installCancellation = cancellation
        return try {
            val entry = catalog.fetch(catalog.STEAM_SEED_URL, cancellation)?.firstOrNull { it.id == catalog.PROTON_SEED_ID }
                ?: return if (cancellation.asBoolean) "cancelled" else "catalog unreachable"
            catalog.install(this, entry, cancellation, progressFor(PROTON_LINES, entry.size / 1_000_000))
        } finally {
            if (SessionState.installCancellation === cancellation) SessionState.installCancellation = null
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (holder !== outputHolder()) return
        if (installingRuntime || SessionState.stopRequested || ended) return
        if (!SessionState.running) {
            SessionEvents.transition(SessionPhase.STARTING_COMPOSITOR, "compositor.starting")
        }
        val runtimeDir = File(filesDir, ".wayland-rt").apply { mkdirs() }
        FileUtils.copyAsset(this, "wayland/keymap.xkb", File(runtimeDir, "keymap.xkb"))

        val turnip = TurnipDriver(this)
        com.droiddeck.launcher.gpu.DriverSetupLog.write(this, "surface.driver-setup")
        if (!CompositorHost.isStarted) {
            CompositorHost.displayChoice = SessionPrefs.androidDriver(this)
            com.droiddeck.launcher.gpu.AutoDriverTrial.displayStarting(this, SessionPrefs.androidDriver(this))
        }
        val driverId = if (CompositorHost.isStarted) null else turnip.install()

        val previous = SessionState.outputSize
        val live = windowOutputSize(holder.surfaceFrame.width(), holder.surfaceFrame.height())
        val size = live ?: if (SessionState.running) previous else outputSize()
        SessionState.outputSize = size
        if (!SessionState.running) SessionState.refreshHz = refreshHz(holder)
        val panel = panelBounds()
        SessionState.upscaleRatio = maxOf(panel.width(), panel.height()).toFloat() / maxOf(size.first, size.second).coerceAtLeast(1)
        Thread({
            runCatching { GameEnvironmentStore.publish(this) }
                .onFailure { Log.e(TAG, "Could not update game environment", it) }
        }, "game-env-publish").start()
        WaylandCompositor.nativeSetScaleMode(SCALE_FIT, ALIGN_CENTER)
        WaylandCompositor.nativeSetUpscaler(SessionPrefs.upscaler(this))
        WaylandCompositor.nativeSetUpscaleSharpness(SessionPrefs.upscaleSharpness(this))
        SessionPrefs.screenEffects(this).push(SessionPrefs.upscaler(this))
        if (!SessionState.running) {
            val waylandLog = File(SessionPaths.beginOrCurrent(this), "wayland.log")
            WaylandCompositor.setSessionLogFile(waylandLog)
            try {
                android.system.Os.setenv("BL_WAYLAND_LOG", waylandLog.path, true)
            } catch (e: Exception) {
                Log.w(TAG, "could not point the compositor's log at $waylandLog", e)
            }
        }
        if (!CompositorHost.isStarted) {
            val mode = SessionPrefs.prefMode(intent.getStringExtra(SessionService.EXTRA_MODE) ?: SessionService.MODE_STEAM)
            val probe = HdrSupport.probe(this)
            WaylandCompositor.nativeSetHdrDisplay(
                probe.displayId, probe.name, probe.formats, probe.hdr10,
                probe.maxLuminance, probe.maxAverageLuminance, probe.minLuminance,
                probe.ratioAvailable, probe.ratio, Build.VERSION.SDK_INT,
            )
            val wanted = SessionPrefs.hdr(this, mode)
            val on = wanted && probe.reason == null
            SessionState.hdr = on
            if (on) {
                try { android.system.Os.setenv("DROIDDECK_WAYLAND_HDR", "1", true) } catch (e: Exception) { Log.w(TAG, "DROIDDECK_WAYLAND_HDR", e) }
                WaylandCompositor.nativeSetZeroCopy(true)
            }
            WaylandCompositor.nativeSetHdrRequest(
                if (on) WaylandCompositor.HDR_MODE_ON else WaylandCompositor.HDR_MODE_OFF,
                "$mode session settings" + (if (wanted && !on) " (refused: ${probe.reason})" else ""),
                on, on,
            )
            Log.i(TAG, "hdr: " + (if (on) "on" else if (wanted) "wanted but ${probe.reason}" else "off") + " · display ${probe.formats.ifEmpty { "SDR" }}")
        }
        com.droiddeck.launcher.gpu.DriverSetupLog.write(this, "compositor.start driver=$driverId")
        CompositorHost.startOrAttach(
            this, holder.surface, runtimeDir.path,
            driverId?.let { turnip.driverPath(it) }, driverId?.let { turnip.libraryName(it) },
            applicationInfo.nativeLibraryDir, size.first, size.second, refreshHz(holder), outputFpsLimit(),
        )
        onOutputAttached(holder)
        if (SessionState.running && size != previous) {
            Log.i(TAG, "output resized: ${previous.first}x${previous.second} -> ${size.first}x${size.second} on a new surface")
            WaylandCompositor.nativeResizeOutput(size.first, size.second)
        }
        if (!SessionState.running) SessionEvents.record("compositor.started")
        if (!SessionState.running) {
            SessionEvents.transition(SessionPhase.STARTING_GUEST, "guest.starting")
            SessionService.start(
                this, intent.getStringExtra(SessionService.EXTRA_MODE) ?: SessionService.MODE_STEAM,
                intent.getStringExtra(SessionService.EXTRA_PROGRAM),
                intent.getStringExtra(SessionService.EXTRA_STEAM_UI),
                intent.getStringExtra(SessionService.EXTRA_STEAM_URL),
                intent.getStringArrayExtra(SessionService.EXTRA_PROGRAM_ARGS),
                intent.getStringExtra(SessionService.EXTRA_GAME_ID),
                sessionActivityDisplayId,
            )
        }
        applyFrameGen()
        applyGameAlignment()
    }

    private var surfaceW = 0
    private var surfaceH = 0

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (holder !== outputHolder()) return
        val resized = surfaceW != 0 && (width != surfaceW || height != surfaceH)
        surfaceW = width
        surfaceH = height
        if (resized) {
            cancelTouchGestures()
            Log.i(TAG, "surface resized to ${width}x$height - rebinding the compositor")
            CompositorHost.resize(holder.surface) { applyFrameGen() }
            resizeOutputForWindow(width, height)
        }
    }

    private fun windowOutputSize(width: Int, height: Int): Pair<Int, Int>? {
        if (width <= 0 || height <= 0 || isInPictureInPictureMode) return null
        if (bottomGame != null) return when {
            SessionState.followScreen ->
                com.droiddeck.launcher.session.SessionDisplay.followSize(width, height, false, SessionState.followScale)
            resolutionChoice() == com.droiddeck.launcher.session.SessionDisplay.MATCH_SCREEN ->
                (width and 1.inv()) to (height and 1.inv())
            else -> null
        }
        return if (SessionState.followScreen)
            com.droiddeck.launcher.session.SessionDisplay.followSize(width, height, controlsBelowWanted(), SessionState.followScale)
        else outputSize()
    }

    private fun resizeOutputForWindow(width: Int, height: Int) {
        if (!CompositorHost.isStarted) return
        val size = windowOutputSize(width, height) ?: return
        if (size == SessionState.outputSize) return
        Log.i(TAG, "output resized: ${SessionState.outputSize.first}x${SessionState.outputSize.second} -> ${size.first}x${size.second}")
        SessionState.outputSize = size
        val panel = panelBounds()
        SessionState.upscaleRatio = maxOf(panel.width(), panel.height()).toFloat() / maxOf(size.first, size.second).coerceAtLeast(1)
        WaylandCompositor.nativeResizeOutput(size.first, size.second)
    }

    private fun followScale(): Float {
        val mode = displayMode()
        val choice = SessionPrefs.resolutionChoice(this, mode, com.droiddeck.launcher.session.SessionDisplay.panelSize(this))
        return com.droiddeck.launcher.session.SessionDisplay.followScale(choice) ?: 1f
    }

    private fun followChoice(): Boolean {
        val mode = displayMode()
        return com.droiddeck.launcher.session.SessionDisplay.isFollow(
            SessionPrefs.resolutionChoice(this, mode, com.droiddeck.launcher.session.SessionDisplay.panelSize(this)))
    }

    private fun applyFollowOrientation(config: android.content.res.Configuration) {
        val wanted = SessionPrefs.windowOrientation(this, SessionState.followScreen, config.smallestScreenWidthDp)
        if (requestedOrientation != wanted) requestedOrientation = wanted
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (refreshActivityDisplayId() && started) {
            SessionService.setActivityDisplay(this, sessionActivityDisplayId)
        }
        cancelTouchGestures()
        applyFollowOrientation(newConfig)
        applyUnfoldedControls()
        resizeOutputForWindow(surfaceW, surfaceH)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (holder !== outputHolder()) return
        cancelOutputTouches()
        surfaceW = 0
        surfaceH = 0
        bottomOutputActive = false
        if (CompositorHost.isStarted) WaylandCompositor.nativeSetCursorComposite(false)
        CompositorHost.detach(holder.surface)
        bottomGame?.takeIf { it.holder === holder }?.let { screen -> uiHandler.post { recoverBottomOutput(screen) } }
    }

    private fun cancelTouchGestures() {
        if (::touchscreenGestures.isInitialized) touchscreenGestures.cancel()
        if (::touchpad.isInitialized) touchpad.cancel()
        if (::directTouchHold.isInitialized) directTouchHold.cancel()
        gesturePointerReady = false
        if (sessionTouchDown) dismissTouch = true
    }

    private fun panelBounds(): android.graphics.Rect = if (Build.VERSION.SDK_INT >= 30) {
        windowManager.maximumWindowMetrics.bounds
    } else {
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        android.graphics.Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
    }

    private fun displayMode(): String = SessionPrefs.prefMode(intent.getStringExtra(SessionService.EXTRA_MODE) ?: SessionService.MODE_STEAM)

    private fun outputSize(): Pair<Int, Int> =
        com.droiddeck.launcher.session.SessionDisplay.resolveChoice(com.droiddeck.launcher.session.SessionDisplay.panelSize(this),
            resolutionChoice(), SessionPrefs.portrait(this) && !controlsBelowWanted())

    private fun resolutionChoice(): String =
        SessionPrefs.resolutionChoice(this, displayMode(), com.droiddeck.launcher.session.SessionDisplay.panelSize(this))

    private fun refreshHz(): Float = refreshHz(null)

    private fun refreshHz(holder: SurfaceHolder?): Float {
        bottomGame?.takeIf { if (holder != null) holder === it.holder else bottomOutputActive }
            ?.hz?.takeIf { it > 1f }?.let { return minOf(it, PerfMode.peakRefreshCap(this)) }
        val display = if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay
        val wanted = window.attributes.preferredDisplayModeId
        val requested = display?.supportedModes?.firstOrNull { wanted != 0 && it.modeId == wanted }?.refreshRate
        val running = display?.refreshRate?.takeIf { it > 1f }
        val hz = listOfNotNull(requested, running).minOrNull() ?: 60f
        val capped = minOf(hz, PerfMode.peakRefreshCap(this))
        return if (capped > 1f) capped else 60f
    }

    private fun outputFpsLimit(): Int = outputFpsLimit(pipUi)

    private fun outputFpsLimit(pip: Boolean): Int =
        SessionPrefs.compositorFpsLimit(if (noSteamSession()) SessionState.fpsLimit else com.droiddeck.launcher.session.GamePacing.holdCap(), pip)

    private fun voteFps(pip: Boolean): Int =
        if (noSteamSession()) outputFpsLimit(pip) else com.droiddeck.launcher.session.GamePacing.vote(outputFpsLimit(pip))

    private var lastGameVote = 0

    private val pacingListener: () -> Unit = { runOnUiThread { applyOutputPacing() } }

    private fun applyOutputPacing() {
        val gameVote = if (noSteamSession()) 0 else com.droiddeck.launcher.session.GamePacing.displayCap()
        if (gameVote != lastGameVote) {
            lastGameVote = gameVote
            Log.i(TAG, if (gameVote > 0) "pacing: display vote $gameVote fps for the game's frame cap, slowest fitting mode"
                else "pacing: display vote back to the session's own")
        }
        Log.i(TAG, "perf: " + PerfMode.apply(this, voteFps(false), lowest = gameVote > 0))
        if (CompositorHost.isStarted) {
            val hz = refreshHz()
            val changed = kotlin.math.abs(SessionState.refreshHz - hz) > 0.1f
            CompositorHost.updatePacing(hz, outputFpsLimit(), voteFps(pipUi))
            if (changed && ::surfaceView.isInitialized) applyFrameGen()
        }
    }

    private fun applyFrameGen() {
        val hz = refreshHz()
        val pip = pipUi
        val request = frameGenRequests.incrementAndGet()
        Thread({
            val problem = synchronized(frameGenRequests) {
                if (request != frameGenRequests.get()) return@Thread
                if (pip) FrameGen.apply(this, FrameGen.Mode.OFF, hz) else FrameGen.apply(this, hz)
            }
            val state = Lossless.state(this)
            runOnUiThread {
                lossless = state
                if (problem != null) Toast.makeText(this, problem, Toast.LENGTH_LONG).show()
            }
        }, "frame-gen").start()
    }

    private fun syncLossless() {
        Thread({
            Lossless.sync(this)
            val state = Lossless.state(this)
            runOnUiThread { lossless = state }
        }, "lossless-sync").start()
    }

    private fun importLossless(dll: File) {
        Thread({
            val message = Lossless.message(this, Lossless.import(this, dll))
            val state = Lossless.state(this)
            runOnUiThread {
                lossless = state
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                if (FrameGen.engine(this) == FrameGen.ENGINE_LSFG) applyFrameGen()
            }
        }, "lossless-import").start()
    }


    private fun watchSession() {
        val handler = Handler(Looper.getMainLooper())
        var ticks = 0
        val loadingStartedAt = SystemClock.elapsedRealtime()
        val poll = object : Runnable {
            override fun run() {
                if (!watching) return
                if (::pip.isInitialized) pip.refresh()
                if (SessionState.takeScreenBack()) {
                    // Wind-down: the person opened something else; go behind it and stop showing over the lock screen.
                    Log.i(TAG, "wind-down: session screen to the back")
                    if (android.os.Build.VERSION.SDK_INT >= 27) {
                        setShowWhenLocked(false)
                        setTurnScreenOn(false)
                    } else {
                        @Suppress("DEPRECATION")
                        window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
                    }
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    moveTaskToBack(true)
                }
                if (SessionState.takeScreenClose()) {
                    // Stop tapped on the notification: close now, as the drawer's Stop does.
                    Log.i(TAG, "closing the session screen: stop from the notification")
                    finish()
                    return
                }
                if (SessionState.stopRequested && !SessionState.running && !installingRuntime &&
                    SessionState.phase != SessionPhase.STOPPING) {
                    SessionState.stopRequested = false
                    SessionEvents.transition(SessionPhase.IDLE, "session.cancelled")
                    collectStartArtifacts("session start cancelled")
                    finish()
                    return
                }
                if (loading.visible && !loading.ended && !SessionState.running && !installingRuntime &&
                    SessionLoadingDecision.shouldReturnToLauncher(
                        loadingStartedAt, SystemClock.elapsedRealtime(), SessionState.running, SessionState.phase)) {
                    finish()
                    return
                }
                if (loading.visible && !loading.ended) {
                    if (!installingRuntime) loading.update(this@SessionActivity, SessionState.logFile)
                    if (ticks++ % 2 == 0) loading.tick()
                }
                handler.postDelayed(this, 500)
            }
        }
        handler.post(poll)
    }

    private fun onSessionEnded(status: Int) {
        ended = true
        if (isInPictureInPictureMode) {
            runOnUiThread { finish() }
            return
        }
        closeSecondScreen(reset = true)
        Thread({
            val hint = sessionExitHint(status)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (status == 0) SessionState.takeRelaunch()?.let { next ->
                    next.putExtra(EXTRA_RETURN_HOME, intent.getBooleanExtra(EXTRA_RETURN_HOME, false))
                    next.putExtra(EXTRA_LINK_TASK, intent.getIntExtra(EXTRA_LINK_TASK, -1))
                    setIntent(next)
                    recreate()
                    return@runOnUiThread
                }
                showEnded(status, hint)
            }
        }, "session-end-hint").start()
    }

    private fun showEnded(status: Int, hint: EndHint?) {
        if (status == 0 && hint?.evenOnSuccess != true) {
            finish()
            return
        }
        val stopped = when (SessionState.mode) {
            SessionService.MODE_RUN -> com.droiddeck.launcher.frontend.Library.nameForProgram(SessionState.program)
                ?.let { getString(R.string.session_ended_named, it) } ?: getString(R.string.session_ended_program)
            else -> getString(R.string.session_ended_named, "Steam")
        }
        repairOffered = hint?.repair == true
        loading.showEnded(
            hint?.text ?: stopped,
            getString(R.string.session_ended_detail, status,
                SessionState.logFile?.path?.let { android.text.BidiFormatter.getInstance().unicodeWrap(it, android.text.TextDirectionHeuristics.LTR) }
                    ?: getString(R.string.session_ended_no_log)),
        )
        focusEndedScreen()
    }

    private fun releasePads() {
        inputMotion.stop()
        physicalInputBindings?.release()
        backQamInput.cancel()
        padBridge?.releaseAll()
    }

    private fun focusEndedScreen() {
        drawerOpen = false
        releasePads()
        uiHandler.post { sessionOverlay.requestFocus() }
    }

    private fun repairRuntime() {
        val again = Intent(intent).putExtra(EXTRA_REPAIR_RUNTIME, true)
        closeAtOnce = true
        finish()
        startActivity(again)
    }

    private fun retrySession() {
        val again = Intent(intent)
        closeAtOnce = true
        finish()
        startActivity(again)
    }

    private class EndHint(val text: String, val evenOnSuccess: Boolean = false, val repair: Boolean = false)

    private fun runtimeDamageHint(): EndHint? {
        val broken = runCatching { com.droiddeck.launcher.runtime.RuntimeHealth.brokenLibraryLinks(this) }.getOrDefault(emptyList())
        if (broken.isEmpty()) return null
        Log.w(TAG, "runtime has ${broken.size} broken library link(s): ${broken.take(8).joinToString()}")
        return EndHint(resources.getQuantityString(R.plurals.session_end_runtime_damaged, broken.size, broken.size, broken.first()), repair = true)
    }

    private fun presentationFault(): String? {
        runCatching { com.droiddeck.launcher.wayland.WaylandCompositor.compositorFault() }.getOrNull()
            ?.takeIf { it.isNotEmpty() }?.let { return it }
        val waylandLog = SessionState.logDirectory?.let { File(it, "wayland.log") }?.takeIf { it.isFile } ?: return null
        return try {
            java.io.RandomAccessFile(waylandLog, "r").use { f ->
                val start = maxOf(0L, waylandLog.length() - 256L * 1024)
                f.seek(start)
                val bytes = ByteArray((waylandLog.length() - start).toInt())
                f.readFully(bytes)
                var fault: String? = null
                String(bytes, Charsets.ISO_8859_1).lineSequence().forEach { line ->
                    val i = line.indexOf("DD_PRESENT_FAULT: ")
                    if (i >= 0) fault = line.substring(i + 18).trim().ifEmpty { null }
                    else if (line.contains("presentation recovered: fault cleared")) fault = null
                }
                fault
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun prootFailureHint(): EndHint? {
        if (SessionState.failureCode != "PROOT_MISSING") return null
        val message = SessionState.failureMessage ?: return null
        return EndHint(message)
    }

    private fun presentationFaultHint(): EndHint? = presentationFault()?.let {
        EndHint(getString(R.string.session_end_present_fault, it), evenOnSuccess = true)
    }

    private fun exitCauseHint(): EndHint? {
        if (SessionState.failureCode != com.droiddeck.launcher.session.ExitCause.FAILURE_PHANTOM &&
            SessionState.failureCode != com.droiddeck.launcher.session.ExitCause.FAILURE_VENDOR) return null
        return SessionState.failureMessage?.let { EndHint(it) }
    }

    private fun sessionExitHint(status: Int): EndHint? = if (status == 0) presentationFaultHint() ?: failedStartHint()
        else runtimeDamageHint() ?: exitCauseHint() ?: sessionEndHint(SessionState.logFile) ?: prootFailureHint()

    /** A guest that exited 0 without ever starting the session (gamescope found no usable Vulkan device). */
    private fun failedStartHint(): EndHint? {
        val code = SessionState.failureCode ?: return null
        if (com.droiddeck.launcher.session.SessionLaunchFailure.entries.none { it.failedStart && it.name == code }) return null
        val hint = sessionEndHint(SessionState.logFile) ?: SessionState.failureMessage?.let { EndHint(it) } ?: return null
        return EndHint(hint.text, evenOnSuccess = true, repair = hint.repair)
    }

    private fun sessionEndHint(log: File?): EndHint? {
        presentationFaultHint()?.let { return it }
        if (log == null || !log.isFile) return null
        return try {
            var enosys = 0
            var fexMissing = false
            val size = log.length()
            val text = java.io.RandomAccessFile(log, "r").use { f ->
                val start = maxOf(0L, size - 512L * 1024)
                f.seek(start)
                val bytes = ByteArray((size - start).toInt())
                f.readFully(bytes)
                String(bytes, Charsets.ISO_8859_1)
            }
            text.lineSequence().forEach { line ->
                if (line.contains("Function not implemented")) enosys++
                if (line.contains(FEX_MISSING)) fexMissing = true
            }
            val steamSetup = com.droiddeck.launcher.session.SteamClientSetupFailure.find(text.lineSequence())
            val launchFailure = com.droiddeck.launcher.session.SessionLaunchFailure.find(text.lineSequence())
            if (steamSetup != null) {
                val message = getString(if (steamSetup.download) R.string.session_end_steam_download else R.string.session_end_steam_setup)
                EndHint(listOfNotNull(message, steamSetup.curlError).joinToString("\n"))
            } else if (launchFailure == com.droiddeck.launcher.session.SessionLaunchFailure.STEAM_ILLEGAL_INSTRUCTION) {
                val message = getString(R.string.session_end_steam_sigill)
                val fallback = if (SessionState.steamClientArch == "arm64") getString(R.string.session_end_steam_try_x64) else null
                EndHint(listOfNotNull(message, fallback).joinToString("\n"))
            } else if (launchFailure == com.droiddeck.launcher.session.SessionLaunchFailure.VULKAN_DEVICE_MISSING) {
                val gpu = com.droiddeck.launcher.gpu.GpuInfo.detect()
                val family = gpu.family
                val adreno = family != com.droiddeck.launcher.gpu.GpuInfo.Family.NOT_ADRENO &&
                    family != com.droiddeck.launcher.gpu.GpuInfo.Family.POWERVR && !family.mali
                val message = getString(R.string.session_end_vulkan_device)
                EndHint(if (adreno) message else "${gpu.name} (${family.label(gpu.name)})\n$message")
            } else if (launchFailure == com.droiddeck.launcher.session.SessionLaunchFailure.STEAM_CLIENT_MISSING) {
                EndHint(getString(R.string.session_end_steam_client_missing))
            } else if (fexMissing) {
                val what = com.droiddeck.launcher.frontend.Library.nameForProgram(SessionState.program) ?: getString(R.string.session_end_program)
                EndHint(getString(R.string.session_end_fex_missing, what), evenOnSuccess = true)
            } else if (enosys >= 8) {
                EndHint(resources.getQuantityString(R.plurals.session_hint_enosys, enosys, enosys,
                    getString(R.string.perf_title), getString(R.string.perf_seccomp), getString(R.string.perf_xalia)))
            } else null
        } catch (e: Exception) {
            null
        }
    }


    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        SessionState.input()
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE -> {
                val steamVolume =
                    SessionState.mode == SessionService.MODE_STEAM && SessionState.running &&
                    SessionState.firstFrameSeen && !SessionState.suspended && !ended &&
                    !pipUi && !drawerOpen && !pcKeyboardOpen &&
                    !gestureSettingsOpen && !inputSettingsOpen && window.decorView.hasWindowFocus()
                if (steamVolume) {
                    val audio = getSystemService(android.media.AudioManager::class.java)
                    if (com.droiddeck.launcher.input.SteamVolumeKeys.dispatch(event, !audio.isVolumeFixed) { direction ->
                            audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, direction, 0)
                        }) return true
                }
                return super.dispatchKeyEvent(event)
            }
        }
        if (!pipUi) {
            if (physicalInputBindings?.onKey(event, resumed && !drawerOpen && !pcKeyboardOpen &&
                    !inputSettingsOpen && !gestureSettingsOpen && !SessionState.suspended && !loading.visible) == true) return true
            if (physicalShortcuts.onKey(
                    event,
                    enabled = resumed && SessionState.running && !SessionState.suspended &&
                        !(drawerOpen && event.keyCode == KeyEvent.KEYCODE_BUTTON_A) &&
                        !(drawerOpen && PhysicalShortcuts.isDrawerNavigationKey(event)) &&
                        (event.deviceId to event.keyCode) !in resumeKeysDown &&
                        !(::loading.isInitialized && (loading.visible || loading.ended)) &&
                        !pcKeyboardOpen && !gestureSettingsOpen && !inputSettingsOpen,
                    steam = SessionState.mode == SessionService.MODE_STEAM,
                ) { action ->
                    pendingBackAction?.let(uiHandler::removeCallbacks)
                    pendingBackAction = null
                    drawerControllerActive = true
                    Log.i(TAG, "physical shortcut ${action.name} device=${event.deviceId} key=${event.keyCode} scan=${event.scanCode}")
                    when (action) {
                        PhysicalShortcuts.Action.STEAM -> sendSteamGuide()
                        PhysicalShortcuts.Action.QAM -> triggerSteamQam()
                        PhysicalShortcuts.Action.DROIDDECK -> drawerOpen = !drawerOpen
                    }
                }) return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            Log.i(TAG, String.format(java.util.Locale.ROOT, "back key device=%d (%s) source=0x%x flags=0x%x",
                event.deviceId, event.device?.name, event.source, event.flags))
        }
        val mouseToGuest = !pipUi && !drawerOpen && !pcKeyboardOpen && !gestureSettingsOpen && !inputSettingsOpen &&
            !SessionState.suspended && !(::loading.isInitialized && (loading.visible || loading.ended))
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
            com.droiddeck.launcher.input.MouseBackInput.isInjectedBack(event)) lastExternalMouse = null
        val mouseBackHandled = mouseBackInput.onKeyEvent(event, mouseToGuest)
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
            com.droiddeck.launcher.input.MouseBackInput.isInjectedBack(event) && mouseToGuest) {
            val device = lastExternalMouse
            if (mouseBackHandled && device != null) {
                Log.i(TAG, String.format(java.util.Locale.ROOT,
                    "injected Back right-click mouse=\"%s\" (%04x:%04x, id %d, sources 0x%x, external=%s, virtual=%s)",
                    device.name, device.vendorId, device.productId, device.id, device.sources,
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || device.isExternal, device.isVirtual))
            } else if (!mouseBackHandled) {
                Log.i(TAG, "injected Back no external mouse found")
            }
        }
        if (mouseBackHandled) return true
        val backToQam = !pipUi && !drawerOpen && !pcKeyboardOpen &&
            !inputSettingsOpen && !gestureSettingsOpen &&
            SessionState.mode == SessionService.MODE_STEAM && SessionState.running && SessionState.firstFrameSeen &&
            !SessionState.suspended && padBridge?.canHoldQam() == true
        if (backQamInput.onKeyEvent(event, backToQam)) {
            pendingBackAction?.let(uiHandler::removeCallbacks)
            pendingBackAction = null
            return true
        }
        if (pipUi) return true
        val pad = com.droiddeck.launcher.input.JoyCon.normalize(event)
        if (pad !== event) return dispatchKeyEvent(pad)
        val fromController = PadBridge.isControllerKeyEvent(event)
        if (fromController && (drawerOpen || pcKeyboardOpen || inputSettingsOpen || gestureSettingsOpen || SessionState.suspended)) {
            padBridge?.setInputEnabled(false)
            padBridge?.onKeyEvent(event)
        }
        if (fromController && event.action == KeyEvent.ACTION_DOWN) {
            if (drawerOpen && !drawerControllerActive) focusDrawer()
            drawerControllerActive = true
        }
        if (fromController && event.keyCode == KeyEvent.KEYCODE_BUTTON_B && ::loading.isInitialized && loading.visible && !loading.ended && !drawerOpen) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                SessionService.stop(this)
                finish()
            }
            return true
        }
        if (::loading.isInitialized && loading.ended) {
            if (event.keyCode == KeyEvent.KEYCODE_BUTTON_B || event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) finish()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        val drawerShortcutKey = event.deviceId to event.keyCode
        if (fromController && (event.keyCode == KeyEvent.KEYCODE_BUTTON_SELECT || event.keyCode == KeyEvent.KEYCODE_BUTTON_START) &&
            ((drawerOpen && SessionState.mode == SessionService.MODE_STEAM) || drawerShortcutKey in drawerShortcutKeysDown)) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                drawerShortcutKeysDown.add(drawerShortcutKey)
                if (event.repeatCount == 0) {
                    releaseDrawerDirection()
                    if (event.keyCode == KeyEvent.KEYCODE_BUTTON_SELECT) sendSteamGuide() else triggerSteamQam()
                }
            } else if (event.action == KeyEvent.ACTION_UP) {
                drawerShortcutKeysDown.remove(drawerShortcutKey)
            }
            return true
        }
        if (drawerOpen) {
            if (fromController && (event.keyCode == KeyEvent.KEYCODE_BUTTON_L1 || event.keyCode == KeyEvent.KEYCODE_BUTTON_R1)) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    drawerPage = sessionDrawerPages(secondScreenDisplays.isNotEmpty())
                        .step(drawerPage, if (event.keyCode == KeyEvent.KEYCODE_BUTTON_R1) 1 else -1)
                    releaseDrawerDirection()
                }
                return true
            }
            val handled = dispatchToDrawer(event)
            if (event.action == KeyEvent.ACTION_DOWN) {
                Log.i(TAG, "drawer key=${KeyEvent.keyCodeToString(event.keyCode)} handled=$handled viewFocused=${sessionOverlay.hasFocus()}")
            }
            if (event.keyCode == KeyEvent.KEYCODE_BUTTON_B || event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (!handled && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    if (drawerLayerOpen) drawerBackRequests++ else drawerOpen = false
                }
                releaseDrawerDirection()
            }
            return true
        }
        val resumeKey = event.keyCode == KeyEvent.KEYCODE_BUTTON_A || event.keyCode == KeyEvent.KEYCODE_BUTTON_START ||
            event.keyCode == KeyEvent.KEYCODE_BUTTON_MODE || event.keyCode == KeyEvent.KEYCODE_HOME ||
            event.keyCode == KeyEvent.KEYCODE_MOVE_HOME
        val resumeKeyId = event.deviceId to event.keyCode
        if (fromController && resumeKey && (SessionState.suspended || resumeKeyId in resumeKeysDown)) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                resumeKeysDown.add(resumeKeyId)
                if (event.repeatCount == 0 && SessionState.suspended) SessionService.resume(this)
            } else if (event.action == KeyEvent.ACTION_UP) {
                resumeKeysDown.remove(resumeKeyId)
            }
            return true
        }
        if ((pcKeyboardOpen || inputSettingsOpen) && fromController) return super.dispatchKeyEvent(event)
        if (event.keyCode != KeyEvent.KEYCODE_BACK && padBridge?.onKeyEvent(event) == true) return true
        val keyboardKey = event.keyCode != KeyEvent.KEYCODE_BACK ||
            com.droiddeck.launcher.input.GuestKeys.isKeyboardEscape(event.keyCode, event.scanCode)
        if (CompositorHost.isStarted && keyboardKey && !fromController) {
            val down = event.action == KeyEvent.ACTION_DOWN
            if (down && event.repeatCount > 0) return true
            val owner = if (event.deviceId <= 0) 16 else 8
            if (com.droiddeck.launcher.input.GuestKeys.send(event) { code, pressed -> sendGuestKey(code, pressed, owner) }) return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        SessionState.input()
        if (pipUi) return true
        if (PadBridge.isControllerMotionEvent(event) && (drawerOpen || pcKeyboardOpen || inputSettingsOpen || gestureSettingsOpen || SessionState.suspended)) {
            padBridge?.setInputEnabled(false)
            padBridge?.onMotionEvent(event)
        }
        if (drawerOpen && PadBridge.isControllerMotionEvent(event)) {
            if (!drawerControllerActive) focusDrawer()
            drawerControllerActive = true
            if (event.actionMasked == MotionEvent.ACTION_MOVE &&
                event.isFromSource(InputDevice.SOURCE_JOYSTICK)
            ) {
                dispatchDrawerDirection(event)
            }
            return true
        }
        if (drawerDirectionKey != KeyEvent.KEYCODE_UNKNOWN) releaseDrawerDirection()
        if ((pcKeyboardOpen || inputSettingsOpen) && PadBridge.isControllerMotionEvent(event)) return super.dispatchGenericMotionEvent(event)
        if (padBridge?.onMotionEvent(event) == true) return true
        if (event.isFromSource(android.view.InputDevice.SOURCE_MOUSE) && !drawerOpen) {
            if (appUiOwnsPointer()) {
                if (super.dispatchGenericMotionEvent(event)) return true
                if (touchEditorOpen) return false
                if (onMouse(event)) return true
                return false
            }
            if (onMouse(event)) return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchTrackballEvent(event: MotionEvent): Boolean =
        onCapturedPointer(event) || super.dispatchTrackballEvent(event)

    private fun controlTakesTouchAt(rawX: Float, rawY: Float): Boolean {
        val at = IntArray(2)
        fun takes(view: View, hit: (Float, Float) -> Boolean): Boolean {
            if (!view.isShown) return false
            view.getLocationOnScreen(at)
            val x = rawX - at[0]
            val y = rawY - at[1]
            return x >= 0f && y >= 0f && x < view.width && y < view.height && hit(x, y)
        }
        return onScreenControls?.let { takes(it, it::takesTouchAt) } == true ||
            steamTouchControls?.let { takes(it, it::takesTouchAt) } == true ||
            unfoldedPanel?.let { takes(it, it::takesTouchAt) } == true ||
            unfoldedDeckSurface?.let { takes(it, it::takesTouchAt) } == true ||
            unfoldedColumn?.getChildAt(0)?.let { takes(it) { _, _ -> true } } == true
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        SessionState.input()
        if (pipUi) return true
        if (event.actionMasked == MotionEvent.ACTION_DOWN && event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) {
            drawerControllerActive = false
            gestureTouchStreamGate.reset()
        }
        return super.dispatchTouchEvent(event)
    }

    private fun dispatchDrawerDirection(event: MotionEvent) {
        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        val hatActive = maxOf(abs(hatX), abs(hatY)) >= DRAWER_HAT_THRESHOLD
        val x = if (hatActive) hatX else centeredStickAxis(event, MotionEvent.AXIS_X)
        val y = if (hatActive) hatY else centeredStickAxis(event, MotionEvent.AXIS_Y)
        val directionThreshold = if (drawerDirectionKey == KeyEvent.KEYCODE_UNKNOWN) {
            DRAWER_STICK_ENTER_THRESHOLD
        } else {
            DRAWER_STICK_EXIT_THRESHOLD
        }
        val previousWasHorizontal = drawerDirectionKey == KeyEvent.KEYCODE_DPAD_LEFT ||
            drawerDirectionKey == KeyEvent.KEYCODE_DPAD_RIGHT
        val horizontalWins = if (previousWasHorizontal) {
            abs(x) >= abs(y) * DRAWER_ACTIVE_DIRECTION_MARGIN
        } else {
            abs(x) > abs(y) * DRAWER_DIRECTION_MARGIN
        }
        val keyCode = when {
            maxOf(abs(x), abs(y)) < directionThreshold -> KeyEvent.KEYCODE_UNKNOWN
            horizontalWins && x < 0f -> KeyEvent.KEYCODE_DPAD_LEFT
            horizontalWins -> KeyEvent.KEYCODE_DPAD_RIGHT
            y < 0f -> KeyEvent.KEYCODE_DPAD_UP
            else -> KeyEvent.KEYCODE_DPAD_DOWN
        }
        val now = SystemClock.uptimeMillis()
        if (keyCode == drawerDirectionKey) return

        Log.i(TAG, "drawer axis source=${event.source} x=$x y=$y direction=$keyCode")
        releaseDrawerDirection()
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) return

        drawerDirectionKey = keyCode
        drawerDirectionDeviceId = event.deviceId
        drawerDirectionDownTime = now
        drawerDirectionRepeatCount = 0
        dispatchDrawerKey(KeyEvent.ACTION_DOWN, 0, now)
        uiHandler.postDelayed(drawerDirectionRepeat, drawerFirstRepeatDelayMs)
    }

    private fun centeredStickAxis(event: MotionEvent, axis: Int): Float {
        val value = event.getAxisValue(axis)
        val flat = (event.device?.getMotionRange(axis, event.source)?.flat ?: 0f)
            .coerceIn(0f, 0.95f)
        val magnitude = abs(value)
        if (magnitude <= flat) return 0f

        val centered = ((magnitude - flat) / (1f - flat)).coerceIn(0f, 1f)
        return if (value < 0f) -centered else centered
    }

    private fun releaseDrawerDirection() {
        uiHandler.removeCallbacks(drawerDirectionRepeat)
        if (drawerDirectionKey == KeyEvent.KEYCODE_UNKNOWN) return
        dispatchDrawerKey(KeyEvent.ACTION_UP, 0, SystemClock.uptimeMillis())
        drawerDirectionKey = KeyEvent.KEYCODE_UNKNOWN
        drawerDirectionDeviceId = -1
        drawerDirectionRepeatCount = 0
    }

    private fun dispatchDrawerKey(action: Int, repeatCount: Int, eventTime: Long) {
        val event = KeyEvent(
            drawerDirectionDownTime, eventTime, action, drawerDirectionKey,
            repeatCount, 0, drawerDirectionDeviceId, 0, 0, InputDevice.SOURCE_DPAD,
        )
        if (action == KeyEvent.ACTION_DOWN && repeatCount == 0) {
            Log.i(TAG, "drawer synthetic key=${KeyEvent.keyCodeToString(drawerDirectionKey)} viewFocused=${sessionOverlay.hasFocus()}")
        }
        dispatchToDrawer(event)
    }

    private fun dockedMenu(): SecondScreenPresentation? = secondScreenPresentation?.takeIf { drawerDocked && it.menuShown }

    private fun dispatchToDrawer(event: KeyEvent): Boolean {
        val bottom = dockedMenu()
        if (bottom != null && event.keyCode != KeyEvent.KEYCODE_BACK) return bottom.dispatchMenuKey(event)
        return super.dispatchKeyEvent(event)
    }

    private fun focusDrawer(): Boolean = dockedMenu()?.focusMenu() ?: sessionOverlay.requestFocus()

    private fun dockDrawer(): Boolean {
        if (pipUi || !started || bottomGame != null || !::displayManager.isInitialized) return false
        val target = com.droiddeck.launcher.input.DualScreen.sessionDisplay(this, displayManager, shownOnDisplayId) ?: return false
        if (secondScreenDisplays.none { it.id == target.displayId }) return false
        val shown = secondScreenPresentation?.display?.displayId
        return shown == null || shown == target.displayId
    }

    private fun openDockedMenu(): Boolean {
        val target = com.droiddeck.launcher.input.DualScreen.sessionDisplay(this, displayManager, shownOnDisplayId) ?: return false
        return try {
            val presentation = secondScreenPresentation ?: secondScreenPresentation(target).also {
                selectedSecondScreenDisplay = target.displayId
                secondScreenPresentation = it
            }
            if (!presentation.isShowing) presentation.show()
            presentation.showMenu(true)
            updateKeyboardRoute()
            presentation.menuShown
        } catch (e: Exception) {
            Log.w(TAG, "could not open the menu on ${target.name}", e)
            if (secondScreenMode == SecondScreenMode.NONE) closeSecondScreen(reset = false)
            false
        }
    }

    private fun closeDockedMenu() {
        drawerDocked = false
        val presentation = secondScreenPresentation ?: return
        presentation.showMenu(false)
        if (secondScreenMode == SecondScreenMode.NONE) closeSecondScreen(reset = false) else updateKeyboardRoute()
    }


    private val relativeMouseRequests = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "relative-mouse").apply { isDaemon = true }
    }
    @Volatile private var desiredRelativeMouseMode = 0

    @Volatile private var relativeMouseRetries = 0

    private fun setRelativeMouse(mode: Int) {
        desiredRelativeMouseMode = mode
        relativeMouseRetries = 0
        requestRelativeMouse()
    }

    private fun requestRelativeMouse() {
        runCatching { relativeMouseRequests.execute { applyRelativeMouse() } }
    }

    private fun applyRelativeMouse() {
        val wanted = desiredRelativeMouseMode
        val touchpadRoute = com.droiddeck.launcher.input.TouchRouter.decide(com.droiddeck.launcher.input.TouchRouter.Snapshot(
            uiBlocking = false,
            mode = routedTouchMode,
            steamSession = SessionState.mode == SessionService.MODE_STEAM,
            steamDesktopUi = SessionState.steamUi == "desktop",
        )) == com.droiddeck.launcher.input.TouchRouter.Route.TOUCHPAD
        val mode = com.droiddeck.launcher.input.TouchGestureConfig.gamescopeRelativeMouse(wanted, mouseAttached(), touchpadRoute)
        if (appliedRelativeMouseMode == mode) return
        val request = org.json.JSONObject()
            .put("kind", "exec")
            .put("argv", org.json.JSONArray(listOf("gamescopectl", "relative_mouse", mode.toString())))
            .put("timeout", 5.0)
        val result = runCatching { AgentGuest.call(this, request, 8_000, trusted = true) }
        val answer = result.getOrNull()
        val applied = answer?.optBoolean("ok") == true
            && answer.optInt("exitCode", -1) == 0
            && !answer.optBoolean("timedOut")
        if (applied) appliedRelativeMouseMode = mode
        else {
            Log.w(TAG, "gamescope did not take relative mouse $mode: ${result.exceptionOrNull() ?: answer}")
            if (relativeMouseRetries++ < RELATIVE_MOUSE_MAX_RETRIES) uiHandler.postDelayed({ requestRelativeMouse() }, 2_000)
        }
        if (desiredRelativeMouseMode != wanted) requestRelativeMouse()
    }

    private fun refreshGestureConfig() {
        gestureConfig = com.droiddeck.launcher.input.GesturePrefs.read(this, gestureGame)
        directHoldBehavior = gestureConfig.directHoldBehavior
        relativeMouseMode = gestureConfig.relativeMouseMode
        setRelativeMouse(relativeMouseMode)
        gestureTouchStreamGate.reset()
        if (::touchscreenGestures.isInitialized) touchscreenGestures.configure(gestureConfig)
        if (::directTouchHold.isInitialized) {
            directTouchHold.configure(gestureConfig)
            directTouchHold.quickLift = com.droiddeck.launcher.session.Experiments.on(this, com.droiddeck.launcher.session.Experiments.QUICK_TAP)
        }
        gesturePointerReady = false
        recognizedGesture = null
    }

    private val gestureOutput = object : TouchscreenGestures.Output {
        override fun moveTo(x: Float, y: Float) {
            val rect = drawnRect() ?: return
            if (pointerLocked) {
                if (gesturePointerReady) moveBy(x - gesturePointerX, y - gesturePointerY, true)
            } else movePointer(x, y)
            gesturePointerX = if (pointerLocked) x else x.coerceIn(rect.left, rect.right)
            gesturePointerY = if (pointerLocked) y else y.coerceIn(rect.top, rect.bottom)
            gesturePointerReady = true
            cursorVisible = false
        }
        override fun moveBy(dx: Float, dy: Float, relative: Boolean) {
            val rect = drawnRect() ?: return
            if (relative || pointerLocked) {
                val scale = sceneScale(rect)
                sendSceneDelta(dx * scale, dy * scale)
            } else moveTo(gesturePointerX + dx, gesturePointerY + dy)
        }
        override fun button(code: Int, down: Boolean) {
            heldButtons.set(16, code, down)
        }
        override fun prepareRelativePan() {
            if (pointerLocked) return
            val rect = drawnRect() ?: return
            moveTo(rect.centerX(), rect.centerY())
        }
        override fun key(code: Int, down: Boolean) {
            if (down) gestureKeysDown.add(code) else gestureKeysDown.remove(code)
            heldKeys.set(2, code, down)
        }
        override fun wheel(steps: Int) { sendSceneWheel(steps) }
        override fun showKeyboard() { uiHandler.post { touchscreenGestures.cancel(); togglePcKeyboard() } }
        override fun gesture(gesture: TouchscreenGestures.Gesture) {
            recognizedGesture = gesture
            uiHandler.removeCallbacks(clearRecognizedGesture)
            uiHandler.postDelayed(clearRecognizedGesture, 1200)
        }
    }

    private val pointerListener = object : PointerGestures.Listener {
        override fun onMove(x: Float, y: Float) {
            if (pointerLocked) moveLockedPointer(x, y) else movePointer(x, y)
        }
        override fun onButton(button: Int, pressed: Boolean, x: Float, y: Float) {
            if (!pointerLocked) movePointer(x, y)
            heldButtons.set(1, button, pressed)
        }
        override fun onWheel(steps: Int) { sendSceneWheel(steps) }
        override fun onThreeFingerTap(): Boolean {
            uiHandler.post { togglePcKeyboard() }
            return true
        }
        override fun onLongPress() {
            @Suppress("DEPRECATION")
            (getSystemService(VIBRATOR_SERVICE) as? android.os.Vibrator)?.vibrate(15)
        }
    }

    private fun placeTouchpadAtGuest(rect: android.graphics.RectF) {
        if (pointerLocked || !CompositorHost.isStarted || outputView().width <= 0 || outputView().height <= 0) return
        if (!WaylandCompositor.nativeCursorInputPos(cursorPosBuf)) return
        val x = cursorPosBuf[0] / InputSpace.WIDTH.toFloat() * outputView().width
        val y = cursorPosBuf[1] / InputSpace.HEIGHT.toFloat() * outputView().height
        touchpad.place(x.coerceIn(rect.left, rect.right), y.coerceIn(rect.top, rect.bottom))
    }

    private fun moveLockedPointer(x: Float, y: Float) {
        val rect = drawnRect() ?: return
        val scale = sceneScale(rect)
        sendSceneDelta((x - rect.centerX()) * scale, (y - rect.centerY()) * scale)
        touchpad.place(rect.centerX(), rect.centerY())
        cursorVisible = false
    }

    private fun movePointer(x: Float, y: Float, fromMouse: Boolean = false) {
        val rect = drawnRect() ?: return
        val cx = x.coerceIn(rect.left, rect.right)
        val cy = y.coerceIn(rect.top, rect.bottom)
        WaylandCompositor.nativeSendPointer(1, InputSpace.x(cx, outputView().width), InputSpace.y(cy, outputView().height))
        showCursor(cx, cy, fromMouse)
    }

    private fun moveInputPointer(dx: Float, dy: Float) {
        if (pointerLocked) {
            sendSceneDelta(dx, dy)
            cursorVisible = false
            return
        }
        val rect = drawnRect()
        val pointerRect = rect ?: return
        val position = cursorPos
        val x = if (position.x >= 0f) position.x.coerceIn(pointerRect.left, pointerRect.right) else pointerRect.centerX()
        val y = if (position.y >= 0f) position.y.coerceIn(pointerRect.top, pointerRect.bottom) else pointerRect.centerY()
        val out = SessionState.outputSize
        val nextX = (x + dx * pointerRect.width() / out.first)
            .coerceIn(pointerRect.left, pointerRect.right)
        val nextY = (y + dy * pointerRect.height() / out.second)
            .coerceIn(pointerRect.top, pointerRect.bottom)
        movePointer(nextX, nextY)
        // Make frame-callback updates visible to drawing before this frame's traversal.
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }

    private fun onPadInput() {
        if (inputUsesPointer && !pointerLocked) return
        lastPadInputMs = android.os.SystemClock.uptimeMillis()
        uiHandler.removeCallbacks(cursorHide)
        mouseOwnsCursor = false
        cursorVisible = false
    }

    private fun moveCapturedMouse(dx: Float, dy: Float) {
        val rect = drawnRect() ?: return
        val scale = sceneScale(rect)
        WaylandCompositor.sendPointerDelta(dx, dy)
        showCursor(
            (cursorPos.x + dx / scale).coerceIn(rect.left, rect.right),
            (cursorPos.y + dy / scale).coerceIn(rect.top, rect.bottom),
            fromMouse = true,
        )
    }

    private fun showCursor(x: Float, y: Float, fromMouse: Boolean = false) {
        cursorPos = androidx.compose.ui.geometry.Offset(x, y)
        syncClientCursor()
        mouseOwnsCursor = fromMouse
        uiHandler.removeCallbacks(cursorResync)
        cursorResyncIdle = 0
        if (fromMouse || !touchDrivesPointer()) uiHandler.postDelayed(cursorResync, 60)
        if (clientHidesCursor) { cursorVisible = false; return }
        if (!inputUsesPointer && !fromMouse && directTouchCursorHidden()) { cursorVisible = false; return }
        if (!inputUsesPointer && android.os.SystemClock.uptimeMillis() - lastPadInputMs < CURSOR_PAD_HOLD_MS) return
        cursorVisible = true
        uiHandler.removeCallbacks(cursorHide)
        if (!fromMouse && SessionState.mode == SessionService.MODE_STEAM && SessionState.steamUi != "desktop") uiHandler.postDelayed(cursorHide, 2500)
    }

    private fun touchDrivesPointer(): Boolean =
        routedTouchMode == SessionPrefs.TOUCH_DIRECT ||
            (routedTouchMode == SessionPrefs.TOUCH_AUTO && !usingTouchpad())

    private fun directTouchCursorHidden(): Boolean = !directCursorOn && touchDrivesPointer()

    private fun syncClientCursor(): Boolean {
        if (!CompositorHost.isStarted) return false
        if (WaylandCompositor.nativeCursorSerial() == cursorSerial) return false
        val n = WaylandCompositor.nativeCursorSnapshot(cursorBuf)
        if (n < 6) return false
        val serial = cursorBuf[0]
        if (serial == 0 || serial == cursorSerial) return false
        cursorSerial = serial
        clientHidesCursor = cursorBuf[1] != 0
        if (clientHidesCursor) return true
        val w = cursorBuf[2]
        val h = cursorBuf[3]
        if (w <= 0 || h <= 0 || n < 6 + w * h) return false
        val bitmap = try {
            android.graphics.Bitmap.createBitmap(cursorBuf, 6, w, w, h, android.graphics.Bitmap.Config.ARGB_8888)
        } catch (e: Exception) {
            Log.w(TAG, "cursor bitmap failed", e)
            return false
        }
        cursorImage = bitmap.asImageBitmap()
        cursorHotX = cursorBuf[4]
        cursorHotY = cursorBuf[5]
        val width = surfaceView.width.takeIf { it > 0 }
        val height = surfaceView.height.takeIf { it > 0 }
        val out = SessionState.outputSize
        if (width != null && height != null)
            cursorImageScale = minOf(width / out.first.toFloat(), height / out.second.toFloat())
        return true
    }

    private var dockedToDisplay = false
    private var automaticPanel: Boolean
        get() = SessionState.secondScreenAutomatic
        set(value) { SessionState.secondScreenAutomatic = value }

    private val shownOnDisplayId: Int get() =
        if (Build.VERSION.SDK_INT >= 30) display?.displayId ?: windowManager.defaultDisplay.displayId
        else windowManager.defaultDisplay.displayId

    private fun refreshSecondScreenDisplays() {
        if (!::displayManager.isInitialized) return
        val primaryId = shownOnDisplayId
        val candidates = SecondScreenDisplays.available(displayManager, primaryId)
        val oldIds = secondScreenDisplays.map { it.id }.toSet()
        secondScreenDisplays = candidates
        reconcileDock(primaryId)
        bottomSwapAvailable = bottomGame != null || bottomGameDisplay() != null
        val newIds = candidates.map { it.id }.toSet()
        if (secondScreenMode != SecondScreenMode.NONE && oldIds.isNotEmpty() && selectedSecondScreenDisplay !in newIds) {
            closeSecondScreen(reset = true)
            SessionState.secondScreenAutoOpened = false
            return
        }
        if (selectedSecondScreenDisplay !in newIds) selectedSecondScreenDisplay = candidates.firstOrNull()?.id ?: -1
        if (secondScreenMode != SecondScreenMode.NONE && candidates.isEmpty()) {
            closeSecondScreen(reset = true)
            SessionState.secondScreenAutoOpened = false
        } else if (started && secondScreenMode != SecondScreenMode.NONE && secondScreenPresentation == null) showSecondScreen(secondScreenMode)
        else if (started && !ended && ::loading.isInitialized && !loading.visible) openDualScreenControls()
        updateKeyboardRoute()
    }

    private fun reconcileDock(primaryId: Int) {
        val nowDocked = com.droiddeck.launcher.input.DualScreen.dockedToDisplay(displayManager, primaryId)
        val automaticOnBuiltIn = automaticPanel && secondScreenMode != SecondScreenMode.NONE &&
            displayManager.getDisplay(selectedSecondScreenDisplay)?.let(com.droiddeck.launcher.input.DualScreen::builtIn) == true
        if (com.droiddeck.launcher.input.DualScreen.leavesBottomOnDock(dockedToDisplay, nowDocked, SessionPrefs.dualScreenSessionMode(this), automaticOnBuiltIn)) {
            closeSecondScreen(reset = true)
            SessionState.secondScreenAutoOpened = false
        }
        dockedToDisplay = nowDocked
    }

    private fun openDualScreenControls() {
        if (SessionState.secondScreenAutoOpened || secondScreenMode != SecondScreenMode.NONE || pipUi) return
        if (!SessionPrefs.dualScreenSessionControls(this)) return
        val target = com.droiddeck.launcher.input.DualScreen.sessionDisplay(this, displayManager, shownOnDisplayId) ?: return
        if (secondScreenDisplays.none { it.id == target.displayId }) return
        SessionState.secondScreenAutoOpened = true
        selectedSecondScreenDisplay = target.displayId
        selectSecondScreenMode(openingPanel())
        automaticPanel = secondScreenMode != SecondScreenMode.NONE
        dualControlsProvisional = ::loading.isInitialized && loading.visible
    }

    private fun leaveDeckPanel() {
        if (secondScreenMode == SecondScreenMode.DECK_CONTROLS && !SessionState.deckPad) selectSecondScreenMode(secondScreenMode)
    }

    private fun openingPanel() = SecondScreenMode.opening(SessionPrefs.secondScreenPanel(this), SessionState.deckPad,
        bottomPages().isNotEmpty())

    private fun settleDualScreenControls() {
        if (!dualControlsProvisional || pipUi || !started || (::loading.isInitialized && loading.visible)) return
        dualControlsProvisional = false
        if (secondScreenMode == SecondScreenMode.NONE) return
        val wanted = openingPanel()
        if (wanted != secondScreenMode) selectSecondScreenMode(wanted) else secondScreenPresentation?.retryTerminal()
    }

    private fun selectSecondScreenDisplay(displayId: Int) {
        if (secondScreenDisplays.none { it.id == displayId }) return
        selectedSecondScreenDisplay = displayId
        SessionState.secondScreenDisplay = displayId
        if (secondScreenMode != SecondScreenMode.NONE) showSecondScreen(secondScreenMode)
    }

    private fun closeBottomPanel() {
        if (dockDrawer()) drawerOpen = true else selectSecondScreenMode(SecondScreenMode.NONE)
    }

    private fun selectSecondScreenMode(mode: SecondScreenMode) {
        dualControlsProvisional = false
        if (mode == SecondScreenMode.NONE) {
            closeSecondScreen(reset = true)
            return
        }
        if (secondScreenDisplays.isEmpty()) {
            panelMode(SecondScreenMode.NONE)
            return
        }
        if (selectedSecondScreenDisplay !in secondScreenDisplays.map { it.id }) {
            selectedSecondScreenDisplay = secondScreenDisplays.first().id
        }
        showSecondScreen(mode)
    }

    private fun showSecondScreen(requested: SecondScreenMode) {
        if (pipUi || !started) return
        val mode = if (requested == SecondScreenMode.DECK_CONTROLS && !SessionState.deckPad) openingPanel() else requested
        val target = displayManager.getDisplay(selectedSecondScreenDisplay)
        if (target == null || !target.isValid || (target.flags and Display.FLAG_PRESENTATION) == 0) {
            closeSecondScreen(reset = false)
            return
        }
        if (com.droiddeck.launcher.input.DualScreen.taken(target.displayId) || bottomGame?.display?.displayId == target.displayId) {
            if (secondScreenPresentation != null) closeSecondScreen(reset = false)
            panelMode(mode)
            return
        }
        var presentation = secondScreenPresentation
        if (presentation?.display?.displayId != target.displayId) {
            if (target.displayId in inputWindowDisplays) {
                panelMode(mode)
                return
            }
            dropDockedDrawer()
            presentation?.closeControls()
            presentation = secondScreenPresentation(target)
            secondScreenPresentation = presentation
        }
        try {
            if (!presentation.isShowing) presentation.show()
            presentation.showMode(mode)
            panelMode(mode)
            SessionState.secondScreenDisplay = selectedSecondScreenDisplay
            updateKeyboardRoute()
        } catch (e: Exception) {
            Log.w(TAG, "could not show second-screen controls on ${target.name}", e)
            closeSecondScreen(reset = true)
        }
    }

    private fun secondScreenPresentation(target: Display) = SecondScreenPresentation(
        this, target,
        onSteamMenu = ::tapSteamButton,
        onQam = ::tapQam,
        onClose = ::closeBottomPanel,
        pad = padBridge,
        onKeyboardClosed = ::bottomKeyboardClosed,
        onMenu = { drawerOpen = true },
        onMenuTouched = {
            if (drawerPinned) {
                drawerPinned = false
                drawerOpenState = true
                updateKeyboardRoute()
            }
        },
        menu = {
            DroidDeckTheme { SessionMenu(docked = true) }
        },
        onSwap = if (bottomSwapAvailable && com.droiddeck.launcher.input.DualScreen.builtIn(target)) ({ putGameOnBottom(true) }) else null,
        onDeckPanel = ::selectDeckPanel,
        dashboard = if (bottomPages().isEmpty()) null else ({
            DroidDeckTheme {
                BottomDashboard(
                    bottomPages(), com.droiddeck.launcher.ui.SessionBottomTab.picked(SessionState.sessionId),
                    gameStarts = gameStarts,
                    onPage = { com.droiddeck.launcher.ui.SessionBottomTab.pick(SessionState.sessionId, it) },
                    strip = { pageId ->
                        com.droiddeck.launcher.ui.SessionBottomStrip(pageId) { if (::hud.isInitialized) hud.liveFps else null }
                    },
                )
            }
        }),
    )

    private fun bottomPages(): List<BottomPage> = sessionBottomPages(BottomPageActions(
        takeScreenshot = ::captureScreenshot,
        fps = { if (::hud.isInitialized) hud.liveFps else null },
        runningGame = { gestureGame },
    ))

    private fun captureScreenshot(onDone: (Boolean) -> Unit) {
        val source = if (bottomOutputActive) bottomGame?.surfaceView
            else if (::surfaceView.isInitialized) surfaceView else null
        val width = source?.width ?: 0
        val height = source?.height ?: 0
        if (source == null || width <= 0 || height <= 0 || source.holder.surface?.isValid != true) {
            onDone(false)
            return
        }
        val bitmap = try {
            android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            onDone(false)
            return
        }
        try {
            android.view.PixelCopy.request(source, bitmap, { result ->
                if (result != android.view.PixelCopy.SUCCESS) {
                    bitmap.recycle()
                    onDone(false)
                    return@request
                }
                Thread {
                    val saved = com.droiddeck.launcher.session.BottomScreenshots.save(applicationContext, bitmap)
                    bitmap.recycle()
                    runOnUiThread { onDone(saved) }
                }.start()
            }, uiHandler)
        } catch (_: IllegalArgumentException) {
            bitmap.recycle()
            onDone(false)
        }
    }

    private fun tapSteamButton() {
        if (SessionState.mode == SessionService.MODE_STEAM) padBridge?.triggerSteamMenu()
    }

    fun inputEditorDisplay(role: InputRole): Display? {
        val main = window.decorView.display
        if (role == InputRole.PRIMARY) return bottomGame?.display ?: main
        if (bottomGame != null) return main
        return com.droiddeck.launcher.input.SecondScreenDisplays.editorCandidates(selectedSecondScreenDisplay,
            secondScreenDisplays.map { it.id }, com.droiddeck.launcher.input.DualScreen::taken).firstNotNullOfOrNull(displayManager::getDisplay)
    }

    fun inputWindowShown(displayId: Int) { inputWindowDisplays += displayId }

    fun inputWindowClosed(displayId: Int) {
        inputWindowDisplays -= displayId
        if (started && displayId !in inputWindowDisplays && secondScreenMode != SecondScreenMode.NONE && secondScreenPresentation == null) showSecondScreen(secondScreenMode)
    }

    private fun refreshInputProfile() {
        val library = com.droiddeck.launcher.input.Sts2Pad.forGame(com.droiddeck.launcher.input.InputLibraries.read(this), gestureGame)
        inputProfile = library.compileActive(secondScreenMode.panel(this))
        primaryInputLayout = library.activeLayout(InputRole.PRIMARY)
        adaptiveSticks = primaryInputLayout?.adaptiveSticks
        quickButtons = primaryInputLayout?.takeIf { it.editable }?.let { l -> l.quickButtons.associateWith { it !in l.style.hidden } }.orEmpty()
        secondaryInputLayout = library.panelLayout(secondScreenMode.panel(this))
        deckPanelLayouts = com.droiddeck.launcher.input.DeckPanel.entries.associateWith { library.panelLayout(it.bindings) }
        inputUsesLocalActions = InputControl.padControls.any { inputProfile.action(InputRole.PHYSICAL, it) !is InputAction.Native }
        inputUsesPointer = inputProfile.bindings.values.any { bindings ->
            bindings.values.any { it is InputAction.Pointer || it is InputAction.MouseButton || it is InputAction.Scroll }
        } || inputProfile.elements.values.any { bindings ->
            bindings.values.any { it is InputAction.Pointer || it is InputAction.MouseButton || it is InputAction.Scroll }
        } || inputProfile.clicks.values.any { bindings -> bindings.values.any { it is InputAction.MouseButton } }
            || inputProfile.keys.any { it.action is InputAction.MouseButton }
        physicalInputBindings?.configure(inputProfile.keys)
        padBridge?.setInputProfile(inputProfile)
        DeckControls.refresh()
        onScreenControls?.updateLayout(primaryInputLayout)
        bottomInputControls?.updateLayout(primaryInputLayout)
        unfoldedPanel?.updateLayout(primaryInputLayout)
        applyGamePadFold()
        if (unfoldedPanel != null) applyUnfoldedControls()
        showUnfoldedDeckPanel()
        updateOnScreenPad()
        secondScreenPresentation?.refreshControls()
    }

    private fun tapQam() {
        if (SessionState.mode == SessionService.MODE_STEAM) padBridge?.triggerQam()
    }

    private fun selectDeckPanel(panel: com.droiddeck.launcher.input.DeckPanel) {
        if (SessionPrefs.deckPanel(this) == panel) return
        releasePads()
        SessionPrefs.setDeckPanel(this, panel)
        refreshInputProfile()
    }

    private fun chooseUnfoldedControls(on: Boolean) {
        SessionPrefs.setUnfoldedControls(this, on)
        unfoldedControls = on
        applyUnfoldedControls()
    }

    private fun chooseUnfoldedControlsWithController(on: Boolean) {
        SessionPrefs.setUnfoldedControlsWithController(this, on)
        unfoldedControlsWithController = on
        applyUnfoldedControls()
    }

    private fun refreshControls() {
        applyUnfoldedControls()
        updateOnScreenControls()
    }

    private fun controlsBelowWanted(): Boolean {
        if (!::sessionRoot.isInitialized || bottomGame != null) return false
        return SessionPrefs.controlsBelowWanted(this, SessionState.mode, sessionRoot.width, sessionRoot.height,
            pipUi || isInPictureInPictureMode)
    }

    private fun applyUnfoldedControls() {
        if (!::sessionRoot.isInitialized) return
        val width = sessionRoot.width
        val height = sessionRoot.height
        val wanted = controlsBelowWanted()
        val tabRow = unfoldedColumn?.getChildAt(0)?.height?.let {
            it - (com.droiddeck.launcher.ui.BAR_HEIGHT.value * resources.displayMetrics.density + 0.5f).toInt()
        } ?: 0
        val gameHeight = if (wanted) com.droiddeck.launcher.session.SessionDisplay.unfoldedGameHeight(width, height, tabRow)
            else FrameLayout.LayoutParams.MATCH_PARENT
        val params = surfaceView.layoutParams as FrameLayout.LayoutParams
        if (params.height != gameHeight) {
            surfaceView.layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, gameHeight, Gravity.TOP)
            Log.i(TAG, if (wanted) "unfolded controls: game ${width}x$gameHeight, controls ${width}x${height - gameHeight}"
                else "unfolded controls: game full screen")
        }
        val portrait = !com.droiddeck.launcher.session.SessionDisplay.foldable(this)
        val dock = if (SessionState.deckPad) com.droiddeck.launcher.input.OnScreenLayout.Dock.deck(portrait, deckPanelLayouts[com.droiddeck.launcher.input.DeckPanel.GAMEPAD])
            else com.droiddeck.launcher.input.OnScreenLayout.Dock(portrait, false)
        var panel = unfoldedPanel
        if (panel != null && (!wanted || panel.dock != dock)) {
            sessionRoot.removeView(unfoldedColumn)
            unfoldedColumn = null
            unfoldedDeckSurface = null
            unfoldedDeckPanel = null
            unfoldedPanel = null
            panel = null
            if (!wanted) updateOnScreenControls()
        }
        if (!wanted) return
        if (panel == null) {
            panel = OnScreenControls(this, padBridge, dock).also { it.updateLayout(primaryInputLayout) }
            val column = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                addView(unfoldedBar().apply {
                    addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                        if (bottom - top != oldBottom - oldTop) post { applyUnfoldedControls() }
                    }
                }, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
                addView(panel, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            }
            sessionRoot.addView(column, sessionRoot.indexOfChild(surfaceView) + 1)
            unfoldedColumn = column
            unfoldedPanel = panel
            showUnfoldedDeckPanel()
            updateOnScreenControls()
        }
        unfoldedColumn?.layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, height - gameHeight, Gravity.BOTTOM)
    }

    private fun unfoldedBar(): View = com.droiddeck.launcher.ui.bottomScreenBarView(this) {
        val deck = unfoldedDeckPanel
        com.droiddeck.launcher.ui.sessionBarModel(getString(if (deck != null) R.string.second_mode_deck_controls else R.string.deck_tab_gamepad),
            { chooseUnfoldedControls(false) }, { drawerOpen = true }, ::tapSteamButton, ::tapQam,
            tabs = deck?.let { com.droiddeck.launcher.ui.deckPanelTabs(this, it, ::selectDeckPanel) })
    }

    private fun showUnfoldedDeckPanel() {
        val column = unfoldedColumn
        val panel = unfoldedPanel
        val selected = SessionPrefs.deckPanel(this).takeIf { column != null && panel?.dock?.grips == true }
        unfoldedDeckPanel = selected
        val layout = selected?.takeIf { it != com.droiddeck.launcher.input.DeckPanel.GAMEPAD }?.let { deckPanelLayouts[it] }
        if (layout != null && unfoldedDeckSurface?.tag == layout) return
        unfoldedDeckSurface?.let { it.releaseInputs(); column?.removeView(it) }
        unfoldedDeckSurface = null
        if (column == null || panel == null) return
        if (layout == null) { panel.visibility = View.VISIBLE; return }
        panel.releaseAll()
        panel.visibility = View.GONE
        unfoldedDeckSurface = com.droiddeck.launcher.ui.InputSurfaceView(this, padBridge, layout.elements, InputRole.PRIMARY, layout.style, haptics = true).also {
            it.tag = layout
            column.addView(it, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    private fun bottomKeyboardPresentation(): SecondScreenPresentation? {
        if (!started) return null
        if (secondScreenPresentation?.showsKeyboard != true && dockDrawer()) {
            val target = com.droiddeck.launcher.input.DualScreen.sessionDisplay(this, displayManager, shownOnDisplayId) ?: return null
            if (drawerOpen || drawerPinned) drawerOpen = false
            typingReturnMode = secondScreenMode
            selectedSecondScreenDisplay = target.displayId
            selectSecondScreenMode(SecondScreenMode.KEYBOARD_TRACKPAD)
        }
        return secondScreenPresentation?.takeIf { it.showsKeyboard && it.display != null }
    }

    private fun openBottomKeyboard() {
        val presentation = bottomKeyboardPresentation() ?: return
        presentation.requestKeyboard(forField = true)
        com.droiddeck.launcher.ui.SessionTyping.focusDisplay(this, presentation.display.displayId)
    }

    private fun bottomKeyboardClosed() {
        com.droiddeck.launcher.ui.SessionTyping.returnFocus(this, taskId)
        val mode = typingReturnMode ?: return
        typingReturnMode = null
        uiHandler.post { if (secondScreenMode == SecondScreenMode.KEYBOARD_TRACKPAD) selectSecondScreenMode(mode) }
    }

    private fun updateKeyboardRoute() {
        AgentGuest.routeKeyboard(this, SessionState.mode == SessionService.MODE_STEAM &&
            (secondScreenPresentation?.showsKeyboard == true || dockDrawer()) &&
            SessionPrefs.androidTextFieldKeyboard(this))
    }

    private fun dropDockedDrawer() {
        drawerPinned = false
        if (!drawerDocked) return
        drawerDocked = false
        drawerLayerOpen = false
        drawerOpenState = false
    }

    private fun closeSecondScreen(reset: Boolean) {
        dropDockedDrawer()
        val focused = secondScreenPresentation?.window?.decorView?.hasWindowFocus() == true
        secondScreenPresentation?.closeControls()
        secondScreenPresentation = null
        if (focused && started) com.droiddeck.launcher.ui.SessionTyping.returnFocus(this, taskId)
        else com.droiddeck.launcher.ui.SessionTyping.close()
        updateKeyboardRoute()
        if (reset) {
            panelMode(SecondScreenMode.NONE)
            automaticPanel = false
        }
    }

    private fun panelMode(mode: SecondScreenMode) {
        val rebind = secondScreenMode.panel(this) != mode.panel(this)
        secondScreenMode = mode
        SessionState.secondScreenMode = mode
        if (rebind) refreshInputProfile()
    }

    private fun effectiveTouchMode(): String {
        val options = steamTouchOptions
        if (options == null || steamTouchControls?.visibility != View.VISIBLE) return SessionPrefs.touchMode(this)
        return when {
            options.inputMode == com.droiddeck.launcher.input.SteamTouchConfig.INPUT_CONTROLLER -> SessionPrefs.TOUCH_OFF
            SessionPrefs.touchMode(this) == SessionPrefs.TOUCH_GESTURES -> SessionPrefs.TOUCH_GESTURES
            options.mouseMode == com.droiddeck.launcher.input.SteamTouchConfig.MOUSE_RELATIVE -> SessionPrefs.TOUCH_PAD
            else -> SessionPrefs.TOUCH_DIRECT
        }
    }

    private fun applyTouchRouting() {
        val next = effectiveTouchMode()
        if (::touchpad.isInitialized) {
            val speed = steamTouchOptions?.trackpadSensitivity?.takeIf { steamTouchControls?.visibility == View.VISIBLE } ?: 1f
            touchpad.sensitivity = 1.15f * speed
        }
        if (next == routedTouchMode) return
        if (::touchscreenGestures.isInitialized) touchscreenGestures.cancel()
        gesturePointerReady = false
        if (::touchpad.isInitialized) touchpad.cancel()
        if (::directTouchHold.isInitialized) directTouchHold.cancel()
        if (CompositorHost.isStarted &&
            (deliversTouches(routedTouchMode) || deliversTouches(next)))
            WaylandCompositor.nativeSendTouch(3, -1, 0, 0)
        if (next == SessionPrefs.TOUCH_OFF) cursorVisible = false
        gestureTouchStreamGate.reset()
        routedTouchMode = next
        requestRelativeMouse()
        if (directTouchCursorHidden()) cursorVisible = false
    }

    private fun deliversTouches(mode: String) =
        mode == SessionPrefs.TOUCH_DIRECT || mode == SessionPrefs.TOUCH_AUTO

    private fun usingTouchpad(): Boolean = when (routedTouchMode) {
        SessionPrefs.TOUCH_PAD -> true
        SessionPrefs.TOUCH_DIRECT -> false
        else -> SessionState.mode != SessionService.MODE_STEAM || SessionState.steamUi == "desktop"
    }

    private fun drawerTouchMode(): String = when (routedTouchMode) {
        SessionPrefs.TOUCH_GESTURES, SessionPrefs.TOUCH_DIRECT,
        SessionPrefs.TOUCH_OFF, SessionPrefs.TOUCH_PAD -> routedTouchMode
        else -> if (usingTouchpad()) SessionPrefs.TOUCH_PAD else SessionPrefs.TOUCH_DIRECT
    }

    private val gamePictureBounds = FloatArray(4)
    private var topPictureMapped = false

    private fun sceneScale(rect: android.graphics.RectF): Float =
        SessionState.outputSize.first / rect.width()

    // Clearing button owners emits releases, so backend transitions share their lock with all mouse writes.
    private fun openEvdevMouse(): Unit = synchronized(heldButtons) {
        if (evdevMouseActive || !evdevMouseOn) return
        val writer = mouseWriter ?: com.droiddeck.launcher.input.FakeInputWriter(
            File(LinuxRuntime.sessionRoot(this), "dev/input").absolutePath,
            com.droiddeck.launcher.input.FakeInputWriter.MOUSE_SLOT,
        ).also { mouseWriter = it }
        if (!writer.open()) return
        heldButtons.clear()
        evdevMouseActive = true
        lastMouseX = Float.NaN
        lastMouseY = Float.NaN
        Log.i(TAG, "raw mouse channel active (pointer locked)")
    }

    private fun closeEvdevMouse(): Unit = synchronized(heldButtons) {
        if (!evdevMouseActive) return
        heldButtons.clear()
        mouseWriter?.softRelease()
        evdevMouseActive = false
        Log.i(TAG, "raw mouse channel idle")
    }

    private fun releaseEvdevMouse(): Unit = synchronized(heldButtons) {
        if (evdevMouseActive) heldButtons.clear()
        evdevMouseActive = false
        mouseWriter?.destroy()
        mouseWriter = null
        Log.i(TAG, "raw mouse channel removed")
    }

    private fun sendSceneDelta(dx: Float, dy: Float): Unit = synchronized(heldButtons) {
        val writer = if (evdevMouseActive) mouseWriter else null
        if (writer != null) writer.writeMouseDelta(dx, dy)
        else WaylandCompositor.sendPointerDelta(dx, dy)
    }

    private fun sendSceneButton(code: Int, down: Boolean): Unit = synchronized(heldButtons) {
        val raw = if (down) evdevMouseActive.also { guestButtonsDown[code] = it }
            else guestButtonsDown.remove(code) ?: evdevMouseActive
        val writer = if (raw) mouseWriter else null
        if (writer != null) writer.writeMouseButton(code.toShort(), down)
        else WaylandCompositor.nativeSendSceneInput(3, code, if (down) 1 else 0)
    }

    private fun sendSceneWheel(steps: Int, horizontal: Boolean = false): Unit = synchronized(heldButtons) {
        val writer = if (evdevMouseActive) mouseWriter else null
        if (writer != null) writer.writeMouseWheel(if (horizontal) 0 else -steps, if (horizontal) steps else 0, 120)
        else if (horizontal) WaylandCompositor.nativeSendSceneInput(11, 0, steps * 120)
        else WaylandCompositor.nativeSendSceneInput(4, steps, 0)
    }

    private fun sendMouseDelta(x: Float, y: Float) {
        cursorVisible = false
        val previousX = lastMouseX
        val previousY = lastMouseY
        lastMouseX = x
        lastMouseY = y
        val rect = drawnRect() ?: return
        if (previousX.isNaN() || previousY.isNaN()) return
        val scale = sceneScale(rect)
        sendSceneDelta((x - previousX) * scale, (y - previousY) * scale)
    }

    private fun drawnRect(): android.graphics.RectF? {
        val width = outputView().width.takeIf { it > 0 } ?: return null
        val height = outputView().height.takeIf { it > 0 } ?: return null
        topPictureMapped = CompositorHost.isStarted && WaylandCompositor.nativeGamePictureRect(gamePictureBounds)
        if (topPictureMapped) {
            return android.graphics.RectF(gamePictureBounds[0], gamePictureBounds[1], gamePictureBounds[2], gamePictureBounds[3])
        }
        val out = SessionState.outputSize
        val scale = minOf(width / out.first.toFloat(), height / out.second.toFloat())
        val drawnW = out.first * scale
        val drawnH = out.second * scale
        val left = (width - drawnW) / 2f
        val top = (height - drawnH) / 2f
        return android.graphics.RectF(left, top, left + drawnW, top + drawnH)
    }

    private var ignoreGameTouch = false
    private var touchEditorOpen by mutableStateOf(false)
    private var lockedSwipeUsed = false
    private var touchSlop = 0f
    private var lockedSwipeX = 0f
    private var lockedSwipeY = 0f
    private var dismissTouch = false
    private var sessionTouchDown = false

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(android.view.InputDevice.SOURCE_MOUSE)) return onMouse(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                sessionTouchDown = true
                dismissTouch = false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> sessionTouchDown = false
        }
        if (drawerOpen && drawerDocked && event.actionMasked == MotionEvent.ACTION_DOWN) {
            drawerLayerOpen = false
            drawerOpenState = false
            drawerPinned = true
            updateKeyboardRoute()
            dismissTouch = true
        }
        if (dismissTouch) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) dismissTouch = false
            return true
        }
        val uiBlocking = drawerOpen || gestureSettingsOpen || inputSettingsOpen || pipUi || SessionState.suspended
        val snapshot = com.droiddeck.launcher.input.TouchRouter.Snapshot(
            uiBlocking = uiBlocking,
            mode = routedTouchMode,
            steamSession = SessionState.mode == SessionService.MODE_STEAM,
            steamDesktopUi = SessionState.steamUi == "desktop",
        )
        val route = com.droiddeck.launcher.input.TouchRouter.decide(snapshot)
        if (route != touchRoute) {
            Log.i(TAG, "touch route $touchRoute -> $route (mode=$routedTouchMode steamUi=${SessionState.steamUi})")
            touchRoute = route
        }
        return when (route) {
            com.droiddeck.launcher.input.TouchRouter.Route.BLOCKED,
            com.droiddeck.launcher.input.TouchRouter.Route.OFF -> true
            com.droiddeck.launcher.input.TouchRouter.Route.GESTURES -> {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) gesturePointerReady = false
                touchscreenGestures.onTouch(event)
            }
            else -> {
                if (com.droiddeck.launcher.input.TouchRouter.steamKeyboardZone(snapshot)) {
                    val wasActive = threeFingerTap.active && event.actionMasked != MotionEvent.ACTION_DOWN
                    if (threeFingerTap.onTouch(event)) padBridge?.triggerSteamKeyboard()
                    if (threeFingerTap.active && !wasActive) {
                        if (route == com.droiddeck.launcher.input.TouchRouter.Route.TOUCHPAD) touchpad.cancel()
                        else {
                            directTouchHold.cancel()
                            WaylandCompositor.nativeSendTouch(3, -1, 0, 0)
                        }
                    }
                    if (threeFingerTap.active || wasActive) return true
                }
                if (route == com.droiddeck.launcher.input.TouchRouter.Route.TOUCHPAD) {
                    val rect = drawnRect() ?: return false
                    if (touchpad.bounds != rect) {
                        val fresh = touchpad.bounds.width() <= 1f
                        touchpad.bounds = rect
                        if (fresh) touchpad.place(rect.centerX(), rect.centerY())
                    }
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) placeTouchpadAtGuest(rect)
                    touchpad.onTouch(event)
                } else {
                    dispatchDirectTouch(event)
                }
            }
        }
    }

    private val directTouchSink = object : DirectTouchHold.Touch {
        override fun down(pointerId: Int, x: Float, y: Float) = sendDirectTouch(0, pointerId, x, y)
        override fun move(pointerId: Int, x: Float, y: Float) = sendDirectTouch(1, pointerId, x, y)
        override fun up(pointerId: Int, x: Float, y: Float) = sendDirectTouch(2, pointerId, x, y)
        override fun cancel() = WaylandCompositor.nativeSendTouch(3, -1, 0, 0)
    }

    private fun sendDirectTouch(action: Int, pointerId: Int, x: Float, y: Float) {
        val rect = drawnRect() ?: return
        val cx = x.coerceIn(rect.left, rect.right)
        val cy = y.coerceIn(rect.top, rect.bottom)
        WaylandCompositor.nativeSendTouch(action, pointerId,
            InputSpace.x(cx, outputView().width), InputSpace.y(cy, outputView().height))
        showCursor(cx, cy)
    }

    private fun dispatchDirectTouch(event: MotionEvent): Boolean {
        val rect = drawnRect() ?: return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN)
            ignoreGameTouch = topPictureMapped && !rect.contains(event.x, event.y)
        if (ignoreGameTouch) {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                directTouchHold.cancel()
                WaylandCompositor.nativeSendTouch(3, -1, 0, 0)
            }
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) ignoreGameTouch = false
            return true
        }
        return forwardTouch(event, rect)
    }

    private fun forwardTouch(event: MotionEvent, rect: android.graphics.RectF): Boolean {
        val swipeX = lockedSwipeX
        val swipeY = lockedSwipeY
        if (programLocksPointer() && event.actionMasked == MotionEvent.ACTION_MOVE && !lockedSwipeUsed &&
            abs(event.x - swipeX) <= touchSlop && abs(event.y - swipeY) <= touchSlop) return true
        val anchor = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP && event.actionIndex == 0 && event.pointerCount > 1) 1 else 0
        lockedSwipeX = event.getX(anchor)
        lockedSwipeY = event.getY(anchor)
        if ((event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) && lockedSwipeUsed) {
            lockedSwipeUsed = false
            directTouchHold.cancel()
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) lockedSwipeUsed = false
        if (lockedSwipeUsed && (event.actionMasked != MotionEvent.ACTION_MOVE || !programLocksPointer())) return true
        if (programLocksPointer() && event.actionMasked == MotionEvent.ACTION_MOVE) {
            if (lockedSwipeUsed) directTouchHold.cancelPendingHold() else directTouchHold.cancelTouch()
            lockedSwipeUsed = true
            val scale = sceneScale(rect)
            sendSceneDelta((event.x - swipeX) * scale, (event.y - swipeY) * scale)
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            if (!pointerLocked) showCursor(event.x.coerceIn(rect.left, rect.right), event.y.coerceIn(rect.top, rect.bottom))
            if (WaylandCompositor.nativeFocusTakesTouch()) {
                listOf(PointerGestures.BTN_LEFT, PointerGestures.BTN_RIGHT, PointerGestures.BTN_MIDDLE).forEach {
                    heldButtons.set(1, it, false)
                }
            }
        }
        directTouchHold.onTouch(event)
        return true
    }

    private fun onMouse(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_ENTER ->
                if (evdevMouseActive) sendMouseDelta(event.x, event.y) else movePointer(event.x, event.y, fromMouse = true)
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                if (evdevMouseActive) sendMouseDelta(event.x, event.y) else movePointer(event.x, event.y, fromMouse = true)
                guestMouseButton(event.actionButton)?.let { heldButtons.set(8, it, event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) }
            }
            MotionEvent.ACTION_SCROLL -> {
                val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                if (v != 0f) sendSceneWheel(-Math.round(v))
            }
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP -> {}
            else -> return false
        }
        return true
    }

    private fun isHardwareMouse(d: InputDevice?): Boolean =
        d != null && !d.isVirtual && (d.supportsSource(InputDevice.SOURCE_MOUSE) || d.supportsSource(InputDevice.SOURCE_MOUSE_RELATIVE))

    /** Android also sends the Back and Forward buttons as key events, so they are handled as keys. */
    private fun guestMouseButton(actionButton: Int): Int? = when (actionButton) {
        MotionEvent.BUTTON_SECONDARY -> PointerGestures.BTN_RIGHT
        MotionEvent.BUTTON_TERTIARY -> PointerGestures.BTN_MIDDLE
        MotionEvent.BUTTON_BACK, MotionEvent.BUTTON_FORWARD -> null
        else -> PointerGestures.BTN_LEFT
    }

    private fun mouseAttached(): Boolean = InputDevice.getDeviceIds().any { id ->
        val d = InputDevice.getDevice(id)
        isHardwareMouse(d) && d?.supportsSource(InputDevice.SOURCE_TOUCHPAD) != true
    }

    private fun externalMouseAttached(): Boolean {
        lastExternalMouse = InputDevice.getDeviceIds().map { InputDevice.getDevice(it) }
            .firstOrNull { device -> device != null && com.droiddeck.launcher.input.MouseBackInput.isExternalMouse(device) }
        return lastExternalMouse != null
    }

    private fun relativeMouseAttached(): Boolean = !isInMultiWindowMode && InputDevice.getDeviceIds().any { id ->
        val d = InputDevice.getDevice(id)
        isHardwareMouse(d) && d?.supportsSource(InputDevice.SOURCE_TOUCHPAD) != true
    }

    private fun updatePointerCapture() {
        if (!::surfaceView.isInitialized) return
        val view = window.decorView
        val want = (pointerLocked || relativeMouseAttached()) && resumed && hasWindowFocus() && !drawerOpen && !pcKeyboardOpen && !inputSettingsOpen && !pipUi && !bottomOutputActive && !touchEditorOpen && mouseAttached()
        if (want == view.hasPointerCapture()) return
        if (want) view.requestPointerCapture() else view.releasePointerCapture()
    }

    private fun programLocksPointer(): Boolean = pointerLocked

    private fun dropMouseCursor() {
        if (!mouseOwnsCursor || mouseAttached()) return
        mouseOwnsCursor = false
        uiHandler.removeCallbacks(cursorResync)
        cursorVisible = false
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        updatePointerCapture()
    }

    private var platformPointerShown: Boolean? = null

    private fun touchEditorChanged() {
        touchEditorOpen = steamTouchControls?.isEditing == true
        updatePointerCapture()
        applyPlatformPointer(appUiOwnsPointer())
    }

    private fun onlyPcKeyboardOpen(): Boolean =
        pcKeyboardOpen && !drawerOpen && !inputSettingsOpen && !pipUi && !touchEditorOpen

    private fun appUiOwnsPointer(): Boolean =
        drawerOpen || pcKeyboardOpen || inputSettingsOpen || pipUi || bottomOutputActive || touchEditorOpen

    private fun applyPlatformPointer(shown: Boolean) {
        if (!::sessionRoot.isInitialized || !::surfaceView.isInitialized) return
        if (shown == platformPointerShown) return
        platformPointerShown = shown
        val icon = if (shown) null
            else android.view.PointerIcon.getSystemIcon(this, android.view.PointerIcon.TYPE_NULL)
        sessionRoot.pointerIcon = icon
        surfaceView.pointerIcon = icon
    }

    private fun onCapturedPointer(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                var dx = event.x
                var dy = event.y
                for (i in 0 until event.historySize) {
                    dx += event.getHistoricalX(i)
                    dy += event.getHistoricalY(i)
                }
                if (pointerLocked) sendSceneDelta(dx, dy) else moveCapturedMouse(dx, dy)
            }
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE ->
                guestMouseButton(event.actionButton)?.let { heldButtons.set(8, it, event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) }
            MotionEvent.ACTION_SCROLL -> {
                val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                if (v != 0f) sendSceneWheel(-Math.round(v))
            }
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP -> {}
            else -> return false
        }
        return true
    }

    private fun logInputDevice(what: String, deviceId: Int) {
        val d = InputDevice.getDevice(deviceId) ?: return
        if (!PadBridge.isFromController(d)) return
        Log.i(TAG, String.format(java.util.Locale.ROOT, "controller %s: \"%s\" (%04x:%04x, id %d, sources 0x%x)",
            what, d.name, d.vendorId, d.productId, d.id, d.sources))
    }

    private fun steamTouch(): com.droiddeck.launcher.input.SteamTouchControls? {
        val device = com.droiddeck.launcher.input.SteamTouchDevice.current ?: return null
        steamTouchControls?.let { view ->
            if (view.device === device) return view
            view.cancelEditing()
            view.releaseAll()
            (view.parent as? android.view.ViewGroup)?.removeView(view)
            steamTouchControls = null
        }
        val root = onScreenControls?.parent as? android.view.ViewGroup ?: return null
        val view = com.droiddeck.launcher.input.SteamTouchControls(this, device,
            onMenu = { drawerOpen = true }, onKeyboard = ::togglePcKeyboard)
        view.visibility = View.GONE
        view.onEditingChanged = { touchEditorChanged() }
        view.onOptions = { options ->
            steamTouchOptions = options
            applyTouchRouting()
        }
        view.onPaste = ::pasteIntoSession
        view.onSaved = {
            device.plugged = false
            uiHandler.postDelayed({ updateOnScreenControls() }, 700)
        }
        view.onTouchMiss = miss@{ event ->
            if (!gestureTouchStreamGate.accepts(GestureTouchStreamGate.Source.ON_SCREEN_CONTROLS, event)) return@miss
            event.offsetLocation(view.left - surfaceView.left.toFloat(), view.top - surfaceView.top.toFloat())
            onTouchEvent(event)
        }
        root.addView(view, root.indexOfChild(onScreenControls) + 1)
        steamTouchControls = view
        steamTouchAvailable = true
        return view
    }

    private fun updateOnScreenControls() {
        updateOnScreenPad()
    }

    private fun updateOnScreenPad() {
        fun hideBottomControls() { bottomInputControls?.takeIf { it.visibility == View.VISIBLE }?.let { it.releaseAll(); it.visibility = View.GONE } }
        val forced = File(Environment.getExternalStorageDirectory(), "Download/droiddeck-osc")
            .takeIf { it.isFile }
            ?.let { FileUtils.readString(it)?.trim()?.lowercase() }
            ?: SessionPrefs.oscMode(this)
        val controls = onScreenControls ?: return
        fun showPinned() {
            controls.setPinnedOnly(true)
            val pinned = controls.hasPinned && !pipUi && !inputSettingsOpen
            if (!pinned) controls.releaseAll()
            controls.visibility = if (pinned) View.VISIBLE else View.GONE
        }
        if (pipUi || unfoldedPanel != null || pcKeyboardOpen || inputSettingsOpen ||
            (SessionState.mode == SessionService.MODE_STEAM && !SessionPrefs.builtinPad(this))) {
            onScreenButtonsVisible = false
            hideBottomControls()
            showPinned()
            steamTouchControls?.let { it.cancelEditing(); it.releaseAll(); it.visibility = View.GONE }
            com.droiddeck.launcher.input.SteamTouchDevice.current?.plugged = false
            applyTouchRouting()
            return
        }
        val buttonsOnly = forced == SessionPrefs.OSC_STEAM_QAM
        val wantsSteam = forced == SessionPrefs.OSC_STEAM_TOUCH && SessionState.mode == SessionService.MODE_STEAM
        val steam = if (wantsSteam) steamTouch() else null
        steamTouchInUse = steam != null
        if (wantsSteam && steam == null && !isFinishing && !isDestroyed) {
            uiHandler.removeCallbacks(steamTouchRetry)
            uiHandler.postDelayed(steamTouchRetry, 1000)
        }
        if (steam == null) {
            steamTouchControls?.let { it.cancelEditing(); it.releaseAll(); it.visibility = View.GONE }
            com.droiddeck.launcher.input.SteamTouchDevice.current?.plugged = false
            applyTouchRouting()
        }
        controls.setButtonsOnly(buttonsOnly)
        val show = when (forced) {
            SessionPrefs.OSC_ALWAYS -> true
            SessionPrefs.OSC_STEAM_QAM -> true
            SessionPrefs.OSC_NEVER -> false
            SessionPrefs.OSC_STEAM_TOUCH -> SessionState.mode == SessionService.MODE_STEAM || !PadBridge.anyControllerConnected()
            else -> !PadBridge.anyControllerConnected() && !SteamControllerBle.connected
        }
        onScreenButtonsVisible = show
        val drawn = show && !keyboardCoversPad()
        if (steam != null) {
            hideBottomControls()
            showPinned()
            if (!drawn) { steam.cancelEditing(); steam.releaseAll() }
            steam.visibility = if (drawn) View.VISIBLE else View.GONE
            com.droiddeck.launcher.input.SteamTouchDevice.current?.plugged = show
            applyTouchRouting()
            Log.i(TAG, "on-screen controls: Steam's touch controller " + if (drawn) "shown" else "hidden")
            return
        }
        val bottomRoot = bottomGame?.surfaceView?.parent as? android.view.ViewGroup
        if (bottomRoot != null && (drawn || controls.hasPinned)) {
            controls.releaseAll(); controls.visibility = View.GONE
            var bottom = bottomInputControls
            if (bottom?.parent !== bottomRoot) {
                (bottom?.parent as? android.view.ViewGroup)?.removeView(bottom)
                bottom = OnScreenControls(bottomRoot.context, padBridge).also { view ->
                    view.onTouchMiss = { event -> onBottomGameTouch(event) }
                    view.onFoldChanged = ::rememberPadFold
                    applyGamePadFold(view)
                    bottomRoot.addView(view, android.view.ViewGroup.LayoutParams(-1, -1))
                }
                bottomInputControls = bottom
            }
            bottom.updateLayout(primaryInputLayout)
            bottom.setButtonsOnly(buttonsOnly)
            bottom.setPinnedOnly(!drawn)
            bottom.visibility = View.VISIBLE
            return
        }
        hideBottomControls()
        val wasDrawn = controls.visibility == View.VISIBLE && !controls.isPinnedOnly
        if (!drawn) showPinned() else { controls.setPinnedOnly(false); controls.visibility = View.VISIBLE }
        if (drawn == wasDrawn) return
        Log.i(TAG, "on-screen controls " + when {
            !drawn -> "hidden"
            buttonsOnly -> "Steam + QAM"
            else -> "full pad"
        })
    }

    /** A game in front starts with the pad folded unless the person unfolded it in that game before; playing on the game folds it again. */
    private fun applyGamePadFold() {
        listOfNotNull(onScreenControls, bottomInputControls).forEach { applyGamePadFold(it) }
    }

    /** Slay the Spire 2's pad is played beside touch, so it starts unfolded, stays unfolded while the game is touched, and keeps its own fold. */
    private fun applyGamePadFold(controls: OnScreenControls) {
        val game = padFoldKey()
        val sts2 = com.droiddeck.launcher.input.Sts2Pad.owns(primaryInputLayout)
        controls.foldOnGameTap = game != null && !sts2
        if (game != null) controls.setQuickHidden(SessionPrefs.padFolded(this, game, default = !sts2))
    }

    private fun padFoldKey(): String? = gestureGame?.let { if (com.droiddeck.launcher.input.Sts2Pad.owns(primaryInputLayout)) "$it.sts2pad" else it }

    private fun rememberPadFold(folded: Boolean) {
        val game = padFoldKey() ?: return
        SessionPrefs.setPadFolded(this, game, folded)
        listOfNotNull(onScreenControls, bottomInputControls).forEach { it.setQuickHidden(folded) }
    }

    /** One picture for the session's telemetry, a few minutes after a game comes to the front (again from the start if it changes). */
    private fun scheduleSessionScreenshot() {
        uiHandler.removeCallbacks(sessionScreenshot)
        if (gestureGame != null && !com.droiddeck.launcher.session.SessionScreenshot.taken(SessionState.logDirectory))
            uiHandler.postDelayed(sessionScreenshot, com.droiddeck.launcher.session.SessionScreenshot.DELAY_MS)
    }

    private fun takeSessionScreenshot() {
        val dir = SessionState.logDirectory?.takeIf { it.isDirectory } ?: return
        if (gestureGame == null || isFinishing || isDestroyed || com.droiddeck.launcher.session.SessionScreenshot.taken(dir)) return
        if (pipUi || SessionState.suspended || !resumed) { uiHandler.postDelayed(sessionScreenshot, 30_000L); return }
        com.droiddeck.launcher.session.SessionScreenshot.capture(window, surfaceView, dir, uiHandler)
    }

    private fun keyboardCoversPad() =
        SessionState.mode == SessionService.MODE_STEAM && AgentGuest.steamKeyboard

    private fun releaseHeldGuestInput() {
        mouseBackInput.cancel()
        heldButtons.release(1 or 2 or 8 or 16)
        guestKeysDown.toList().forEach { sendGuestKey(it, false) }
        heldKeys.release(8 or 16 or 32)
    }

    private fun sendGuestKey(key: Int, down: Boolean, owner: Int = 1) {
        if (down && pipUi) return
        if (owner == 1) { if (down) guestKeysDown.add(key) else guestKeysDown.remove(key) }
        heldKeys.set(owner, key, down)
    }

    private fun capturePausedFrame(manual: Boolean = false) {
        if (!SessionState.running || pipUi || isInPictureInPictureMode || bottomOutputActive) return
        if (SessionState.suspended && pausedFrame != null) return
        if ((suspendPolicy == SessionPrefs.SUSPEND_NEVER && !manual && !SessionState.manualPause) || !::surfaceView.isInitialized) return
        if (surfaceView.holder.surface?.isValid != true) return
        val width = surfaceView.width
        val height = surfaceView.height
        if (width <= 0 || height <= 0) return
        val scale = minOf(1f, PAUSED_FRAME_MAX_EDGE / maxOf(width, height).toFloat())
        val bitmap = try {
            android.graphics.Bitmap.createBitmap(
                maxOf(1, (width * scale).toInt()), maxOf(1, (height * scale).toInt()), android.graphics.Bitmap.Config.ARGB_8888,
            )
        } catch (_: OutOfMemoryError) {
            return
        }
        val surfaceAt = IntArray(2).also { surfaceView.getLocationInWindow(it) }
        val overlayAt = IntArray(2).also { sessionOverlay.getLocationInWindow(it) }
        val left = surfaceAt[0] - overlayAt[0]
        val top = surfaceAt[1] - overlayAt[1]
        val bounds = android.graphics.Rect(left, top, left + width, top + height)
        try {
            android.view.PixelCopy.request(surfaceView, bitmap, { result ->
                if (result == android.view.PixelCopy.SUCCESS && !isDestroyed) {
                    pausedFrame = com.droiddeck.launcher.ui.PausedFrame(bitmap.asImageBitmap(), bounds)
                    pausedFrameWanted = false
                } else {
                    bitmap.recycle()
                }
            }, uiHandler)
        } catch (_: IllegalArgumentException) {
            bitmap.recycle()
        }
    }

    private fun pauseNow() {
        if (!SessionState.running || SessionState.suspended) return
        drawerOpen = false
        pausedFrame = null
        capturePausedFrame(manual = true)
        SessionService.pause(this)
    }

    private fun requestPausedFrame() {
        if (pausedFrame != null) return
        pausedFrameWanted = true
        if (resumed && surfaceW > 0) capturePausedFrame()
    }

    private fun pipBounds(): android.graphics.Rect {
        val rect = android.graphics.Rect()
        if (!::surfaceView.isInitialized || !surfaceView.getGlobalVisibleRect(rect)) return rect
        val (w, h) = SessionState.outputSize
        if (w <= 0 || h <= 0) return rect
        val scale = minOf(rect.width().toFloat() / w, rect.height().toFloat() / h)
        val fittedW = (w * scale).toInt()
        val fittedH = (h * scale).toInt()
        rect.inset((rect.width() - fittedW) / 2, (rect.height() - fittedH) / 2)
        return rect
    }

    private fun showPipUi(show: Boolean) {
        pipUi = show
        if (show) {
            if (::hud.isInitialized) hud.setHidden(true)
            drawerOpen = false
            pcKeyboardOpen = false
            pendingBackAction?.let(uiHandler::removeCallbacks)
            pendingBackAction = null
            releaseDrawerDirection()
            onScreenControls?.releaseAll()
            bottomInputControls?.releaseAll()
            releasePads()
            touchpad.cancel()
            directTouchHold.cancel()
            guestKeysDown.toList().forEach { sendGuestKey(it, false) }
            heldKeys.clear()
            heldButtons.clear()
            keyboard?.hide()
            sessionClipboard.stop()
            padMotion?.stop()
            cursorVisible = false
            closeSecondScreen(reset = false)
            onScreenControls?.visibility = View.GONE
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (CompositorHost.isStarted) {
                WaylandCompositor.nativeSendTouch(3, -1, 0, 0)
                listOf(PointerGestures.BTN_LEFT, PointerGestures.BTN_RIGHT, PointerGestures.BTN_MIDDLE).forEach {
                    heldButtons.set(1, it, false)
                }
                WaylandCompositor.nativeSetScaleMode(SCALE_FIT, ALIGN_CENTER)
            }
        } else if (!isFinishing && !isDestroyed) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            updateOnScreenControls()
            if (resumed) { sessionClipboard.start(); updatePadMotion() }
            if (started) {
                settleDualScreenControls()
                refreshSecondScreenDisplays()
            }
            if (CompositorHost.isStarted) applyFrameGen()
        }
    }

    override fun onUserLeaveHint() {
        if (::pip.isInitialized) pip.leaving()
        super.onUserLeaveHint()
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(inPip, newConfig)
        if (::pip.isInitialized) pip.changed(inPip)
        if (!inPip && surfaceW > 0) resizeOutputForWindow(surfaceW, surfaceH)
        applyUnfoldedControls()
        updateBottomGame()
    }

    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        if (::pip.isInitialized && (requestCode >= 0 || intent.component?.packageName == packageName ||
                intent.action in setOf(Intent.ACTION_CHOOSER, Intent.ACTION_SEND, Intent.ACTION_OPEN_DOCUMENT,
                    Intent.ACTION_GET_CONTENT, "android.settings.PICTURE_IN_PICTURE_SETTINGS"))) pip.background()
        super.startActivityForResult(intent, requestCode, options)
    }


    override fun onStart() {
        super.onStart()
        if (runtimeRemovalBlocked) return
        started = true
        if (::hud.isInitialized) hud.setBackgrounded(false)
        refreshActivityDisplayId()
        displayManager.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        com.droiddeck.launcher.input.DualScreen.watchTaken(bottomScreenListener)
        for (name in arrayOf("peak_refresh_rate", "min_refresh_rate")) {
            contentResolver.registerContentObserver(android.provider.Settings.System.getUriFor(name), false, refreshSettingObserver)
        }
        reconcileDock(shownOnDisplayId)
        settleDualScreenControls()
        refreshSecondScreenDisplays()
        if (secondScreenMode != SecondScreenMode.NONE && secondScreenPresentation == null) showSecondScreen(secondScreenMode)
        else openDualScreenControls()
        startedScreens++
        // A screen floating in picture-in-picture may never be resumed; screenshots still need its pixels.
        if (::surfaceView.isInitialized) com.droiddeck.launcher.agent.AgentRemote.capture = { dir, done ->
            com.droiddeck.launcher.session.SessionScreenshot.capture(window, surfaceView, dir, uiHandler, done)
        }
        SessionState.screenShown = true
        SessionService.setActivityVisible(this, true, sessionActivityDisplayId)
        updateBottomGame()
    }

    override fun onStop() {
        if (runtimeRemovalBlocked) { super.onStop(); return }
        started = false
        if (::hud.isInitialized) hud.setBackgrounded(true)
        displayManager.unregisterDisplayListener(displayListener)
        com.droiddeck.launcher.input.DualScreen.unwatchTaken(bottomScreenListener)
        contentResolver.unregisterContentObserver(refreshSettingObserver)
        if (!screenIsOff()) closeSecondScreen(reset = false)
        startedScreens = (startedScreens - 1).coerceAtLeast(0)
        // The person closed the small window a remote command opened: that's a "stop", wind it down.
        if (com.droiddeck.launcher.agent.RemotePip.owned && SessionState.running && !isChangingConfigurations && !screenIsOff()) {
            com.droiddeck.launcher.agent.RemotePip.owned = false
            com.droiddeck.launcher.agent.RemoteWindDown.used("closed the small window")
        }
        updateBottomGame()
        if (startedScreens == 0) {
            SessionState.screenShown = false
            SessionService.setActivityVisible(this, false, sessionActivityDisplayId)
        }
        super.onStop()
    }

    private var remotePipLaunch = false

    /**
     * A remote start opened this screen with ActivityOptions.makeLaunchIntoPip, so it should be floating already. If
     * Android ignored that, float it now, and failing that send it to the back: never stay full screen over the
     * person's app.
     */
    private fun floatForRemote() {
        if (isFinishing || isDestroyed) return
        if (isInPictureInPictureMode) {
            SessionEvents.record("remote.pip_start", emptyMap())
            pip.changed(true)
            return
        }
        val entered = runCatching {
            enterPictureInPictureMode(android.app.PictureInPictureParams.Builder()
                .setAspectRatio(android.util.Rational(16, 9)).build())
        }.getOrDefault(false)
        SessionEvents.record("remote.pip_fallback", mapOf("entered" to entered))
        if (!entered) {
            com.droiddeck.launcher.agent.RemotePip.owned = false
            SessionState.pipActive = false
            moveTaskToBack(true)
        }
    }

    /** Shows this screen over the lock screen and turns the screen on (unattended runs and signed remote commands only). */
    private fun showOverLockScreen(event: String?) {
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        event?.let { SessionEvents.record(it, emptyMap()) }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (intent.action == SessionService.ACTION_REMOTE_WAKE) {
            showOverLockScreen("remote.wake")
            return
        }
        if (intent.action == SessionService.ACTION_AGENT_START) {
            if (SessionState.running || SessionState.phase !in setOf(SessionPhase.IDLE, SessionPhase.FAILED)) {
                Log.w(TAG, "ignoring agent start while session phase is ${SessionState.phase}")
                return
            }
            // A stopped screen (phone locked, or a failed session left behind) recreates only once it shows
            // again, so a remote start has to bring it over the lock screen first.
            if (intent.getBooleanExtra(SessionService.EXTRA_REMOTE, false)) showOverLockScreen("remote.start")
            setIntent(intent)
            recreate()
            return
        }
        if (this.intent.getBooleanExtra(EXTRA_RETURN_HOME, false)) intent.putExtra(EXTRA_RETURN_HOME, true)
        if (!intent.hasExtra(EXTRA_LINK_TASK)) intent.putExtra(EXTRA_LINK_TASK, this.intent.getIntExtra(EXTRA_LINK_TASK, -1))
        setIntent(intent)
        if (intent.action == SessionService.ACTION_RESUME) {
            intent.action = null
            SessionService.resume(this)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::surfaceView.isInitialized) com.droiddeck.launcher.agent.AgentRemote.capture = { dir, done ->
            com.droiddeck.launcher.session.SessionScreenshot.capture(window, surfaceView, dir, uiHandler, done)
        }
        com.droiddeck.launcher.input.SystemKeyCapture.attach(this, { hasWindowFocus() && !appUiOwnsPointer() && CompositorHost.isStarted }) { event ->
            com.droiddeck.launcher.input.GuestKeys.send(event) { code, down -> sendGuestKey(code, down, 8) }
        }
        if (refreshActivityDisplayId() && started) {
            SessionService.setActivityDisplay(this, sessionActivityDisplayId)
        }
        applyFollowOrientation(resources.configuration)
        if (runtimeRemovalBlocked) return
        if (!SessionState.suspended) pausedFrame = null
        syncLoadingWithSession()
        if (::memoryHud.isInitialized && SessionState.running && SessionState.firstFrameSeen) memoryHud.refresh()
        if (intent?.action == SessionService.ACTION_RESUME) {
            intent.action = null
            SessionService.resume(this)
        }
        (getSystemService(INPUT_SERVICE) as? InputManager)
            ?.registerInputDeviceListener(deviceListener, Handler(Looper.getMainLooper()))
        padBridge?.setStickDeadZone(ControllerPrefs.deadZone(this))
        refreshSecondScreenDisplays()
        if (SessionState.guestPid > 1) padBridge?.syncConnectedControllers()
        onScreenControls?.reload()
        controllerSettings = ControllerPrefs.read(this)
        resumed = true
        updatePointerCapture()
        if (!pipUi) sessionClipboard.start()
        updatePadMotion()
        ControllerPrefs.prefs(this).registerOnSharedPreferenceChangeListener(shortcutPrefListener)
        readPrefs()
        refreshInputProfile()
        refreshControls()
        if (::pip.isInitialized) pip.resumed()
        if (CompositorHost.isStarted) applyFrameGen()
    }

    override fun onPause() {
        com.droiddeck.launcher.input.SystemKeyCapture.detach(this)
        if (runtimeRemovalBlocked) { super.onPause(); return }
        physicalShortcuts.clear()
        backQamInput.cancel()
        mouseBackInput.cancel()
        capturePausedFrame()
        padBridge?.setInputEnabled(false)
        sessionClipboard.stop()
        if (::touchscreenGestures.isInitialized) touchscreenGestures.cancel()
        if (::touchpad.isInitialized) touchpad.cancel()
        if (::directTouchHold.isInitialized) directTouchHold.cancel()
        uiHandler.removeCallbacks(clearRecognizedGesture)
        uiHandler.removeCallbacks(cursorResync)
        val screenOff = screenIsOff()
        if (!screenOff) {
            gestureSettingsOpen = false
            inputSettingsOpen = false
        }
        releasePads()
        heldKeys.clear()
        heldButtons.clear()
        if (!screenOff) {
            drawerOpen = false
            pcKeyboardOpen = false
        }
        (getSystemService(INPUT_SERVICE) as? InputManager)?.unregisterInputDeviceListener(deviceListener)
        releaseDrawerDirection()
        onScreenControls?.releaseAll()
        bottomInputControls?.releaseAll()
        resumed = false
        updatePointerCapture()
        updatePadMotion()
        keyboard?.takeIf { it.shown }?.hide()
        ControllerPrefs.prefs(this).unregisterOnSharedPreferenceChangeListener(shortcutPrefListener)
        super.onPause()
    }

    private fun outputHolder(): SurfaceHolder = bottomGame?.holder ?: surfaceView.holder

    private fun outputView(): SurfaceView = bottomGame?.takeIf { bottomOutputActive }?.surfaceView ?: surfaceView

    private fun onOutputAttached(holder: SurfaceHolder) {
        if (holder !== outputHolder()) return
        bottomOutputActive = bottomGame?.holder === holder
        updateOnScreenPad()
        updatePointerCapture()
        if (bottomOutputActive) bottomRecoveries = 0
        if (CompositorHost.isStarted) WaylandCompositor.nativeSetCursorComposite(bottomOutputActive)
        surfaceView.visibility = if (bottomOutputActive) View.INVISIBLE else View.VISIBLE
        Log.i(TAG, "compositor output attached: " +
            if (bottomOutputActive) "bottom screen display ${bottomGame?.display?.displayId}" else "phone")
        if (pausedFrameWanted) uiHandler.postDelayed({
            if (pausedFrameWanted && pausedFrame == null && resumed) capturePausedFrame()
        }, PAUSED_FRAME_REDRAW_MS)
    }

    private fun bottomGameDisplay(): Display? {
        if (!::displayManager.isInitialized) return null
        return com.droiddeck.launcher.input.DualScreen.sessionDisplay(this, displayManager, shownOnDisplayId)
            ?.takeIf { it.isValid && com.droiddeck.launcher.input.DualScreen.builtIn(it) }
    }

    private fun putGameOnBottom(on: Boolean) {
        if (on && bottomGame == null && bottomGameDisplay() == null) {
            android.widget.Toast.makeText(this, R.string.swap_screens_unavailable, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        SessionState.gameOnBottom = on
        gameOnBottom = on
        Log.i(TAG, "game screen: " + if (on) "bottom" else "top")
        updateBottomGame()
    }

    private fun updateBottomGame() {
        if (!::surfaceView.isInitialized) return
        val target = bottomGameDisplay()
        val want = com.droiddeck.launcher.ui.GameScreenSwap.wanted(
            requested = gameOnBottom,
            activityStarted = started && !runtimeRemovalBlocked,
            sessionEnded = ended,
            inPip = pipUi || isInPictureInPictureMode,
            bottomScreenFree = target != null,
        )
        val shown = if (want) target else null
        val current = bottomGame
        if (current != null && current.display.displayId == shown?.displayId) return
        if (current != null || shown != null) cancelOutputTouches()
        if (current != null) {
            restoreTopOutput(current)
            runCatching { current.dismiss() }
        }
        if (shown != null) {
            closeSecondScreen(reset = false)
            val screen = com.droiddeck.launcher.ui.BottomGameScreen(this, shown, this, ::onBottomGameTouch)
            bottomGame = screen
            surfaceW = 0
            surfaceH = 0
            screen.setOnDismissListener {
                if (bottomGame === screen) {
                    restoreTopOutput(screen)
                    refreshSecondScreenDisplays()
                }
            }
            try {
                screen.show()
            } catch (e: Exception) {
                restoreTopOutput(screen)
                runCatching { screen.dismiss() }
                Log.w(TAG, "could not show the game on ${shown.name}", e)
            }
            if (bottomGame === screen) Log.i(TAG, "requested game output on the bottom screen (display ${shown.displayId})")
        }
        refreshSecondScreenDisplays()
    }

    private fun cancelOutputTouches() {
        cancelTouchGestures()
        if (::directTouchHold.isInitialized) directTouchHold.cancel()
        if (CompositorHost.isStarted && deliversTouches(routedTouchMode)) WaylandCompositor.nativeSendTouch(3, -1, 0, 0)
    }

    private fun recoverBottomOutput(screen: com.droiddeck.launcher.ui.BottomGameScreen) {
        if (bottomGame !== screen || bottomOutputActive || !started || screen.holder.surface?.isValid == true) return
        Log.i(TAG, "bottom screen surface gone - game back on the top screen")
        restoreTopOutput(screen)
        runCatching { screen.dismiss() }
        refreshSecondScreenDisplays()
        if (++bottomRecoveries <= BOTTOM_RECOVERY_TRIES) uiHandler.postDelayed({ updateBottomGame() }, BOTTOM_RECOVERY_MS)
    }

    private fun restoreTopOutput(screen: com.droiddeck.launcher.ui.BottomGameScreen) {
        if (bottomGame !== screen) return
        bottomGame = null
        bottomOutputActive = false
        updateOnScreenPad()
        surfaceW = 0
        surfaceH = 0
        CompositorHost.detach(screen.holder.surface)
        surfaceView.visibility = View.VISIBLE
        applyOutputPacing()
        if (surfaceView.holder.surface?.isValid == true) surfaceCreated(surfaceView.holder)
    }

    private fun onBottomGameTouch(event: MotionEvent): Boolean {
        if (pipUi) return true
        if (!event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            drawerControllerActive = false
            gestureTouchStreamGate.reset()
        }
        if (!gestureTouchStreamGate.accepts(GestureTouchStreamGate.Source.SURFACE, event)) return false
        return onTouchEvent(event)
    }

    @androidx.compose.runtime.Composable
    private fun SwappedTopPanel() {
        val pages = bottomPages()
        val swapBack = { putGameOnBottom(false) }
        val steam = SessionState.mode == SessionService.MODE_STEAM
        val openMenu = { drawerOpen = true }
        fun bar(title: String?, extras: List<com.droiddeck.launcher.ui.BarExtra> = emptyList(), tabs: com.droiddeck.launcher.ui.BarTabs? = null) =
            com.droiddeck.launcher.ui.BottomBarModel(
                title, openMenu, openMenu, if (steam) ({ tapSteamButton() }) else null, if (steam) ({ tapQam() }) else null,
                extras + com.droiddeck.launcher.ui.BarExtra(getString(R.string.swap_screens), icon = R.drawable.ic_bottom_swap, onClick = swapBack),
                tabs = tabs,
            )
        val keyboardExtra = com.droiddeck.launcher.ui.BarExtra(getString(R.string.second_show_keyboard), icon = R.drawable.ic_bottom_keyboard) {
            keyboard?.toggle()
        }
        val profileLayout = secondaryInputLayout
        androidx.compose.foundation.layout.Box(
            Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)
                .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } },
        ) {
            when {
                secondScreenMode.controls && (secondScreenMode != SecondScreenMode.DECK_CONTROLS || SessionState.deckPad) ->
                    androidx.compose.foundation.layout.Column(Modifier.fillMaxSize()) {
                        when (secondScreenMode) {
                            SecondScreenMode.KEYBOARD_TRACKPAD ->
                                com.droiddeck.launcher.ui.BottomScreenBar(bar(getString(SecondScreenMode.KEYBOARD_TRACKPAD.label), listOf(keyboardExtra)))
                            SecondScreenMode.DECK_CONTROLS -> com.droiddeck.launcher.ui.BottomScreenBar(bar(getString(SecondScreenMode.DECK_CONTROLS.label),
                                tabs = com.droiddeck.launcher.ui.deckPanelTabs(this@SessionActivity, SessionPrefs.deckPanel(this@SessionActivity), ::selectDeckPanel)))
                            else -> com.droiddeck.launcher.ui.BottomScreenBar(bar(getString(secondScreenMode.label)))
                        }
                        androidx.compose.runtime.key(profileLayout) {
                            androidx.compose.ui.viewinterop.AndroidView(
                                factory = { context -> com.droiddeck.launcher.ui.InputSurfaceView(context, padBridge, profileLayout?.elements.orEmpty(),
                                    surfaceStyle = profileLayout?.style ?: com.droiddeck.launcher.input.InputSurfaceStyle()) },
                                modifier = Modifier.fillMaxWidth().weight(1f),
                            )
                        }
                    }
                secondScreenMode == SecondScreenMode.TERMINAL -> androidx.compose.foundation.layout.Column(Modifier.fillMaxSize()) {
                    var terminal by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<com.droiddeck.launcher.ui.SessionTerminalPanel?>(null) }
                    com.droiddeck.launcher.ui.BottomScreenBar(bar(getString(SecondScreenMode.TERMINAL.label), listOf(
                        com.droiddeck.launcher.ui.BarExtra(getString(R.string.drawer_keyboard), icon = R.drawable.ic_bottom_keyboard) { terminal?.showKeyboard() },
                    )))
                    androidx.compose.ui.viewinterop.AndroidView(
                        factory = { context -> com.droiddeck.launcher.ui.SessionTerminalPanel(context).also { terminal = it } },
                        modifier = Modifier.fillMaxWidth().weight(1f),
                    )
                }
                pages.isEmpty() -> com.droiddeck.launcher.ui.BottomScreenBar(bar(null))
                else -> BottomDashboard(
                    pages, com.droiddeck.launcher.ui.SessionBottomTab.picked(SessionState.sessionId),
                    gameStarts = gameStarts,
                    onPage = { com.droiddeck.launcher.ui.SessionBottomTab.pick(SessionState.sessionId, it) },
                    bar = bar(getString(R.string.second_mode_dashboard)),
                    strip = { pageId ->
                        com.droiddeck.launcher.ui.SessionBottomStrip(pageId) { if (::hud.isInitialized) hud.liveFps else null }
                    },
                )
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val decor = window.decorView
        decor.requestUnbufferedDispatch(unbufferedSources())
        decor.viewTreeObserver.addOnGlobalFocusChangeListener { _, _ -> decor.post { decor.requestUnbufferedDispatch(unbufferedSources()) } }
    }

    private fun unbufferedSources() =
        if (lowLatency) UNBUFFERED_SOURCES or InputDevice.SOURCE_CLASS_POINTER else UNBUFFERED_SOURCES

    private fun applyLowLatency() {
        com.droiddeck.launcher.input.FakeInputWriter.setLowLatency(lowLatency)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) window.decorView.requestUnbufferedDispatch(unbufferedSources())
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) backQamInput.cancel()
        if (!hasFocus) mouseBackInput.cancel()
        if (runtimeRemovalBlocked) return
        if (!hasFocus) {
            if (::touchscreenGestures.isInitialized) touchscreenGestures.cancel()
            if (::touchpad.isInitialized) touchpad.cancel()
            releaseHeldGuestInput()
        }
        if (hasFocus && !pipUi) {
            goFullscreen()
            refreshClipboard()
        }
        updatePointerCapture()
    }

    fun refreshClipboard() {
        if (resumed) sessionClipboard.refresh()
    }

    private fun goFullscreen() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30)
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    /** One flavour line per activity, so it holds still through the launch. */
    private val launchFlavor: String by lazy { com.droiddeck.launcher.session.LaunchInfo.flavor(System.nanoTime() / 1000) }

    /** The launch lines, read again as the loading step changes, and when the guest says which engine it started, so the
     *  FEX line, rotation row and engine line show once known. */
    @androidx.compose.runtime.Composable
    private fun launchLines(step: String): List<String> =
        androidx.compose.runtime.remember(step, com.droiddeck.launcher.session.LaunchInfo.engine) { runCatching { com.droiddeck.launcher.session.LaunchInfo.lines(this) }.getOrDefault(emptyList()) }

    /** The first-frame callback fires once, and only to an activity listening then, so attach and resume read the state. */
    private fun syncLoadingWithSession() {
        if (!::loading.isInitialized || !::hud.isInitialized || !::memoryHud.isInitialized) return
        if (!loading.visible || loading.ended || !SessionState.running) return
        if (!com.droiddeck.launcher.session.LaunchInfo.sessionDrawn(SessionState.firstFrameSeen)) return
        loading.visible = false
        hud.start()
        memoryHud.start()
    }

    private val endListener: (Int) -> Unit = { status -> onSessionEnded(status) }
    private val firstFrameListener = Runnable {
        SessionEvents.firstFrame()
        if (SessionState.mode == SessionService.MODE_STEAM) SteamRepair.clientShown(this)
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            loading.visible = false
            com.droiddeck.launcher.session.LaunchInfo.firstFrame(System.currentTimeMillis())
            hud.start()
            memoryHud.start()
            if (started) {
                settleDualScreenControls()
                openDualScreenControls()
            }
        }
    }

    override fun onDestroy() {
        com.droiddeck.launcher.agent.AgentRemote.capture = null
        if (AgentGuest.readyListener === agentReadyListener) AgentGuest.readyListener = null
        if (com.droiddeck.launcher.session.GamePacing.listener === pacingListener) com.droiddeck.launcher.session.GamePacing.listener = null
        relativeMouseRequests.shutdownNow()
        backQamInput.cancel()
        uiHandler.removeCallbacks(steamTouchRetry)
        uiHandler.removeCallbacks(cursorResync)
        uiHandler.removeCallbacks(sessionScreenshot)
        releaseEvdevMouse()
        if (runtimeRemovalBlocked) { super.onDestroy(); return }
        watching = false
        releaseDrawerDirection()
        pendingBackAction?.let(uiHandler::removeCallbacks)
        pendingBackAction = null
        if (::pip.isInitialized) pip.destroyed()
        closeSecondScreen(reset = false)
        uiScope.cancel()
        bottomInputControls?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        bottomInputControls = null
        bottomGame?.let { screen -> bottomGame = null; runCatching { screen.dismiss() } }
        if (::hud.isInitialized) hud.stop()
        if (::memoryHud.isInitialized) memoryHud.stop()
        inputMotion.stop()
        padBridge?.setInputEnabled(false)
        physicalInputBindings?.close()
        padBridge?.stop()
        DeckControls.clearRouter(inputRouter)
        inputRouter = null
        heldKeys.clear()
        heldButtons.clear()
        steamController?.stop()
        if (SessionState.padBridge === padBridge) SessionState.padBridge = null
        padMotion?.stop()
        if (SessionState.deckPadListener === deckPadListener) SessionState.deckPadListener = null
        if (SessionState.endListener === endListener) SessionState.endListener = null
        WaylandCompositor.clearFirstFrameListener(firstFrameListener)
        WaylandCompositor.clearPointerLockListener(pointerLockListener)
        super.onDestroy()
    }

    override fun finish() {
        if (isFinishing) return
        if (!closeAtOnce && intent.getBooleanExtra(EXTRA_RETURN_HOME, false)) {
            closeLinkTasks()
            if (!isTaskRoot) moveTaskToBack(true)
            super.finishAndRemoveTask()
        } else super.finish()
        overridePendingTransition(0, 0)
    }

    private fun closeLinkTasks() {
        val linkTask = intent.getIntExtra(EXTRA_LINK_TASK, -1)
        if (linkTask == -1) return
        val tasks = runCatching { getSystemService(android.app.ActivityManager::class.java)?.appTasks }.getOrNull().orEmpty()
        for (task in tasks) {
            runCatching {
                val info = task.taskInfo
                @Suppress("DEPRECATION")
                val id = if (android.os.Build.VERSION.SDK_INT >= 29) info.taskId else info.persistentId
                val base = info.baseIntent
                if (id == linkTask && base.component?.className == FrontEndActivity::class.java.name &&
                    com.droiddeck.launcher.frontend.GameLaunchIntent.accepts(base.action)) task.finishAndRemoveTask()
            }
        }
    }

    companion object {
        const val EXTRA_RETURN_HOME = "returnHome"
        const val EXTRA_LINK_TASK = "linkTask"
        const val EXTRA_REPAIR_RUNTIME = "repairRuntime"
        private const val PAUSED_FRAME_MAX_EDGE = 1920f
        private const val PAUSED_FRAME_REDRAW_MS = 150L
        private const val BOTTOM_RECOVERY_MS = 1_000L
        private const val BOTTOM_RECOVERY_TRIES = 3
        private const val TAG = "SessionActivity"
        private const val PASTE_OWNER = 64
        private const val PASTE_SETTLE_MS = 250L
        private const val SIGN_IN_TYPE_DELAY_MS = 400L
        private var startedScreens = 0
        @Volatile private var activeInstallWorker: Any? = null
        private const val FEX_MISSING = "droiddeck-fex: x86 Linux programs need"
        private const val UNBUFFERED_SOURCES = InputDevice.SOURCE_CLASS_JOYSTICK or InputDevice.SOURCE_CLASS_TRACKBALL or InputDevice.SOURCE_CLASS_POSITION
        private const val CURSOR_PAD_HOLD_MS = 1200L
        private const val CURSOR_RESYNC_IDLE_TICKS = 33
        private const val BTN_SIDE = 0x113
        private const val BTN_EXTRA = 0x114
        private const val RELATIVE_MOUSE_MAX_RETRIES = 5
        private const val DRAWER_HAT_THRESHOLD = 0.5f
        private const val DRAWER_STICK_ENTER_THRESHOLD = 0.55f
        private const val DRAWER_STICK_EXIT_THRESHOLD = 0.35f
        private const val DRAWER_DIRECTION_MARGIN = 1.15f
        private const val DRAWER_ACTIVE_DIRECTION_MARGIN = 0.85f
        private const val DRAWER_SLOW_REPEAT_FLOOR_MS = 240L
        private const val DRAWER_FAST_REPEAT_INTERVAL_MS = 90L
        private const val DRAWER_REPEAT_ACCELERATION_MS = 1_400L
        private const val SCALE_FIT = 1
        private const val ALIGN_CENTER = 0
        private const val ALIGN_PICTURE_TOP = 3
        private const val ALIGN_PICTURE_BOTTOM = 4
        private const val ALIGN_PICTURE_LEFT = 5
        private const val ALIGN_PICTURE_RIGHT = 6
        private val RUNTIME_LINES = PackageLines(
            R.string.session_runtime_downloading, R.string.session_runtime_downloading_mb,
            R.string.session_runtime_checking, R.string.session_runtime_unpacking,
            LoadingState.Topic.RUNTIME, checkingReadable = true,
        )
        private val PROTON_LINES = PackageLines(
            R.string.session_proton_downloading, R.string.session_proton_downloading_mb,
            R.string.session_proton_checking, R.string.session_proton_unpacking,
            LoadingState.Topic.STEAM, checkingReadable = false,
        )
    }
}


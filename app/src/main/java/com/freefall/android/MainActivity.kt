package com.freefall.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.accessibility.AccessibilityManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView

class MainActivity : Activity(), FreefallConnection.Listener {
    private lateinit var urlInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var modeSpinner: Spinner
    private lateinit var driveConsent: CheckBox
    private lateinit var connectButton: Button
    private lateinit var captureButton: Button
    private lateinit var taskInput: EditText
    private lateinit var sendButton: Button
    private lateinit var voiceButton: Button
    private lateinit var statusText: TextView
    private lateinit var accessibilityButton: Button
    private var pendingConnection: FreefallConnection? = null
    private var captureStarted = false
    private var sessionReady = false
    private var cleartextWarningAcceptedUrl: String? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var speechListening = false
    private var pendingVoiceStart = false

    private val captureRequestCode = 7102
    private val microphoneRequestCode = 7103

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != captureRequestCode) return
        if (resultCode == Activity.RESULT_OK && data != null) {
            val serviceIntent = Intent(this, ScreenCaptureService::class.java)
                .putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent)
            captureStarted = true
            captureButton.text = "Stop screen sharing"
            sendButton.isEnabled = true
            voiceButton.isEnabled = true
            setStatus("Screen sharing is active. Freefall can now see the screen.")
        } else {
            setStatus("Screen sharing was not approved. The session remains connected without frames.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 44)
        }
        setStatus("Not connected. Start the Freefall brain on your Windows/Linux computer first.")
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(24))
            setBackgroundColor(0xFF07111E.toInt())
            // Keep the native form clear of status/navigation bars on Android 15+ edge-to-edge devices.
            setOnApplyWindowInsetsListener { view, insets ->
                @Suppress("DEPRECATION")
                view.setPadding(
                    dp(20) + insets.systemWindowInsetLeft,
                    dp(20) + insets.systemWindowInsetTop,
                    dp(20) + insets.systemWindowInsetRight,
                    dp(24) + insets.systemWindowInsetBottom
                )
                @Suppress("DEPRECATION")
                insets.consumeSystemWindowInsets()
            }
        }
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content)

        content.addView(TextView(this).apply {
            text = "FREEFALL"
            textSize = 28f
            letterSpacing = 0.14f
            setTextColor(0xFF67E8D4.toInt())
        }, matchWrap())
        content.addView(TextView(this).apply {
            text = "Android client · connects to your desktop brain"
            textSize = 14f
            setTextColor(0xFF9FB2C7.toInt())
        }, marginParams(bottom = 22))

        section(content, "BRAIN CONNECTION")
        urlInput = field("WebSocket URL", "").apply { hint = "ws://PC-LAN-IP:8765/v1/session" }.also { content.addView(it, marginParams(bottom = 10)) }
        tokenInput = field("Remote bearer token", "").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            contentDescription = "Remote bearer token, password field"
        }.also { content.addView(it, marginParams(bottom = 10)) }
        val tokenHelp = TextView(this).apply {
            text = "On your computer, start the remote Freefall server and paste its token here. Use the computer LAN IP—not localhost or the phone IP. The token stays in memory and is not saved."
            textSize = 12f; setTextColor(0xFF8298AE.toInt())
        }
        content.addView(tokenHelp, marginParams(bottom = 16))

        section(content, "PERMISSION MODE")
        modeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("dry-run · preview only", "guide · explain, never act", "drive · can control this phone"))
            setBackgroundColor(0xFF14263A.toInt())
        }
        content.addView(modeSpinner, marginParams(bottom = 8))
        driveConsent = CheckBox(this).apply {
            text = "I explicitly allow Drive actions on this phone"
            setTextColor(0xFFE4EDF6.toInt())
            buttonTintList = android.content.res.ColorStateList.valueOf(0xFF67E8D4.toInt())
            isChecked = false
        }
        content.addView(driveConsent, marginParams(bottom = 14))

        connectButton = button("Connect to brain").also { content.addView(it, marginParams(bottom = 10)) }
        connectButton.setOnClickListener { connect() }
        accessibilityButton = button("Enable Freefall Accessibility").also { content.addView(it, marginParams(bottom = 10)) }
        accessibilityButton.setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        captureButton = button("Start screen sharing").also { content.addView(it, marginParams(bottom = 18)) }
        captureButton.setOnClickListener { toggleCapture() }
        // Keep these controls tappable so an unconnected app explains what is needed.
        captureButton.isEnabled = true

        section(content, "TASK")
        taskInput = field("What should Freefall do?", "Summarize this page and suggest next steps.").apply {
            minLines = 3; gravity = Gravity.TOP or Gravity.START
        }
        content.addView(taskInput, marginParams(bottom = 10))
        sendButton = button("Send task").also { content.addView(it, marginParams(bottom = 18)) }
        sendButton.isEnabled = true
        sendButton.setOnClickListener {
            val ok = FreefallRuntime.connection?.sendTask(taskInput.text.toString()) == true
            setStatus(if (ok) "Task sent to the Freefall brain." else "Connect to the Freefall brain first. Screen sharing is optional for text and voice tasks.")
        }
        voiceButton = button("Speak a task").also { content.addView(it, marginParams(bottom = 18)) }
        voiceButton.isEnabled = true
        voiceButton.setOnClickListener {
            if (speechListening) {
                stopVoiceInput()
                setStatus("Voice input cancelled.")
            } else startVoiceInput()
        }

        section(content, "STATUS")
        statusText = TextView(this).apply {
            textSize = 13f; setTextColor(0xFFE4EDF6.toInt())
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setBackgroundColor(0xFF102338.toInt())
            text = "Not connected"
        }
        content.addView(statusText, marginParams(bottom = 22))

        content.addView(TextView(this).apply {
            text = "Privacy: screen sharing is opt-in. With Freefall Accessibility enabled, detectable password fields are excluded and blacked out. You can explicitly choose to share without Accessibility, but password fields may then be visible in frames. Voice uses Android speech recognition; if on-device recognition is unavailable, your configured speech service may process the audio."
            textSize = 12f; setTextColor(0xFF8298AE.toInt())
        }, matchWrap())

        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        root.requestApplyInsets()
        refreshAccessibilityStatus()
    }

    private fun connect() {
        val url = urlInput.text.toString().trim()
        if (url.isBlank()) { setStatus("Enter your desktop brain URL."); return }
        val mode = when (modeSpinner.selectedItemPosition) { 1 -> "guide"; 2 -> "drive"; else -> "dry-run" }
        if (mode == "drive" && !driveConsent.isChecked) {
            setStatus("Drive is blocked until you explicitly check the consent box."); return
        }
        val accessibilityReady = isAccessibilityEnabled() && FreefallAccessibilityService.instance != null
        if (mode == "drive" && !accessibilityReady) {
            AlertDialog.Builder(this)
                .setTitle("Drive needs Accessibility")
                .setMessage("Enable Freefall Accessibility before connecting in Drive mode. It allows approved touch gestures on this phone. Connection, dry-run and guide do not require it.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Open settings") { _, _ -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .show()
            return
        }
        if (url.startsWith("ws://", ignoreCase = true) && cleartextWarningAcceptedUrl != url) {
            AlertDialog.Builder(this)
                .setTitle("Unencrypted connection")
                .setMessage("ws:// does not encrypt the bearer token or screen data in transit. Continue only on a private, trusted LAN. For other networks, configure TLS and use wss://.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Continue on trusted LAN") { _, _ -> cleartextWarningAcceptedUrl = url; connect() }
                .show()
            return
        }
        stopConnection()
        val dm = realDisplaySize()
        FreefallRuntime.selectedMode = mode
        FreefallRuntime.driveConsent = mode == "drive" && driveConsent.isChecked
        FreefallRuntime.accessibilityAvailable = accessibilityReady
        FreefallRuntime.allowUnverifiedCapture = false
        val conn = FreefallConnection(
            this,
            mode,
            dm.first,
            dm.second,
            accessibilityEnabled = accessibilityReady,
            token = tokenInput.text.toString()
        )
        pendingConnection = conn
        FreefallRuntime.connection = conn
        connectButton.isEnabled = false
        conn.connect(url)
    }

    private fun toggleCapture() {
        if (captureStarted) {
            stopCaptureService()
            captureStarted = false
            captureButton.text = "Start screen sharing"
            stopVoiceInput()
            setStatus("Screen sharing stopped. You can still send typed or voice tasks.")
            return
        }
        if (!sessionReady || FreefallRuntime.connection == null) { setStatus("Connect to the Freefall brain first. The Android screen-sharing permission prompt appears after connection."); return }
        val accessibilityReady = isAccessibilityEnabled() && FreefallAccessibilityService.instance != null
        if (accessibilityReady) {
            FreefallRuntime.allowUnverifiedCapture = false
            requestScreenCapturePermission()
        } else {
            AlertDialog.Builder(this)
                .setTitle("Share without password masking?")
                .setMessage("Screen sharing works without Accessibility, but password fields cannot be reliably masked. Only continue if the visible screen is safe to transmit.")
                .setNegativeButton("Cancel", null)
                .setNeutralButton("Enable Accessibility") { _, _ -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .setPositiveButton("Share without masking") { _, _ ->
                    FreefallRuntime.allowUnverifiedCapture = true
                    requestScreenCapturePermission()
                }
                .show()
        }
    }

    private fun requestScreenCapturePermission() {
        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(projectionManager.createScreenCaptureIntent(), captureRequestCode)
    }

    private fun stopCaptureService() {
        FreefallRuntime.captureActive = false
        stopService(Intent(this, ScreenCaptureService::class.java).setAction(ScreenCaptureService.ACTION_STOP))
    }

    private fun stopConnection() {
        stopCaptureService()
        captureStarted = false
        FreefallRuntime.captureActive = false
        pendingConnection?.disconnect()
        pendingConnection = null
        FreefallRuntime.connection = null
        sessionReady = false
        connectButton.isEnabled = true
        captureButton.isEnabled = true
        captureButton.text = "Start screen sharing"
        sendButton.isEnabled = true
        voiceButton.isEnabled = true
        stopVoiceInput()
        FreefallRuntime.allowUnverifiedCapture = false
    }

    override fun onStatus(message: String) = runOnUiThread {
        if (captureStarted && !FreefallRuntime.captureActive) {
            captureStarted = false
            captureButton.text = "Start screen sharing"
        }
        setStatus(message)
    }

    override fun onSessionCreated(provider: String?, decider: String?, missingKey: String?) = runOnUiThread {
        val brainInfo = buildString {
            append("Freefall brain connected.")
            if (!provider.isNullOrBlank()) append("\nPlanner/provider: $provider")
            if (!decider.isNullOrBlank()) append("\nSafety decider: $decider")
            if (!missingKey.isNullOrBlank()) append("\nMissing configuration: $missingKey")
            append("\n\nWhen you start screen sharing, Android will show its own screen-capture permission prompt. Frames are sent to this brain and may be processed by the configured AI provider.")
            if (!FreefallRuntime.accessibilityAvailable) append("\n\nAccessibility is off. You can enable it for password-field masking and touch control, or explicitly continue with screen sharing without masking.")
        }
        AlertDialog.Builder(this)
            .setTitle("Review before sharing")
            .setMessage(brainInfo)
            .setCancelable(false)
            .setNegativeButton("Disconnect") { _, _ -> stopConnection(); setStatus("Disconnected before screen sharing.") }
            .setPositiveButton("Continue") { _, _ ->
                sessionReady = true
                captureButton.isEnabled = true
                sendButton.isEnabled = true
                voiceButton.isEnabled = true
                connectButton.isEnabled = true
                setStatus("Connected. Start screen sharing when you're ready.")
            }
            .show()
    }

    override fun onTaskUpdated(title: String, state: String) = runOnUiThread {
        setStatus(if (title.isBlank()) "Task state: $state" else "$title · $state")
    }

    override fun onConfirmation(confirmId: String, summary: String, countdownSeconds: Double) = runOnUiThread {
        AlertDialog.Builder(this)
            .setTitle("Confirm this action?")
            .setMessage("$summary\n\nThis confirmation expires in about ${countdownSeconds.toInt()} seconds.")
            .setCancelable(false)
            .setNegativeButton("Deny") { _, _ -> pendingConnection?.sendConfirmation(confirmId, false) }
            .setPositiveButton("Approve") { _, _ -> pendingConnection?.sendConfirmation(confirmId, true) }
            .show()
    }

    override fun onDriveRequest(requestId: String, summary: String, countdownSeconds: Double) = runOnUiThread {
        AlertDialog.Builder(this)
            .setTitle("Allow Drive for this task?")
            .setMessage("$summary\n\nThis permission is separate from confirming individual actions. Expires in about ${countdownSeconds.toInt()} seconds.")
            .setCancelable(false)
            .setNegativeButton("No") { _, _ -> pendingConnection?.sendDriveReply(requestId, false) }
            .setPositiveButton("Allow this task") { _, _ -> pendingConnection?.sendDriveReply(requestId, true) }
            .show()
    }

    override fun onBrainMessage(message: String) = runOnUiThread { if (message.isNotBlank()) setStatus(message) }

    override fun onDisconnected(message: String) = runOnUiThread {
        stopCaptureService()
        captureStarted = false
        sessionReady = false
        connectButton.isEnabled = true
        captureButton.isEnabled = true
        captureButton.text = "Start screen sharing"
        sendButton.isEnabled = true
        voiceButton.isEnabled = true
        stopVoiceInput()
        FreefallRuntime.connection = null
        FreefallRuntime.allowUnverifiedCapture = false
        pendingConnection = null
        setStatus(message)
    }

    override fun onResume() {
        super.onResume()
        refreshAccessibilityStatus()
        FreefallRuntime.accessibilityAvailable = isAccessibilityEnabled() && FreefallAccessibilityService.instance != null
    }

    override fun onDestroy() {
        stopVoiceInput()
        speechRecognizer?.destroy()
        speechRecognizer = null
        if (isFinishing) stopConnection()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Android 13; kept for API 26 compatibility")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == microphoneRequestCode) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED && pendingVoiceStart) {
                pendingVoiceStart = false
                startVoiceInput()
            } else {
                pendingVoiceStart = false
                setStatus("Microphone permission was not granted. Typed tasks still work.")
            }
        }
    }

    private fun startVoiceInput() {
        if (!sessionReady || FreefallRuntime.connection == null) {
            setStatus("Connect to the Freefall brain first. Voice tasks do not require screen sharing.")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingVoiceStart = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), microphoneRequestCode)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            setStatus("No Android speech-recognition service is installed. Typed tasks are still available.")
            return
        }
        stopVoiceInput()
        speechRecognizer = try {
            if (Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            } else {
                SpeechRecognizer.createSpeechRecognizer(this)
            }
        } catch (e: Exception) {
            setStatus("Could not start Android speech recognition: " + (e.message ?: "unknown error"))
            return
        }
        speechRecognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = runOnUiThread { setStatus("Listening… speak your task now.") }
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = runOnUiThread { voiceButton.text = "Processing speech…" }
            override fun onError(error: Int) = runOnUiThread {
                speechListening = false
                voiceButton.text = "Speak a task"
                setStatus(speechErrorText(error))
            }
            override fun onResults(results: Bundle?) = runOnUiThread {
                speechListening = false
                voiceButton.text = "Speak a task"
                val words = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (words.isBlank()) {
                    setStatus("No speech was recognized. Tap Speak a task and try again.")
                } else {
                    taskInput.setText(words)
                    val sent = FreefallRuntime.connection?.sendTask(words, spoken = true) == true
                    setStatus(if (sent) "Voice task sent to Freefall." else "Speech was transcribed, but it could not be sent. Check the desktop connection.")
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (!partial.isNullOrBlank()) runOnUiThread { taskInput.setText(partial) }
            }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        val speechIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }
        try {
            speechListening = true
            voiceButton.text = "Listening… tap to stop"
            speechRecognizer?.startListening(speechIntent)
        } catch (e: Exception) {
            speechListening = false
            voiceButton.text = "Speak a task"
            setStatus("Voice recognition failed to start: " + (e.message ?: "unknown error"))
        }
    }

    private fun stopVoiceInput() {
        if (speechListening) {
            try { speechRecognizer?.cancel() } catch (_: Exception) { }
        }
        speechListening = false
        if (::voiceButton.isInitialized) voiceButton.text = "Speak a task"
    }

    private fun speechErrorText(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "Microphone audio error. Try again."
        SpeechRecognizer.ERROR_CLIENT -> "Speech recognition was cancelled."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required for voice tasks."
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition needs a network connection on this device."
        SpeechRecognizer.ERROR_NO_MATCH -> "No speech was recognized. Try speaking more clearly."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognition is busy. Try again in a moment."
        SpeechRecognizer.ERROR_SERVER -> "The Android speech service returned an error."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech was heard. Tap Speak a task and try again."
        else -> "Speech recognition failed (code " + error + ")."
    }

    private fun refreshAccessibilityStatus() {
        if (!::accessibilityButton.isInitialized) return
        accessibilityButton.text = if (isAccessibilityEnabled() && FreefallAccessibilityService.instance != null) "Freefall Accessibility enabled ✓" else "Enable Freefall Accessibility"
    }

    private fun isAccessibilityEnabled(): Boolean {
        val manager = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        return manager.getEnabledAccessibilityServiceList(android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { it.resolveInfo.serviceInfo.packageName == packageName && it.resolveInfo.serviceInfo.name.contains("FreefallAccessibilityService") }
    }

    private fun realDisplaySize(): Pair<Int, Int> {
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay.getRealMetrics(metrics)
        return metrics.widthPixels to metrics.heightPixels
    }

    private fun setStatus(message: String) { if (::statusText.isInitialized) statusText.text = message }

    private fun section(parent: LinearLayout, title: String) {
        parent.addView(TextView(this).apply {
            text = title; textSize = 11f; letterSpacing = 0.12f
            setTextColor(0xFF67E8D4.toInt())
        }, marginParams(top = 8, bottom = 8))
    }

    private fun field(label: String, value: String): EditText = EditText(this).apply {
        hint = label; setText(value); textSize = 14f
        setTextColor(0xFFE4EDF6.toInt()); setHintTextColor(0xFF8298AE.toInt())
        setPadding(dp(14), dp(12), dp(14), dp(12))
        setBackgroundColor(0xFF14263A.toInt())
        minHeight = dp(48)
    }

    private fun button(label: String): Button = Button(this).apply {
        text = label; isAllCaps = false; textSize = 14f
        setTextColor(0xFF07111E.toInt())
        backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF67E8D4.toInt())
        minHeight = dp(48)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun matchWrap() = LinearLayout.LayoutParams(-1, -2)
    private fun marginParams(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = dp(top); bottomMargin = dp(bottom)
    }
}

package com.freefall.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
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
    private lateinit var statusText: TextView
    private lateinit var accessibilityButton: Button
    private var pendingConnection: FreefallConnection? = null
    private var captureStarted = false
    private var cleartextWarningAcceptedUrl: String? = null

    private val captureRequestCode = 7102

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
        urlInput = field("WebSocket URL", "ws://192.168.1.10:8765/v1/session").also { content.addView(it, marginParams(bottom = 10)) }
        tokenInput = field("Remote bearer token", "").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            contentDescription = "Remote bearer token, password field"
        }.also { content.addView(it, marginParams(bottom = 10)) }
        val tokenHelp = TextView(this).apply {
            text = "Only needed when the desktop brain listens on your network. The token stays in memory and is not saved."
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
        captureButton.isEnabled = false

        section(content, "TASK")
        taskInput = field("What should Freefall do?", "Summarize this page and suggest next steps.").apply {
            minLines = 3; gravity = Gravity.TOP or Gravity.START
        }
        content.addView(taskInput, marginParams(bottom = 10))
        sendButton = button("Send task").also { content.addView(it, marginParams(bottom = 18)) }
        sendButton.isEnabled = false
        sendButton.setOnClickListener {
            val ok = FreefallRuntime.connection?.sendTask(taskInput.text.toString()) == true
            setStatus(if (ok) "Task sent to the desktop brain." else "Not ready yet. Connect to the brain first.")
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
            text = "Privacy: screen sharing is opt-in. Android shows its own screen-capture prompt and a persistent notification. Password-type accessibility nodes are excluded and detectable password rectangles are blacked out before frames are sent. Keep the accessibility service enabled while sharing; masking cannot be guaranteed for apps that hide their fields from Android accessibility."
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
        if (!isAccessibilityEnabled() || FreefallAccessibilityService.instance == null) {
            AlertDialog.Builder(this)
                .setTitle("Enable Android Accessibility")
                .setMessage("Freefall needs Accessibility while screen sharing to keep password fields out of the accessibility tree and to perform authorized phone actions. Enable Freefall in Android Accessibility settings, then return here.")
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
        val conn = FreefallConnection(
            this,
            mode,
            dm.first,
            dm.second,
            accessibilityEnabled = true,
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
            sendButton.isEnabled = false
            setStatus("Screen sharing stopped.")
            return
        }
        if (FreefallRuntime.connection == null) { setStatus("Connect to the brain first."); return }
        if (!isAccessibilityEnabled() || FreefallAccessibilityService.instance == null) { setStatus("Freefall Accessibility is not active. Enable it in Android settings, return here, and retry."); return }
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
        connectButton.isEnabled = true
        captureButton.isEnabled = false
        captureButton.text = "Start screen sharing"
        sendButton.isEnabled = false
    }

    override fun onStatus(message: String) = runOnUiThread {
        if (captureStarted && !FreefallRuntime.captureActive) {
            captureStarted = false
            captureButton.text = "Start screen sharing"
            sendButton.isEnabled = false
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
        }
        AlertDialog.Builder(this)
            .setTitle("Review before sharing")
            .setMessage(brainInfo)
            .setCancelable(false)
            .setNegativeButton("Disconnect") { _, _ -> stopConnection(); setStatus("Disconnected before screen sharing.") }
            .setPositiveButton("Continue") { _, _ ->
                captureButton.isEnabled = true
                sendButton.isEnabled = false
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
        connectButton.isEnabled = true
        captureButton.isEnabled = false
        captureButton.text = "Start screen sharing"
        sendButton.isEnabled = false
        FreefallRuntime.connection = null
        pendingConnection = null
        setStatus(message)
    }

    override fun onResume() { super.onResume(); refreshAccessibilityStatus() }

    override fun onDestroy() {
        if (isFinishing) stopConnection()
        super.onDestroy()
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

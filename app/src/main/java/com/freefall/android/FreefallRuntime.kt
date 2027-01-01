package com.freefall.android

/** Shared in-process state for the Activity, capture service and accessibility service. */
object FreefallRuntime {
    @Volatile var connection: FreefallConnection? = null
    @Volatile var selectedMode: String = "dry-run"
    @Volatile var driveConsent: Boolean = false
    @Volatile var allowUnverifiedCapture: Boolean = false
    @Volatile var accessibilityAvailable: Boolean = false
    @Volatile var captureActive: Boolean = false
    @Volatile var frameWidth: Int = 0
    @Volatile var frameHeight: Int = 0
    @Volatile var frameSequence: Int = 0
    @Volatile var screenWidth: Int = 0
    @Volatile var screenHeight: Int = 0
}

package it.frafol.camera

/**
 * Privacy gate for companion (Camera Link) microphone audio, USB and
 * Wi-Fi alike: the desktop SetAudioEnabled command alone must never turn
 * the microphone on. Capture requires the in-app microphone switch on
 * AND the RECORD_AUDIO permission granted; either one off keeps the mic
 * silent even if the desktop asks.
 */
object LiveAudioPolicy {
    fun companionAudioAllowed(
        inAppSwitchOn: Boolean,
        permissionGranted: Boolean,
        desktopEnabled: Boolean
    ): Boolean = inAppSwitchOn && permissionGranted && desktopEnabled

    /**
     * WebRTC mic is live only while running on Wi-Fi with the switch on
     * and RECORD_AUDIO granted, including when audio is switched on
     * after the stream already started without it.
     */
    fun webrtcMicActive(
        running: Boolean,
        wifi: Boolean,
        switchOn: Boolean,
        permissionGranted: Boolean
    ): Boolean = running && wifi && switchOn && permissionGranted
}

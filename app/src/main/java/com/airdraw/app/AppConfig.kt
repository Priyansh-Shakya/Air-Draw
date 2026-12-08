package com.airdraw.app

object AppConfig {

    // ---- SERVER URL GOES HERE ----
    // For physical device via USB with `adb reverse tcp:5000 tcp:5000`: use 127.0.0.1 or localhost
    // For Android Emulator: use 10.0.2.2
    const val SERVER_URL = "http://127.0.0.1:5000/upload"

    const val API_KEY = "1u-3mJDtUzogKTkwHCRWQC4CTp60siKMNZ97cDyxQ9Y"

    // Length of each recorded clip, in milliseconds. Clips are recorded
    // back-to-back, so this is also effectively the upload interval.
    const val CLIP_DURATION_MS = 10_000L
}

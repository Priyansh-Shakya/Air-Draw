package com.airdraw.app

object AppConfig {

    // ---- SERVER URL GOES HERE ----
    const val SERVER_URL = "https://air-draw-1ibk.onrender.com/upload"

    const val API_KEY = "1u-3mJDtUzogKTkwHCRWQC4CTp60siKMNZ97cDyxQ9Y"

    // Length of each recorded clip, in milliseconds. Clips are recorded
    // back-to-back, so this is also effectively the upload interval.
    const val CLIP_DURATION_MS = 10_000L
}

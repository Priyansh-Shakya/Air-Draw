object AppConfig {

    // ---- SERVER URL GOES HERE ----
    // Android Emulator -> use 10.0.2.2 (special alias to your machine's localhost)
    // Real physical device -> use your machine's LAN IP instead, e.g. "http://192.168.1.5:5000/upload"
    const val SERVER_URL = "http://10.0.2.2:5000/upload"

    // Length of each recorded clip, in milliseconds. Clips are recorded
    // back-to-back, so this is also effectively the upload interval.
    const val CLIP_DURATION_MS = 10_000L
}

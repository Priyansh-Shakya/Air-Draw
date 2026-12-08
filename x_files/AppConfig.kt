object AppConfig {

    // ---- SERVER URL GOES HERE ----
    // Android Emulator -> use 10.0.2.2 (special alias to your machine's localhost)
    // Real physical device -> use your machine's LAN IP instead, e.g. "http://192.168.1.5:5000/upload"
    //   (localhost on a real device means the device itself, not your laptop)
    const val SERVER_URL = "http://10.0.2.2:5000/upload"

    const val CAPTURE_INTERVAL_MS = 10_000L
}

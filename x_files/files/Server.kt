import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun main() {
    val uploadsDir = File("uploads").apply { mkdirs() }
    val timestampFormat = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)

    embeddedServer(Netty, port = 5000, host = "0.0.0.0") {
        routing {
            post("/upload") {
                val cam = call.request.queryParameters["cam"] ?: "unknown"
                val bytes = call.receive<ByteArray>()

                if (bytes.isEmpty()) {
                    call.respond(HttpStatusCode.BadRequest, "empty body")
                    return@post
                }

                // .mp4 now -- clips, not still frames
                val fileName = "${cam}_${timestampFormat.format(Date())}.mp4"
                File(uploadsDir, fileName).writeBytes(bytes)

                println("Saved $fileName (${bytes.size} bytes)")
                call.respond(HttpStatusCode.OK, "saved: $fileName")
            }
        }
    }.start(wait = true)
}

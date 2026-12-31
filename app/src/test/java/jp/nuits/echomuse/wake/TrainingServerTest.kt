package jp.nuits.echomuse.wake

import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TrainingServerTest {
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val events = LinkedBlockingQueue<TrainingEvent>()
    private val profile = WakeProfile(1, "モデル01").addSpeaker().changeClips(1) { List(5) { "only-features" } }
        .copy(similarPhrases = listOf("this-model-only"))
    private val sounds = listOf("dishes", "fan", "background")
    private val server = TrainingServer(LocalEndpoint(loopback, 8, 0), profile, sounds, { it.toByteArray() }, events::add)
    private lateinit var host: String
    private fun event() = events.poll(5, TimeUnit.SECONDS) ?: error("No server event")

    private fun request(path: String, status: Int, token: String = "", body: String = "",
                        get: Boolean = false, hostname: String = host, origin: String = "http://$host"): String {
        val response = Socket(loopback, host.substringAfter(':').toInt()).use { socket ->
            socket.soTimeout = 5000
            val bytes = body.toByteArray()
            val lines = listOf(
                (if (get) "GET " else "POST ") + path + " HTTP/1.1", "Host: $hostname", "Origin: $origin",
                "X-Echo-Wake: 1", "X-Wake-Session: $token", "Content-Length: ${bytes.size}",
                "Content-Type: application/json", "", "",
            )
            socket.getOutputStream().apply { write(lines.joinToString("\r\n").toByteArray()); write(bytes) }
            socket.getInputStream().readBytes().decodeToString()
        }
        assertEquals(status.toString(), response.split(' ')[1])
        assertTrue(response.contains("Cache-Control: no-store"))
        assertFalse(response.contains("Access-Control-Allow-Origin"))
        return response.substringAfter("\r\n\r\n")
    }

    @Test fun localAccessRequiresApprovalAndEndsAfterOneValidatedTransfer() = runBlocking {
        val job = launch(Dispatchers.IO) { server.serve() }
        try {
            host = (event() as TrainingEvent.Listening).url.removePrefix("http://")
            assertEquals("index.html", request("/", 200, get = true))
            assertEquals("negatives.bin", request("/negatives.bin", 200, get = true))
            request("/other", 404, get = true)
            request("/connect", 403, origin = "https://example.org")
            request("/connect", 403, hostname = "example.org")
            request("/data", 403)
            val rejected = JSONObject(request("/connect", 200))
            val request = event() as TrainingEvent.Request
            assertEquals(request.code, rejected.getString("code"))
            request("/data", 202, rejected.getString("token"))
            server.decide(request, false)
            assertTrue(event() is TrainingEvent.Listening)
            request("/data", 403, rejected.getString("token"))
            val token = JSONObject(request("/connect", 200)).getString("token")
            val pending = event() as TrainingEvent.Request
            request("/connect", 409)
            server.decide(request, true)
            request("/data", 202, token)
            server.decide(pending, true)
            assertTrue(event() is TrainingEvent.Connected)
            request("/model", 409, token, "{}")
            request("/data", 403, "invalid")
            val data = JSONObject(request("/data", 200, token))
            assertTrue(data.toString().contains("only-features"))
            assertEquals(1, data.getInt("modelNumber"))
            assertEquals("モデル01", data.getString("name"))
            assertEquals(3, data.getJSONArray("householdSounds").length())
            assertEquals("background", data.getJSONArray("householdSounds").getString(2))
            assertEquals("this-model-only", data.getJSONArray("similarPhrases").getString(0))
            assertFalse(data.has("profiles"))
            request("/data", 409, token)
            request("/model", 400, token, "{}")
            request("/model", 400, token, "[".repeat(5000) + "]".repeat(5000))
            request("/model", 400, token, sampleModel().toString() + "{}")
            request("/model", 400, token, sampleModel(2).toString())
            request("/model", 200, token, sampleModel().toString())
            val received = event() as TrainingEvent.Received
            assertEquals(1, received.candidate.modelNumber)
            assertEquals("ねえ、ひまり", received.candidate.name)
            assertNull(profile.model)
            withTimeout(5000) { job.join() }
        } finally {
            server.close()
        }
    }

    @Test fun closingServerBeforeApprovalInterruptsIdleSockets() = runBlocking {
        val job = launch(Dispatchers.IO) { server.serve() }
        host = (event() as TrainingEvent.Listening).url.removePrefix("http://")
        Socket(loopback, host.substringAfter(':').toInt()).use {
            server.close()
            withTimeout(2500) { job.join() }
        }
    }

    @Test fun includesOnlyLocalSubnet() {
        fun ip(address: String) = InetAddress.getByName(address) as Inet4Address
        val endpoint = LocalEndpoint(ip("192.168.1.211"), 25)
        assertTrue(endpoint.contains(ip("192.168.1.130")))
        assertFalse(endpoint.contains(ip("192.168.1.120")))
        assertFalse(endpoint.contains(ip("192.168.2.211")))
    }
}

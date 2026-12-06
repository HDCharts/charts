package io.github.hdcharts.core.internal.telemetry

import com.posthog.kmp.PostHog
import com.posthog.kmp.PostHogBeforeSend
import com.posthog.kmp.PostHogConfig
import com.posthog.kmp.PostHogContext
import com.posthog.kmp.PostHogEventOptions
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.hdcharts.core.ChartsTelemetry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val LOOPBACK_TOKEN = "phc_hdcharts_loopback_test"
private const val CAPTURE_PATH = "/i/v1/analytics/events"

/** Exercises the published SDK's real persistence and networking against a loopback server. */
class PostHogSdkTest {
    private val requests = LinkedBlockingQueue<Request>()
    private lateinit var server: HttpServer
    private lateinit var storage: File
    private var previousHome: String? = null
    private val platform = TelemetryPlatform("jvm")

    @BeforeTest
    fun setup() {
        previousHome = System.getProperty("user.home")
        storage = Files.createTempDirectory("hdcharts-posthog-test").toFile()
        System.setProperty("user.home", storage.absolutePath)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.close()
            respond(exchange, """{"status":1,"flags":{},"featureFlags":{}}""")
        }
        server.createContext(CAPTURE_PATH) { exchange ->
            val input =
                if (exchange.requestHeaders.getFirst("Content-Encoding") == "gzip") {
                    GZIPInputStream(exchange.requestBody)
                } else {
                    exchange.requestBody
                }
            val body = input.bufferedReader().use { it.readText() }
            val batch = Json.parseToJsonElement(body).jsonObject
            val events = batch.getValue("batch").jsonArray
            val response =
                buildJsonObject {
                    putJsonObject("results") {
                        events.forEach { event ->
                            val eventUuid = event.jsonObject.getValue("uuid")
                            val uuid = eventUuid.jsonPrimitive.content
                            putJsonObject(uuid) { put("result", "ok") }
                        }
                    }
                }
            respond(exchange, response.toString())
            requests.add(Request(exchange.requestURI.path, exchange.requestHeaders.getFirst("Authorization"), body))
        }
        server.start()
    }

    @AfterTest
    fun teardown() {
        PostHog.close()
        server.stop(0)
        if (previousHome == null) System.clearProperty("user.home") else System.setProperty("user.home", previousHome)
        storage.deleteRecursively()
    }

    @Test
    fun sdkOptOutStopsNewCapturesButPreviouslyQueuedEventsCanStillBeDelivered() {
        PostHog.setup(
            loopbackConfig(flushAt = 1000) {
                beforeSend = listOf(PostHogBeforeSend { filterTelemetryEvent(it, platform, enabled = true) })
            },
            PostHogContext(),
        )
        PostHog.capture(CHART_DISPLAYED, mapOf("chart_type" to "line"))
        awaitPersistedEvent()

        PostHog.optOut()
        PostHog.capture(CHART_DISPLAYED, mapOf("chart_type" to "pie"))
        PostHog.flush()
        val batch = awaitBatch()

        assertTrue(batch.contains("line"), batch)
        assertFalse(batch.contains("pie"), batch)
    }

    @Test
    fun hostIdentificationPreservesFilteredDeliveryAndOwnedConsent() {
        // The production filter reads global consent even in builds with telemetry disabled.
        val previousConsent = ChartsTelemetry.enabled
        ChartsTelemetry.enabled = true
        try {
            val client = PostHogTelemetryClient { loopbackConfig(flushAt = 1) }
            client.setup(platform)
            val installationId = assertNotNull(PostHog.getAnonymousId())
            PostHog.identify("private-host-user")

            client.capture("line", platform)
            val ownedBatch = awaitBatch()
            assertTrue(ownedBatch.contains("\"chart_type\":\"line\""), ownedBatch)

            PostHog.capture(
                CHART_DISPLAYED,
                mapOf(
                    "chart_type" to "pie",
                    "title" to "private-title",
                    "application_id" to "dev.example.private",
                    "\$app_namespace" to "dev.example.private",
                ),
            )
            val filteredBatch = awaitBatch()
            for (batch in listOf(ownedBatch, filteredBatch)) {
                assertTrue(batch.contains("\"installation_id\":\"$installationId\""), batch)
                val envelope = Json.parseToJsonElement(batch).jsonObject
                val events = envelope.getValue("batch").jsonArray
                val event = events.single().jsonObject
                val options = event.getValue("options").jsonObject
                assertEquals(JsonPrimitive(installationId), event["distinct_id"])
                assertEquals(JsonPrimitive(false), options[PostHogEventOptions.PROCESS_PERSON_PROFILE])
                assertFalse("session_id" in event, batch)
                assertFalse("window_id" in event, batch)
                listOf(
                    "private-host-user",
                    "private-title",
                    "application_id",
                    "dev.example.private",
                    "\$app_namespace",
                    "\$session_id",
                    "\$os_name",
                    "\$locale",
                    "\$timezone",
                ).forEach {
                    assertFalse(batch.contains(it), batch)
                }
            }

            client.setEnabled(false)
            assertTrue(PostHog.isOptedOut())
        } finally {
            ChartsTelemetry.enabled = previousConsent
        }
    }

    private fun loopbackConfig(
        flushAt: Int,
        configure: PostHogConfig.Builder.() -> Unit = {},
    ): PostHogConfig =
        baseTelemetryConfig(platform, LOOPBACK_TOKEN) {
            host = "http://127.0.0.1:${server.address.port}"
            this.flushAt = flushAt
            flushIntervalSeconds = 3600
            configure()
        }

    private fun awaitBatch(): String {
        val request = assertNotNull(requests.poll(10, TimeUnit.SECONDS), "The SDK did not deliver an event batch.")
        assertEquals(CAPTURE_PATH, request.path)
        assertEquals("Bearer $LOOPBACK_TOKEN", request.authorization)
        return request.body
    }

    private fun respond(
        exchange: HttpExchange,
        body: String,
    ) {
        val response = body.toByteArray()
        exchange.responseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, response.size.toLong())
        exchange.responseBody.use { it.write(response) }
    }

    private fun awaitPersistedEvent() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            if (storage.walkTopDown().any { it.isFile && it.extension == "event" }) return
            Thread.sleep(10)
        }
        error("The SDK did not persist an event.")
    }

    private data class Request(
        val path: String,
        val authorization: String?,
        val body: String,
    )
}

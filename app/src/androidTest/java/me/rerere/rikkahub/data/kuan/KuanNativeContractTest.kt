package me.rerere.rikkahub.data.kuan

import android.app.Application
import android.content.ContextWrapper
import androidx.core.net.toUri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.BackgroundTarget
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.OpenAIWire
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.ChatErrorSolution
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext

@RunWith(AndroidJUnit4::class)
class KuanNativeContractTest {
    @Test
    fun workPreservesTheWirePrefixAndReadsMeasuredCacheUsage() = runBlocking<Unit> {
        withTimeout(30_000) {
            isolatedSession { isolated, slot, scope ->
                val sent = CopyOnWriteArrayList<JsonObject>()
                val api = fixtureApi(Fixture()) { request ->
                    when {
                        request.url.encodedPath == "/v1/models" &&
                            request.header("Authorization") == "Bearer fixture-key-group-2" -> reply(
                            request, 200,
                            """{"data":[{"id":"fixture-work","input_modalities":["text"],"supported_reasoning_levels":["low"],
                                "supports_parallel_tool_calls":true,"supports_search_tool":true}]}""",
                        )
                        request.url.encodedPath == "/v1/responses" -> {
                            sent += request.jsonBody()
                            val cached = if (sent.size == 1) 0 else 12000
                            sse(
                                request,
                                """{"type":"response.output_text.delta","item_id":"work","content_index":0,"delta":"OK"}""",
                                """{"type":"response.completed","response":{"status":"completed","output":[],"usage":{"input_tokens":12500,"output_tokens":1,"input_tokens_details":{"cached_tokens":$cached}}}}""",
                                "[DONE]",
                            )
                        }
                        else -> null
                    }
                }
                val session = KuanSession(isolated, scope, api)
                val settings = SettingsStore(
                    PreferenceDataStoreFactory.create(scope = scope) { File(slot, "cache.preferences_pb") }, scope,
                )
                val catalog = KuanCatalog(scope, session, api, settings)
                session.state.first { !it.loading }
                session.signIn("native-fixture@example.invalid", "fixture-password")
                catalog.state.first { !it.busy && it.groupId == 1L }
                catalog.refresh(2, force = true)
                val work = settings.awaitLoaded().providers.filterIsInstance<ProviderSetting.OpenAI>()
                    .single { it.kuanRoute()?.groupId == 2L }
                val files = GlobalContext.get().get<FilesManager>()
                val provider = KuanProvider(
                    api, session, catalog, KuanAssets(isolated, session, api, files), KuanJobs(isolated, session, api),
                )
                val conversation = Uuid.random().toString()
                val params = TextGenerationParams(
                    model = work.models.single(), sessionId = conversation, providerReasoningEffort = "low",
                    tools = listOf(me.rerere.rikkahub.data.ai.tools.local.buildTimeInfoTool()),
                )
                fun message(role: MessageRole, value: String) =
                    UIMessage(role = role, parts = listOf(UIMessagePart.Text(value)))
                val first = message(MessageRole.USER, buildString {
                    appendLine("Synthetic mobile cache check $conversation. Do not call tools. Reply with only OK.")
                    repeat(1300) { appendLine("Row $it: stable mobile context value.") }
                    append("Reply with only OK.")
                })
                val next = listOf(first, message(MessageRole.ASSISTANT, "OK"), message(MessageRole.USER, "Again only OK."))
                for ((i, messages) in listOf(listOf(first), next).withIndex()) {
                    val chunks = mutableListOf<StreamChunk>()
                    provider.streamText(work, messages, params).collect { chunks += it }
                    val usage = chunks.filterIsInstance<StreamChunk.Usage>().single().usage
                    assertTrue(usage.cacheReported && !usage.estimated)
                    assertEquals(if (i == 0) 0 else 12000, usage.cachedTokens)
                    assertEquals(conversation, sent[i].string("prompt_cache_key"))
                    assertEquals(conversation, sent[i].obj("x_kuanapi_chat")?.string("conversation_id"))
                    assertEquals("low", sent[i].obj("reasoning")?.string("effort"))
                }
                assertEquals(2, sent.size)
                assertTrue(sent[0].array("tools").orEmpty().any { it.asObject().string("name") == "get_time_info" })
                assertEquals(sent[0].minus("input"), sent[1].minus("input"))
                assertTrue(sent[0].array("input")!!.single() == sent[1].array("input")!!.first())
                if (InstrumentationRegistry.getArguments().getString("exportCacheProbe") == "true") {
                    File(isolated.cacheDir, "cache-probe.json").writeText(JsonArray(sent).toString())
                }
            }
        }
    }

    @Test
    fun sendingAfterTheServerMissesAnUploadAndTheReplyConnectionDropsContinuesTheConversation() = runBlocking {
        withTimeout(85_000) {
            isolatedSession { isolated, slot, scope ->
                val fixture = Fixture()
                val rejectedSubmit = java.util.concurrent.atomic.AtomicReference<JsonObject?>()
                val duplicateRecovered = AtomicInteger()
                val failPoll = AtomicBoolean(true)
                val api = fixtureApi(fixture) { request ->
                    val path = request.url.encodedPath
                    when {
                        path == "$KUAN_API/kuan/chat-jobs" && fixture.submits.get() == 2 -> {
                            val body = request.jsonBody()
                            if (rejectedSubmit.compareAndSet(null, body)) {
                                reply(request, 408, """{"code":408,"message":"Incomplete body","data":null}""")
                            } else {
                                assertEquals(rejectedSubmit.get(), body)
                                duplicateRecovered.incrementAndGet()
                                null
                            }
                        }
                        path.startsWith("$KUAN_API/kuan/chat-jobs/") && request.method == "GET" -> {
                            val id = path.substringAfterLast('/')
                            if (fixture.created?.string("client_job_id") != id) missingJob(request)
                            else if (fixture.submits.get() == 3 && failPoll.get()) {
                                reply(request, 404, "<html>interrupted route</html>")
                            } else null
                        }
                        else -> null
                    }
                }
                val session = KuanSession(isolated, scope, api)
                val settings = SettingsStore(
                    PreferenceDataStoreFactory.create(scope = scope) { File(slot, "send-after-timeout.preferences_pb") }, scope,
                )
                val catalog = KuanCatalog(scope, session, api, settings)
                session.signIn("native-fixture@example.invalid", "fixture-password")
                catalog.state.first { !it.busy && it.groupId == 1L }
                val model = settings.awaitLoaded().providers.filterIsInstance<ProviderSetting.OpenAI>()
                    .single { it.kuanRoute()?.lane == KuanLane.WEB }.models.single()
                settings.update { current ->
                    current.copy(chatModelId = model.id, assistants = current.assistants.map { it.copy(chatModelId = model.id) })
                }

                val koin = GlobalContext.get()
                val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
                val files = koin.get<FilesManager>()
                val jobs = KuanJobs(isolated, session, api)
                val providers = ProviderManager(api.client, app) { _, _ -> error("Unexpected OAuth provider") }.apply {
                    registerProvider("kuan", KuanProvider(api, session, catalog, KuanAssets(isolated, session, api, files), jobs))
                }
                val chat = ChatService(
                    app, scope, koin.get(), settings, koin.get(),
                    ChatRequestFactory(app, providers, koin.get(), koin.get(), koin.get(), koin.get(), koin.get()),
                    koin.get(), koin.get(), koin.get(), koin.get(), files, koin.get(), koin.get(), jobs,
                )
                val id = Uuid.random()
                chat.addConversationReference(id)
                suspend fun send(text: String) {
                    withContext(Dispatchers.Main) { chat.sendMessage(id, listOf(UIMessagePart.Text(text))) }
                }
                suspend fun waitForReplies(count: Int) {
                    chat.getConversationFlow(id).first { conversation ->
                        conversation.currentMessages.count {
                            it.role == MessageRole.ASSISTANT && it.finishedAt != null && it.toText().contains("Final answer")
                        } == count
                    }
                    chat.getGenerationJobStateFlow(id).first { it == null }
                }
                try {
                    chat.initializeConversation(id)
                    send("Before idle 1")
                    waitForReplies(1)
                    send("Before idle 2")
                    waitForReplies(2)
                    send("After timeout")
                    chat.errors.first { errors -> errors.any { it.solution == ChatErrorSolution.RecoverKuanJob } }
                    send("Queued during the interruption")
                    chat.getInboxFlow(id).first { it.paused && it.messages.size == 1 }
                    failPoll.set(false)
                    send("New message after reconnect")
                    waitForReplies(5)
                    assertEquals(5, fixture.submits.get())
                    assertEquals(5, fixture.receipts.get())
                    assertEquals(1, duplicateRecovered.get())
                    assertNull(jobs.pending(id))
                    assertEquals(listOf(
                        "Before idle 1", "Before idle 2", "After timeout",
                        "Queued during the interruption", "New message after reconnect",
                    ), chat.getConversationFlow(id).value.currentMessages.filter { it.role == MessageRole.USER }.map { it.toText() })
                    assertFalse(chat.getInboxFlow(id).value.paused)
                    assertTrue(chat.errors.value.none { it.solution == ChatErrorSolution.RecoverKuanJob })
                } finally {
                    chat.removeConversationReference(id)
                    chat.deleteConversation(id)
                }
            }
        }
    }

    @Test
    fun brokenSubmissionResumesTheAcceptedJobAndUsesTheSameIdForAnUnacceptedJob() = runBlocking {
        withTimeout(45_000) {
            isolatedSession { isolated, _, scope ->
                val fixture = Fixture()
                val ids = CopyOnWriteArrayList<String>()
                val beforeCommit = AtomicBoolean(false)
                val dropPost = AtomicBoolean(true)
                val api = KuanApi(KuanApi.privateClient().newBuilder().addInterceptor { chain ->
                    val request = chain.request()
                    val path = request.url.encodedPath
                    if (path == "$KUAN_API/kuan/chat-jobs" && request.method == "POST") {
                        ids += checkNotNull(request.header("Idempotency-Key"))
                        if (dropPost.compareAndSet(true, false)) {
                            if (!beforeCommit.get()) chain.proceed(request).close()
                            throw IOException("Fixture broken pipe")
                        }
                    }
                    if (path.startsWith("$KUAN_API/kuan/chat-jobs/") && fixture.created == null) {
                        return@addInterceptor missingJob(request)
                    }
                    if (request.method == "DELETE") throw IOException("Fixture receipt connection failed")
                    chain.proceed(request)
                }.addInterceptor(fixture).build())
                val session = KuanSession(isolated, scope, api)
                session.signIn("native-fixture@example.invalid", "fixture-password")
                val route = KuanRoute(checkNotNull(session.state.value.profile).scope, 1, KuanLane.WEB)
                val jobs = KuanJobs(isolated, session, api)
                val convo = Uuid.random()
                repeat(2) { turn ->
                    beforeCommit.set(turn == 1)
                    dropPost.set(true)
                    fixture.created = null
                    val params = jobParams(convo)
                    val seen = mutableListOf<StreamChunk>()
                    jobs.start(route, "fixture-key-group-1", "chat_completions", params, buildJsonObject {}).collect { seen += it }
                    assertTrue(seen.filterIsInstance<StreamChunk.TextDelta>().any { it.text == fixture.finalReply })
                    jobs.acknowledge(convo, checkNotNull(params.backgroundTarget?.messageId))
                    assertNull(jobs.pending(convo))
                }
                assertEquals(2, fixture.submits.get())
                assertEquals(3, ids.size)
                assertTrue(ids[0] != ids[1] && ids[1] == ids[2])
            }
        }
    }

    @Test
    fun oldJobIsUnblockedOnlyByAnOwnedTerminalResultOrAnAuthoritative404() = runBlocking {
        withTimeout(40_000) {
            isolatedSession { isolated, _, scope ->
                val fixture = Fixture()
                val state = java.util.concurrent.atomic.AtomicReference("normal")
                val api = fixtureApi(fixture) { request ->
                    val path = request.url.encodedPath
                    if (!path.startsWith("$KUAN_API/kuan/chat-jobs/")) null
                    else when (state.get()) {
                        "edge" -> reply(request, 404, "<html>Missing route</html>")
                        "missing" -> missingJob(request)
                        "ended" -> {
                            val job = checkNotNull(fixture.created)
                            reply(request, 202, buildJsonObject {
                                put("code", 0)
                                put("data", buildJsonObject {
                                    put("id", job.string("client_job_id"))
                                    put("client_job_id", job.string("client_job_id"))
                                    put("conversation_id", job.string("conversation_id"))
                                    put("assistant_message_id", job.string("assistant_message_id"))
                                    put("request_persisted", true)
                                    put("accepted_at", "2026-12-03T00:00:00Z")
                                    put("status", "completed")
                                    put("protocol", "chat_completions")
                                })
                            }.toString())
                        }
                        else -> null
                    }
                }
                val session = KuanSession(isolated, scope, api)
                session.signIn("native-fixture@example.invalid", "fixture-password")
                val route = KuanRoute(checkNotNull(session.state.value.profile).scope, 1, KuanLane.WEB)
                val jobs = KuanJobs(isolated, session, api)
                val convo = Uuid.random()
                fun begin() = jobs.start(route, "fixture-key-group-1", "chat_completions", jobParams(convo), buildJsonObject {})
                begin().take(1).collect {}
                val first = checkNotNull(jobs.pending(convo))
                state.set("edge")
                assertTrue(runCatching { jobs.events(first).collect {} }.exceptionOrNull() is KuanJobRecoveryNeeded)
                assertEquals(first.id, jobs.pending(convo)?.id)
                state.set("missing")
                val ended = runCatching { jobs.events(first).collect {} }.exceptionOrNull()
                assertEquals("missing", (ended as? KuanJobEnded)?.state)
                assertNull(jobs.pending(convo))

                state.set("normal")
                begin().take(1).collect {}
                assertTrue(jobs.pending(convo) != null)
                state.set("ended")
                jobs.cancel(convo)
                assertNull(jobs.pending(convo))
                assertEquals(2, fixture.submits.get())
            }
        }
    }

    private fun jobParams(conversation: Uuid) = TextGenerationParams(
        model = me.rerere.ai.provider.Model(modelId = "fixture-web", displayName = "Fixture"),
        sessionId = conversation.toString(),
        backgroundTarget = BackgroundTarget(Uuid.random(), Uuid.random(), Uuid.random()),
    )

    private fun missingJob(request: Request) = reply(request, 404, """{"code":404,"message":"Task not found","data":null}""")

    @Test
    fun liveSnapshotsReconnectAtTheLastDeliveredEventWithoutSubmittingAgain() = runBlocking {
        withTimeout(15_000) {
            isolatedSession { isolated, _, scope ->
                val fixture = Fixture()
                val views = CopyOnWriteArrayList<Pair<String, Int>>()
                val polls = CopyOnWriteArrayList<Int>()
                val staleRead = AtomicBoolean(true)
                val firstVisible = CompletableDeferred<Unit>()
                val api = fixtureApi(fixture) { request ->
                    val path = request.url.encodedPath
                    val job = fixture.created
                    val after = request.url.queryParameter("after")?.toInt()
                    if (job == null || request.method != "GET" || after == null) null
                    else if (path.endsWith("/events")) {
                        assertEquals("text/event-stream", request.header("Accept"))
                        assertEquals("identity", request.header("Accept-Encoding"))
                        views += path to after
                        if (after == 0) {
                            // Deliver text while the task is running, then drop only this viewer.
                            jobSse(request, fixture.receipt(job, "running", 1, listOf(fixture.event(1, fixture.delta("First ")))))
                        } else {
                            val done = """{"id":"fixture","choices":[{"delta":{},"finish_reason":"stop"}]}"""
                            jobSse(request, fixture.receipt(job, "completed", 3, listOf(fixture.event(2, fixture.delta("second")), fixture.event(3, done))))
                        }
                    } else if (path.endsWith("/${job.string("client_job_id")}")) {
                        runBlocking { withTimeout(2_000) { firstVisible.await() } }
                        polls += after
                        if (staleRead.compareAndSet(true, false)) missingJob(request)
                        else reply(request, 200, """{"code":0,"data":${fixture.receipt(job, "running", 1, emptyList())}}""")
                    } else null
                }
                val session = KuanSession(isolated, scope, api)
                session.signIn("native-fixture@example.invalid", "fixture-password")
                val route = KuanRoute(checkNotNull(session.state.value.profile).scope, 1, KuanLane.WEB)
                val jobs = KuanJobs(isolated, session, api)
                val convo = Uuid.random()
                val text = mutableListOf<String>()
                jobs.start(route, "fixture-key-group-1", "chat_completions", jobParams(convo), buildJsonObject {}).collect {
                    if (it is StreamChunk.TextDelta) {
                        text += it.text
                        if (it.text == "First ") firstVisible.complete(Unit)
                    }
                }
                assertEquals(listOf("First ", "second"), text)
                assertEquals(listOf(0, 1), views.map { it.second })
                assertEquals(1, views.map { it.first }.distinct().size)
                assertEquals(listOf(1, 1), polls)
                assertEquals(1, fixture.submits.get())
                assertEquals(3L, jobs.pending(convo)?.cursor)
            }
        }
    }

    @Test
    fun aProviderDenialBeforeTheTerminalSnapshotIsNotReportedAsADisconnect() = runBlocking {
        withTimeout(15_000) {
            isolatedSession { isolated, _, scope ->
                val fixture = Fixture()
                val views = AtomicInteger()
                val api = fixtureApi(fixture) { request ->
                    if (!request.url.encodedPath.endsWith("/events")) null else {
                        views.incrementAndGet()
                        val job = checkNotNull(fixture.created)
                        val denied = fixture.event(1, """{"type":"error","error":{"code":"403","message":"Forbidden"}}""")
                        jobSse(request, fixture.receipt(job, "running", 1, listOf(denied)),
                            fixture.receipt(job, "failed", 1, emptyList()))
                    }
                }
                val session = KuanSession(isolated, scope, api)
                session.signIn("native-fixture@example.invalid", "fixture-password")
                val route = KuanRoute(checkNotNull(session.state.value.profile).scope, 1, KuanLane.WEB)
                val jobs = KuanJobs(isolated, session, api)
                val convo = Uuid.random()
                val ended = runCatching {
                    jobs.start(route, "fixture-key-group-1", "chat_completions", jobParams(convo), buildJsonObject {}).collect {}
                }.exceptionOrNull() as? KuanJobEnded
                assertEquals("failed", ended?.state)
                assertEquals(KuanJobFailure.ACCESS_DENIED, ended?.failure)
                assertNull(jobs.pending(convo))
                assertEquals(1, views.get())
                assertEquals(1, fixture.submits.get())
            }
        }
    }

    @Test
    fun signingOutDoesNotDeliverAnotherSnapshotFromTheOpenConnection() = runBlocking {
        withTimeout(15_000) {
            isolatedSession { isolated, _, scope ->
                val fixture = Fixture()
                val signedOut = CountDownLatch(1)
                val mime = "text/event-stream".toMediaType()
                val api = fixtureApi(fixture) { request ->
                    if (!request.url.encodedPath.endsWith("/events")) null else {
                        val job = checkNotNull(fixture.created)
                        val first = fixture.receipt(job, "running", 1, listOf(fixture.event(1, fixture.delta("First"))))
                        val late = fixture.receipt(job, "running", 2, listOf(fixture.event(2, fixture.delta("Old session"))))
                        val bytes = object : Source {
                            var next = 0
                            override fun read(sink: Buffer, byteCount: Long): Long {
                                val snapshot = when (next++) {
                                    0 -> first
                                    1 -> {
                                        if (!signedOut.await(5, TimeUnit.SECONDS)) throw IOException("Fixture sign-out timed out")
                                        late
                                    }
                                    else -> return -1
                                }
                                return Buffer().writeUtf8("event: snapshot\ndata: $snapshot\n\n").readAll(sink)
                            }
                            override fun timeout() = Timeout.NONE
                            override fun close() = Unit
                        }.buffer()
                        reply(request, 200, "").newBuilder().header("Content-Type", mime.toString()).body(object : ResponseBody() {
                            override fun contentType() = mime
                            override fun contentLength() = -1L
                            override fun source() = bytes
                        }).build()
                    }
                }
                val session = KuanSession(isolated, scope, api)
                session.signIn("native-fixture@example.invalid", "fixture-password")
                val route = KuanRoute(checkNotNull(session.state.value.profile).scope, 1, KuanLane.WEB)
                val jobs = KuanJobs(isolated, session, api)
                val seen = mutableListOf<String>()
                val error = runCatching {
                    jobs.start(route, "fixture-key-group-1", "chat_completions", jobParams(Uuid.random()), buildJsonObject {}).collect {
                        if (it is StreamChunk.TextDelta) {
                            seen += it.text
                            if (it.text == "First") {
                                session.signOut()
                                signedOut.countDown()
                            }
                        }
                    }
                }.exceptionOrNull() as? KuanHttpError
                assertEquals("SIGN_IN_REQUIRED", error?.code)
                assertEquals(listOf("First"), seen)
                assertEquals(1, fixture.submits.get())
            }
        }
    }

    @Test
    fun coldStartCanReopenTheOriginalJobWhileItsSavedLoginIsStillChecking() = runBlocking {
        withTimeout(15_000) {
            isolatedSession { isolated, _, scope ->
                val fixture = Fixture()
                val reopening = AtomicBoolean(false)
                val checking = CompletableDeferred<Unit>()
                val verified = CompletableDeferred<Unit>()
                val api = fixtureApi(fixture) { request ->
                    when {
                        request.url.encodedPath == "$KUAN_API/auth/me" && reopening.get() -> {
                            checking.complete(Unit)
                            runBlocking { withTimeout(5_000) { verified.await() } }
                            null
                        }
                        else -> null
                    }
                }
                val session = KuanSession(isolated, scope, api)
                session.signIn("native-fixture@example.invalid", "fixture-password")
                val route = KuanRoute(checkNotNull(session.state.value.profile).scope, 1, KuanLane.WEB)
                val jobs = KuanJobs(isolated, session, api)
                val convo = Uuid.random()
                jobs.start(route, "fixture-key-group-1", "chat_completions", jobParams(convo), buildJsonObject {})
                    .take(1).collect {}
                val record = checkNotNull(jobs.pending(convo))
                reopening.set(true)
                val cold = KuanSession(isolated, scope, api)
                val recovered = KuanJobs(isolated, cold, api)
                checking.await()
                val result = async {
                    val received = mutableListOf<StreamChunk>()
                    recovered.events(record).collect { received += it }
                    received
                }
                assertNull(cold.state.value.profile)
                assertNull(withTimeoutOrNull(250) { result.await() })
                verified.complete(Unit)
                assertTrue(result.await().filterIsInstance<StreamChunk.TextDelta>().any { it.text == fixture.finalReply })
                assertEquals(1, fixture.submits.get())
                assertEquals(4L, recovered.pending(convo)?.cursor)
            }
        }
    }

    private fun jobSse(request: Request, vararg snapshots: JsonObject): Response {
        val mime = "text/event-stream"
        return reply(request, 200, "").newBuilder().header("Content-Type", mime)
            .body(snapshots.joinToString("") { "event: snapshot\ndata: $it\n\n" }.toResponseBody(mime.toMediaType()))
            .build()
    }

    @Test
    fun chatRecoversFrom401AfterSuccessfulTurnsWithoutSubmittingTheReplyTwice() = runBlocking {
        withTimeout(60_000) {
            isolatedSession { isolated, slot, scope ->
                val fixture = Fixture()
                val refreshes = AtomicInteger()
                val uploadRejections = AtomicInteger()
                val polls = CopyOnWriteArrayList<Pair<String, String?>>()
                val api = fixtureApi(fixture) { request ->
                    val path = request.url.encodedPath
                    when {
                        path == "$KUAN_API/auth/refresh" -> {
                            val n = refreshes.incrementAndGet()
                            assertEquals(if (n == 1) "fixture-refresh" else "rotated-refresh-1", request.jsonBody().string("refresh_token"))
                            fixture.access = "rotated-access-$n"
                            reply(request, 200, """{"code":0,"data":{"access_token":"${fixture.access}","refresh_token":"rotated-refresh-$n"}}""")
                        }
                        path == "$KUAN_API/kuan/chat-assets" && request.header("Authorization") == "Bearer fixture-user-42" -> {
                            uploadRejections.incrementAndGet()
                            reply(request, 401, """{"reason":"TOKEN_EXPIRED"}""")
                        }
                        request.method == "GET" && path.startsWith("$KUAN_API/kuan/chat-jobs/") &&
                            !path.endsWith("/events") && fixture.submits.get() == 3 -> {
                            val cursor = request.url.queryParameter("after")
                            polls += path to cursor
                            if (cursor == "1" && request.header("Authorization") == "Bearer rotated-access-1") {
                                unreadableUnauthorized(request)
                            } else null
                        }
                        else -> null
                    }
                }
                val session = KuanSession(isolated, scope, api)
                val settings = SettingsStore(
                    PreferenceDataStoreFactory.create(scope = scope) { File(slot, "recovery.preferences_pb") }, scope,
                )
                val catalog = KuanCatalog(scope, session, api, settings)
                session.signIn("native-fixture@example.invalid", "fixture-password")
                val owner = checkNotNull(session.state.value.profile)
                val epoch = session.state.value.epoch
                catalog.state.first { !it.busy && it.groupId == 1L }
                val web = settings.awaitLoaded().providers.filterIsInstance<ProviderSetting.OpenAI>()
                    .single { it.kuanRoute()?.lane == KuanLane.WEB }
                val model = web.models.single()
                val files = GlobalContext.get().get<FilesManager>()
                val jobs = KuanJobs(isolated, session, api)
                val provider = KuanProvider(api, session, catalog, KuanAssets(isolated, session, api, files), jobs)
                val conversation = Uuid.random()
                val attachment = files.saveUploadFromBytes(fixture.original, "recovery.py", "text/x-python")
                try {
                    repeat(3) { turn ->
                        val parts = buildList {
                            add(UIMessagePart.Text("Test turn $turn"))
                            if (turn == 2) add(UIMessagePart.Document(
                                files.getFile(attachment).toUri().toString(), "recovery.py", "text/x-python",
                            ))
                        }
                        val input = UIMessage(role = MessageRole.USER, parts = parts)
                        val messageId = Uuid.random()
                        val result = provider.generateText(
                            web, listOf(input), TextGenerationParams(
                                model = model, sessionId = conversation.toString(),
                                backgroundTarget = BackgroundTarget(Uuid.random(), input.id, messageId),
                            ),
                        )
                        assertEquals(fixture.finalReply, result.message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text })
                        jobs.acknowledge(conversation, messageId)
                        assertNull(jobs.pending(conversation))
                    }
                    assertEquals(2, refreshes.get())
                    assertEquals(1, uploadRejections.get())
                    assertEquals(1, fixture.uploads.get())
                    assertEquals(3, fixture.submits.get())
                    assertEquals(3, fixture.receipts.get())
                    assertEquals(listOf("0", "1", "1"), polls.map { it.second })
                    assertEquals(1, polls.map { it.first }.distinct().size)
                    assertEquals(owner, session.state.value.profile)
                    assertEquals(epoch, session.state.value.epoch)
                } finally {
                    files.delete(attachment.id)
                }
            }
        }
    }

    @Test
    fun concurrent401sShareOneRefresh() = runBlocking {
        withTimeout(25_000) {
            isolatedSession { isolated, _, scope ->
                val bothRejected = CountDownLatch(2)
                val refreshes = AtomicInteger()
                val fixture = Fixture()
                val api = fixtureApi(fixture) { request ->
                    when (request.url.encodedPath) {
                        "$KUAN_API/fixture-read" -> if (request.header("Authorization") == "Bearer fixture-user-42") {
                            bothRejected.countDown()
                            check(bothRejected.await(5, TimeUnit.SECONDS))
                            reply(request, 401, """{"reason":"TOKEN_EXPIRED"}""")
                        } else {
                            assertEquals("Bearer next", request.header("Authorization"))
                            reply(request, 200, """{"code":0,"data":{}}""")
                        }
                        "$KUAN_API/auth/refresh" -> {
                            refreshes.incrementAndGet()
                            reply(request, 200, """{"code":0,"data":{"access_token":"next","refresh_token":"next-refresh"}}""")
                        }
                        else -> null
                    }
                }
                val session = KuanSession(isolated, scope, api)
                session.signIn("native-fixture@example.invalid", "fixture-password")
                val owner = checkNotNull(session.state.value.profile)
                List(2) { async { session.json(owner.scope, "$KUAN_API/fixture-read") } }.awaitAll()
                assertEquals(1, refreshes.get())
            }
        }
    }

    @Test
    fun rotationIsSavedWhenTheCallerLeavesAndOfflineStartupKeepsTheLogin() = runBlocking {
        withTimeout(30_000) {
            isolatedSession { isolated, _, scope ->
                val fixture = Fixture()
                val started = CompletableDeferred<Unit>()
                val rotate = CountDownLatch(1)
                val offlineAttempt = CompletableDeferred<Unit>()
                val offline = AtomicBoolean(false)
                val refreshes = AtomicInteger()
                val api = fixtureApi(fixture) { request ->
                    when (request.url.encodedPath) {
                        "$KUAN_API/auth/me" -> if (offline.get()) {
                            offlineAttempt.complete(Unit)
                            throw IOException("Fixture is offline")
                        } else null
                        "$KUAN_API/fixture-read" -> if (request.header("Authorization") == "Bearer fixture-user-42") {
                            reply(request, 401, """{"reason":"TOKEN_EXPIRED"}""")
                        } else {
                            assertEquals("Bearer next", request.header("Authorization"))
                            reply(request, 200, """{"code":0,"data":{}}""")
                        }
                        "$KUAN_API/auth/refresh" -> {
                            assertEquals(1, refreshes.incrementAndGet())
                            started.complete(Unit)
                            check(rotate.await(5, TimeUnit.SECONDS))
                            fixture.access = "next"
                            reply(request, 200, """{"code":0,"data":{"access_token":"next","refresh_token":"next-refresh"}}""")
                        }
                        else -> null
                    }
                }
                val session = KuanSession(isolated, scope, api)
                session.signIn("native-fixture@example.invalid", "fixture-password")
                val owner = checkNotNull(session.state.value.profile)
                val read = async { session.json(owner.scope, "$KUAN_API/fixture-read") }
                started.await()
                read.cancel()
                rotate.countDown()
                read.cancelAndJoin()
                offline.set(true)
                val reopened = KuanSession(isolated, scope, api)
                offlineAttempt.await()
                assertNull(reopened.state.value.profile)
                assertTrue(reopened.state.value.ownerBound)
                assertTrue(reopened.state.value.recovering)
                offline.set(false)
                reopened.recoverIfNeeded()
                assertEquals(owner, reopened.state.value.profile)
                assertFalse(reopened.state.value.recovering)
                reopened.json(owner.scope, "$KUAN_API/fixture-read")
                assertEquals(1, refreshes.get())
            }
        }
    }

    @Test
    fun revokedSessionIsNotRefreshedOrReplayed() = runBlocking {
        withTimeout(20_000) {
            isolatedSession { isolated, _, scope ->
                val fixture = Fixture()
                val calls = AtomicInteger()
                val api = fixtureApi(fixture) { request ->
                    when (request.url.encodedPath) {
                        "$KUAN_API/auth/refresh" -> error("Revoked access must not be refreshed")
                        "$KUAN_API/fixture-read" -> {
                            calls.incrementAndGet()
                            reply(request, 401, """{"code":"TOKEN_REVOKED"}""")
                        }
                        else -> null
                    }
                }
                val session = KuanSession(isolated, scope, api)
                session.signIn("native-fixture@example.invalid", "fixture-password")
                val owner = checkNotNull(session.state.value.profile)
                val error = runCatching { session.json(owner.scope, "$KUAN_API/fixture-read") }.exceptionOrNull()
                assertEquals("SESSION_EXPIRED", (error as? KuanHttpError)?.code)
                assertEquals(1, calls.get())
                assertNull(session.state.value.profile)
                assertTrue(session.state.value.ownerBound)
                assertFalse(session.state.value.recovering)
            }
        }
    }

    @Test
    fun directReplyRechecksOnlyTheOriginalGroupBeforeOutputStarts() = runBlocking {
        withTimeout(30_000) {
            isolatedSession { isolated, slot, scope ->
                val fixture = Fixture()
                val calls = AtomicInteger()
                val replacementChecks = AtomicInteger()
                val api = fixtureApi(fixture) { request ->
                    when (request.url.encodedPath) {
                        "$KUAN_API/chat/api-key" -> if (calls.get() > 0) {
                            assertEquals(1L, request.jsonBody().long("group_id"))
                            replacementChecks.incrementAndGet()
                            reply(request, 200, """{"code":0,"data":{"group_id":1,"status":"active","key":"replacement"}}""")
                        } else null
                        "/v1/chat/completions" -> when (calls.incrementAndGet()) {
                            1 -> {
                                assertEquals("Bearer fixture-key-group-1", request.header("Authorization"))
                                reply(request, 401, """{"code":"INVALID_API_KEY"}""")
                            }
                            2 -> {
                                assertEquals("Bearer replacement", request.header("Authorization"))
                                sse(request, """{"id":"fixture","choices":[{"delta":{"content":"Recovered"},"finish_reason":"stop"}]}""", "[DONE]")
                            }
                            3 -> reply(request, 401, """{"code":"API_KEY_DISABLED"}""")
                            4 -> sse(request,
                                """{"id":"fixture","choices":[{"delta":{"content":"Partial"}}]}""",
                                """{"type":"error","error":{"code":"INVALID_API_KEY"}}""",
                            )
                            else -> error("Unexpected reply replay")
                        }
                        else -> null
                    }
                }
                val session = KuanSession(isolated, scope, api)
                val settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) {
                    File(slot, "recovery.preferences_pb")
                }, scope)
                val catalog = KuanCatalog(scope, session, api, settings)
                session.signIn("native-fixture@example.invalid", "fixture-password")
                catalog.state.first { !it.busy && it.groupId == 1L }
                val web = settings.awaitLoaded().providers.filterIsInstance<ProviderSetting.OpenAI>()
                    .single { it.kuanRoute()?.lane == KuanLane.WEB }
                val provider = KuanProvider(
                    api, session, catalog, KuanAssets(isolated, session, api, GlobalContext.get().get()),
                    KuanJobs(isolated, session, api),
                )
                val input = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Test reply"))))
                val params = TextGenerationParams(model = web.models.single())
                val result = provider.generateText(web, input, params)
                assertEquals("Recovered", result.message.parts.filterIsInstance<UIMessagePart.Text>().single().text)
                val disabled = runCatching { provider.generateText(web, input, params) }.exceptionOrNull()
                assertEquals("API_KEY_DISABLED", (disabled as? KuanHttpError)?.code)
                val partial = runCatching { provider.generateText(web, input, params) }.exceptionOrNull()
                assertTrue(partial is KuanProtocolError)
                assertEquals(1, replacementChecks.get())
                assertEquals(4, calls.get())
            }
        }
    }

    private suspend fun isolatedSession(block: suspend (ContextWrapper, File, AppScope) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val slot = File.createTempFile("kuan-auth-recovery-", ".tmp", context.cacheDir)
        check(slot.delete() && slot.mkdirs())
        val isolated = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir() = slot
            override fun getApplicationContext() = this
        }
        val scope = AppScope()
        try {
            block(isolated, slot, scope)
        } finally {
            scope.cancel()
            slot.deleteRecursively()
        }
    }

    private fun fixtureApi(fixture: Fixture, before: (Request) -> Response?): KuanApi =
        KuanApi(KuanApi.privateClient().newBuilder()
            .addInterceptor { chain -> before(chain.request()) ?: chain.proceed(chain.request()) }
            .addInterceptor(fixture).build())

    private fun reply(request: Request, status: Int, json: String) = Response.Builder().request(request)
        .protocol(Protocol.HTTP_1_1).code(status).message("Fixture").body(json.toResponseBody()).build()

    private fun sse(request: Request, vararg frames: String): Response {
        val mime = "text/event-stream"
        return reply(request, 200, "").newBuilder().header("Content-Type", mime)
            .body(frames.joinToString("") { "data: $it\n\n" }.toResponseBody(mime.toMediaType()))
            .build()
    }

    private fun Request.jsonBody() = KuanJson.parseToJsonElement(
        Buffer().also { checkNotNull(body).writeTo(it) }.readUtf8(),
    ).asObject()

    private fun unreadableUnauthorized(request: Request) = reply(request, 401, "{}").newBuilder().body(object : ResponseBody() {
        private val bytes = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long = throw IOException("Fixture response decoding failed")
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }.buffer()
        override fun contentType() = "application/json".toMediaType()
        override fun contentLength() = -1L
        override fun source(): BufferedSource = bytes
    }).build()

    @Test
    fun cloudSyncUsesServerRevisionAndRetainsClassicFilesAndOtherEdits() = runBlocking<Unit> {
        withTimeout(45_000) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val slot = File.createTempFile("kuan-cloud-contract-", ".tmp", context.cacheDir)
            check(slot.delete() && slot.mkdirs())
            val fixture = Fixture()
            val isolated = object : ContextWrapper(context) {
                override fun getNoBackupFilesDir() = slot
                override fun getApplicationContext() = this
                override fun getSharedPreferences(name: String, mode: Int) =
                    super.getSharedPreferences(name + slot.name, mode)
            }
            val scope = AppScope()
            try {
                val baseline = File(slot, "baseline.zip")
                fixture.writeArchive(baseline, 42, "classic")
                fixture.cloudBytes = baseline.readBytes()
                val api = KuanApi(KuanApi.privateClient().newBuilder().addInterceptor(fixture).build())
                val session = KuanSession(isolated, scope, api)
                session.state.first { !it.loading }
                session.signIn("native-fixture@example.invalid", "fixture-password")
                val profile = session.profile()
                val epoch = session.state.value.epoch
                val files = GlobalContext.get().get<FilesManager>()
                val local = files.saveUploadFromBytes(fixture.original, "native.py", "text/x-python")
                val sent = UIMessage(role = MessageRole.USER, parts = listOf(
                    UIMessagePart.Text("Original local version"),
                    UIMessagePart.Document(files.getFile(local).toUri().toString(), "native.py", "text/x-python"),
                ))
                val conversation = Conversation(
                    assistantId = Uuid.random(), title = "Native conversation",
                    messageNodes = listOf(MessageNode(messages = listOf(sent))),
                )
                val service = KuanCloudHistory(isolated, session, files, KuanFiles(isolated, session, api, files))
                var nativeId = ""
                val import: suspend (java.util.zip.ZipFile, KuanArchive) -> KuanHistoryResult = { zip, archive ->
                    assertTrue(archive.conversations.any { it.id == "classic" })
                    assertArrayEquals(fixture.original, zip.getInputStream(zip.getEntry("assets/a1")).use { it.readBytes() })
                    val native = archive.conversations.last()
                    nativeId = native.id
                    val asset = archive.assets.getValue(native.messages.single().files.single().assetId!!)
                    assertEquals("native.py", asset.name)
                    assertArrayEquals(fixture.original, zip.getInputStream(zip.getEntry(asset.path)).use { it.readBytes() })
                    KuanHistoryResult(1, 2, 0, 0)
                }
                val first = service.sync(conversation, profile, epoch, import)
                assertTrue(first.published)
                assertFalse(first.conflict)
                assertFalse(service.sync(conversation, profile, epoch, import).published)
                assertEquals(1, fixture.cloudWrites.get())

                val cloud = checkNotNull(fixture.cloudBytes)
                val modifiedCloud = java.io.ByteArrayOutputStream()
                java.util.zip.ZipInputStream(cloud.inputStream()).use { source ->
                    ZipOutputStream(modifiedCloud).use { next ->
                        while (true) {
                            val row = source.nextEntry ?: break
                            val bytes = source.readBytes()
                            next.putNextEntry(ZipEntry(row.name))
                            next.write(if (row.name == "manifest.json") {
                                bytes.decodeToString().replace("Original local version", "Classic changed this independently").encodeToByteArray()
                            } else bytes)
                            next.closeEntry()
                        }
                    }
                }
                fixture.cloudBytes = modifiedCloud.toByteArray()
                val oldId = nativeId
                val edited = conversation.copy(messageNodes = listOf(MessageNode(messages = listOf(sent.copy(
                    parts = listOf(UIMessagePart.Text("Native edited version"), sent.parts.last()),
                )))))
                val merged = service.sync(edited, profile, epoch) { zip, archive ->
                    import(zip, archive)
                    assertTrue(archive.conversations.any { it.id == oldId && it.messages.single().content == "Classic changed this independently" })
                    assertTrue(archive.conversations.any { it.id != oldId && it.messages.last().content == "Native edited version" })
                    KuanHistoryResult(1, 2, 0, 0)
                }
                assertTrue(merged.conflict && merged.published)
                val last = checkNotNull(fixture.cloudBytes)
                fixture.rejectCloudWrite = true
                assertTrue(runCatching { service.sync(edited.copy(title = "Concurrent change"), profile, epoch, import) }
                    .exceptionOrNull() is KuanProtocolError)
                assertEquals(2, fixture.cloudWrites.get())
                assertArrayEquals(last, fixture.cloudBytes)
                files.delete(local.id)
            } finally {
                scope.cancel()
                slot.deleteRecursively()
            }
        }
    }

    @Test
    fun anExpiredSessionRetriesOnlyReplaySafeRequestsAndPreservesLocalOwnership() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val slot = File.createTempFile("kuan-session-contract-", ".tmp", context.cacheDir)
        check(slot.delete() && slot.mkdirs())
        val isolated = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir() = slot
            override fun getApplicationContext() = this
        }
        val fixture = Fixture()
        val refreshCalls = AtomicInteger()
        val writeCalls = AtomicInteger()
        fun reply(request: Request, status: Int, json: String) = Response.Builder().request(request)
            .protocol(Protocol.HTTP_1_1).code(status).message("Fixture").body(json.toResponseBody()).build()
        val api = KuanApi(KuanApi.privateClient().newBuilder().addInterceptor { chain ->
            val request = chain.request()
            when (request.url.encodedPath) {
                "/api/v1/auth/refresh" -> when (refreshCalls.incrementAndGet()) {
                    1 -> reply(request, 200, """{"code":0,"data":{"access_token":"next","refresh_token":"next-refresh"}}""")
                    2 -> reply(request, 502, "{}")
                    else -> reply(request, 401, """{"code":401,"reason":"REFRESH_TOKEN_INVALID"}""")
                }
                "/api/v1/chat/api-key" -> {
                    writeCalls.incrementAndGet()
                    if (request.header("Authorization") == "Bearer next") reply(request, 200, """{"code":0,"data":{}}""")
                    else reply(request, 401, "{}")
                }
                "/api/v1/fixture-read" -> reply(request, 401, "{}")
                else -> fixture.intercept(chain)
            }
        }.build())
        val scope = AppScope()
        try {
            val session = KuanSession(isolated, scope, api)
            session.state.first { !it.loading }
            session.signIn("native-fixture@example.invalid", "fixture-password")
            val owner = checkNotNull(session.state.value.profile)
            assertEquals(401, (runCatching { session.json(owner.scope, "$KUAN_API/chat/api-key", "POST", buildJsonObject {}) }
                .exceptionOrNull() as? KuanHttpError)?.status)
            assertEquals(0, refreshCalls.get())
            session.json(owner.scope, "$KUAN_API/chat/api-key", "POST", buildJsonObject {}, replaySafe = true)
            assertEquals(1, refreshCalls.get())
            assertEquals(3, writeCalls.get())
            assertEquals(502, (runCatching { session.json(owner.scope, "$KUAN_API/fixture-read") }
                .exceptionOrNull() as? KuanHttpError)?.status)
            assertEquals(owner, session.state.value.profile)
            assertEquals("SESSION_EXPIRED", (runCatching { session.json(owner.scope, "$KUAN_API/fixture-read") }
                .exceptionOrNull() as? KuanHttpError)?.code)
            assertNull(session.state.value.profile)
            assertTrue(session.state.value.ownerBound)
            assertTrue(runCatching { session.signIn("second@example.invalid", "fixture-password") }
                .exceptionOrNull() is KuanProtocolError)
        } finally {
            scope.cancel()
            slot.deleteRecursively()
        }
    }

    @Test
    fun responsesReplyUsesTheSamePresentationAsChatCompletions() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val decoder = KuanStreamDecoder(OpenAIWire(OkHttpClient()), responses = true)
        val handler = StreamChunkHandler()
        val events = decoder.accept(
            """{"type":"response.output_text.delta","item_id":"work","content_index":0,"delta":${JsonPrimitive(Fixture().finalReply)}}""",
        ) + decoder.accept(
            """{"type":"response.completed","response":{"id":"work-reply","status":"completed","output":[]}}""",
        ) + decoder.accept("[DONE]")
        val raw = events.fold(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())) { message, chunk ->
            handler.handle(listOf(message), chunk).single()
        }
        val finished = finishKuanPresentation(context, raw)
        val text = finished.parts.filterIsInstance<UIMessagePart.Text>().single()
        assertEquals("Final answer", text.text)
        assertEquals("Use A", text.kuanFormGroups().single().array("buttons")!!.single().asObject().string("prompt"))
        assertEquals(1, finished.annotations.size)
        assertTrue(decoder.terminated)
    }

    @Test
    fun groupedChatReplaysTheSameJobAndImportsLegacyOriginalsOnce() = runBlocking {
        withTimeout(90000) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val slot = File.createTempFile("kuan-native-contract-", ".tmp", context.cacheDir)
            check(slot.delete() && slot.mkdirs())
            val isolated = object : ContextWrapper(context) {
                override fun getNoBackupFilesDir() = slot
                override fun getApplicationContext() = this
            }
            val scope = AppScope()
            try {
                val fixture = Fixture()
                val api = KuanApi(KuanApi.privateClient().newBuilder().addInterceptor(fixture).build())
                val session = KuanSession(isolated, scope, api)
                val settings = SettingsStore(
                    PreferenceDataStoreFactory.create(scope = scope) { File(slot, "contract.preferences_pb") }, scope,
                )
                val catalog = KuanCatalog(scope, session, api, settings)
                session.state.first { !it.loading }
                assertTrue(session.policy().registration)
                assertFalse(session.signIn("native-fixture@example.invalid", "fixture-password"))
                val profile = session.profile()
                assertEquals(42L, profile.id)
                val rejected = runCatching { KuanOperations(session, api).billing() }.exceptionOrNull()
                assertEquals(403, (rejected as? KuanHttpError)?.status)
                assertEquals(0, fixture.adminRequests.get())
                catalog.state.first { !it.busy && it.groupId == 1L }
                val web = settings.awaitLoaded().providers.filterIsInstance<ProviderSetting.OpenAI>()
                    .single { it.kuanRoute()?.let { route -> route.groupId == 1L && route.lane == KuanLane.WEB } == true }
                val selected = web.models.single()
                assertEquals(listOf("standard", "extended"), selected.serverReasoningLevels)
                catalog.refresh(2, force = true)
                assertEquals(2L, catalog.state.value.groupId)
                val work = settings.awaitLoaded().providers.filterIsInstance<ProviderSetting.OpenAI>()
                    .single { it.kuanRoute()?.groupId == 2L }
                val workModel = work.models.single { it.type != ModelType.IMAGE }
                assertEquals("fixture-work", workModel.modelId)
                assertTrue(work.useResponseApi)
                assertEquals("fixture-key-group-1", catalog.key(profile.scope, 1))
                assertEquals(1, fixture.keyRequests.count { it == 1L })

                val files = GlobalContext.get().get<FilesManager>()
                val kuanFiles = KuanFiles(isolated, session, api, files)
                val source = files.saveUploadFromBytes(fixture.original, "source.py", "text/x-python")
                val sourcePart = UIMessagePart.Document(files.getFile(source).toUri().toString(), "source.py", "text/x-python")
                val earlier = UIMessage(role = MessageRole.USER, parts = listOf(sourcePart))
                val follow = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Read the original file")))
                val conversation = Uuid.random()
                val reply = Uuid.random()
                val jobs = KuanJobs(isolated, session, api)
                val provider = KuanProvider(api, session, catalog, KuanAssets(context, session, api, files), jobs)
                val params = TextGenerationParams(
                    model = selected, sessionId = conversation.toString(),
                    backgroundTarget = BackgroundTarget(Uuid.random(), follow.id, reply),
                    providerReasoningEffort = "standard",
                )
                val rendered = mutableListOf<StreamChunk>()
                provider.streamText(web, listOf(earlier, follow), params).collect { rendered += it }
                assertTrue(rendered.any { it is StreamChunk.ServerToolStart && it.toolName == "kuan_background" })
                assertEquals("Draft discarded" + fixture.finalReply, rendered.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
                assertTrue(StreamChunk.ResetAttempt in rendered)
                assertEquals(1, fixture.submits.get())
                val created = checkNotNull(fixture.created)
                assertEquals("fixture-key-group-1", created.string("api_key"))
                val payload = created.array("attempts")!!.single().asObject().obj("body")!!
                assertEquals("standard", payload.string("reasoning_effort"))
                assertEquals(true, payload.obj("x_kuanapi_chat")!!.flag("web_only"))
                val oldAttachment = payload.array("messages")!!.first().asObject().array("content")!!.single()
                    .asObject().obj("file")!!
                assertEquals("source.py", oldAttachment.string("filename"))
                assertEquals("kuan-asset://" + fixture.assetId, oldAttachment.string("file_data"))
                assertEquals(1, fixture.uploads.get())

                val reopened = KuanJobs(isolated, session, api)
                val saved = checkNotNull(reopened.pending(conversation))
                var replyState = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
                var handler = StreamChunkHandler(selected)
                reopened.events(saved).collect { event ->
                    if (event == StreamChunk.ResetAttempt) {
                        replyState = replyState.copy(parts = emptyList())
                        handler = StreamChunkHandler(selected)
                    } else replyState = handler.handle(listOf(replyState), event).single()
                }
                val projected = finishKuanPresentation(context, replyState)
                val answer = projected.parts.filterIsInstance<UIMessagePart.Text>().single()
                assertEquals("Final answer", answer.text)
                assertEquals("Pick a file", answer.kuanFormGroups().single().string("question"))
                assertEquals("https://example.com/file", (projected.annotations.single() as UIMessageAnnotation.UrlCitation).url)
                assertEquals(1, fixture.submits.get())
                reopened.acknowledge(conversation, reply)
                assertEquals(1, fixture.receipts.get())
                assertNull(reopened.pending(conversation))

                for ((settings, model, group) in listOf(Triple(web, selected, 1L), Triple(work, workModel, 2L))) {
                    val action = KuanChatImage(earlier.id, group, "fixture-paint-$group")
                    val request = UIMessage(role = MessageRole.USER, parts = listOf(action.prompt("Edit the original")))
                    val replyFrames = mutableListOf<StreamChunk>()
                    provider.streamText(
                        settings,
                        action.context(listOf(earlier, follow, request)),
                        TextGenerationParams(model = model),
                    ).collect { replyFrames += it }
                    assertEquals(KUAN_TEST_IMAGE_PNG, replyFrames.filterIsInstance<StreamChunk.ImageSnapshot>().single().data)
                    assertEquals(1, replyFrames.count { it is StreamChunk.Finish })
                    val (path, body) = fixture.imageRequests.last()
                    assertEquals(if (group == 1L) "/v1/chat/completions" else "/v1/responses", path)
                    assertEquals("fixture-paint-$group", body.obj("x_kuanapi_chat")!!.string("image_model"))
                    assertTrue(body.obj("x_kuanapi_chat")!!.flag("force_image"))
                    assertTrue(body.toString().contains("kuan-asset://" + fixture.assetId))
                    assertFalse(body.toString().contains("Read the original file"))
                }
                assertEquals(2, fixture.imageRequests.size)
                assertEquals(1, fixture.uploads.get())

                val filePath = "/download/file/" + "a".repeat(32) + "/original.py"
                val link = kuanFileLink("http://ai.larryllr.cc.cd" + filePath) as KuanFileLink.Owned
                val downloaded = kuanFiles.save(link)
                assertEquals("source.py", downloaded.name)
                assertEquals("py", downloaded.file.extension)
                assertArrayEquals(fixture.original, downloaded.file.readBytes())
                assertEquals(downloaded, kuanFiles.cached(link))

                val archive = File(slot, "legacy.zip")
                val legacyId = "android-fixture-" + Uuid.random()
                fixture.writeArchive(archive, owner = 43, conversation = legacyId)
                val chat = GlobalContext.get().get<ChatService>()
                val history = KuanHistory(isolated, session, settings, files, kuanFiles, chat)
                assertTrue(runCatching { history.import(archive.toUri()) }.exceptionOrNull() is KuanProtocolError)
                fixture.writeArchive(archive, owner = 42, conversation = legacyId)
                val first = history.import(archive.toUri())
                val duplicate = history.import(archive.toUri())
                assertEquals(KuanHistoryResult(1, 2, 0, 0), first)
                assertEquals(KuanHistoryResult(0, 0, 1, 0), duplicate)
                val importedId = Uuid.parse(UUID.nameUUIDFromBytes(
                    "kuan-history/${profile.scope}/conversation/$legacyId".encodeToByteArray(),
                ).toString())
                val imported = checkNotNull(chat.getConversation(importedId)).currentMessages.last()
                assertEquals(MessageRole.ASSISTANT, imported.role)
                assertEquals(1, imported.annotations.size)
                assertEquals("Pick a file", (imported.parts.single() as UIMessagePart.Text).kuanFormGroups().single().string("question"))
                session.signOut()
                assertNull(session.state.value.profile)
                assertTrue(session.state.value.ownerBound)
                assertTrue(runCatching { session.signIn("second@example.invalid", "fixture-password") }
                    .exceptionOrNull() is KuanProtocolError)
            } finally {
                scope.cancel()
                slot.deleteRecursively()
            }
        }
    }

    @Test
    fun administratorUpdateUsesTheReadRevisionAndPreservesOtherRates() = runBlocking {
        withTimeout(30000) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val slot = File.createTempFile("kuan-admin-contract-", ".tmp", context.cacheDir)
            check(slot.delete() && slot.mkdirs())
            val isolated = object : ContextWrapper(context) {
                override fun getNoBackupFilesDir() = slot
                override fun getApplicationContext() = this
            }
            val scope = AppScope()
            try {
                val fixture = Fixture(admin = true)
                val api = KuanApi(KuanApi.privateClient().newBuilder().addInterceptor(fixture).build())
                val session = KuanSession(isolated, scope, api)
                session.state.first { !it.loading }
                assertFalse(session.signIn("native-fixture@example.invalid", "fixture-password"))
                val operations = KuanOperations(session, api)
                val accounts = operations.webAccounts()
                assertTrue(accounts.accounts.single().enabled)
                assertEquals(3, accounts.accounts.single().activeRequests)
                assertFalse(operations.setWebAccount(accounts, 100, false).accounts.single().enabled)
                val billing = operations.billing()
                val bad = runCatching { operations.savePrice(billing, "fixture-model", "unlisted", KuanBillingPrice("1", "0")) }
                assertTrue(bad.exceptionOrNull() is KuanProtocolError)
                val saved = operations.savePrice(billing, "fixture-model", "standard", KuanBillingPrice("1.250", "0.0010"))
                assertEquals(KuanBillingPrice("1.25", "0.001"), saved.price("fixture-model", "standard"))
                assertEquals(KuanBillingPrice("0.5", "0"), saved.price("other-model", ""))
                assertEquals(KuanBillingPrice("1", "0"), saved.price("fixture-model", ""))
                assertEquals(4, fixture.adminRequests.get())
                session.signOut()
            } finally {
                scope.cancel()
                slot.deleteRecursively()
            }
        }
    }

    private class Fixture(private val admin: Boolean = false) : Interceptor {
        @Volatile var access = "fixture-user-42"
        val original = "print('source preserved')\n".encodeToByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(original).joinToString("") { "%02x".format(it) }
        val assetId = "asset-" + hash.take(32)
        val keyRequests = CopyOnWriteArrayList<Long>()
        val submits = AtomicInteger()
        val uploads = AtomicInteger()
        val receipts = AtomicInteger()
        val adminRequests = AtomicInteger()
        val imageRequests = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        val cloudWrites = AtomicInteger()
        @Volatile var cloudBytes: ByteArray? = null
        @Volatile var rejectCloudWrite = false
        @Volatile var created: JsonObject? = null
        @Volatile var released = false

        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            check(req.url.isHttps && req.url.host == "kuanapi.kuankuan.de5.net")
            val path = req.url.encodedPath
            val auth = req.header("Authorization")
            return when {
                path == "/api/v1/settings/public" -> ok(req, """{"registration_enabled":true}""")
                path == "/api/v1/auth/login" -> {
                    val second = read(req).string("email")!!.startsWith("second")
                    ok(req, """{"access_token":"fixture-user-${if (second) 43 else 42}","refresh_token":"fixture-refresh","expires_in":3600}""")
                }
                path == "/api/v1/auth/me" -> {
                    val id = if (auth == "Bearer $access") 42L else auth?.removePrefix("Bearer fixture-user-")?.toLongOrNull()
                    if (id == null) response(req, 401, "{}")
                    else ok(req, """{"id":$id,"role":"${if (admin) "admin" else "user"}","email":"native-fixture@example.invalid","balance":12.43}""")
                }
                path == "/api/v1/auth/logout" -> ok(req, "{}")
                path == "/api/v1/kuan/chat-sync" -> {
                    check(auth == "Bearer fixture-user-42")
                    val prior = cloudBytes
                    if (req.method == "PUT") {
                        val expected = prior?.let { "\"${fixtureDigest(it)}\"" }
                        if (rejectCloudWrite || (prior == null && req.header("If-None-Match") != "*") ||
                            (prior != null && req.header("If-Match") != expected)) {
                            ok(req, "null", 412)
                        } else {
                            val bytes = Buffer().also { req.body!!.writeTo(it) }.readByteArray()
                            cloudBytes = bytes
                            cloudWrites.incrementAndGet()
                            ok(req, cloudMeta(bytes))
                        }
                    } else if (prior == null) {
                        ok(req, "null", 404)
                    } else if (req.url.queryParameter("meta") == "1") {
                        ok(req, cloudMeta(prior))
                    } else {
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                            .header("Content-Type", "application/vnd.kuanapi.chat-sync+zip")
                            .body(prior.toResponseBody("application/vnd.kuanapi.chat-sync+zip".toMediaType())).build()
                    }
                }
                path == "/api/v1/kuan/web-accounts" -> {
                    check(admin && auth == "Bearer fixture-user-42")
                    adminRequests.incrementAndGet()
                    val enabled = req.method == "GET"
                    if (!enabled) {
                        val write = read(req)
                        check(write.string("revision") == "a".repeat(64) && write.long("account_id") == 100L && write["enabled"] == JsonPrimitive(false))
                    }
                    response(req, 200, """{"revision":"${(if (enabled) "a" else "b").repeat(64)}",
                        "accounts":[{"id":100,"plan_type":"fixture","enabled":$enabled,"eligible":true,"active_requests":3}]}""")
                }
                path == "/api/v1/kuan/chat-billing" -> {
                    check(admin && auth == "Bearer fixture-user-42")
                    adminRequests.incrementAndGet()
                    val readOnly = req.method == "GET"
                    val policy = if (readOnly) """{"default":{"multiplier":"1","minimum_usd":"0"},
                        "rules":[{"model":"other-model","effort":"","multiplier":"0.5","minimum_usd":"0"}]}""" else {
                        val write = read(req)
                        check(write.string("revision") == "c".repeat(64))
                        checkNotNull(write.obj("policy")).toString()
                    }
                    response(req, 200, """{"revision":"${(if (readOnly) "c" else "d").repeat(64)}","policy":$policy,
                        "models":[{"id":"fixture-model","supported_reasoning_levels":[{"effort":"standard"}]}]}""")
                }
                path == "/api/v1/groups/chat" -> {
                    check(auth == "Bearer fixture-user-42")
                    ok(req, """[{"id":1,"name":"GPT fixture","platform":"openai"},{"id":2,"name":"Work fixture","platform":"openai"}]""")
                }
                path == "/api/v1/chat/api-key" -> {
                    check(auth == "Bearer fixture-user-42")
                    val id = checkNotNull(read(req).long("group_id"))
                    keyRequests += id
                    ok(req, """{"group_id":$id,"key":"fixture-key-group-$id","status":"active"}""")
                }
                path == "/v1/models" -> {
                    check(req.url.queryParameter("kuan_chat") == "1")
                    val data = if (auth == "Bearer fixture-key-group-1") {
                        """{"data":[{"id":"fixture-web","kuan_chatgpt_web":true,
                            "kuan_web_lane":"auto","supported_reasoning_levels":[{"effort":"standard"},"extended"]},
                            {"id":"admin-pro","kuan_chatgpt_web":true,"kuan_admin_only":true},
                            {"id":"fixture-paint-1","task":"image"}]}"""
                    } else {
                        check(auth == "Bearer fixture-key-group-2")
                        """{"data":[{"id":"fixture-work","input_modalities":["text"]},
                            {"id":"fixture-paint-2","task":"image"}]}"""
                    }
                    response(req, 200, data)
                }
                path == "/api/v1/kuan/chat-assets" -> {
                    check(auth == "Bearer $access")
                    assertArrayEquals(original, Buffer().also { req.body!!.writeTo(it) }.readByteArray())
                    uploads.incrementAndGet()
                    ok(req, """{"id":"$assetId","sha256":"$hash","size":${original.size}}""")
                }
                path == "/v1/chat/completions" || path == "/v1/responses" -> {
                    val work = path == "/v1/responses"
                    check(auth == if (work) "Bearer fixture-key-group-2" else "Bearer fixture-key-group-1")
                    imageRequests += path to read(req)
                    val frames = listOf(
                        """{"type":"response.image_generation_call.in_progress","stage":"generating"}""",
                        """{"type":"image_generation.completed","url":"data:image/png;base64,$KUAN_TEST_IMAGE_PNG"}""",
                    ) + if (work) {
                        listOf("""{"type":"response.completed","response":{"id":"completed","status":"completed","output":[]}}""")
                    } else {
                        listOf("""{"id":"fixture","choices":[{"delta":{},"finish_reason":"stop"}]}""", "[DONE]")
                    }
                    response(req, 200, frames.joinToString("") { "data: $it\n\n" }, "text/event-stream")
                }
                path == "/api/v1/kuan/chat-jobs" && req.method == "POST" -> {
                    check(auth == "Bearer $access")
                    val job = read(req)
                    check(req.header("Idempotency-Key") == job.string("client_job_id"))
                    created = job
                    released = false
                    submits.incrementAndGet()
                    ok(req, receipt(job, "queued", 0, emptyList()).toString(), 202)
                }
                path.startsWith("/api/v1/kuan/chat-jobs/") && path.endsWith("/events") ->
                    response(req, 404, """{"code":404,"message":"Fixture legacy endpoint","data":null}""")
                path.startsWith("/api/v1/kuan/chat-jobs/") -> {
                    check(auth == "Bearer $access")
                    val job = checkNotNull(created)
                    check(path.substringAfterLast('/') == job.string("client_job_id"))
                    val cursor = checkNotNull(req.url.queryParameter("after")?.toInt())
                    if (req.method == "DELETE") {
                        check(cursor == 4)
                        receipts.incrementAndGet()
                        ok(req, "null")
                    } else if (cursor == 0 && !released) {
                        released = true
                        ok(req, receipt(job, "running", 1, listOf(event(1, delta("Draft discarded")))).toString())
                    } else {
                        val events = listOf(
                            event(1, delta("Draft discarded")),
                            event(2, """{"type":"kuan.response.reset"}"""),
                            event(3, delta(finalReply)),
                            event(4, """{"id":"fixture","choices":[{"delta":{},"finish_reason":"stop"}]}"""),
                        )
                        ok(req, receipt(job, "completed", 4, events.drop(cursor)).toString())
                    }
                }
                path.startsWith("/download/file/") -> {
                    assertNull(auth)
                    response(
                        req, 200, original.decodeToString(), "text/x-python",
                        "attachment; filename*=UTF-8''source.py",
                    )
                }
                else -> error("Unexpected fixture path: $path")
            }
        }

        fun receipt(job: JsonObject, status: String, items: Int, events: List<JsonObject>) = buildJsonObject {
            put("id", job.string("client_job_id"))
            put("client_job_id", job.string("client_job_id"))
            put("conversation_id", job.string("conversation_id"))
            put("assistant_message_id", job.string("assistant_message_id"))
            put("status", status)
            put("protocol", "chat_completions")
            put("request_persisted", true)
            put("accepted_at", "2026-11-23T00:00:00Z")
            put("cursor", items)
            put("event_count", items)
            put("events", JsonArray(events))
        }

        fun event(seq: Int, raw: String) = buildJsonObject {
            put("seq", seq)
            put("protocol", "chat_completions")
            put("event", KuanJson.parseToJsonElement(raw))
        }
        fun delta(value: String) = """{"id":"fixture","choices":[{"delta":{"content":${JsonPrimitive(value)}}}]}"""
        private fun read(req: Request) = KuanJson.parseToJsonElement(
            Buffer().also { req.body!!.writeTo(it) }.readUtf8(),
        ).asObject()
        private fun ok(req: Request, data: String, code: Int = 200) = response(req, code, """{"code":0,"data":$data}""")
        private fun fixtureDigest(bytes: ByteArray) =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        private fun cloudMeta(bytes: ByteArray) = """{"size":${bytes.size},"sha256":"${fixtureDigest(bytes)}"}"""
        private fun response(req: Request, code: Int, body: String, mime: String = "application/json", disposition: String? = null) =
            Response.Builder().request(req).code(code).protocol(Protocol.HTTP_1_1).message("Synthetic fixture")
                .header("Content-Type", mime).apply { disposition?.let { header("Content-Disposition", it) } }
                .body(body.toResponseBody(mime.toMediaType())).build()

        val finalReply = """Final answer

            |<box><title>Pick a file</title><button onClick={()=>GenUI.issueNewTurn("Use A")}>File A</button></box>
            |
            |### Sources
            |- [File](https://example.com/file)
        """.trimMargin().trimEnd()

        fun writeArchive(path: File, owner: Long, conversation: String) {
            val manifest = buildJsonObject {
                put("ownerId", owner.toString())
                put("version", 1)
                put("conversations", buildJsonArray {
                    add(buildJsonObject {
                        put("id", conversation)
                        put("title", "Fixture import")
                        put("createdAt", 1000)
                        put("updatedAt", 2000)
                        put("messages", KuanJson.parseToJsonElement("""[
                            {"id":"m1","role":"user","content":"Retain the code","createdAt":1000,
                              "attachments":[{"assetId":"a1","name":"source.py","type":"text/x-python"}]},
                            {"id":"m2","role":"assistant","content":${JsonPrimitive(finalReply)},"createdAt":2000}
                        ]"""))
                    })
                })
                put("assets", KuanJson.parseToJsonElement(
                    """[{"assetId":"a1","path":"assets/a1","name":"source.py","type":"text/x-python","size":${original.size}}]""",
                ))
            }
            ZipOutputStream(path.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifest.toString().encodeToByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("assets/a1"))
                zip.write(original)
                zip.closeEntry()
            }
        }
    }
}

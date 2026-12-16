package com.monimo.api.threaddump

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.monimo.api.auth.User
import com.monimo.api.auth.UserRepository
import com.monimo.api.auth.UserRole
import com.monimo.api.common.security.InternalTokenProperties
import com.monimo.api.config.Application
import com.monimo.api.config.ApplicationRepository
import com.monimo.api.support.TestInfraConfig
import com.sun.net.httpserver.HttpServer
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.web.client.ResponseErrorHandler
import org.springframework.web.client.RestTemplate
import java.net.InetSocketAddress
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import javax.sql.DataSource

// 가짜 Collector 한 대. POST /internal/thread-dump 에 정해 둔 상태 코드 · 본문으로 답하고, 받은 요청을 기록한다
class FakeCollector : AutoCloseable {
    data class Received(val token: String?, val body: String)

    val received = ConcurrentLinkedQueue<Received>()
    @Volatile var status = 503
    @Volatile var body = """{"code":"AGENT_NOT_REACHABLE","message":"이 Collector 에 연결된 에이전트가 아닙니다."}"""
    // 답하기 전에 기다린다. 덤프가 도는 동안을 흉내 낸다
    @Volatile var delayMs = 0L

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/internal/thread-dump") { ex ->
            received.add(Received(ex.requestHeaders.getFirst("X-Internal-Token"), ex.requestBody.readAllBytes().toString(Charsets.UTF_8)))
            if (delayMs > 0) Thread.sleep(delayMs)
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        start()
    }

    val baseUrl get() = "http://127.0.0.1:${server.address.port}"
    override fun close() = server.stop(0)
}

class FakeCollectors : AutoCloseable {
    val a = FakeCollector()
    val b = FakeCollector()
    fun reset() {
        listOf(a, b).forEach { it.received.clear(); it.status = 503; it.delayMs = 0 }
    }
    val receivedCount get() = a.received.size + b.received.size
    override fun close() { a.close(); b.close() }
}

@TestConfiguration(proxyBeanMethods = false)
class ThreadDumpTestConfig {
    @Bean(destroyMethod = "close") fun fakeCollectors() = FakeCollectors()

    // 실제 HTTP 클라이언트를 쓰되 주소만 가짜 Collector 2대로 돌린다
    @Bean @Primary
    fun testCollectorClient(fakes: FakeCollectors, props: CollectorClientProperties, token: InternalTokenProperties): CollectorClient =
        HttpCollectorClient(props.copy(urls = listOf(fakes.a.baseUrl, fakes.b.baseUrl)), token.internalToken)
}

// 스레드 덤프 3개 문 + 자동 덤프 내부 문을 실제 HTTP 로 돈다. Collector 는 가짜 2대, PG · ClickHouse 는 Testcontainers. 서비스 이름 접두 td-
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // 같은 파드에 여러 번 뜨는 시험이 많아 수동 덤프 쿨다운을 끈다. 쿨다운은 ThreadDumpCooldownApiTest 에서
    properties = ["monimo.internal-token=test-internal-token", "monimo.thread-dump.manual-cooldown=0s"],
)
@Import(TestInfraConfig::class, ThreadDumpTestConfig::class)
class ThreadDumpApiTest(
    rest: TestRestTemplate,
    objectMapper: ObjectMapper,
    users: UserRepository,
    applications: ApplicationRepository,
    passwordEncoder: PasswordEncoder,
    dataSource: DataSource,
    fakes: FakeCollectors,
    tokenProps: InternalTokenProperties,
    dumps: ThreadDumpRepository,
) : BehaviorSpec({

    val jdbc = JdbcTemplate(dataSource)
    val now = Instant.parse("2026-10-08T09:00:00Z")
    users.save(User(UUID.randomUUID(), "td-admin@app.io", passwordEncoder.encode("pw"), "덤프관리자", UserRole.ADMIN, now, now))
    users.save(User(UUID.randomUUID(), "td-viewer@app.io", passwordEncoder.encode("pw"), "보는사람", UserRole.VIEWER, now, now))

    val order = applications.save(Application(UUID.randomUUID(), "td-order", null, null, now, now))

    fun pod(agentKey: String): UUID {
        val uuid = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO agents (agent_uuid, application_id, agent_key, hostname, status) VALUES (?, ?, ?, ?, 'UP')",
            uuid, order.id, agentKey, agentKey,
        )
        return uuid
    }

    val podUuid = pod("td-order-pod-1")
    // 목록 시험은 덤프가 정해진 수만큼만 있는 파드로 한다
    val listPodUuid = pod("td-order-pod-list")
    // 자동 덤프용 파드. 15번 시험이 pod-1 에 덤프를 남기므로 따로 둔다
    val autoPodUuid = pod("td-order-pod-2")

    fun json(response: ResponseEntity<String>): JsonNode = objectMapper.readTree(response.body)

    // TestRestTemplate 은 Apache HttpClient 5 를 써서 503 에 한 번 자동 재시도한다. 팬아웃 횟수를 세야 하므로 재시도 없는 클라이언트로 부른다
    val plain = RestTemplate(SimpleClientHttpRequestFactory()).apply {
        errorHandler = object : ResponseErrorHandler {
            override fun hasError(response: org.springframework.http.client.ClientHttpResponse) = false
        }
    }

    fun call(method: HttpMethod, path: String, bearer: String, body: Any? = null): ResponseEntity<String> {
        val headers = HttpHeaders().apply {
            contentType = MediaType.APPLICATION_JSON
            setBearerAuth(bearer)
        }
        return plain.exchange(rest.rootUri + path, method, HttpEntity(body?.let(objectMapper::writeValueAsString), headers), String::class.java)
    }

    fun login(email: String): String {
        val headers = HttpHeaders().apply { contentType = MediaType.APPLICATION_JSON }
        val body = objectMapper.writeValueAsString(mapOf("email" to email, "password" to "pw"))
        return json(rest.exchange("/api/v1/auth/login", HttpMethod.POST, HttpEntity(body, headers), String::class.java))["data"]["access_token"].asText()
    }

    val admin = login("td-admin@app.io")
    val viewer = login("td-viewer@app.io")

    fun dumpText(n: Int) = "\"main\" #1 prio=5 cpu=${n}.00ms runnable\n   java.lang.Thread.State: RUNNABLE\n"

    // 묶음 Extension 이 보내는 결과. 장마다 thread_count 를 다르게 둬 순서를 확인한다
    fun extensionBatch(vararg threadCounts: Int): String {
        val items = threadCounts.mapIndexed { i, n ->
            mapOf("seq" to i + 1, "taken_at" to Instant.now().plusSeconds(i * 3L).toString(), "elapsed_ms" to 66, "thread_count" to n, "dump" to dumpText(n))
        }
        return objectMapper.writeValueAsString(mapOf("service" to "td-order", "instance" to "td-order-pod-1", "format" to "jstack", "dumps" to items))
    }

    // 묶음 이전 Extension 의 결과 모양 (shop #34 ⓓ)
    fun extensionSingle(threadCount: Int) = objectMapper.writeValueAsString(
        mapOf("service" to "td-order", "instance" to "td-order-pod-1", "taken_at" to Instant.now().toString(), "elapsed_ms" to 66,
            "thread_count" to threadCount, "format" to "jstack", "dump" to dumpText(threadCount)),
    )

    fun savedBatches(agentKey: String) = dumps.findBatchPage(null, agentKey, null, null, 500).size

    fun request(token: String, uuid: UUID = podUuid, body: Map<String, Any?> = emptyMap()) =
        call(HttpMethod.POST, "/api/v1/agents/$uuid/thread-dumps", token, body)

    val alertEventUuid = UUID.randomUUID()

    fun autoRequest(uuid: UUID = autoPodUuid, token: String? = "test-internal-token", requestedBy: String? = null, alertKind: String = "CPU"): ResponseEntity<String> {
        val headers = HttpHeaders().apply {
            contentType = MediaType.APPLICATION_JSON
            token?.let { set("X-Internal-Token", it) }
        }
        val body = mapOf("agent_uuid" to uuid.toString(), "requested_by" to requestedBy, "alert_event_uuid" to alertEventUuid.toString(), "alert_kind" to alertKind)
        return plain.exchange(rest.rootUri + "/api/v1/internal/thread-dumps", HttpMethod.POST, HttpEntity(objectMapper.writeValueAsString(body), headers), String::class.java)
    }

    fun singleRow(agentKey: String, requestedBy: String, requestedAt: Instant): ThreadDumpRow {
        val uuid = UUID.randomUUID()
        val ms = requestedAt.toEpochMilli()
        return ThreadDumpRow(uuid, uuid, 1, agentKey, "td-order", requestedBy, ms, ms, 1, 0, 1, "old")
    }

    lateinit var firstBatch: JsonNode

    Given("덤프 요청 (15번)") {
        When("Collector 한 대만 에이전트를 쥐고 있으면") {
            fakes.reset()
            fakes.b.status = 200
            fakes.b.body = extensionBatch(42, 43, 44)
            val response = request(admin)
            val data = json(response)["data"]

            Then("200 이고 세 장이 한 묶음으로 저장돼 돌아온다. 사람이 뜬 덤프라 경보는 없다") {
                response.statusCode.value() shouldBe 200
                data["alert_event_uuid"].isNull shouldBe true
                data["agent_uuid"].asText() shouldBe podUuid.toString()
                data["requested_by"].asText() shouldBe "td-admin@app.io"
                data["requested_count"].asInt() shouldBe 3
                data["interval_ms"].asLong() shouldBe 3000
                data["dump_count"].asInt() shouldBe 3
                data["dumps"].map { it["seq"].asInt() } shouldContainExactly listOf(1, 2, 3)
                data["dumps"].map { it["thread_count"].asInt() } shouldContainExactly listOf(42, 43, 44)
                firstBatch = data
            }

            Then("맨 위 dump_uuid · thread_count · dump 는 첫 장 값이다 (묶음 이전 화면용)") {
                data["dump_uuid"].asText() shouldBe data["dumps"][0]["dump_uuid"].asText()
                data["thread_count"].asInt() shouldBe 42
                data["dump"].asText().startsWith("\"main\" #1") shouldBe true
            }

            Then("두 대 모두에게 내부 토큰과 기본 묶음(3장 · 3초 · 회신 여유 24초)을 보냈다") {
                fakes.receivedCount shouldBe 2
                val sent = fakes.b.received.first()
                sent.token shouldBe tokenProps.internalToken
                val body = objectMapper.readTree(sent.body)
                body["service"].asText() shouldBe "td-order"
                body["instance"].asText() shouldBe "td-order-pod-1"
                body["count"].asInt() shouldBe 3
                body["interval_ms"].asLong() shouldBe 3000
                body["timeout_ms"].asLong() shouldBe 24000
            }
        }

        When("모든 Collector 가 503 이면") {
            fakes.reset()
            val response = request(admin)

            Then("한 번 더 팬아웃한 뒤 503 AGENT_NOT_REACHABLE") {
                response.statusCode.value() shouldBe 503
                json(response)["error"]["code"].asText() shouldBe "AGENT_NOT_REACHABLE"
                fakes.receivedCount shouldBe 4
            }
        }

        When("Collector 가 503 이 아닌 오류로 답하면") {
            fakes.reset()
            fakes.a.status = 500
            fakes.b.status = 500
            val response = request(admin)

            Then("다시 묻지 않고 503 AGENT_NOT_REACHABLE") {
                response.statusCode.value() shouldBe 503
                fakes.receivedCount shouldBe 2
            }
        }

        When("에이전트를 쥔 Collector 가 504 를 주면") {
            fakes.reset()
            fakes.a.status = 504
            fakes.a.body = """{"code":"THREAD_DUMP_TIMEOUT","message":"늦음"}"""
            val response = request(admin)

            Then("재시도 없이 503 THREAD_DUMP_TIMEOUT") {
                response.statusCode.value() shouldBe 503
                json(response)["error"]["code"].asText() shouldBe "THREAD_DUMP_TIMEOUT"
                fakes.receivedCount shouldBe 2
            }
        }

        When("묶음 이전 Extension 이 한 장만 돌려주면") {
            fakes.reset()
            fakes.a.status = 200
            fakes.a.body = extensionSingle(7)
            val data = json(request(admin))["data"]

            Then("1장 묶음으로 저장한다") {
                data["requested_count"].asInt() shouldBe 1
                data["dump_count"].asInt() shouldBe 1
                data["thread_count"].asInt() shouldBe 7
            }
        }

        When("세 장을 요청했는데 두 장만 오면") {
            fakes.reset()
            fakes.a.status = 200
            fakes.a.body = extensionBatch(5, 6)
            val data = json(request(admin))["data"]

            Then("뜬 두 장을 저장하고 요청한 장 수는 3 으로 남는다") {
                data["requested_count"].asInt() shouldBe 3
                data["dump_count"].asInt() shouldBe 2
            }
        }

        When("200 인데 결과에 쓸 수 있는 장이 없으면") {
            fakes.reset()
            fakes.a.status = 200
            fakes.a.body = """{"service":"td-order","instance":"td-order-pod-1","dumps":[{"seq":1}]}"""
            val before = savedBatches("td-order-pod-1")
            val response = request(admin)

            Then("502 THREAD_DUMP_INVALID 이고 저장하지 않는다") {
                response.statusCode.value() shouldBe 502
                json(response)["error"]["code"].asText() shouldBe "THREAD_DUMP_INVALID"
                savedBatches("td-order-pod-1") shouldBe before
            }
        }

        When("묶음 길이가 6초를 넘게 부르면") {
            fakes.reset()
            val response = request(admin, body = mapOf("count" to 3, "interval_ms" to 4000))

            Then("400 이고 Collector 를 부르지 않는다") {
                response.statusCode.value() shouldBe 400
                json(response)["error"]["code"].asText() shouldBe "INVALID_REQUEST"
                fakes.receivedCount shouldBe 0
            }
        }

        When("같은 파드의 묶음이 도는 중에 또 부르면") {
            fakes.reset()
            fakes.a.status = 200
            fakes.a.body = extensionBatch(1, 2, 3)
            fakes.a.delayMs = 1_500
            val first = CompletableFuture.supplyAsync { request(admin) }
            while (fakes.a.received.isEmpty()) Thread.sleep(20)
            val second = request(admin)

            Then("뒤의 요청은 409 THREAD_DUMP_IN_PROGRESS 이고 앞의 묶음은 끝난다") {
                second.statusCode.value() shouldBe 409
                json(second)["error"]["code"].asText() shouldBe "THREAD_DUMP_IN_PROGRESS"
                first.join().statusCode.value() shouldBe 200
            }
        }

        When("없는 파드로 부르면") {
            fakes.reset()
            val response = request(admin, uuid = UUID.randomUUID())

            Then("404 이고 Collector 를 부르지 않는다") {
                response.statusCode.value() shouldBe 404
                fakes.receivedCount shouldBe 0
            }
        }

        When("VIEWER 가 부르면") {
            val response = request(viewer)

            Then("403 FORBIDDEN") {
                response.statusCode.value() shouldBe 403
                json(response)["error"]["code"].asText() shouldBe "FORBIDDEN"
            }
        }
    }

    Given("덤프 목록 (16번)") {
        fakes.reset()
        fakes.a.status = 200
        fakes.a.body = extensionBatch(10, 11, 12)
        val older = json(request(admin, uuid = listPodUuid))["data"]["batch_uuid"].asText()
        fakes.a.body = extensionBatch(20, 21, 22)
        val newer = json(request(admin, uuid = listPodUuid))["data"]["batch_uuid"].asText()

        When("agent_key 로 거르면") {
            val data = json(call(HttpMethod.GET, "/api/v1/thread-dumps?agent_key=td-order-pod-list&limit=500", viewer))["data"]

            Then("최근순 묶음 두 줄이고 본문은 없다") {
                data.map { it["batch_uuid"].asText() } shouldContainExactly listOf(newer, older)
                data.first().has("dump") shouldBe false
                data.first()["dump_count"].asInt() shouldBe 3
                data.first()["thread_count"].asInt() shouldBe 20
            }
        }

        When("limit 1 로 두 쪽을 읽으면") {
            val first = json(call(HttpMethod.GET, "/api/v1/thread-dumps?agent_key=td-order-pod-list&limit=1", viewer))
            val cursor = first["page"]["next_cursor"].asText()
            val next = json(call(HttpMethod.GET, "/api/v1/thread-dumps?agent_key=td-order-pod-list&limit=1&cursor=$cursor", viewer))

            Then("겹치지 않고 이어진다") {
                first["data"].map { it["batch_uuid"].asText() } shouldContainExactly listOf(newer)
                next["data"].map { it["batch_uuid"].asText() } shouldContainExactly listOf(older)
                next["page"]["next_cursor"].isNull shouldBe true
            }
        }

        When("from 만 보내면") {
            val response = call(HttpMethod.GET, "/api/v1/thread-dumps?from=2026-10-08T00:00:00Z", viewer)

            Then("400 INVALID_REQUEST") {
                response.statusCode.value() shouldBe 400
                json(response)["error"]["code"].asText() shouldBe "INVALID_REQUEST"
            }
        }
    }

    Given("자동 덤프 내부 문 (#164)") {
        When("내부 토큰으로 처음 부르면") {
            fakes.reset()
            fakes.a.status = 200
            fakes.a.body = extensionBatch(11, 12, 13)
            val response = autoRequest()
            val data = json(response)["data"]

            Then("기본 묶음을 떠서 저장하고 requested_by 는 detector, 덤프를 부른 경보 사건 · 지표가 남는다") {
                response.statusCode.value() shouldBe 200
                data["skipped"].asBoolean() shouldBe false
                data["agent_key"].asText() shouldBe "td-order-pod-2"
                data["dump_count"].asInt() shouldBe 3
                data["thread_count"].asInt() shouldBe 11
                val saved = json(call(HttpMethod.GET, "/api/v1/thread-dumps/${data["batch_uuid"].asText()}", viewer))["data"]
                saved["requested_by"].asText() shouldBe "detector"
                saved["alert_event_uuid"].asText() shouldBe alertEventUuid.toString()
                saved["alert_kind"].asText() shouldBe "CPU"
                val listed = json(call(HttpMethod.GET, "/api/v1/thread-dumps?agent_key=td-order-pod-2&limit=1", viewer))["data"][0]
                listed["alert_kind"].asText() shouldBe "CPU"
            }
        }

        When("쿨다운 안에 같은 파드로 다시 부르면") {
            fakes.reset()
            val response = autoRequest()
            val data = json(response)["data"]

            Then("200 skipped 이고 Collector 를 부르지 않는다") {
                response.statusCode.value() shouldBe 200
                data["skipped"].asBoolean() shouldBe true
                data["batch_uuid"].isNull shouldBe true
                data["last_dump_at"].isNull shouldBe false
                fakes.receivedCount shouldBe 0
            }
        }

        When("직전 덤프가 쿨다운보다 오래된 파드로 부르면") {
            // 6분 전 자동 덤프를 직접 넣어 둔다 — 쿨다운(5분)이 지난 상태
            val oldPodUuid = pod("td-order-pod-3")
            dumps.insert(listOf(singleRow("td-order-pod-3", "detector", Instant.now().minusSeconds(360))))
            fakes.reset()
            fakes.b.status = 200
            fakes.b.body = extensionBatch(5, 5, 5)
            val data = json(autoRequest(uuid = oldPodUuid))["data"]

            Then("다시 뜬다") {
                data["skipped"].asBoolean() shouldBe false
                fakes.receivedCount shouldBe 2
            }
        }

        When("HEAP 경보로 부르면") {
            val heapPodUuid = pod("td-order-pod-heap")
            fakes.reset()
            fakes.a.status = 200
            fakes.a.body = extensionBatch(9)
            val data = json(autoRequest(uuid = heapPodUuid, alertKind = "HEAP"))["data"]

            Then("한 장만 떠 달라고 보내고 한 장 묶음으로 저장한다") {
                objectMapper.readTree(fakes.a.received.first().body)["count"].asInt() shouldBe 1
                data["skipped"].asBoolean() shouldBe false
                data["dump_count"].asInt() shouldBe 1
                val saved = json(call(HttpMethod.GET, "/api/v1/thread-dumps/${data["batch_uuid"].asText()}", viewer))["data"]
                saved["requested_count"].asInt() shouldBe 1
                saved["alert_kind"].asText() shouldBe "HEAP"
            }
        }

        When("1분 전에 사람이 뜬 덤프만 있는 파드로 부르면") {
            val manualPodUuid = pod("td-order-pod-4")
            dumps.insert(listOf(singleRow("td-order-pod-4", "td-admin@app.io", Instant.now().minusSeconds(60))))
            fakes.reset()
            fakes.a.status = 200
            fakes.a.body = extensionBatch(8, 8, 8)
            val data = json(autoRequest(uuid = manualPodUuid))["data"]

            Then("쿨다운에 세지 않고 새로 뜬다") {
                data["skipped"].asBoolean() shouldBe false
                data["thread_count"].asInt() shouldBe 8
            }
        }

        When("토큰 없이 부르면") {
            val response = autoRequest(token = null)

            Then("401 UNAUTHENTICATED") {
                response.statusCode.value() shouldBe 401
            }
        }

        When("없는 파드로 부르면") {
            val response = autoRequest(uuid = UUID.randomUUID())

            Then("404 NOT_FOUND") {
                response.statusCode.value() shouldBe 404
            }
        }
    }

    Given("덤프 상세 (17번)") {
        When("묶음 uuid 로 부르면") {
            val data = json(call(HttpMethod.GET, "/api/v1/thread-dumps/${firstBatch["batch_uuid"].asText()}", viewer))["data"]

            Then("장 전부가 seq 순으로 본문까지 나온다") {
                data["agent_uuid"].asText() shouldBe podUuid.toString()
                data["dumps"].map { it["thread_count"].asInt() } shouldContainExactly listOf(42, 43, 44)
                data["dumps"][2]["dump"].asText().contains("RUNNABLE") shouldBe true
            }
        }

        When("첫 장의 dump_uuid 로 부르면 (묶음 이전 화면)") {
            val data = json(call(HttpMethod.GET, "/api/v1/thread-dumps/${firstBatch["dump_uuid"].asText()}", viewer))["data"]

            Then("그 장의 묶음이 나온다") {
                data["batch_uuid"].asText() shouldBe firstBatch["batch_uuid"].asText()
                data["dump_count"].asInt() shouldBe 3
            }
        }

        When("없는 uuid 로 부르면") {
            val response = call(HttpMethod.GET, "/api/v1/thread-dumps/${UUID.randomUUID()}", viewer)

            Then("404 NOT_FOUND") {
                response.statusCode.value() shouldBe 404
                json(response)["error"]["code"].asText() shouldBe "NOT_FOUND"
            }
        }
    }
})

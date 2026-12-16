package com.monimo.api.threaddump

import com.fasterxml.jackson.databind.ObjectMapper
import com.monimo.api.auth.User
import com.monimo.api.auth.UserRepository
import com.monimo.api.auth.UserRole
import com.monimo.api.config.Application
import com.monimo.api.config.ApplicationRepository
import com.monimo.api.support.TestInfraConfig
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.context.annotation.Import
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.web.client.ResponseErrorHandler
import org.springframework.web.client.RestTemplate
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

// 수동 덤프 쿨다운(기본 60초)을 실제 HTTP 로 돈다. Collector 는 가짜 2대. 서비스 이름 접두 tc-
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["monimo.internal-token=test-internal-token"],
)
@Import(TestInfraConfig::class, ThreadDumpTestConfig::class)
class ThreadDumpCooldownApiTest(
    rest: TestRestTemplate,
    objectMapper: ObjectMapper,
    users: UserRepository,
    applications: ApplicationRepository,
    passwordEncoder: PasswordEncoder,
    dataSource: DataSource,
    fakes: FakeCollectors,
    dumps: ThreadDumpRepository,
) : BehaviorSpec({

    val jdbc = JdbcTemplate(dataSource)
    val now = Instant.parse("2026-12-17T00:00:00Z")
    users.save(User(UUID.randomUUID(), "tc-admin@app.io", passwordEncoder.encode("pw"), "쿨다운관리자", UserRole.ADMIN, now, now))
    val order = applications.save(Application(UUID.randomUUID(), "tc-order", null, null, now, now))

    fun pod(agentKey: String): UUID {
        val uuid = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO agents (agent_uuid, application_id, agent_key, hostname, status) VALUES (?, ?, ?, ?, 'UP')",
            uuid, order.id, agentKey, agentKey,
        )
        return uuid
    }

    // 그 파드에 ago 초 전에 뜬 덤프 한 줄을 넣는다
    fun dumpedAgo(agentKey: String, requestedBy: String, ago: Long) {
        val uuid = UUID.randomUUID()
        val ms = Instant.now().minusSeconds(ago).toEpochMilli()
        dumps.insert(listOf(ThreadDumpRow(uuid, uuid, 1, agentKey, "tc-order", requestedBy, ms, ms, 1, 0, 1, "old")))
    }

    val plain = RestTemplate(SimpleClientHttpRequestFactory()).apply {
        errorHandler = object : ResponseErrorHandler {
            override fun hasError(response: org.springframework.http.client.ClientHttpResponse) = false
        }
    }
    fun json(body: String?) = objectMapper.readTree(body)
    val token = run {
        val headers = HttpHeaders().apply { contentType = MediaType.APPLICATION_JSON }
        val body = objectMapper.writeValueAsString(mapOf("email" to "tc-admin@app.io", "password" to "pw"))
        json(plain.exchange(rest.rootUri + "/api/v1/auth/login", HttpMethod.POST, HttpEntity(body, headers), String::class.java).body)["data"]["access_token"].asText()
    }
    fun request(uuid: UUID) = plain.exchange(
        rest.rootUri + "/api/v1/agents/$uuid/thread-dumps", HttpMethod.POST,
        HttpEntity("{}", HttpHeaders().apply { contentType = MediaType.APPLICATION_JSON; setBearerAuth(token) }), String::class.java,
    )
    fun extensionBatch(n: Int) = objectMapper.writeValueAsString(mapOf("service" to "tc-order", "instance" to "x", "format" to "jstack",
        "dumps" to listOf(mapOf("seq" to 1, "taken_at" to Instant.now().toString(), "elapsed_ms" to 5, "thread_count" to n, "dump" to "\"main\" #1\n"))))

    Given("수동 덤프 쿨다운 (60초)") {
        When("30초 전에 자동 덤프가 뜬 파드로 부르면") {
            val uuid = pod("tc-order-pod-1")
            dumpedAgo("tc-order-pod-1", "detector", 30)
            fakes.reset()
            val response = request(uuid)

            Then("429 이고 몇 초 뒤에 다시인지 알려 주며 Collector 를 부르지 않는다") {
                response.statusCode.value() shouldBe 429
                val error = json(response.body)["error"]
                error["code"].asText() shouldBe "TOO_MANY_REQUESTS"
                error["message"].asText() shouldContain "초 뒤에 다시"
                fakes.receivedCount shouldBe 0
            }
        }

        When("직전 덤프가 60초보다 오래된 파드로 부르면") {
            val uuid = pod("tc-order-pod-2")
            dumpedAgo("tc-order-pod-2", "tc-admin@app.io", 70)
            fakes.reset()
            fakes.a.status = 200
            fakes.a.body = extensionBatch(9)
            val response = request(uuid)

            Then("200 으로 뜬다") {
                response.statusCode.value() shouldBe 200
            }
        }
    }
})

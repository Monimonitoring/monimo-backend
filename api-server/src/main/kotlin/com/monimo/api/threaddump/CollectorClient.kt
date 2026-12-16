package com.monimo.api.threaddump

import com.monimo.api.common.security.InternalTokenProperties
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

// Collector 호출 설정 (application.yml monimo.collector). urls 는 팬아웃 대상 전부 — 1a 는 compose 이름 하나, K8s 는 헤드리스 Service 의 파드 주소들
@ConfigurationProperties("monimo.collector")
data class CollectorClientProperties(
    val urls: List<String> = listOf("http://localhost:8081"),
    val connectTimeout: Duration = Duration.ofSeconds(2),
    // Collector 가 묶음 길이 + timeout_ms 를 스스로 지키고 늦으면 504 를 주므로, 여기는 그보다 조금만 길면 된다
    val responseMargin: Duration = Duration.ofSeconds(2),
)

// 묶음 한 번의 모양. timeout 은 마지막 장 뒤 결과가 오기까지의 여유
data class DumpPlan(val count: Int, val interval: Duration, val timeout: Duration) {
    // Collector 가 결과를 기다리는 시간 = 묶음 길이 + 여유
    val wait: Duration get() = interval.multipliedBy((count - 1).toLong()).plus(timeout)
}

// Collector 한 대의 답. 팬아웃은 Collector 수만큼 이 값을 받는다
sealed interface DumpOutcome {
    // 200. 본문은 Extension 결과 JSON 그대로 (service · instance · format · dumps[] , 묶음 이전 Extension 은 taken_at · thread_count · dump 가 맨 위)
    data class Dumped(val body: String) : DumpOutcome
    // 503 AGENT_NOT_REACHABLE : 이 Collector 는 그 에이전트의 폴링을 쥐고 있지 않다
    data object NotReachable : DumpOutcome
    // 504 THREAD_DUMP_TIMEOUT : 에이전트를 쥐고는 있는데 시간 안에 덤프가 안 왔다
    data object Timeout : DumpOutcome
    // 연결 실패 · 그 밖의 응답. Collector 가 죽었거나 주소가 틀렸다
    data class Failed(val reason: String) : DumpOutcome
}

fun interface CollectorClient {
    fun threadDump(service: String, instance: String, plan: DumpPlan): List<DumpOutcome>
}

// Collector 내부 문 POST /internal/thread-dump 를 전부에 동시에 보낸다 (#122 계약). 판단은 하지 않고 답만 모아 준다
class HttpCollectorClient(
    private val props: CollectorClientProperties,
    private val internalToken: String,
) : CollectorClient {

    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(props.connectTimeout)
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    // 순차로 보내면 Collector N대 × timeout 이 된다. Java 17 이라 가상 스레드는 못 쓴다
    private val executor = Executors.newCachedThreadPool { r -> Thread(r, "collector-fanout").apply { isDaemon = true } }

    override fun threadDump(service: String, instance: String, plan: DumpPlan): List<DumpOutcome> {
        val body = """{"service":${quote(service)},"instance":${quote(instance)},"timeout_ms":${plan.timeout.toMillis()},""" +
            """"count":${plan.count},"interval_ms":${plan.interval.toMillis()}}"""
        val futures = props.urls.map { url -> CompletableFuture.supplyAsync({ send(url, body, plan.wait) }, executor) }
        return futures.map { it.join() }
    }

    private fun send(url: String, body: String, wait: Duration): DumpOutcome {
        val request = HttpRequest.newBuilder(URI.create("${url.trimEnd('/')}$PATH"))
            .timeout(wait.plus(props.responseMargin))
            .header("Content-Type", "application/json")
            .header("X-Internal-Token", internalToken)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val started = System.nanoTime()
        val outcome = try {
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            when (response.statusCode()) {
                200 -> DumpOutcome.Dumped(response.body())
                503 -> DumpOutcome.NotReachable
                504 -> DumpOutcome.Timeout
                else -> DumpOutcome.Failed("$url: HTTP ${response.statusCode()}")
            }
        } catch (e: Exception) {
            DumpOutcome.Failed("$url: ${e.javaClass.simpleName}")
        }
        // Collector 는 시간 초과(504)를 wait 에 맞춰 답하므로 그 줄의 ms − wait_ms 가 답을 들고 오는 길이다. 응답 여유(2초)가 모자란지 이것으로 본다
        log.info("Collector 덤프 답 url={} 결과={} ms={} wait_ms={}", url, outcome.javaClass.simpleName, (System.nanoTime() - started) / 1_000_000, wait.toMillis())
        return outcome
    }

    private fun quote(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private companion object {
        val log = LoggerFactory.getLogger(HttpCollectorClient::class.java)
        const val PATH = "/internal/thread-dump"
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CollectorClientProperties::class, ThreadDumpProperties::class)
class CollectorClientConfig {
    @Bean
    fun collectorClient(props: CollectorClientProperties, token: InternalTokenProperties): CollectorClient =
        HttpCollectorClient(props, token.internalToken)
}

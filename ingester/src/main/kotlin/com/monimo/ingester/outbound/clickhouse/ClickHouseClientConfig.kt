package com.monimo.ingester.outbound.clickhouse

import com.clickhouse.client.api.Client
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Duration
import java.time.temporal.ChronoUnit

@ConfigurationProperties("monimo.clickhouse")
data class ClickHouseProperties(
    val endpoint: String,
    val database: String,
    val username: String,
    val password: String,
    // 응답을 기다리는 상한 (#291). client-v2 기본값은 0 = 끝없이 기다림이다.
    // ClickHouse 가 연결은 받고 답을 안 하면 그 insert 에서 스레드가 영영 멈추고, 그 토픽의 랙이 계속 는다.
    // 넘으면 SocketTimeoutException 이 나고 FailureClassifier 가 일시 장애로 본다 : 같은 이름표로 다시 넣으므로 중복이 안 생긴다.
    // 30초인 이유 : 묶음 insert 는 평소 100ms 안쪽이다. 병합이 밀려 ClickHouse 가 일부러 늦추는 경우(parts_to_delay_insert, 최대 1초)를
    // 넉넉히 넘기고, 랙 판정 기준(60초, ADR #77)보다 짧다
    val socketTimeout: Duration = Duration.ofSeconds(30),
    // 연결을 맺는 상한. 기본값(30초)을 그대로 적어 둔다
    val connectTimeout: Duration = Duration.ofSeconds(30),
)

// 적재용 ClickHouse 클라이언트 (client-v2). 대량 insert는 이걸로 한다.
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ClickHouseProperties::class)
class ClickHouseClientConfig {

    @Bean(destroyMethod = "close")
    fun clickHouseClient(properties: ClickHouseProperties): Client =
        Client.Builder()
            .addEndpoint(properties.endpoint)
            .setUsername(properties.username)
            .setPassword(properties.password)
            .setDefaultDatabase(properties.database)
            .setSocketTimeout(properties.socketTimeout.toMillis(), ChronoUnit.MILLIS)
            .setConnectTimeout(properties.connectTimeout.toMillis(), ChronoUnit.MILLIS)
            .build()
}

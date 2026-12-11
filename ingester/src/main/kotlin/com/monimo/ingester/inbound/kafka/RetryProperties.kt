package com.monimo.ingester.inbound.kafka // 들어오는 문(inbound) : Kafka 쪽

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

// 적재 실패 때 다시 넣는 간격. application.yml 의 monimo.ingester.retry.* 를 읽는다 (ADR #51 · #78).
//
// 묶음이 못 들어가면(ClickHouse 가 죽음 · 느림 · 모르는 실패) 2초 → 4초 → ... → 30초마다 **들어갈 때까지** 다시 넣는다.
// 총 시간의 한도는 없다 (#300, ADR #78). 전에는 일시 장애 10분 · 모르는 실패 1분을 버틴 뒤 raw.dlq 로 보냈다.
// 독성(protobuf 못 풂 · 데이터가 틀린 코드)은 기다리지 않고 바로 raw.dlq 로 간다
//
// 환경변수로 덮어쓴다: MONIMO_INGESTER_RETRY_MAX_INTERVAL=1m 같은 식 (스프링 Duration 표기)
@ConfigurationProperties("monimo.ingester.retry")
data class RetryProperties(
    val initialInterval: Duration = Duration.ofSeconds(2), // 첫 대기
    val multiplier: Double = 2.0, // 다음 대기 = 이전 대기 × 이 값
    val maxInterval: Duration = Duration.ofSeconds(30), // 한 번 대기의 상한. 이 뒤로는 30초마다
    val dlqTopic: String = "raw.dlq", // 나쁜 레코드를 보내는 곳. compose.yaml 이 만든다 (파티션 1 · 30일)
)

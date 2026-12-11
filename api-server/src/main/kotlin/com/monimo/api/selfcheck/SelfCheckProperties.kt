package com.monimo.api.selfcheck

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

// 자기 점검 설정 (application.yml monimo.self-check). 게이지는 관리 포트(업무 포트 + 10000, ADR #61)에 있다
@ConfigurationProperties("monimo.self-check")
data class SelfCheckProperties(
    val detectorManagementUrl: String = "http://localhost:18083",
    val collectorManagementUrl: String = "http://localhost:18081",
    val notifierManagementUrl: String = "http://localhost:18084",
    val ingesterManagementUrl: String = "http://localhost:18082",
    // PG 두드림이 이보다 오래 걸리면 실패로 친다. Watchdog 의 호출 기한(10초) 안에 답이 가야 해서 그 절반
    val postgresTimeout: Duration = Duration.ofSeconds(5),
    // 낡음 게이지가 이보다 크면 멈춘 것으로 친다. Detector 는 1분 주기 3번, Collector 는 30초 주기 6번
    val detectorMaxAge: Duration = Duration.ofSeconds(180),
    val collectorMaxAge: Duration = Duration.ofSeconds(180),
    // Notifier 는 큐를 몇 초마다 읽으므로 180초면 멈춘 것. 이 게이지는 "큐 읽기 성공" 이지 발송 성공이 아니다 (#267)
    val notifierMaxAge: Duration = Duration.ofSeconds(180),
    // 발송 큐(notification_outbox)에 PENDING · IN_FLIGHT 로 이보다 오래 남은 줄이 있으면 Slack 으로 안 나가는 것 (#267).
    // 정상이면 몇 초 안에 SENT 가 되고, 웹훅이 틀리거나 서킷이 열리면 재시도하며 여기 남는다
    val outboxMaxPending: Duration = Duration.ofSeconds(180),
    // 최근 이 시간 안에 FAILED 가 된 줄 수를 같이 돌려준다 (재시도를 다 쓴 것). FAILED 는 그 상태로 영원히 남는 끝난 사건이라
    // 창을 길게 두면 Watchdog 이 매 주기(60초) 같은 줄을 창이 닫힐 때까지 보낸다. 두 주기 반이면 한 주기를 놓쳐도 잡고 두세 번에 그친다
    val outboxFailedWindow: Duration = Duration.ofSeconds(150),
    // 컨슈머 랙 (ADR #75). 가장 오래 밀린 레코드가 Kafka 에 들어온 뒤 이보다 오래 처리되지 않았으면 적재가 밀린 것.
    // 묶음 insert(ADR #76) 뒤 평소에는 1초 아래다(목표 부하 p95 0.2 ~ 0.3초, 순간 최대 약 4초).
    // 60초 = Ingester 를 다시 띄울 때(배포 · 재시작) 생기는 랙보다 길고, 장애는 약 70초(+ 재는 주기 10초) 안에 잡는다 (ADR #77).
    // ClickHouse 가 멈추면 Ingester 는 설계대로 들어갈 때까지 다시 넣으며 기다린다(ADR #78). 그 시간을 조용히 보내지 않게 하는 값이다
    val ingesterMaxLagAge: Duration = Duration.ofSeconds(60),
    // Ingester 가 랙을 10초마다 잰다. 6번 못 재면 숫자가 낡은 것으로 친다 (Kafka 에 못 묻고 있다)
    val ingesterMaxRefreshAge: Duration = Duration.ofSeconds(60),
    val gaugeTimeout: Duration = Duration.ofSeconds(2),
)

package com.monimo.ingester.inbound.kafka

import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.header.internals.RecordHeaders
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer.SingleRecordHeader // 같은 이름 헤더를 쌓지 않고 바꿔 치운다
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.listener.ConsumerAwareRecordRecoverer
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer
import org.springframework.kafka.listener.DefaultErrorHandler
import org.springframework.util.backoff.ExponentialBackOff

// RawConsumer.onBatch 가 예외를 던졌을 때 무엇을 할지 정하는 곳 (ADR #51).
//
// **묶음으로 받게 된 뒤(#292) 달라진 것** : 이 핸들러는 **기다렸다 다시 부르기만** 한다. 포기는 RawConsumer 가 한다.
//   레코드 하나의 잘못(바이트가 깨짐 · ClickHouse 가 그 데이터를 거절)은 RawConsumer 가 직접 가려내 아래 rawDlqRecoverer 로 보낸다.
//   그래서 여기까지 올라오는 예외는 **묶음 전체가 못 들어간 경우**(ClickHouse 가 죽음 · 느림 · 모르는 실패)뿐이다.
//   스프링은 묶음 리스너의 예외를 「같은 레코드를 그대로 다시 넘겨주기」 로 재시도한다 (FallbackBatchErrorHandler).
//   다시 poll 하지 않으므로 묶음의 경계가 그대로이고, 같은 이름표(DedupToken)로 다시 넣게 된다.
//   기다리는 동안 스프링이 파티션을 pause 하고 poll 을 계속 돌려 max.poll.interval.ms(5분) 천장은 걸리지 않는다.
//
//   **얼마나 버티다 포기하나(일시 장애 10분 · 모르는 실패 1분)는 RawConsumer 가 센다.** 스프링에 맡기면 안 되는 이유 둘 :
//     스프링은 시간을 다 쓰면 **poll 전체**를 복구 담당에 넘긴다. 그 안에는 이미 넣은 묶음도 있다. 그것이 raw.dlq 를 거쳐
//       되넣어지면 새 자리 · 새 이름표를 받아 두 번 들어간다
//     스프링은 처리 뒤 poll 의 끝을 커밋한다 (ackAfterHandle). 우리가 일부러 안 넣고 들고 있는 레코드까지 넘어가 버린다
//   그래서 여기서는 대기에 끝을 두지 않고(2초 → 4초 → ... → 30초마다 계속), 스프링의 커밋을 끈다
//
// 지금까지는 이 설정이 없어서 스프링 기본값(SeekUtils.DEFAULT_BACK_OFF = FixedBackOff(0, 9))이 쓰였다 :
//   간격 0초로 10번(약 4초) 시도하고 → 기본 복구 담당(로그 한 줄)을 부르고 → 오프셋을 넘겼다.
//   ClickHouse 가 10초만 죽어 있어도 그 사이 메시지가 영구 유실됐다. 직접 재현했다 (spans 226,417줄 그대로, 대조군 +4).
//
// 바꾼 것 : 복구 담당 = raw.dlq 로 보내기. 로그만 찍고 넘기는 기본값 대신 메시지를 옮겨 담는다.
// 실패 종류마다 다른 대기 시간(FailureClassifier · RetryProperties)은 #292 부터 RawConsumer 가 본다
//
// 이 빈을 만들어 두면 Spring Boot 가 리스너 컨테이너 팩토리에 자동으로 꽂는다
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RetryProperties::class)
class RawErrorHandlerConfig {

    // 레코드 하나를 raw.dlq 로 보내는 담당. 부르는 곳은 RawConsumer 다 (#292) :
    //   묶음 안에서 나쁜 레코드만 골라 보낼 때 · 묶음이 버티는 시간을 다 써서 통째로 보낼 때
    // 에러 핸들러에도 꽂아 둔다. 스프링이 「다시 해 볼 필요 없는 예외」 로 보는 몇 가지(ClassCastException 등)는 대기 없이
    // 바로 복구 담당으로 가는데, 그때 로그만 남기고 버리는 기본값 대신 raw.dlq 에 남게 하려는 것이다. 우리 코드에서는 나지 않는다
    @Bean
    fun rawDlqRecoverer(
        template: KafkaTemplate<*, *>, // Boot 가 만든 것. application.yml 의 producer 직렬화 설정(String 키 · ByteArray 값)을 쓴다
        properties: RetryProperties,
        counter: DlqCounter,
    ): ConsumerAwareRecordRecoverer {
        // 기본 대상은 "<토픽>-dlt" 라 리졸버를 직접 준다.
        // 파티션 번호는 -1 = 「Kafka 가 고른다」 로 넘긴다 (#292).
        // 전에는 원본 번호를 그대로 넘기고 verifyPartition 이 목적지에 그 번호가 없으면 비우게 했다 (ADR #51 채택 ⑦).
        // 그 검사는 consumer 가 넘어올 때만 돈다. 지금은 모든 토픽이 파티션 1개라 어느 쪽이든 0번으로 가지만,
        // 신호 토픽의 파티션을 늘리는 날 consumer 없이 불리는 경로에서 조용히 멈춘다. 그래서 처음부터 비운다
        val dlq = DeadLetterPublishingRecoverer(template) { _, _ -> TopicPartition(properties.dlqTopic, -1) }

        // DLQ 발행이 실패하면 예외를 던져 오프셋이 넘어가지 않게 한다. 안 켜면 "보냈다" 고 치고 넘어가 조용히 유실된다.
        // 발행 실패 = Kafka 자체 문제라 그때 막히는 것은 맞는 동작이다 (ADR #51 채택 ⑤)
        dlq.setFailIfSendResultIsError(true)

        // DLQ 레코드에 우리 헤더 둘을 더한다.
        //   x-dlq-attempt : 이 레코드가 DLQ 를 몇 번 거쳤나. 재처리 잡(범위 밖)이 "N번 넘으면 포기" 를 판단할 때 쓴다.
        //                   자동 헤더(kafka_dlt-exception-*)는 stripPreviousExceptionHeaders 기본값 때문에 매번 덮어써져 카운터로 못 쓴다
        //   x-dlq-reason  : 어느 분류로 왔나 (poison · transient · unknown). 재처리 잡이 독성은 건너뛰게
        // SingleRecordHeader 로 주는 이유 : 보통 헤더는 원본 복사본에 add 만 되어 재처리 N번이면 N개가 쌓인다.
        // SingleRecordHeader 는 같은 이름을 remove 한 뒤 add 하므로 항상 하나만 남는다 (읽는 쪽은 lastHeader 라 어느 쪽이든 맞지만, 쌓이지 않게)
        dlq.setHeadersFunction { record, failure ->
            val attempt = record.headers().lastHeader(HEADER_ATTEMPT)?.value()?.let { String(it).toIntOrNull() } ?: 0
            RecordHeaders().apply {
                add(SingleRecordHeader(HEADER_ATTEMPT, (attempt + 1).toString().toByteArray()))
                add(SingleRecordHeader(HEADER_REASON, FailureClassifier.classify(failure).name.lowercase().toByteArray()))
            }
        }

        // 보낸 뒤에 세고 로그를 남긴다. 보내기가 실패하면(위 setFailIfSendResultIsError) 세지 않는다
        return ConsumerAwareRecordRecoverer { record, consumer, failure ->
            val reason = FailureClassifier.classify(failure)
            dlq.accept(record, consumer, failure)
            counter.sent(reason)
            // 토픽 이름을 찍는다 : 신호별로 토픽이 갈려서 "raw-" 로 박아 두면 어느 신호가 실패했는지 안 보인다 (#281)
            log.warn(
                "{}-{}@{} → {} (reason={}, cause={})",
                record.topic(), record.partition(), record.offset(), properties.dlqTopic,
                reason.name.lowercase(), rootMessage(failure),
            )
        }
    }

    @Bean
    fun rawErrorHandler(rawDlqRecoverer: ConsumerAwareRecordRecoverer, properties: RetryProperties): DefaultErrorHandler {
        // 2초 → 4초 → 8초 → 16초 → 30초 → 30초 ... 끝이 없다. 포기는 RawConsumer 가 한다
        val backOff = ExponentialBackOff(properties.initialInterval.toMillis(), properties.multiplier).apply {
            maxInterval = properties.maxInterval.toMillis()
        }
        return DefaultErrorHandler(rawDlqRecoverer, backOff).apply {
            // 스프링이 처리 뒤에 poll 의 끝을 커밋하지 않게 한다. 커밋은 RawConsumer 만 한다 (BatchBoundary)
            isAckAfterHandle = false
        }
    }

    companion object {
        const val HEADER_ATTEMPT = "x-dlq-attempt"
        const val HEADER_REASON = "x-dlq-reason"
        private val log = LoggerFactory.getLogger(RawErrorHandlerConfig::class.java)

        // 로그용. 원인 사슬의 맨 안쪽 메시지 (예: "clickhouse" 라는 UnknownHostException 메시지).
        // 깊이를 제한한다 : A→B→A 처럼 두 예외가 서로를 원인으로 가리키면 자기참조 검사만으로는 무한 루프다. DLQ 로그를 찍는 자리라 제일 나쁜 자리다
        private fun rootMessage(t: Throwable): String? {
            var cur = t
            var depth = 0
            while (cur.cause != null && cur.cause !== cur && depth < ROOT_MAX_DEPTH) { cur = cur.cause!!; depth++ }
            return cur.message ?: cur::class.simpleName
        }
        private const val ROOT_MAX_DEPTH = 10
    }
}

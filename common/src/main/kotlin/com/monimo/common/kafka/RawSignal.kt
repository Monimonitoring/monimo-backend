package com.monimo.common.kafka // 이 파일의 소속. 폴더 경로와 같아야 한다. 다른 모듈은 import 해서 쓴다

// Kafka raw 토픽들의 메시지 형식. 개발환경 9단계에서 고정했다 (ADR `#65`) : 이후 변경은 PR + ADR 로만 한다.
// 값 = Collector 가 받은 OTLP Export*ServiceRequest 의 protobuf 바이트 그대로 · **키 = 없음(null)**.
//
// 토픽은 신호별로 셋이다 (ADR `#74` 가 `#65` ④ 를 되돌림 ② 로 바꿨다, `#281`) : raw.traces · raw.metrics · raw.logs.
// **어느 신호인지는 토픽이 정한다** (`#306`, ADR `#80`). 전에는 키에 신호 이름을 넣었는데, 한 토픽의 키가 모두 같아서
// Kafka 가 「같은 키 = 같은 파티션」 으로 전부 한 칸에 넣었다 : 파티션을 늘려도 한 칸만 쓴다.
// 키를 비우면 Kafka 가 고르게 나눠 담는다. 순서는 필요 없다 : ClickHouse 가 데이터 안의 시각으로 정렬한다.
// 옛 메시지(키가 신호 이름)도 그대로 읽힌다 : Ingester 는 키를 보지 않는다
//
// 아래 글자(토픽 이름 셋 · 키 셋)와 "바이트 그대로" 는 common 시험이 쇼핑몰 실데이터 표본으로 고정한다
// (RawMessageFormatTest · OtlpProtobufRoundTripTest). 글자를 바꾸면 그 시험이 먼저 빨개진다 :
// 토픽 이름은 코드 밖(compose kafka-init · kafka-init Job · 점검 스크립트)에서도 쓰이므로 같이 고쳐야 한다
//
// 토픽(또는 옛 키)이 세 신호 어느 것도 아닐 때. IllegalArgumentException 의 한 종류지만 타입을 따로 둔 이유 :
// Ingester 가 이 예외만 "독성(재시도 소용없음)" 으로 분류한다. IllegalArgumentException 을 통째로 잡으면 변환기의
// 다른 IAE 까지 걸린다. Ingester 는 토픽 셋만 구독하므로 이게 나는 경우는 구독 목록과 이 enum 이 어긋났을 때뿐이다
class UnknownRawKeyException(what: String) : IllegalArgumentException("모르는 raw 신호: $what")

// 토픽 이름을 const 로 따로 두는 이유 : @KafkaListener(topics = [...]) 는 **컴파일 시점 상수**만 받는다.
// enum 항목의 topic 값(RawSignal.TRACES.topic)은 실행 중에 정해지는 값이라 애너테이션에 못 쓴다
object RawTopics {
  const val TRACES = "raw.traces"
  const val METRICS = "raw.metrics"
  const val LOGS = "raw.logs"

  val ALL = listOf(TRACES, METRICS, LOGS) // 점검 · 시험이 "토픽 셋" 을 한 덩이로 받을 때
}

enum class RawSignal(val key: String, val topic: String) {//val key는 이 클래스에 들어올 매개변수
  TRACES("traces", RawTopics.TRACES), //항목 : TRACES, 위 매개변수 key 값이 traces
  METRICS("metrics", RawTopics.METRICS), //항목 : METRICS, 위 매개변수 key 값이 metrics
  LOGS("logs", RawTopics.LOGS); //항목 : LOGS, 위 매개변수 key 값이 logs

  companion object {//항목 하나가 아닌 RawSignal 클래스 속에서 하나 
    // 토픽 → 신호. Ingester 가 레코드마다 부른다 (#306). 모르는 토픽은 예외 : 전용 타입이라 독성으로 분류된다 (ADR #51)
    fun fromTopic(topic: String): RawSignal =
      entries.firstOrNull { it.topic == topic } ?: throw UnknownRawKeyException(topic)

    // 옛 키 → 신호. 키에 신호 이름을 넣던 때(#306 전)의 형식이다. 운영 코드는 더 안 부른다 (되넣기는 아래 topicOfKey).
    // 남겨 둔 이유 : 옛 키 글자 셋을 RawMessageFormatTest 가 이 함수로 고정한다. 옛 DLQ 레코드가 다 빠지면 같이 지운다
    fun fromKey(key: String): RawSignal = // 결과값으로 RawSignal속 항목을 내보내는 함수
      entries.firstOrNull {it.key == key } ?: throw //entries를 하나하나 보면서 key 가 같은 첫 것 찾는
UnknownRawKeyException(key)// 예외 처리. 전용 타입이라 Ingester 가 "데이터가 틀렸다" 로 분류할 수 있다 (ADR #51)

    // DLQ 레코드를 되넣을 토픽. **모르면 null** 이고 예외를 던지지 않는다 : 되넣기가 "되넣을 곳이 없다" 를 건너뛰기로 다룬다 (#281).
    // 먼저 원래 토픽(스프링이 DLQ 로 보낼 때 붙이는 kafka_dlt-original-topic 헤더)을 보고, 그게 raw 토픽 셋이 아니면 옛 키를 본다.
    // #306 뒤로는 키가 비어 있어 헤더로만 고를 수 있고, 그 전에 DLQ 에 들어간 레코드는 둘 다 있다
    fun topicOf(originalTopic: String?, key: String?): String? =
      entries.firstOrNull { it.topic == originalTopic }?.topic ?: topicOfKey(key)

    // 옛 키 → 그 신호의 토픽. 모르는 키면 null
    fun topicOfKey(key: String?): String? = entries.firstOrNull { it.key == key }?.topic
  }
}

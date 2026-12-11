package com.monimo.ingester.inbound.kafka

import com.monimo.common.kafka.RawTopics
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.kafka.KafkaProperties
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

// 컨슈머 랙을 Ingester 밖에서 보듯 잰다 (ADR #75). 결과는 게이지 셋으로 내놓고 판정은 하지 않는다 (ADR #54 와 같은 나눔).
//
//   monimo.ingester.consumer.lag.records{topic}  아직 처리 못 한 레코드 수
//   monimo.ingester.consumer.lag.age{topic}      아직 처리 못 한 첫 레코드가 Kafka 에 들어온 뒤 흐른 초. 밀린 것이 없으면 0
//   monimo.ingester.consumer.lag.refresh.age     위 둘을 마지막으로 끝까지 잰 뒤 흐른 초. 못 재고 있으면 커진다
//
// 왜 Kafka 클라이언트가 스스로 내는 지표(records-lag-max)를 안 쓰나 : 그 값은 리스너가 poll 할 때만 갱신된다.
// ClickHouse 가 막혀 리스너가 insert 를 붙잡고 있거나 pause 로 멈추면(ADR #51 · #78, 들어갈 때까지) 값이 그대로 멈춘다.
// 랙이 가장 클 때 숫자가 얼어붙는 셈이다. 그래서 리스너와 다른 스레드에서, 리스너가 남긴 커밋 자리를
// Kafka 에 직접 묻는다 (LinkedIn Burrow 와 같은 생각 : 컨슈머의 자기 보고 대신 커밋을 밖에서 평가).
//
// 왜 시간이 필요한가 : 레코드 수는 들어오는 속도에 따라 뜻이 달라진다. 「몇 초 밀렸나」는 수집 지연 목표와 바로 맞댈 수 있다.
// 시각은 밀린 첫 레코드를 하나 읽어 그 레코드의 Kafka timestamp 로 정한다. 읽기만 하고 커밋하지 않으며 그룹에도 들어가지 않는다.
@Component
class ConsumerLagProbe(
    private val kafka: KafkaProperties,
    private val props: ConsumerLagProperties,
    private val registry: MeterRegistry,
    private val clock: Clock,
) : SmartLifecycle {

    // 스프링이 만들 때는 시스템 시계를 쓴다. 시험은 위 생성자로 시계를 바꿔 넣는다
    @Autowired
    constructor(kafka: KafkaProperties, props: ConsumerLagProperties, registry: MeterRegistry) :
        this(kafka, props, registry, Clock.systemUTC())

    private val group: String = requireNotNull(kafka.consumer.groupId) { "spring.kafka.consumer.group-id 가 없다" }

    // 토픽마다 마지막으로 잰 값. 게이지가 읽는다 (다른 스레드라 동시 맵)
    private val records = ConcurrentHashMap<String, Double>()
    private val ages = ConcurrentHashMap<String, Double>()

    // 한 번도 못 쟀으면 기동 시각부터 센다 (ADR #54 의 낡음 게이지와 같은 약속)
    private val lastSuccess = AtomicReference(clock.instant())

    private var executor: ScheduledExecutorService? = null
    private var admin: Admin? = null
    private var peek: KafkaConsumer<ByteArray, ByteArray>? = null

    // 랙 게이지를 만들었나. 처음 한 번 끝까지 잰 뒤에야 만든다 (아래 registerLagGauges)
    @Volatile private var lagGaugesRegistered = false

    init {
        // 꺼 두면 게이지도 안 만든다 : 만들어 두면 refresh.age 가 기동부터 계속 자라 자기 점검이 늘 stale 을 말한다
        if (props.enabled) {
            Gauge.builder(REFRESH_AGE_METRIC) { secondsSince(lastSuccess.get()) }
                .description("컨슈머 랙을 마지막으로 끝까지 잰 뒤 흐른 시간. Kafka 에 못 물으면 커진다")
                .baseUnit("seconds")
                .register(registry)
        }
    }

    // 랙 게이지(records · age)는 **처음 한 번 끝까지 잰 뒤에** 만든다.
    // 기동할 때 0 으로 만들어 두면, 다시 켜진 Ingester 가 아직 한 번도 안 잰 1초 동안 「랙 0 · 방금 잼」으로 보인다.
    // 실측(lag-bench stop-ingester)에서 그 1초에 자기 점검이 ok=true 를 냈고, 바로 다음 회차가 76건 · 189초였다.
    // 게이지가 없으면 자기 점검은 그동안 unreachable(아직 모름)을 낸다 : 모르는 것을 0 이라고 말하지 않는다
    private fun registerLagGauges() {
        if (lagGaugesRegistered) return
        lagGaugesRegistered = true
        RawTopics.ALL.forEach { topic ->
            Gauge.builder(RECORDS_METRIC) { records.getValue(topic) }
                .description("Ingester 가 아직 처리하지 못한 레코드 수 (Kafka 끝 오프셋 - 커밋 오프셋)")
                .baseUnit("records")
                .tag("topic", topic)
                .register(registry)
            Gauge.builder(AGE_METRIC) { ages.getValue(topic) }
                .description("아직 처리 못 한 첫 레코드가 Kafka 에 들어온 뒤 흐른 시간. 밀린 것이 없으면 0")
                .baseUnit("seconds")
                .tag("topic", topic)
                .register(registry)
        }
    }

    // 한 회차. 토픽 셋을 다 재야 성공으로 친다. 하나라도 못 재면 그 토픽 값은 지난 값 그대로 두고 refresh.age 가 자란다
    fun probeOnce() {
        val admin = admin ?: Admin.create(adminConfig()).also { admin = it }
        val peek = peek ?: KafkaConsumer<ByteArray, ByteArray>(peekConfig()).also { peek = it }
        val timeout = props.kafkaTimeout.toMillis()

        val partitions = admin.describeTopics(RawTopics.ALL).allTopicNames().get(timeout, TimeUnit.MILLISECONDS)
            .flatMap { (topic, desc) -> desc.partitions().map { TopicPartition(topic, it.partition()) } }
        val committed = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(timeout, TimeUnit.MILLISECONDS)
        val starts = admin.listOffsets(partitions.associateWith { OffsetSpec.earliest() }).all().get(timeout, TimeUnit.MILLISECONDS)
        val ends = admin.listOffsets(partitions.associateWith { OffsetSpec.latest() }).all().get(timeout, TimeUnit.MILLISECONDS)

        val now = clock.instant()
        val byTopic = partitions.groupBy { it.topic() }.mapValues { (_, tps) ->
            combine(
                tps.map { tp ->
                    val offsets = PartitionOffsets(
                        start = starts.getValue(tp).offset(),
                        end = ends.getValue(tp).offset(),
                        committed = committed[tp]?.offset(),
                    )
                    val lag = offsets.lagRecords()
                    TopicLag(lag, lagAge(lag, if (lag > 0) peekTimestamp(peek, tp, offsets.nextToProcess()) else null, now))
                },
            )
        }

        var complete = byTopic.keys.containsAll(RawTopics.ALL)
        byTopic.forEach { (topic, lag) ->
            records[topic] = lag.records.toDouble()
            if (lag.age == null) complete = false else ages[topic] = lag.age.toMillis() / 1000.0
        }
        if (complete) {
            lastSuccess.set(now)
            registerLagGauges() // 값이 다 채워진 뒤라 게이지가 처음 읽는 값도 잰 값이다
        }
    }

    // 밀린 첫 레코드 하나를 읽어 Kafka 에 들어온 시각을 본다. 읽은 레코드는 버린다 (커밋 · 그룹 없음).
    // 못 읽으면 null : 기한 안에 Kafka 가 안 줬거나 그 자리가 보관 기간에 지워졌다. 다음 회차에 다시 본다
    // (처리는 레코드를 지우지 않으므로 「처리돼서 못 읽는」 일은 없다)
    private fun peekTimestamp(peek: KafkaConsumer<ByteArray, ByteArray>, tp: TopicPartition, offset: Long): Instant? {
        peek.assign(listOf(tp))
        peek.seek(tp, offset)
        val deadline = System.nanoTime() + props.kafkaTimeout.toNanos()
        while (System.nanoTime() < deadline) {
            val first = peek.poll(Duration.ofMillis(200)).records(tp).firstOrNull()
            if (first != null) return Instant.ofEpochMilli(first.timestamp()).takeIf { first.timestamp() >= 0 }
        }
        return null
    }

    private fun adminConfig(): Map<String, Any> = kafka.buildAdminProperties(null) + mapOf(
        AdminClientConfig.CLIENT_ID_CONFIG to "ingester-lag-probe",
        AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG to props.kafkaTimeout.toMillis().toInt(),
        AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG to props.kafkaTimeout.toMillis().toInt(),
    )

    // 그룹 없이 파티션을 직접 고르는 소비자. 커밋을 끄고 한 번에 하나만 받는다.
    // group.id 를 지우는 이유 : 우리 그룹 이름(ingester)을 달고 있으면 실수로 커밋했을 때 리스너의 자리를 덮는다
    private fun peekConfig(): Map<String, Any> = kafka.buildConsumerProperties(null) - ConsumerConfig.GROUP_ID_CONFIG + mapOf(
        ConsumerConfig.CLIENT_ID_CONFIG to "ingester-lag-peek",
        ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
        ConsumerConfig.MAX_POLL_RECORDS_CONFIG to 1,
        // 시각 하나만 필요하다. 1 바이트로 두면 Kafka 는 첫 배치 하나만 준다 (최소 한 배치는 늘 준다). 기본값이면 밀렸을 때 회차마다 파티션당 1MB 를 끌어온다
        ConsumerConfig.MAX_PARTITION_FETCH_BYTES_CONFIG to 1,
        ConsumerConfig.FETCH_MAX_BYTES_CONFIG to 1,
        ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "earliest",
        ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG to ByteArrayDeserializer::class.java,
        ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG to ByteArrayDeserializer::class.java,
        ConsumerConfig.REQUEST_TIMEOUT_MS_CONFIG to props.kafkaTimeout.toMillis().toInt(),
        ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG to props.kafkaTimeout.toMillis().toInt(),
    )

    private fun secondsSince(at: Instant): Double = Duration.between(at, clock.instant()).toMillis() / 1000.0

    // 리스너와 다른 스레드 하나. 회차가 길어져도 겹치지 않게 「끝난 뒤 간격」으로 돈다
    override fun start() {
        if (!props.enabled) return
        executor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "consumer-lag-probe").apply { isDaemon = true } }
            .also { it.scheduleWithFixedDelay(::safeProbe, 0, props.interval.toMillis(), TimeUnit.MILLISECONDS) }
    }

    private fun safeProbe() {
        try {
            probeOnce()
        } catch (e: Exception) {
            // Kafka 가 죽었거나 느리다. 값은 지난 그대로, refresh.age 가 자라서 밖(self-check)이 안다
            log.warn("컨슈머 랙을 못 쟀다 ({}). 마지막으로 잰 지 {}초", e.javaClass.simpleName, secondsSince(lastSuccess.get()))
            closeClients() // 끊긴 연결을 들고 있지 않게 다음 회차에 새로 만든다
        }
    }

    // 닫기도 재는 스레드에서 한다 : KafkaConsumer 는 스레드 하나에서만 써야 해서, 다른 스레드가 닫으면 회차 도중에 깨진다.
    // 회차가 끝나기를 기다린 뒤 닫는 일을 줄 세운다. 기한 안에 안 끝나면 데몬 스레드라 JVM 과 같이 내려간다
    override fun stop() {
        val running = executor ?: return closeClients() // 시작하지 않았으면(시험) 부른 스레드가 쓰던 것이라 여기서 닫는다
        running.submit(::closeClients)
        running.shutdown()
        running.awaitTermination(props.kafkaTimeout.toMillis() * 2, TimeUnit.MILLISECONDS)
        executor = null
    }

    private fun closeClients() {
        runCatching { peek?.close(Duration.ofSeconds(1)) }
        runCatching { admin?.close(Duration.ofSeconds(1)) }
        peek = null
        admin = null
    }

    override fun isRunning(): Boolean = executor != null

    companion object {
        const val RECORDS_METRIC = "monimo.ingester.consumer.lag.records"
        const val AGE_METRIC = "monimo.ingester.consumer.lag.age"
        const val REFRESH_AGE_METRIC = "monimo.ingester.consumer.lag.refresh.age"
        private val log = LoggerFactory.getLogger(ConsumerLagProbe::class.java)
    }
}

// monimo.ingester.lag.* (application.yml). 판정 기준(몇 초면 문제인가)은 여기 없다 : 읽는 쪽(self-check)이 정한다
@ConfigurationProperties("monimo.ingester.lag")
data class ConsumerLagProperties(
    val enabled: Boolean = true,
    // 몇 초마다 재나. self-check 를 부르는 Watchdog 이 1분 주기라 그보다 충분히 잦게
    val interval: Duration = Duration.ofSeconds(10),
    // Kafka 한 번 묻는 기한. 회차 하나가 interval 을 크게 넘지 않게
    val kafkaTimeout: Duration = Duration.ofSeconds(5),
)

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ConsumerLagProperties::class)
class ConsumerLagConfig

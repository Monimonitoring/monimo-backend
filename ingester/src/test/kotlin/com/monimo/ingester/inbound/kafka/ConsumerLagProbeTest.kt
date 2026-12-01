package com.monimo.ingester.inbound.kafka

import com.monimo.common.kafka.RawTopics
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.apache.kafka.clients.admin.AdminClient
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.apache.kafka.common.serialization.StringSerializer
import org.springframework.boot.autoconfigure.kafka.KafkaProperties
import org.testcontainers.kafka.KafkaContainer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

// 바늘을 손으로 돌리는 시계. 「95초 전에 들어온 레코드」를 기다리지 않고 만든다
class HandClock(var now: Instant) : Clock() {
    override fun instant(): Instant = now
    override fun getZone() = ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId?) = this
}

// 진짜 Kafka 에 묻는다. 스프링 컨텍스트 없이 Probe 하나만 만든다 : 리스너가 같이 돌면 커밋 자리가 저절로 움직여 숫자를 못 정한다
class ConsumerLagProbeTest : BehaviorSpec({

    val kafka = KafkaContainer("apache/kafka:3.9.2").apply { start() }
    AdminClient.create(mapOf("bootstrap.servers" to kafka.bootstrapServers)).use { admin ->
        admin.createTopics(RawTopics.ALL.map { NewTopic(it, 1, 1.toShort()) }).all().get()
    }
    afterSpec { kafka.stop() }

    val group = "ingester"
    val properties = KafkaProperties().apply {
        bootstrapServers = listOf(kafka.bootstrapServers)
        consumer.groupId = group
    }
    val start = Instant.parse("2026-11-28T03:00:00Z")
    val clock = HandClock(start)
    val registry = SimpleMeterRegistry()
    val probe = ConsumerLagProbe(properties, ConsumerLagProperties(kafkaTimeout = Duration.ofSeconds(3)), registry, clock)
    afterSpec { probe.stop() }

    fun records(topic: String) = registry.get(ConsumerLagProbe.RECORDS_METRIC).tag("topic", topic).gauge().value()
    fun age(topic: String) = registry.get(ConsumerLagProbe.AGE_METRIC).tag("topic", topic).gauge().value()
    fun refreshAge() = registry.get(ConsumerLagProbe.REFRESH_AGE_METRIC).gauge().value()

    val producer = KafkaProducer<String, ByteArray>(
        mapOf(
            ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers,
            ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG to StringSerializer::class.java,
            ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG to ByteArraySerializer::class.java,
        ),
    )
    afterSpec { producer.close() }

    // 리스너가 「여기까지 처리했다」를 남기는 것을 흉내 낸다 (같은 그룹 이름으로 커밋만)
    fun commit(topic: String, offset: Long) {
        KafkaConsumer<ByteArray, ByteArray>(
            mapOf(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers,
                ConsumerConfig.GROUP_ID_CONFIG to group,
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG to ByteArrayDeserializer::class.java,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG to ByteArrayDeserializer::class.java,
            ),
        ).use { it.commitSync(mapOf(TopicPartition(topic, 0) to OffsetAndMetadata(offset))) }
    }

    Given("아직 한 번도 재지 않았다 (Ingester 가 막 켜졌다)") {
        When("게이지를 찾으면") {
            Then("랙 게이지는 아직 없다 : 모르는 것을 0 으로 보이지 않는다 (refresh.age 만 있다)") {
                registry.find(ConsumerLagProbe.AGE_METRIC).gauge() shouldBe null
                registry.find(ConsumerLagProbe.RECORDS_METRIC).gauge() shouldBe null
                registry.find(ConsumerLagProbe.REFRESH_AGE_METRIC).gauge() shouldNotBe null
            }
        }
    }

    Given("세 토픽이 비어 있다") {
        When("한 번 재면") {
            probe.probeOnce()

            Then("레코드 랙 · 시간 랙 모두 0, 방금 잰 것이라 refresh.age 0") {
                RawTopics.ALL.forEach {
                    records(it) shouldBe 0.0
                    age(it) shouldBe 0.0
                }
                refreshAge() shouldBe 0.0
            }
        }
    }

    Given("raw.traces 에 레코드 3건이 들어왔는데 (Kafka 시각 = 시계 기준 95초 전) Ingester 는 하나도 커밋하지 않았다") {
        val sentAt = start.minusSeconds(95)
        repeat(3) {
            producer.send(ProducerRecord(RawTopics.TRACES, null, sentAt.toEpochMilli(), "traces", ByteArray(8))).get()
        }

        When("재면") {
            probe.probeOnce()

            Then("raw.traces 만 랙 3 · 95초, 나머지 둘은 0") {
                records(RawTopics.TRACES) shouldBe 3.0
                age(RawTopics.TRACES) shouldBe 95.0
                records(RawTopics.METRICS) shouldBe 0.0
                age(RawTopics.LOGS) shouldBe 0.0
            }
        }

        When("Ingester 가 첫 레코드만 처리해 커밋 1 을 남기고, 시계가 10초 흐른 뒤 재면") {
            commit(RawTopics.TRACES, 1)
            clock.now = start.plusSeconds(10)
            probe.probeOnce()

            Then("랙 2 · 시간 랙은 다음 레코드(같은 시각) 기준 105초") {
                records(RawTopics.TRACES) shouldBe 2.0
                age(RawTopics.TRACES) shouldBe 105.0
            }
        }

        When("다 처리해 커밋 3 을 남기고 재면") {
            commit(RawTopics.TRACES, 3)
            probe.probeOnce()

            Then("랙 0 · 시간 랙 0 : 다 따라잡았다") {
                records(RawTopics.TRACES) shouldBe 0.0
                age(RawTopics.TRACES) shouldBe 0.0
            }
        }
    }

    Given("재는 동안 Probe 는 읽기만 한다") {
        When("레코드를 엿본 뒤에도") {
            Then("우리 그룹의 커밋 자리는 Probe 가 움직이지 않는다 (마지막으로 남긴 3 그대로)") {
                AdminClient.create(mapOf("bootstrap.servers" to kafka.bootstrapServers)).use { admin ->
                    admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get()[TopicPartition(RawTopics.TRACES, 0)]!!.offset() shouldBe 3
                }
            }
        }
    }

    Given("Kafka 가 멈췄다") {
        kafka.stop()

        When("시계가 40초 흐른 뒤 재려고 하면") {
            clock.now = start.plusSeconds(50)
            val failed = runCatching { probe.probeOnce() }.isFailure

            Then("못 잰다. 값은 지난 그대로이고 refresh.age 가 마지막 성공(10초 시점)부터 40초로 자란다") {
                failed shouldBe true
                records(RawTopics.TRACES) shouldBe 0.0
                refreshAge() shouldBeGreaterThanOrEqual 40.0
            }
        }
    }
})

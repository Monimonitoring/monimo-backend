package com.monimo.api.common.config

import com.monimo.api.common.error.QueryTooLargeException
import com.monimo.api.support.TestInfraConfig
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

// application.yml 의 ClickHouse 읽을 행 수 상한이 쿼리 세션에 들어가고, 넘으면 422 로 가는 QueryTooLargeException 이 되는지 본다 (#289).
// 상한만 1만 행으로 작게 덮어쓴다
@SpringBootTest(properties = ["monimo.clickhouse.data-source-properties.clickhouse_setting_max_rows_to_read=10000"])
@Import(TestInfraConfig::class)
class ClickHouseReadLimitTest(
    @Qualifier("clickHouseJdbcTemplate") clickHouse: NamedParameterJdbcTemplate,
) : BehaviorSpec({

    val jdbc = clickHouse.jdbcTemplate

    Given("ClickHouse 읽을 행 수 상한이 걸린 API server") {
        Then("상한이 쿼리 세션에 들어간다") {
            jdbc.queryForObject("SELECT getSetting('max_rows_to_read')", Long::class.java) shouldBe 10_000L
        }

        When("상한 안에서 읽으면") {
            val count = jdbc.queryForObject("SELECT count() FROM numbers(5000)", Long::class.java)

            Then("그대로 돌려준다") {
                count shouldBe 5_000L
            }
        }

        When("상한을 넘으면") {
            Then("QueryTooLargeException") {
                shouldThrow<QueryTooLargeException> { jdbc.queryForObject("SELECT count() FROM numbers(100000)", Long::class.java) }
            }
        }
    }
})

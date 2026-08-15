package debugging.retryduplication

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/**
 * 같은 메시지가 중복 전달되는 시나리오.
 *
 * at-least-once 큐(Kafka, SQS, Pub/Sub)에서는 같은 메시지가 두 번 이상 전달되는 것이 **정상 동작**이다.
 * 버그가 아니다. 컨슈머가 그걸 감당해야 한다.
 *
 * 게다가 중복이 서로 다른 워커에 **동시에** 전달될 수도 있다.
 * 이 테스트는 그 상황을 재현한다. 중복 배달 두 건이 나란히 출발한다.
 *
 * 검증하는 것: 최종 적립액 == 고유 메시지 수 x 적립 단위
 */
class RetryDuplicationTest {

    companion object {
        private const val ROUNDS = 20
        private const val UNIQUE_MESSAGES = 100
        private const val THREADS = 20
        private const val USER_ID = 1L
        private const val AMOUNT = 100L

        private lateinit var pg: PostgreSQLContainer<*>
        private lateinit var ds: HikariDataSource

        @BeforeAll
        @JvmStatic
        fun setUp() {
            pg = PostgreSQLContainer("postgres:16-alpine")
            pg.start()
            ds = HikariDataSource(HikariConfig().apply {
                jdbcUrl = pg.jdbcUrl
                username = pg.username
                password = pg.password
                maximumPoolSize = THREADS + 4
            })
            Schema.create(ds)
        }

        @AfterAll
        @JvmStatic
        fun tearDown() {
            ds.close()
            pg.stop()
        }
    }

    @Test
    fun `같은 메시지가 두 번 와도 적립은 한 번만 되어야 한다`() {
        val consumer = PointRewardConsumer(ds)
        val pool = Executors.newFixedThreadPool(THREADS)
        val samples = mutableListOf<String>()
        var violations = 0

        val expectedBalance = UNIQUE_MESSAGES * AMOUNT

        try {
            repeat(ROUNDS) { round ->
                Schema.reset(ds, USER_ID)

                // 고유 메시지 100개, 각각 2번씩 배달 = 200건.
                // 배달 순서를 섞어서 중복 두 건이 나란히 도착하게 만든다.
                val deliveries = (1..UNIQUE_MESSAGES)
                    .flatMap { listOf("msg-$it", "msg-$it") }

                val barrier = CyclicBarrier(THREADS)

                // 주의: chunked() 로 연속 구간을 나누면 중복 쌍이 같은 스레드에 몰려
                // 순차 처리되어 버그가 재현되지 않는다. (실제로 이 하네스의 첫 버전이 그랬다)
                // 인덱스 기준 라운드로빈으로 나눠서 msg-N 의 두 배달이 서로 다른 스레드에 가게 한다.
                val chunks = (0 until THREADS).map { t ->
                    deliveries.filterIndexed { idx, _ -> idx % THREADS == t }
                }

                val tasks = chunks.map { chunk ->
                    pool.submit {
                        barrier.await()
                        chunk.forEach { messageId ->
                            try {
                                consumer.consume(messageId, USER_ID, AMOUNT)
                            } catch (e: Exception) {
                                // 중복 키 충돌 등으로 실패하는 것은 이 시나리오에서 정상이다.
                                // 중요한 것은 최종 적립액이지 개별 호출의 성공 여부가 아니다.
                            }
                        }
                    }
                }
                tasks.forEach { it.get(60, TimeUnit.SECONDS) }

                val balance = Schema.balanceOf(ds, USER_ID)
                val processed = Schema.processedCount(ds)

                if (balance != expectedBalance) {
                    violations++
                    if (samples.size < 5) {
                        samples += "round=%2d  적립액=%6d (기대 %d, 초과 %+d)  처리표시=%3d건"
                            .format(round, balance, expectedBalance, balance - expectedBalance, processed)
                    }
                }
            }
        } finally {
            pool.shutdown()
        }

        println()
        println("=".repeat(78))
        println(" 조건: 고유 메시지 ${UNIQUE_MESSAGES}건을 각각 2번씩 배달(총 ${UNIQUE_MESSAGES * 2}건), 스레드 $THREADS 개, $ROUNDS 라운드")
        println(" 기대: 매 라운드 적립액 = $expectedBalance (고유 ${UNIQUE_MESSAGES}건 x $AMOUNT)")
        println(" 결과: $ROUNDS 라운드 중 $violations 라운드에서 적립액이 틀렸다")
        println("=".repeat(78))
        samples.forEach { println("  $it") }
        println()

        assertEquals(
            0, violations,
            "\n같은 메시지로 포인트가 여러 번 적립됐다.\n" +
                "PointRewardConsumer.consume() 은 처리 이력을 확인하고 있는데도 그렇다.\n" +
                "고칠 곳이 두 군데다. 하나만 고치면 통과하지 않는다.\n"
        )
    }
}

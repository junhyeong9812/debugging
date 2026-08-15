package debugging.lockordering

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import java.sql.SQLException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals

/**
 * 양방향 동시 이체 시나리오.
 *
 * A 가 B 에게 보내는 동시에 B 가 A 에게 보낸다.
 * 서비스에서 흔한 상황이다. 정산일에 상호 정산이 몰리거나, 중고거래에서 두 사람이
 * 서로에게 동시에 송금하거나.
 *
 * 주의해서 볼 것: **돈은 한 푼도 새지 않는다.** 총액은 항상 맞는다.
 * Postgres 가 데드락을 감지해서 한쪽을 통째로 롤백시키기 때문이다.
 * 그래서 이건 정합성 사고가 아니라 **가용성 사고**다. 사용자의 이체가 그냥 실패한다.
 *
 * 데드락 감지를 빨리 보려고 컨테이너의 deadlock_timeout 을 50ms 로 낮췄다 (기본 1s).
 */
class DeadlockTest {

    companion object {
        private const val ROUNDS = 20
        private const val THREADS = 10          // 절반은 A->B, 절반은 B->A
        private const val INITIAL_BALANCE = 1_000_000L
        private const val AMOUNT = 100L
        private const val ACCOUNT_A = 1L
        private const val ACCOUNT_B = 2L
        private const val DEADLOCK_SQLSTATE = "40P01"

        private lateinit var pg: PostgreSQLContainer<*>
        private lateinit var ds: HikariDataSource

        @BeforeAll
        @JvmStatic
        fun setUp() {
            pg = PostgreSQLContainer("postgres:16-alpine")
                .withCommand("postgres", "-c", "deadlock_timeout=50ms")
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
    fun `양방향 동시 이체에서 데드락이 나지 않아야 한다`() {
        val service = TransferService(ds)
        val pool = Executors.newFixedThreadPool(THREADS)
        val deadlocks = AtomicInteger(0)
        val otherFailures = AtomicInteger(0)
        var balanceViolations = 0

        try {
            repeat(ROUNDS) {
                Schema.reset(ds, listOf(ACCOUNT_A, ACCOUNT_B), INITIAL_BALANCE)
                val expectedTotal = INITIAL_BALANCE * 2

                val barrier = CyclicBarrier(THREADS)
                val tasks = (0 until THREADS).map { i ->
                    pool.submit {
                        // 짝수 스레드는 A->B, 홀수 스레드는 B->A
                        val (from, to) = if (i % 2 == 0) ACCOUNT_A to ACCOUNT_B else ACCOUNT_B to ACCOUNT_A
                        barrier.await()
                        try {
                            service.transfer(from, to, AMOUNT)
                        } catch (e: SQLException) {
                            if (e.sqlState == DEADLOCK_SQLSTATE) deadlocks.incrementAndGet()
                            else otherFailures.incrementAndGet()
                        } catch (e: Exception) {
                            val sqlState = (e.cause as? SQLException)?.sqlState
                            if (sqlState == DEADLOCK_SQLSTATE) deadlocks.incrementAndGet()
                            else otherFailures.incrementAndGet()
                        }
                    }
                }
                tasks.forEach { it.get(60, TimeUnit.SECONDS) }

                if (Schema.totalBalance(ds) != expectedTotal) balanceViolations++
            }
        } finally {
            pool.shutdown()
        }

        val attempts = ROUNDS * THREADS

        println()
        println("=".repeat(78))
        println(" 조건: 계좌 2개, 스레드 $THREADS 개가 양방향으로 동시 이체, $ROUNDS 라운드 반복")
        println(" 기대: 데드락 0건, 총액 항상 보존")
        println("-".repeat(78))
        println("  이체 시도                : $attempts")
        println("  총액 불일치 라운드        : $balanceViolations   <- 돈은 새지 않는다")
        println("  기타 실패                : ${otherFailures.get()}")
        println()
        println("  >> 데드락으로 실패한 이체 : ${deadlocks.get()}")
        println("=".repeat(78))
        println()

        // 총액은 먼저 확인한다. 이게 깨지면 훨씬 심각한 문제다.
        assertEquals(0, balanceViolations, "총액이 보존되지 않았다. 데드락보다 심각한 문제다.")

        assertEquals(
            0, deadlocks.get(),
            "\n데드락으로 이체가 ${deadlocks.get()}건 실패했다.\n" +
                "돈이 새지는 않았지만 사용자 입장에서는 이체가 실패한 것이다.\n" +
                "TransferService.transfer() 를 고쳐서 데드락 자체가 생기지 않게 하라.\n" +
                "재시도로 덮는 것은 답이 아니다. 원인을 없애야 한다.\n"
        )
    }
}

package debugging.lostupdate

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
 * 동시 차감 시나리오.
 *
 * 이 테스트가 왜 이렇게 생겼는지 (그냥 스레드를 for 문으로 만들면 안 되는 이유)
 *
 *   - CyclicBarrier 로 전원을 한 지점에 모았다가 동시에 출발시킨다.
 *     그냥 for 문으로 스레드를 만들면 첫 스레드가 이미 끝난 뒤 마지막 스레드가 생성되어
 *     경합 자체가 안 생긴다. 그러면 버그가 있어도 테스트는 통과한다.
 *
 *   - 한 번이 아니라 ROUNDS 번 반복하고 위반 횟수를 센다.
 *     동시성 버그는 확률적으로 나타난다. 1회 통과는 "버그가 없다"의 근거가 되지 못한다.
 *     반대로 100회 중 1회만 깨져도 그건 100% 버그다.
 *
 *   - 최종 잔액 하나만 보지 않고 잔액과 원장 합계를 대조한다.
 *     잔액만 보면 "덜 깎였다"와 "요청이 덜 들어왔다"를 구분할 수 없다.
 */
class LostUpdateTest {

    companion object {
        private const val ROUNDS = 100
        private const val THREADS = 20
        private const val INITIAL_BALANCE = 10_000L
        private const val DEDUCT_AMOUNT = 500L
        private const val USER_ID = 1L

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
                // 스레드 전원이 동시에 커넥션을 잡아야 경합이 생긴다.
                // 풀이 스레드 수보다 작으면 커넥션 대기가 직렬화 역할을 해버린다.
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
    fun `동시 차감 후에도 잔액과 원장 합계가 일치해야 한다`() {
        val service = PointService(ds)
        val pool = Executors.newFixedThreadPool(THREADS)
        val violations = mutableListOf<String>()

        try {
            repeat(ROUNDS) { round ->
                Schema.reset(ds, USER_ID, INITIAL_BALANCE)

                val barrier = CyclicBarrier(THREADS)
                val tasks = (1..THREADS).map {
                    pool.submit {
                        barrier.await()               // 전원 집합, 여기서 동시에 출발
                        try {
                            service.deduct(USER_ID, DEDUCT_AMOUNT)
                        } catch (e: InsufficientPointException) {
                            // 잔액 부족으로 거절되는 것은 정상 동작이다.
                        }
                    }
                }
                tasks.forEach { it.get(30, TimeUnit.SECONDS) }

                val balance = Schema.balanceOf(ds, USER_ID)
                val ledgerSum = Schema.ledgerSumOf(ds, USER_ID)
                val actuallyDeducted = INITIAL_BALANCE - balance

                if (actuallyDeducted != ledgerSum || balance < 0) {
                    violations += "round=%3d  잔액=%6d  실제차감=%6d  원장합계=%6d  (차이 %d)"
                        .format(round, balance, actuallyDeducted, ledgerSum, ledgerSum - actuallyDeducted)
                }
            }
        } finally {
            pool.shutdown()
        }

        println()
        println("=".repeat(78))
        println(" 조건: 초기잔액 $INITIAL_BALANCE, 스레드 $THREADS 개가 각각 $DEDUCT_AMOUNT 차감, $ROUNDS 라운드 반복")
        println(" 기대: 매 라운드 (초기잔액 - 잔액) == 원장합계")
        println(" 결과: $ROUNDS 라운드 중 ${violations.size} 라운드에서 불변식이 깨졌다")
        println("=".repeat(78))
        violations.take(5).forEach { println("  $it") }
        if (violations.size > 5) println("  ... 외 ${violations.size - 5}건")
        println()

        assertEquals(
            0, violations.size,
            "\n원장에는 빠졌다고 적혀있는 금액과 실제로 줄어든 잔액이 다르다.\n" +
                "PointService.deduct() 를 고쳐서 이 테스트를 통과시켜라.\n"
        )
    }
}

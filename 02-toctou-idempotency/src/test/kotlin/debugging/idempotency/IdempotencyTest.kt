package debugging.idempotency

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals

/**
 * 같은 주문에 동시에 결제 요청이 들어오는 시나리오.
 *
 * 현실에서 이런 일이 생기는 경로
 *   - 사용자가 결제 버튼을 빠르게 두 번 누른다
 *   - 응답 타임아웃 후 클라이언트가 재시도한다
 *   - 결제 완료 웹훅이 at-least-once 로 두 번 온다 (게다가 서버 두 대에 각각)
 */
class IdempotencyTest {

    companion object {
        private const val ROUNDS = 100
        private const val THREADS = 20
        private const val ORDER_ID = 1001L
        private const val AMOUNT = 50_000L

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
    fun `같은 주문에 동시 요청이 와도 결제는 한 건만 생겨야 한다`() {
        val service = PaymentService(ds)
        val pool = Executors.newFixedThreadPool(THREADS)
        val violations = mutableListOf<String>()

        try {
            repeat(ROUNDS) { round ->
                Schema.reset(ds)

                val barrier = CyclicBarrier(THREADS)
                val createdCount = AtomicInteger(0)

                val tasks = (1..THREADS).map {
                    pool.submit {
                        barrier.await()
                        if (service.pay(ORDER_ID, AMOUNT)) {
                            createdCount.incrementAndGet()
                        }
                    }
                }
                tasks.forEach { it.get(30, TimeUnit.SECONDS) }

                val rows = Schema.paymentCountOf(ds, ORDER_ID)

                // 두 가지를 함께 본다.
                //   rows        = 실제로 DB 에 몇 건이 생겼나
                //   createdCount = 서비스가 "내가 만들었다"고 답한 횟수
                // 이 둘이 어긋나면 "만들었다고 답했는데 안 만들어졌다"거나 그 반대다.
                if (rows != 1 || createdCount.get() != 1) {
                    violations += "round=%3d  DB 결제행=%2d  생성했다고 응답한 횟수=%2d"
                        .format(round, rows, createdCount.get())
                }
            }
        } finally {
            pool.shutdown()
        }

        println()
        println("=".repeat(78))
        println(" 조건: 같은 주문($ORDER_ID)에 스레드 $THREADS 개가 동시 결제 요청, $ROUNDS 라운드 반복")
        println(" 기대: 매 라운드 결제행 1건, 생성 응답 1회")
        println(" 결과: $ROUNDS 라운드 중 ${violations.size} 라운드에서 불변식이 깨졌다")
        println("=".repeat(78))
        violations.take(5).forEach { println("  $it") }
        if (violations.size > 5) println("  ... 외 ${violations.size - 5}건")
        println()

        assertEquals(
            0, violations.size,
            "\n한 주문에 결제가 여러 건 생겼다.\n" +
                "PaymentService.pay() 는 이미 결제가 있는지 먼저 확인하고 있는데도 그렇다.\n" +
                "왜 그 확인이 통하지 않는지 설명할 수 있어야 한다.\n"
        )
    }
}

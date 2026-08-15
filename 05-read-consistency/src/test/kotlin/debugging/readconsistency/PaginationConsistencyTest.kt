package debugging.readconsistency

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals

/**
 * 읽는 동안 새 데이터가 계속 들어오는 시나리오.
 *
 * 정산 리포트를 훑는 동안에도 결제는 계속 발생한다. 서비스를 멈추고 리포트를 뽑지는 않으니까.
 *
 * 검증하는 것 두 가지
 *   1. 수집된 ID 에 중복이 없다 (있으면 금액이 부풀려진다)
 *   2. 조회 시작 시점에 이미 존재하던 건은 하나도 빠지지 않았다
 *
 * 조회 중에 새로 들어온 건이 포함되는 것은 문제 삼지 않는다. 그건 정책의 문제지 버그가 아니다.
 */
class PaginationConsistencyTest {

    companion object {
        private const val ROUNDS = 5
        private const val PRELOADED = 2_000
        private const val PAGE_SIZE = 20
        private const val MERCHANT_ID = 7L
        private const val AMOUNT = 10_000L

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
                maximumPoolSize = 8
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
    fun `조회 중 데이터가 들어와도 중복이나 누락이 없어야 한다`() {
        val service = ReportService(ds)
        val writerPool = Executors.newSingleThreadExecutor()

        var totalDuplicates = 0
        var totalMissing = 0
        val samples = mutableListOf<String>()

        try {
            repeat(ROUNDS) { round ->
                Schema.reset(ds)
                Schema.insertMany(ds, PRELOADED, MERCHANT_ID, AMOUNT)

                // 조회를 시작하는 시점의 스냅샷. 이 이하의 ID 는 전부 수집되어야 한다.
                val maxIdAtStart = Schema.maxId(ds)
                val expected = (1L..maxIdAtStart).toSet()

                // 리포트를 읽는 동안 결제가 계속 들어온다
                val keepWriting = AtomicBoolean(true)
                val writer = writerPool.submit {
                    while (keepWriting.get()) {
                        Schema.insert(ds, MERCHANT_ID, AMOUNT)
                        Thread.sleep(1)
                    }
                }

                val collected = service.fetchAllIds(PAGE_SIZE)

                keepWriting.set(false)
                writer.get(30, TimeUnit.SECONDS)

                val duplicates = collected.size - collected.toSet().size
                val missing = expected - collected.toSet()

                totalDuplicates += duplicates
                totalMissing += missing.size

                samples += "round=%d  수집=%5d건  중복=%4d건  누락=%4d건  (시작 시점 %d건)"
                    .format(round, collected.size, duplicates, missing.size, expected.size)
            }
        } finally {
            writerPool.shutdown()
        }

        println()
        println("=".repeat(78))
        println(" 조건: 기존 $PRELOADED 건을 페이지 $PAGE_SIZE 개씩 훑는 동안 1ms 마다 새 건이 들어옴")
        println(" 기대: 중복 0건, 누락 0건")
        println("-".repeat(78))
        samples.forEach { println("  $it") }
        println("-".repeat(78))
        println("  >> 총 중복 ${totalDuplicates}건, 총 누락 ${totalMissing}건")
        println("=".repeat(78))
        println()

        assertEquals(
            0, totalDuplicates + totalMissing,
            "\n리포트에 중복 ${totalDuplicates}건, 누락 ${totalMissing}건이 있다.\n" +
                "중복은 정산 금액을 부풀리고 누락은 정산 금액을 깎는다. 둘 다 돈 문제다.\n" +
                "ReportService.fetchAllIds() 를 고쳐라.\n"
        )
    }
}

package debugging.partialfailure

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import kotlin.test.assertEquals

/**
 * 부분 실패 시나리오.
 *
 * 다른 박스와 달리 **스레드가 하나다.** 동시성 문제가 아니다.
 * 순차 처리 중에 프로세스가 죽는 것만으로도 시스템은 얼마든지 어긋날 수 있다.
 *
 * 검증하는 것: PG 에서 돈이 빠져나간 건 전부를 우리 DB 만 보고 찾아낼 수 있는가.
 * 상태가 PENDING 이든 CONFIRMED 이든 상관없다. **흔적이 있기만 하면 된다.**
 * 흔적이 있으면 배치가 찾아내 복구하거나 취소할 수 있고, 없으면 고객이 전화할 때까지 아무도 모른다.
 */
class PartialFailureTest {

    companion object {
        private const val ORDER_COUNT = 300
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
    fun `처리 도중 죽어도 PG 승인 건은 전부 DB에서 추적 가능해야 한다`() {
        Schema.reset(ds)

        val gateway = FakePaymentGateway()
        gateway.reset()

        // 3건에 1건 꼴로 PG 승인 직후에 죽는다. 랜덤이 아니라 결정적이다.
        val crashPoint = CrashPoint { orderId -> orderId % 3 == 0L }
        val service = OrderPaymentService(ds, gateway, crashPoint)

        var crashed = 0
        (1..ORDER_COUNT).forEach { orderId ->
            try {
                service.pay(orderId.toLong(), AMOUNT)
            } catch (e: SimulatedCrashException) {
                crashed++   // 실제 운영에서는 여기서 프로세스가 사라진다. 아무도 안 잡아준다.
            }
        }

        val approvedByPg = gateway.approvals.keys           // 돈이 실제로 빠진 주문들
        val knownToUs = Schema.knownOrderIds(ds)            // 우리 DB 가 아는 주문들
        val orphans = approvedByPg - knownToUs              // 돈은 빠졌는데 우리는 모르는 건

        println()
        println("=".repeat(78))
        println(" 조건: 주문 $ORDER_COUNT 건 순차 처리, 3건 중 1건은 PG 승인 직후 프로세스가 죽음")
        println(" 기대: 죽더라도 PG 승인 건 전부가 DB 에 흔적을 남긴다")
        println("-".repeat(78))
        println("  PG 가 승인한 건 (돈이 빠짐)      : ${approvedByPg.size}")
        println("  우리 DB 가 아는 건               : ${knownToUs.size}")
        println("     - CONFIRMED                  : ${Schema.countByStatus(ds, "CONFIRMED")}")
        println("     - PENDING                    : ${Schema.countByStatus(ds, "PENDING")}")
        println("  처리 중 죽은 건                  : $crashed")
        println()
        println("  >> 돈은 빠졌는데 우리가 모르는 건 : ${orphans.size}")
        println("=".repeat(78))
        if (orphans.isNotEmpty()) {
            println("  예시 주문번호: ${orphans.sorted().take(10)}")
            println("  이 건들은 DB 를 아무리 조회해도 나오지 않는다. 조회할 근거 자체가 없다.")
        }
        println()

        assertEquals(
            0, orphans.size,
            "\nPG 에서 돈이 빠져나갔는데 우리 DB 에 흔적이 하나도 없는 건이 ${orphans.size}건 있다.\n" +
                "이 건들은 자동 복구도, 대사 배치도, CS 조회도 불가능하다.\n" +
                "OrderPaymentService.pay() 를 고쳐서 어떤 지점에서 죽더라도 흔적이 남게 하라.\n"
        )
    }
}

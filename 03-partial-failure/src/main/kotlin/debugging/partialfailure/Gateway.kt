package debugging.partialfailure

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

/** 프로세스가 그 자리에서 죽었다고 가정하기 위한 예외. */
class SimulatedCrashException(message: String) : RuntimeException(message)

/**
 * 외부 결제사(PG) 흉내.
 *
 * 중요한 성질: **이쪽 기록은 우리가 롤백할 수 없다.**
 * approve() 가 성공하면 고객 카드에서 돈이 빠져나간 것이고,
 * 우리 쪽 트랜잭션이 뭘 하든 그 사실은 되돌아가지 않는다.
 *
 * 이 박스가 다루는 것이 정확히 그 지점이다.
 * DB 트랜잭션은 우리 DB만 되돌린다. 외부 세계는 안 되돌아간다.
 */
class FakePaymentGateway {
    private val seq = AtomicLong(1)

    /** PG 쪽에 남은 승인 기록. 우리 DB 와 대조할 기준이다. */
    val approvals: MutableMap<Long, String> = ConcurrentHashMap()

    fun approve(orderId: Long, amount: Long): String {
        val approvalNo = "APV-%08d".format(seq.getAndIncrement())
        approvals[orderId] = approvalNo
        return approvalNo
    }

    fun reset() {
        approvals.clear()
    }
}

/**
 * "여기서 프로세스가 죽는다"를 결정적으로 재현하기 위한 장치.
 * 랜덤을 쓰지 않는다. 같은 입력이면 같은 지점에서 항상 죽어야 재현 가능한 실험이 된다.
 */
class CrashPoint(private val shouldCrash: (Long) -> Boolean) {
    fun maybeCrash(orderId: Long, where: String) {
        if (shouldCrash(orderId)) {
            throw SimulatedCrashException("주문 $orderId 처리 중 $where 에서 프로세스가 죽었다")
        }
    }
}

object Schema {

    val DDL = """
        DROP TABLE IF EXISTS payments;

        CREATE TABLE payments (
            payment_id  BIGSERIAL PRIMARY KEY,
            order_id    BIGINT      NOT NULL UNIQUE,
            amount      BIGINT      NOT NULL,
            status      TEXT        NOT NULL,   -- PENDING | CONFIRMED
            approval_no TEXT,
            created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
        );
    """.trimIndent()

    fun create(dataSource: DataSource) {
        dataSource.connection.use { conn -> conn.createStatement().use { it.execute(DDL) } }
    }

    fun reset(dataSource: DataSource) {
        dataSource.connection.use { conn ->
            conn.createStatement().use { it.execute("TRUNCATE payments RESTART IDENTITY") }
        }
    }

    /** DB 가 알고 있는 주문 번호 전체. 상태가 무엇이든 "흔적이 있다"로 친다. */
    fun knownOrderIds(dataSource: DataSource): Set<Long> =
        dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT order_id FROM payments").use { ps ->
                ps.executeQuery().use { rs ->
                    buildSet { while (rs.next()) add(rs.getLong(1)) }
                }
            }
        }

    fun countByStatus(dataSource: DataSource, status: String): Int =
        dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT count(*) FROM payments WHERE status = ?").use { ps ->
                ps.setString(1, status)
                ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
            }
        }
}

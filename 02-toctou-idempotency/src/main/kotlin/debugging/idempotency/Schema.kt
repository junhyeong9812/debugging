package debugging.idempotency

import javax.sql.DataSource

/**
 * 이 박스가 쓰는 테이블.
 *
 * 불변식: 한 주문에 대한 결제 레코드는 최대 1건이다.
 *
 *     SELECT count(*) FROM payments WHERE order_id = ?   ->   0 또는 1
 *
 * 참고: 이 박스에서는 Schema 도 고칠 수 있는 대상이다.
 * 방어를 애플리케이션 코드에만 둘지, 테이블 제약으로 내릴지가 이 문제의 핵심이기 때문이다.
 */
object Schema {

    val DDL = """
        DROP TABLE IF EXISTS payments;

        CREATE TABLE payments (
            payment_id BIGSERIAL PRIMARY KEY,
            order_id   BIGINT      NOT NULL,
            amount     BIGINT      NOT NULL,
            created_at TIMESTAMPTZ NOT NULL DEFAULT now()
        );
    """.trimIndent()

    fun create(dataSource: DataSource) {
        dataSource.connection.use { conn ->
            conn.createStatement().use { it.execute(DDL) }
        }
    }

    fun reset(dataSource: DataSource) {
        dataSource.connection.use { conn ->
            conn.createStatement().use { it.execute("TRUNCATE payments RESTART IDENTITY") }
        }
    }

    fun paymentCountOf(dataSource: DataSource, orderId: Long): Int =
        dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT count(*) FROM payments WHERE order_id = ?").use { ps ->
                ps.setLong(1, orderId)
                ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
            }
        }
}

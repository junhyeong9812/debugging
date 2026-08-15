package debugging.idempotency

import javax.sql.DataSource

/**
 * [정답] UNIQUE 제약을 추가한 버전.
 *
 * 바뀐 것은 인덱스 한 줄이다. 이 한 줄이 방어의 본체다.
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

        -- 이 한 줄이 이 문제의 답이다.
        -- 애플리케이션이 아니라 DB 가 "한 주문에 결제는 하나"를 판정하게 만든다.
        -- 동시에 들어온 N 개의 INSERT 중 정확히 하나만 성공하고 나머지는 충돌한다.
        CREATE UNIQUE INDEX ux_payments_order_id ON payments (order_id);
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

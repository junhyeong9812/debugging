package debugging.idempotency

import javax.sql.DataSource

/**
 * [정답] 사전 조회를 버리고 DB 제약이 판정하게 한 버전.
 *
 * 자세한 이유는 EXPLANATION.md 참고.
 */
class PaymentService(private val dataSource: DataSource) {

    fun pay(orderId: Long, amount: Long): Boolean {
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                // 조회하지 않고 바로 INSERT 를 시도한다.
                // ON CONFLICT DO NOTHING 은 UNIQUE 위반이 나면 조용히 넘어간다.
                //
                // 핵심은 "판정을 누가 하느냐"다.
                // 사전 조회는 조회와 INSERT 사이가 원자적이지 않아 판정 근거가 될 수 없다.
                // UNIQUE 인덱스는 INSERT 그 순간에 원자적으로 판정한다.
                val inserted = conn.prepareStatement(
                    """
                    INSERT INTO payments (order_id, amount)
                    VALUES (?, ?)
                    ON CONFLICT (order_id) DO NOTHING
                    """.trimIndent()
                ).use { ps ->
                    ps.setLong(1, orderId)
                    ps.setLong(2, amount)
                    ps.executeUpdate()
                }

                conn.commit()

                // affected rows 가 판정 결과다.
                // 1 이면 내가 만든 것, 0 이면 이미 있던 것.
                return inserted == 1
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
    }
}

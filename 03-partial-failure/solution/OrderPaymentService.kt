package debugging.partialfailure

import javax.sql.DataSource

/**
 * [정답] 승인 전에 흔적을 먼저 남기는(write-ahead) 버전.
 *
 * 자세한 이유는 EXPLANATION.md 참고.
 */
class OrderPaymentService(
    private val dataSource: DataSource,
    private val gateway: FakePaymentGateway,
    private val crashPoint: CrashPoint,
) {

    fun pay(orderId: Long, amount: Long) {
        // === Tx1. 되돌릴 수 없는 일을 하기 "전에" 의도를 먼저 커밋한다 ===
        //
        // 이 커밋이 이 설계의 전부다.
        // 외부 승인은 우리가 롤백할 수 없으므로, 승인하기 전에 "이 주문을 승인하러 간다"는
        // 사실을 내구성 있게 남겨야 한다. 그래야 그 다음 어디서 죽더라도 흔적이 남는다.
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                conn.prepareStatement(
                    """
                    INSERT INTO payments (order_id, amount, status)
                    VALUES (?, ?, 'PENDING')
                    ON CONFLICT (order_id) DO NOTHING
                    """.trimIndent()
                ).use { ps ->
                    ps.setLong(1, orderId)
                    ps.setLong(2, amount)
                    ps.executeUpdate()
                }
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
        // 여기서 죽으면: PENDING 만 남고 PG 승인은 없다.
        //   -> 대사 배치가 PG 에 조회해보고 승인이 없으면 그냥 정리하면 된다. 안전한 실패다.

        // === 되돌릴 수 없는 구간 ===
        val approvalNo = gateway.approve(orderId, amount)

        crashPoint.maybeCrash(orderId, "PG 승인 직후")
        // 여기서 죽으면: PENDING 이 남아 있고 PG 에는 승인이 있다.
        //   -> 대사 배치가 PENDING 을 훑어 PG 에 조회하고, 승인이 있으면 CONFIRMED 로 올리거나
        //      주문이 성립 못 했으면 취소한다. **찾을 수 있으므로 복구가 가능하다.**

        // === Tx2. 결과를 확정한다 ===
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                conn.prepareStatement(
                    """
                    UPDATE payments
                       SET status = 'CONFIRMED', approval_no = ?
                     WHERE order_id = ?
                       AND status = 'PENDING'
                    """.trimIndent()
                ).use { ps ->
                    ps.setString(1, approvalNo)
                    ps.setLong(2, orderId)
                    ps.executeUpdate()
                }
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
    }

    /**
     * 대사(복구) 경로. PENDING 으로 남은 건을 PG 에 조회해 확정하거나 취소한다.
     *
     * 이 메서드가 존재할 수 있는 이유가 PENDING 흔적이 남기 때문이다.
     * 흔적이 없으면 이런 배치를 짜고 싶어도 조회할 대상 자체가 없다.
     *
     * `WHERE status = 'PENDING'` 조건이 재시도의 멱등성을 보장한다.
     * 이미 CONFIRMED 인 건은 몇 번을 돌려도 다시 처리되지 않는다.
     */
    fun reconcilePending(): Int {
        val pendingOrders = dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT order_id FROM payments WHERE status = 'PENDING'").use { ps ->
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
            }
        }

        var repaired = 0
        pendingOrders.forEach { orderId ->
            val approvalNo = gateway.approvals[orderId] ?: return@forEach
            dataSource.connection.use { conn ->
                conn.prepareStatement(
                    "UPDATE payments SET status = 'CONFIRMED', approval_no = ? WHERE order_id = ? AND status = 'PENDING'"
                ).use { ps ->
                    ps.setString(1, approvalNo)
                    ps.setLong(2, orderId)
                    if (ps.executeUpdate() == 1) repaired++
                }
            }
        }
        return repaired
    }
}

package debugging.idempotency

import javax.sql.DataSource

/**
 * 주문에 대한 결제 레코드를 생성한다.
 *
 * 요구사항
 *   1. 한 주문에는 결제가 한 번만 생성되어야 한다.
 *   2. 이미 결제된 주문에 다시 요청이 오면 조용히 넘어간다 (재요청은 정상이다).
 *   3. 새로 생성했으면 true, 이미 있었으면 false 를 반환한다.
 *
 * 결제 버튼 중복 클릭과 클라이언트 재시도를 막으려고 "먼저 조회해서 있으면 넘어간다"를 넣었다.
 * QA 에서 버튼을 아무리 빠르게 여러 번 눌러도 결제는 한 건만 생겼다.
 *
 * 배포 후, 결제 완료 웹훅이 몰린 날에 한 주문에 결제가 3건 찍힌 건이 발견됐다.
 *
 * TODO(box-02): 테스트를 먼저 돌려서 증상을 확인하라.
 *               이 클래스만 고쳐도 되고, Schema.kt 를 같이 고쳐도 된다.
 *               "어디에서 막을 것인가"가 이 문제의 핵심이다.
 */
class PaymentService(private val dataSource: DataSource) {

    fun pay(orderId: Long, amount: Long): Boolean {
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                // 1) 이미 이 주문에 결제가 있는지 확인한다
                val existing = conn.prepareStatement(
                    "SELECT count(*) FROM payments WHERE order_id = ?"
                ).use { ps ->
                    ps.setLong(1, orderId)
                    ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
                }

                // 2) 있으면 아무것도 하지 않는다
                if (existing > 0) {
                    conn.commit()
                    return false
                }

                // 3) 없으면 만든다
                conn.prepareStatement(
                    "INSERT INTO payments (order_id, amount) VALUES (?, ?)"
                ).use { ps ->
                    ps.setLong(1, orderId)
                    ps.setLong(2, amount)
                    ps.executeUpdate()
                }

                conn.commit()
                return true
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
    }
}

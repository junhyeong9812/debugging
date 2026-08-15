package debugging.partialfailure

import javax.sql.DataSource

/**
 * 주문을 결제한다. 외부 PG 에 승인을 요청하고, 성공하면 우리 DB 에 결제를 기록한다.
 *
 * 요구사항
 *   1. PG 승인이 성공하면 그 사실이 우리 시스템에 기록되어야 한다.
 *   2. 처리 도중 어디서 끊기더라도, **PG 에서 돈이 빠져나간 건은 우리가 알 수 있어야 한다.**
 *      (모르면 고객이 문의할 때까지 아무도 모른다)
 *
 * 이 코드는 정상 경로에서 완벽하게 동작한다. 테스트도 전부 통과했다.
 *
 * 배포 후 CS 로 문의가 들어온다.
 *   "결제는 됐다고 문자가 왔는데 주문 내역에 아무것도 없어요."
 * 확인해보니 우리 DB 에는 그 주문에 대한 기록이 아예 없었다. 조회할 근거조차 없었다.
 *
 * TODO(box-03): 테스트를 먼저 돌려서 몇 건이나 새는지 확인하라.
 *               이 박스는 동시성 문제가 아니다. 스레드는 하나뿐이다.
 *               "중간에 끊기면 무엇이 남는가"만 생각하면 된다.
 */
class OrderPaymentService(
    private val dataSource: DataSource,
    private val gateway: FakePaymentGateway,
    private val crashPoint: CrashPoint,
) {

    fun pay(orderId: Long, amount: Long) {
        // 1) 외부 PG 에 승인을 요청한다. 성공하면 고객 카드에서 돈이 빠진다.
        val approvalNo = gateway.approve(orderId, amount)

        // 2) 여기서 프로세스가 죽을 수 있다 (배포, OOM, 인스턴스 교체, 네트워크 단절)
        crashPoint.maybeCrash(orderId, "PG 승인 직후")

        // 3) 우리 DB 에 기록한다
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                conn.prepareStatement(
                    """
                    INSERT INTO payments (order_id, amount, status, approval_no)
                    VALUES (?, ?, 'CONFIRMED', ?)
                    """.trimIndent()
                ).use { ps ->
                    ps.setLong(1, orderId)
                    ps.setLong(2, amount)
                    ps.setString(3, approvalNo)
                    ps.executeUpdate()
                }
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
    }
}

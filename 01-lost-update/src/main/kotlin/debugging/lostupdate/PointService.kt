package debugging.lostupdate

import javax.sql.DataSource

class InsufficientPointException(message: String) : RuntimeException(message)

/**
 * 주문 결제 시 사용자의 보유 포인트를 차감한다.
 *
 * 요구사항
 *   1. 보유 포인트가 부족하면 차감하지 않고 InsufficientPointException 을 던진다.
 *   2. 차감에 성공하면 point_ledger 에 사용 내역을 남긴다.
 *   3. 잔액과 원장은 항상 일치해야 한다 (Schema 의 불변식 참고).
 *
 * 코드 리뷰에서는 아무도 이상한 점을 찾지 못했고, 단위 테스트도 전부 통과했다.
 * 배포 후 정산 담당자가 "원장에 찍힌 사용액과 실제로 빠진 포인트가 안 맞는다"고 제보했다.
 *
 * TODO(box-01): 테스트를 먼저 돌려서 증상을 눈으로 확인하라.
 *               그 다음 이 클래스를 고쳐서 테스트를 통과시켜라.
 *               답을 보기 전에 최소 한 번은 스스로 가설을 세워볼 것.
 */
class PointService(private val dataSource: DataSource) {

    fun deduct(userId: Long, amount: Long) {
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                // 1) 현재 잔액을 읽는다
                val balance = conn.prepareStatement(
                    "SELECT point_balance FROM users WHERE user_id = ?"
                ).use { ps ->
                    ps.setLong(1, userId)
                    ps.executeQuery().use { rs ->
                        check(rs.next()) { "사용자 없음: $userId" }
                        rs.getLong(1)
                    }
                }

                // 2) 충분한지 확인한다
                if (balance < amount) {
                    throw InsufficientPointException(
                        "보유 포인트 부족: 보유=$balance, 요청=$amount"
                    )
                }

                // 3) 차감한 값으로 갱신한다
                conn.prepareStatement(
                    "UPDATE users SET point_balance = ? WHERE user_id = ?"
                ).use { ps ->
                    ps.setLong(1, balance - amount)
                    ps.setLong(2, userId)
                    ps.executeUpdate()
                }

                // 4) 사용 내역을 남긴다
                conn.prepareStatement(
                    "INSERT INTO point_ledger (user_id, amount) VALUES (?, ?)"
                ).use { ps ->
                    ps.setLong(1, userId)
                    ps.setLong(2, amount)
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

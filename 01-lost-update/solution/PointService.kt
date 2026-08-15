package debugging.lostupdate

import javax.sql.DataSource

class InsufficientPointException(message: String) : RuntimeException(message)

/**
 * [정답] 조건부 UPDATE 로 고친 버전.
 *
 * 바뀐 것은 3단계 하나뿐이다. 자세한 이유는 EXPLANATION.md 참고.
 */
class PointService(private val dataSource: DataSource) {

    fun deduct(userId: Long, amount: Long) {
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                // 판정과 갱신을 한 문장으로 합친다.
                // point_balance = point_balance - ? 로 "빼기"를 DB 가 계산하게 하고,
                // WHERE 에 point_balance >= ? 를 넣어 잔액 검사까지 같은 문장 안에서 하게 한다.
                //
                // 이 UPDATE 는 행 락을 잡고 실행되며, 앞선 트랜잭션이 커밋한 최신 값을 읽는다
                // (UPDATE 는 스냅샷이 아니라 current read 를 한다).
                // 따라서 두 트랜잭션이 같은 값을 읽고 각자 빼는 상황이 원천적으로 생기지 않는다.
                val updated = conn.prepareStatement(
                    """
                    UPDATE users
                       SET point_balance = point_balance - ?
                     WHERE user_id = ?
                       AND point_balance >= ?
                    """.trimIndent()
                ).use { ps ->
                    ps.setLong(1, amount)
                    ps.setLong(2, userId)
                    ps.setLong(3, amount)
                    ps.executeUpdate()
                }

                // affected rows 가 판정 결과다.
                // 0 이면 조건(잔액 충분)이 안 맞아서 갱신이 안 된 것이므로 부족으로 처리한다.
                if (updated == 0) {
                    throw InsufficientPointException("보유 포인트 부족: 요청=$amount")
                }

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

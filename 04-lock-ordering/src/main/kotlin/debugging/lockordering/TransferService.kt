package debugging.lockordering

import java.sql.Connection
import javax.sql.DataSource

object Schema {

    val DDL = """
        DROP TABLE IF EXISTS accounts;

        CREATE TABLE accounts (
            account_id BIGINT PRIMARY KEY,
            balance    BIGINT NOT NULL
        );
    """.trimIndent()

    fun create(dataSource: DataSource) {
        dataSource.connection.use { conn -> conn.createStatement().use { it.execute(DDL) } }
    }

    fun reset(dataSource: DataSource, accountIds: List<Long>, initialBalance: Long) {
        dataSource.connection.use { conn ->
            conn.createStatement().use { it.execute("DELETE FROM accounts") }
            conn.prepareStatement("INSERT INTO accounts (account_id, balance) VALUES (?, ?)").use { ps ->
                accountIds.forEach { id ->
                    ps.setLong(1, id)
                    ps.setLong(2, initialBalance)
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        }
    }

    fun totalBalance(dataSource: DataSource): Long =
        dataSource.connection.use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT COALESCE(SUM(balance), 0) FROM accounts").use { rs ->
                    rs.next(); rs.getLong(1)
                }
            }
        }
}

class InsufficientBalanceException(message: String) : RuntimeException(message)

/**
 * 계좌 간 이체.
 *
 * 요구사항
 *   1. 출금 계좌의 잔액이 부족하면 이체하지 않는다.
 *   2. 이체 전후로 전체 계좌 잔액의 합은 변하지 않는다.
 *   3. 두 계좌를 함께 다루므로 다른 이체가 끼어들지 못하게 잠근 뒤 처리한다.
 *
 * 두 계좌를 모두 `FOR UPDATE` 로 잠그기 때문에 동시성은 안전하다고 판단했다.
 * 실제로 테스트에서 잔액 합계는 언제나 정확했다.
 *
 * 그런데 운영에서 이체 실패 알람이 간헐적으로 뜬다.
 * 로그를 보면 `ERROR: deadlock detected (SQLSTATE 40P01)`.
 * 돈이 새지는 않았는데 사용자 이체가 그냥 실패한다. 재시도하면 대개 성공한다.
 *
 * TODO(box-04): 테스트를 먼저 돌려서 실패 건수를 확인하라.
 *               힌트 하나만: 두 계좌를 "어떤 순서로" 잠그는지 보라.
 */
class TransferService(private val dataSource: DataSource) {

    fun transfer(fromId: Long, toId: Long, amount: Long) {
        require(fromId != toId) { "같은 계좌로는 이체할 수 없다" }

        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                // 1) 출금 계좌를 잠그고 잔액을 읽는다
                val fromBalance = lockAndRead(conn, fromId)

                // 2) 입금 계좌를 잠근다
                lockAndRead(conn, toId)

                if (fromBalance < amount) {
                    throw InsufficientBalanceException("잔액 부족: 계좌=$fromId, 보유=$fromBalance, 요청=$amount")
                }

                // 3) 옮긴다
                addBalance(conn, fromId, -amount)
                addBalance(conn, toId, amount)

                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
    }

    private fun lockAndRead(conn: Connection, accountId: Long): Long =
        conn.prepareStatement("SELECT balance FROM accounts WHERE account_id = ? FOR UPDATE").use { ps ->
            ps.setLong(1, accountId)
            ps.executeQuery().use { rs ->
                check(rs.next()) { "계좌 없음: $accountId" }
                rs.getLong(1)
            }
        }

    private fun addBalance(conn: Connection, accountId: Long, delta: Long) {
        conn.prepareStatement("UPDATE accounts SET balance = balance + ? WHERE account_id = ?").use { ps ->
            ps.setLong(1, delta)
            ps.setLong(2, accountId)
            ps.executeUpdate()
        }
    }
}

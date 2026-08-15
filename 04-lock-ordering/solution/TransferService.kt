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
 * [정답] 잠금 순서를 계좌 ID 오름차순으로 고정한 버전.
 *
 * 자세한 이유는 EXPLANATION.md 참고.
 */
class TransferService(private val dataSource: DataSource) {

    fun transfer(fromId: Long, toId: Long, amount: Long) {
        require(fromId != toId) { "같은 계좌로는 이체할 수 없다" }

        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                // 핵심은 이 두 줄이다.
                //
                // 잠글 대상을 "이체 방향"이 아니라 "계좌 ID 순서"로 정한다.
                // A->B 이든 B->A 이든 항상 작은 ID 를 먼저 잠근다.
                // 모든 트랜잭션이 같은 순서로 잠그면 순환 대기가 만들어지지 않고,
                // 순환이 없으면 데드락도 없다.
                //
                // 정렬 기준은 무엇이든 상관없다. 전역적으로 일관되기만 하면 된다.
                val first = minOf(fromId, toId)
                val second = maxOf(fromId, toId)

                lockAndRead(conn, first)
                lockAndRead(conn, second)

                // 잔액 확인은 잠근 뒤에 다시 읽어서 한다.
                val fromBalance = readBalance(conn, fromId)
                if (fromBalance < amount) {
                    throw InsufficientBalanceException("잔액 부족: 계좌=$fromId, 보유=$fromBalance, 요청=$amount")
                }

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

    private fun readBalance(conn: Connection, accountId: Long): Long =
        conn.prepareStatement("SELECT balance FROM accounts WHERE account_id = ?").use { ps ->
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

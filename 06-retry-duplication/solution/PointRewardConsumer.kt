package debugging.retryduplication

import javax.sql.DataSource

object Schema {

    val DDL = """
        DROP TABLE IF EXISTS processed_messages;
        DROP TABLE IF EXISTS users;

        CREATE TABLE users (
            user_id       BIGINT PRIMARY KEY,
            point_balance BIGINT NOT NULL
        );

        CREATE TABLE processed_messages (
            message_id   TEXT PRIMARY KEY,
            processed_at TIMESTAMPTZ NOT NULL DEFAULT now()
        );
    """.trimIndent()

    fun create(dataSource: DataSource) {
        dataSource.connection.use { conn -> conn.createStatement().use { it.execute(DDL) } }
    }

    fun reset(dataSource: DataSource, userId: Long) {
        dataSource.connection.use { conn ->
            conn.createStatement().use { st ->
                st.execute("DELETE FROM processed_messages")
                st.execute("DELETE FROM users")
            }
            conn.prepareStatement("INSERT INTO users (user_id, point_balance) VALUES (?, 0)").use { ps ->
                ps.setLong(1, userId)
                ps.executeUpdate()
            }
        }
    }

    fun balanceOf(dataSource: DataSource, userId: Long): Long =
        dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT point_balance FROM users WHERE user_id = ?").use { ps ->
                ps.setLong(1, userId)
                ps.executeQuery().use { rs -> check(rs.next()); rs.getLong(1) }
            }
        }

    fun processedCount(dataSource: DataSource): Int =
        dataSource.connection.use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT count(*) FROM processed_messages").use { rs -> rs.next(); rs.getInt(1) }
            }
        }
}

/**
 * [정답] 처리 표시를 "먼저", 그리고 적립과 "같은 트랜잭션"에서 하는 버전.
 *
 * 자세한 이유는 EXPLANATION.md 참고.
 */
class PointRewardConsumer(private val dataSource: DataSource) {

    fun consume(messageId: String, userId: Long, amount: Long) {
        dataSource.connection.use { conn ->
            // 고친 곳 (2) 처리 표시와 적립이 같은 트랜잭션 안에 있다.
            // 나뉘어 있으면 그 사이에서 죽었을 때 "적립은 됐는데 표시는 안 된" 상태가 남고,
            // 재시도가 그걸 새 메시지로 보고 또 적립한다.
            conn.autoCommit = false
            try {
                // 고친 곳 (1) 조회하지 않고 바로 INSERT 를 시도한다.
                // PRIMARY KEY 가 "이 메시지를 처리할 권리"를 정확히 하나에게만 준다.
                // 조회로 확인하면 조회와 적립 사이에 다른 워커가 끼어든다.
                val claimed = conn.prepareStatement(
                    "INSERT INTO processed_messages (message_id) VALUES (?) ON CONFLICT DO NOTHING"
                ).use { ps ->
                    ps.setString(1, messageId)
                    ps.executeUpdate()
                }

                // 0 이면 다른 누군가가 이미 이 메시지를 가져갔다는 뜻이다.
                if (claimed == 0) {
                    conn.commit()
                    return
                }

                conn.prepareStatement(
                    "UPDATE users SET point_balance = point_balance + ? WHERE user_id = ?"
                ).use { ps ->
                    ps.setLong(1, amount)
                    ps.setLong(2, userId)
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

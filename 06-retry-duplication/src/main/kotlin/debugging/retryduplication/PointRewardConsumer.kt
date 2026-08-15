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
 * 주문 완료 메시지를 받아 사용자에게 포인트를 적립하는 컨슈머.
 *
 * 요구사항
 *   1. 메시지 하나당 포인트는 정확히 한 번만 적립된다.
 *   2. 큐는 at-least-once 라서 같은 메시지가 두 번 이상 올 수 있다. 그래도 1번을 지켜야 한다.
 *
 * 그래서 `processed_messages` 테이블에 처리 이력을 남기고, 처리 전에 확인하도록 만들었다.
 * 로컬에서 같은 메시지를 열 번 넣어봐도 적립은 한 번만 됐다.
 *
 * 배포 후 이벤트 기간에 포인트가 과다 적립됐다는 정산 리포트가 올라온다.
 * 적립 합계가 주문 건수보다 많다. 어떤 사용자는 같은 주문으로 세 번 적립받았다.
 *
 * 참고: 적립 UPDATE 는 `point_balance = point_balance + ?` 형태라 그 자체는 원자적이다.
 *       이 박스는 잔액 갱신 방식의 문제가 아니다. 01번과 헷갈리지 마라.
 *
 * TODO(box-06): 테스트를 먼저 돌려서 얼마나 초과 적립되는지 확인하라.
 *               고칠 것이 두 군데다. 하나만 고치면 테스트가 통과하지 않는다.
 */
class PointRewardConsumer(private val dataSource: DataSource) {

    fun consume(messageId: String, userId: Long, amount: Long) {
        // 1) 이미 처리한 메시지인지 확인한다
        val alreadyProcessed = dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT count(*) FROM processed_messages WHERE message_id = ?").use { ps ->
                ps.setString(1, messageId)
                ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) > 0 }
            }
        }
        if (alreadyProcessed) return

        // 2) 포인트를 적립한다
        dataSource.connection.use { conn ->
            conn.prepareStatement("UPDATE users SET point_balance = point_balance + ? WHERE user_id = ?").use { ps ->
                ps.setLong(1, amount)
                ps.setLong(2, userId)
                ps.executeUpdate()
            }
        }

        // 3) 처리했다고 표시한다
        dataSource.connection.use { conn ->
            conn.prepareStatement("INSERT INTO processed_messages (message_id) VALUES (?)").use { ps ->
                ps.setString(1, messageId)
                ps.executeUpdate()
            }
        }
    }
}

package debugging.lostupdate

import javax.sql.DataSource

/**
 * 이 박스가 쓰는 테이블.
 *
 * users.point_balance 는 "지금 남은 포인트"이고,
 * point_ledger 는 "언제 얼마가 빠졌는지"의 기록이다.
 *
 * 두 테이블은 항상 아래 관계를 만족해야 한다.
 *
 *     초기잔액 - users.point_balance  ==  SUM(point_ledger.amount)
 *
 * 이 등식이 이 박스의 불변식이고, 테스트는 이것만 본다.
 * 최종 잔액 숫자 하나만 보면 "덜 깎였다"와 "덜 요청됐다"를 구분할 수 없기 때문이다.
 */
object Schema {

    val DDL = """
        DROP TABLE IF EXISTS point_ledger;
        DROP TABLE IF EXISTS users;

        CREATE TABLE users (
            user_id       BIGINT PRIMARY KEY,
            point_balance BIGINT NOT NULL
        );

        CREATE TABLE point_ledger (
            ledger_id  BIGSERIAL PRIMARY KEY,
            user_id    BIGINT      NOT NULL,
            amount     BIGINT      NOT NULL,
            created_at TIMESTAMPTZ NOT NULL DEFAULT now()
        );
    """.trimIndent()

    fun create(dataSource: DataSource) {
        dataSource.connection.use { conn ->
            conn.createStatement().use { it.execute(DDL) }
        }
    }

    /** 라운드마다 초기 상태로 되돌린다. */
    fun reset(dataSource: DataSource, userId: Long, initialBalance: Long) {
        dataSource.connection.use { conn ->
            conn.createStatement().use { st ->
                st.execute("TRUNCATE point_ledger RESTART IDENTITY")
                st.execute("DELETE FROM users")
            }
            conn.prepareStatement("INSERT INTO users (user_id, point_balance) VALUES (?, ?)").use { ps ->
                ps.setLong(1, userId)
                ps.setLong(2, initialBalance)
                ps.executeUpdate()
            }
        }
    }

    fun balanceOf(dataSource: DataSource, userId: Long): Long =
        dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT point_balance FROM users WHERE user_id = ?").use { ps ->
                ps.setLong(1, userId)
                ps.executeQuery().use { rs ->
                    check(rs.next()) { "사용자 없음: $userId" }
                    rs.getLong(1)
                }
            }
        }

    fun ledgerSumOf(dataSource: DataSource, userId: Long): Long =
        dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT COALESCE(SUM(amount), 0) FROM point_ledger WHERE user_id = ?").use { ps ->
                ps.setLong(1, userId)
                ps.executeQuery().use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            }
        }
}

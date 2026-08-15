package debugging.readconsistency

import javax.sql.DataSource

object Schema {

    val DDL = """
        DROP TABLE IF EXISTS settlements;

        CREATE TABLE settlements (
            id          BIGSERIAL PRIMARY KEY,
            merchant_id BIGINT      NOT NULL,
            amount      BIGINT      NOT NULL,
            created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
        );
    """.trimIndent()

    fun create(dataSource: DataSource) {
        dataSource.connection.use { conn -> conn.createStatement().use { it.execute(DDL) } }
    }

    fun reset(dataSource: DataSource) {
        dataSource.connection.use { conn ->
            conn.createStatement().use { it.execute("TRUNCATE settlements RESTART IDENTITY") }
        }
    }

    fun insert(dataSource: DataSource, merchantId: Long, amount: Long) {
        dataSource.connection.use { conn ->
            conn.prepareStatement("INSERT INTO settlements (merchant_id, amount) VALUES (?, ?)").use { ps ->
                ps.setLong(1, merchantId)
                ps.setLong(2, amount)
                ps.executeUpdate()
            }
        }
    }

    fun insertMany(dataSource: DataSource, count: Int, merchantId: Long, amount: Long) {
        dataSource.connection.use { conn ->
            conn.prepareStatement("INSERT INTO settlements (merchant_id, amount) VALUES (?, ?)").use { ps ->
                repeat(count) {
                    ps.setLong(1, merchantId)
                    ps.setLong(2, amount)
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        }
    }

    fun maxId(dataSource: DataSource): Long =
        dataSource.connection.use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT COALESCE(MAX(id), 0) FROM settlements").use { rs -> rs.next(); rs.getLong(1) }
            }
        }
}

/**
 * 정산 리포트 전체를 페이지 단위로 훑어서 내려받는다.
 *
 * 요구사항
 *   1. 리포트에 같은 건이 두 번 나오면 안 된다 (금액이 두 배로 잡힌다).
 *   2. 조회를 시작한 시점에 존재하던 건은 하나도 빠지면 안 된다.
 *   3. 건수가 많으므로 한 번에 다 읽지 말고 페이지로 나눠 읽는다.
 *
 * 흔한 페이지네이션 방식 그대로다. 개발 환경에서는 아무 문제 없었다.
 *
 * 그런데 월말 정산 때 총액이 실제보다 크게 나온다는 제보가 들어온다.
 * 리포트를 열어보니 같은 정산 건이 두 번, 어떤 건 세 번 찍혀 있다.
 * 정산이 한가한 시간에 돌리면 멀쩡하고, 거래가 몰리는 시간에 돌리면 틀어진다.
 *
 * TODO(box-05): 테스트를 먼저 돌려서 중복 건수를 확인하라.
 *               "거래가 몰릴 때만 틀어진다"가 결정적인 단서다.
 */
class ReportService(private val dataSource: DataSource) {

    fun fetchAllIds(pageSize: Int): List<Long> {
        val collected = mutableListOf<Long>()
        var offset = 0

        while (true) {
            val page = dataSource.connection.use { conn ->
                conn.prepareStatement(
                    """
                    SELECT id
                      FROM settlements
                     ORDER BY id DESC
                     LIMIT ?
                    OFFSET ?
                    """.trimIndent()
                ).use { ps ->
                    ps.setInt(1, pageSize)
                    ps.setInt(2, offset)
                    ps.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(rs.getLong(1)) }
                    }
                }
            }

            if (page.isEmpty()) break
            collected += page
            offset += pageSize
        }

        return collected
    }
}

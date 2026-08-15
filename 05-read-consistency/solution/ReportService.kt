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
 * [정답] OFFSET 을 버리고 커서(keyset) 방식으로 바꾼 버전.
 *
 * 자세한 이유는 EXPLANATION.md 참고.
 */
class ReportService(private val dataSource: DataSource) {

    fun fetchAllIds(pageSize: Int): List<Long> {
        val collected = mutableListOf<Long>()

        // OFFSET 은 "앞에서 몇 개를 건너뛸까"라서 앞쪽이 늘어나면 창이 통째로 밀린다.
        // 커서는 "이 값보다 작은 것부터"라서 앞쪽에 뭐가 들어오든 창이 움직이지 않는다.
        var cursor = Long.MAX_VALUE

        while (true) {
            val page = dataSource.connection.use { conn ->
                conn.prepareStatement(
                    """
                    SELECT id
                      FROM settlements
                     WHERE id < ?
                     ORDER BY id DESC
                     LIMIT ?
                    """.trimIndent()
                ).use { ps ->
                    ps.setLong(1, cursor)
                    ps.setInt(2, pageSize)
                    ps.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(rs.getLong(1)) }
                    }
                }
            }

            if (page.isEmpty()) break
            collected += page

            // 다음 페이지는 이번 페이지의 마지막 값보다 "엄격하게 작은" 것부터.
            // 등호를 넣으면(<=) 마지막 행이 매번 다시 나온다.
            cursor = page.last()
        }

        return collected
    }
}

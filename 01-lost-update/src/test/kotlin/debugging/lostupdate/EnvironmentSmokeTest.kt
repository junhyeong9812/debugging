package debugging.lostupdate

import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import java.sql.DriverManager
import kotlin.test.assertEquals

/**
 * 환경 스모크. 문제 풀이와는 무관하다.
 *
 * Docker 데몬에 붙을 수 있고 Postgres 이미지를 받아와 띄울 수 있는지만 확인한다.
 * 이게 깨지면 나머지 박스는 전부 의미가 없으므로 가장 먼저 돌린다.
 *
 * 처음 실행할 때는 이미지를 내려받느라 몇 분 걸릴 수 있다.
 */
class EnvironmentSmokeTest {

    @Test
    fun `postgres 컨테이너가 뜨고 쿼리가 돈다`() {
        PostgreSQLContainer("postgres:16-alpine").use { pg ->
            pg.start()

            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
                conn.createStatement().use { st ->
                    st.executeQuery("SELECT 1").use { rs ->
                        check(rs.next()) { "결과 행이 없다" }
                        assertEquals(1, rs.getInt(1))
                    }
                }

                // 격리 수준 기본값을 눈으로 확인해 둔다.
                // Postgres 기본은 READ COMMITTED 이고, 이 박스의 lost update 는 그 위에서 재현된다.
                conn.createStatement().use { st ->
                    st.executeQuery("SHOW transaction_isolation").use { rs ->
                        rs.next()
                        println("[smoke] transaction_isolation = ${rs.getString(1)}")
                    }
                }
            }

            println("[smoke] jdbcUrl = ${pg.jdbcUrl}")
        }
    }
}

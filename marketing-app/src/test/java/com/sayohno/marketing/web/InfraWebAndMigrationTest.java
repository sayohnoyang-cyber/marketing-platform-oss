package com.sayohno.marketing.web;

import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.result.Result;
import com.sayohno.marketing.support.TestIdentityConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.task.TaskSchedulingProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestIdentityConfiguration.class)
class InfraWebAndMigrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TaskSchedulingProperties schedulingProperties;

    @Test
    void corsAllowsPatchPreflight() throws Exception {
        mockMvc.perform(options("/api/campaigns/1")
                        .header(HttpHeaders.ORIGIN, "http://127.0.0.1:5173")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "PATCH"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_METHODS, containsString("PATCH")));
    }

    @Test
    void healthReportsRealDbProbeAndDisabledRedisInH2TestProfile() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.status").value("UP"))
                .andExpect(jsonPath("$.data.components.db.status").value("UP"))
                .andExpect(jsonPath("$.data.components.redis.status").value("DISABLED"));
    }

    @Test
    void healthReturns503WhenDatabaseOrRedisProbeFails() throws Exception {
        DataSource brokenDb = mock(DataSource.class);
        when(brokenDb.getConnection()).thenThrow(new SQLException("database down"));
        @SuppressWarnings("unchecked")
        ObjectProvider<RedisConnectionFactory> disabledRedisProvider = mock(ObjectProvider.class);
        MarketingProperties disabledRedisProps = new MarketingProperties();
        disabledRedisProps.getRedis().setEnabled(false);

        HealthController dbDownController = new HealthController(brokenDb, disabledRedisProvider, disabledRedisProps);
        ResponseEntity<Result<Map<String, Object>>> dbDownResponse = dbDownController.health();
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, dbDownResponse.getStatusCode());
        assertNotNull(dbDownResponse.getBody());
        assertEquals("DOWN", dbDownResponse.getBody().getData().get("status"));

        DataSource okDb = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        when(okDb.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.execute("SELECT 1")).thenReturn(true);

        RedisConnectionFactory brokenRedisFactory = mock(RedisConnectionFactory.class);
        RedisConnection brokenRedisConn = mock(RedisConnection.class);
        when(brokenRedisFactory.getConnection()).thenReturn(brokenRedisConn);
        when(brokenRedisConn.ping()).thenThrow(new RuntimeException("redis timeout"));

        @SuppressWarnings("unchecked")
        ObjectProvider<RedisConnectionFactory> enabledRedisProvider = mock(ObjectProvider.class);
        when(enabledRedisProvider.getIfAvailable()).thenReturn(brokenRedisFactory);
        MarketingProperties enabledRedisProps = new MarketingProperties();
        enabledRedisProps.getRedis().setEnabled(true);

        HealthController redisDownController = new HealthController(okDb, enabledRedisProvider, enabledRedisProps);
        ResponseEntity<Result<Map<String, Object>>> redisDownResponse = redisDownController.health();
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, redisDownResponse.getStatusCode());
        assertNotNull(redisDownResponse.getBody());
        assertEquals("DOWN", redisDownResponse.getBody().getData().get("status"));
    }

    @Test
    void unsupportedHttpMethodReturns405() throws Exception {
        mockMvc.perform(delete("/api/health"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("A000003"));
    }

    @Test
    void schedulingPoolIsConfiguredWithMultipleThreads() {
        assertEquals(4, schedulingProperties.getPool().getSize());
        assertEquals("marketing-sched-", schedulingProperties.getThreadNamePrefix());
    }

    @Test
    void v015MigrationScriptAppliesCleanlyOnH2MysqlMode() throws Exception {
        String url = "jdbc:h2:mem:v015_verify;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement stmt = conn.createStatement()) {
            // 先创建与 V012-V014 一致的基础表结构（不含 V015 索引），再直接执行 V015 脚本验证兼容性
            String businessSql = new String(
                    InfraWebAndMigrationTest.class.getResourceAsStream("/db/business.sql").readAllBytes(),
                    StandardCharsets.UTF_8);
            for (String part : businessSql.replaceAll("(?m)^--.*$", "").split(";")) {
                String trimmed = part.trim();
                if (trimmed.isEmpty() || trimmed.toUpperCase().startsWith("CREATE INDEX")) {
                    continue;
                }
                stmt.execute(trimmed);
            }

            String v015Sql = new String(
                    InfraWebAndMigrationTest.class.getResourceAsStream("/db/V015__add_missing_indexes.sql").readAllBytes(),
                    StandardCharsets.UTF_8);
            for (String part : v015Sql.replaceAll("(?m)^--.*$", "").split(";")) {
                if (!part.isBlank()) {
                    stmt.execute(part);
                }
            }

            Set<String> createdIndexes = new HashSet<>();
            try (ResultSet rs = stmt.executeQuery("SELECT INDEX_NAME FROM INFORMATION_SCHEMA.INDEXES")) {
                while (rs.next()) {
                    createdIndexes.add(rs.getString(1).toLowerCase());
                }
            }
            for (String expected : new String[]{
                    "idx_claim_ticket_status_lease",
                    "idx_claim_ticket_voucher",
                    "idx_claim_ticket_request",
                    "idx_campaign_claim_intent_voucher",
                    "idx_issued_voucher_user_inventory",
                    "idx_issued_voucher_plan_inventory",
                    "idx_outbox_type_aggregate",
                    "idx_link_domain_uri_del"
            }) {
                assertTrue(createdIndexes.contains(expected), "缺少预期索引: " + expected);
            }
        }
    }
}

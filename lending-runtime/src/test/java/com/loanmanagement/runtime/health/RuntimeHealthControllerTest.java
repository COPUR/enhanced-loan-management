package com.loanmanagement.runtime.health;

import com.loanmanagement.runtime.config.LendingRuntimeProperties;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RuntimeHealthControllerTest {

    @Test
    void returnsOkWhenPostgresAndRedisAreHealthy() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject("SELECT 1", Integer.class)).thenReturn(1);

        RedisConnection conn = mock(RedisConnection.class);
        when(conn.ping()).thenReturn("PONG");
        RedisConnectionFactory factory = mock(RedisConnectionFactory.class);
        when(factory.getConnection()).thenReturn(conn);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.getConnectionFactory()).thenReturn(factory);

        LendingRuntimeProperties props = new LendingRuntimeProperties();
        props.setDryRun(true);

        ResponseEntity<RuntimeHealthController.RuntimeHealthResponse> resp =
                new RuntimeHealthController(jdbc, redis, props).health();

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertEquals("UP", resp.getBody().status());
        assertEquals("UP", resp.getBody().postgres());
        assertEquals("UP", resp.getBody().redis());
        assertEquals("DRY_RUN", resp.getBody().mode());
    }

    @Test
    void returnsServiceUnavailableWhenDependenciesFail() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject("SELECT 1", Integer.class)).thenThrow(new RuntimeException("pg down"));

        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.getConnectionFactory()).thenReturn(null);

        LendingRuntimeProperties props = new LendingRuntimeProperties();
        props.setDryRun(false);

        ResponseEntity<RuntimeHealthController.RuntimeHealthResponse> resp =
                new RuntimeHealthController(jdbc, redis, props).health();

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertEquals("DEGRADED", resp.getBody().status());
        assertEquals("DOWN", resp.getBody().postgres());
        assertEquals("DOWN", resp.getBody().redis());
        assertEquals("LIVE", resp.getBody().mode());
    }
}

package com.loanmanagement.runtime.health;

import com.loanmanagement.runtime.config.LendingRuntimeProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class RuntimeHealthController {

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final LendingRuntimeProperties properties;

    public RuntimeHealthController(
            JdbcTemplate jdbcTemplate,
            StringRedisTemplate redisTemplate,
            LendingRuntimeProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.properties = properties;
    }

    @GetMapping("/health")
    public ResponseEntity<RuntimeHealthResponse> health() {
        boolean pgUp = checkPostgres();
        boolean redisUp = checkRedis();
        boolean healthy = pgUp && redisUp;
        RuntimeHealthResponse body = new RuntimeHealthResponse(
                healthy ? "UP" : "DEGRADED",
                pgUp ? "UP" : "DOWN",
                redisUp ? "UP" : "DOWN",
                properties.isDryRun() ? "DRY_RUN" : "LIVE");
        return ResponseEntity.status(healthy ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }

    private boolean checkPostgres() {
        try {
            Integer one = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            return Integer.valueOf(1).equals(one);
        } catch (Exception ex) {
            return false;
        }
    }

    private boolean checkRedis() {
        try {
            var connectionFactory = redisTemplate.getConnectionFactory();
            if (connectionFactory == null) {
                return false;
            }
            try (var conn = connectionFactory.getConnection()) {
                return "PONG".equalsIgnoreCase(conn.ping());
            }
        } catch (Exception ex) {
            return false;
        }
    }

    public record RuntimeHealthResponse(
            String status,
            String postgres,
            String redis,
            String mode
    ) {
    }
}

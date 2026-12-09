package com.bitadilat.common;

import java.time.Duration;
import java.time.Instant;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Hafif servis ve veritabanı canlılık (liveness/readiness) uç noktası.
 * Hem {@code GET /api/v1/health} hem de bulut sağlık kontrolleri (Docker/Render/Railway) için {@code GET /health}
 * adreslerinden kimlik doğrulamasız erişilir. Hata durumunda iç ayrıntı sızdırmadan 503 döner.
 */
@Slf4j
@RestController
public class HealthController {

    public record HealthView(
            String status,
            String service,
            String database,
            long dbLatencyMs,
            long uptimeSeconds,
            Instant timestamp) {
    }

    private final JdbcTemplate jdbc;
    private final Instant startedAt = Instant.now();

    public HealthController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping({"/api/v1/health", "/health"})
    public ResponseEntity<HealthView> health() {
        Instant now = Instant.now();
        long uptime = Math.max(0L, Duration.between(startedAt, now).getSeconds());
        long startNanos = System.nanoTime();
        try {
            Integer ok = jdbc.queryForObject("SELECT 1", Integer.class);
            long latencyMs = Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
            if (ok != null && ok == 1) {
                return ResponseEntity.ok(new HealthView(
                        "UP", "bitadilat-api", "UP", latencyMs, uptime, now));
            }
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new HealthView("DEGRADED", "bitadilat-api", "DOWN", latencyMs, uptime, now));
        } catch (RuntimeException e) {
            long latencyMs = Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
            log.warn("Health check veritabanı sorgusu başarısız: {}", e.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new HealthView("DEGRADED", "bitadilat-api", "DOWN", latencyMs, uptime, now));
        }
    }
}

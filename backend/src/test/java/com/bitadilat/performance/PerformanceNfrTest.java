package com.bitadilat.performance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bitadilat.Wave2TestBase;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;

/**
 * Performans ve Eşzamanlı Yük NFR Testi (TEST_PLAN.md R4 / Performance NFR: p95 < 500 ms, %0 hata oranı).
 * Gerçek PostgreSQL 16 ve Spring Security JWT zinciri üzerinde eşzamanlı isteklerle p50/p95/p99 gecikmelerini ölçer.
 */
class PerformanceNfrTest extends Wave2TestBase {

    private static final Logger log = LoggerFactory.getLogger(PerformanceNfrTest.class);
    private static final long P95_THRESHOLD_MS = 500L;
    private static final int CONCURRENCY = 10;
    private static final int TOTAL_REQUESTS_PER_ENDPOINT = 60;

    private record Stats(String name, int total, int errors, double avgMs, long p50Ms, long p95Ms, long p99Ms,
                         long maxMs) {
    }

    @Test
    void corePublicAndAuthenticatedEndpointsMeet500msP95UnderConcurrentLoad() throws Exception {
        Account customer = register();
        String addrId = addressId(customer, "Kadıköy");
        createRequest(customer, addrId);

        // JVM ve HikariCP bağlantı havuzu ısınması (warm-up)
        for (int i = 0; i < 5; i++) {
            call(HttpMethod.GET, "/api/v1/health", null, null).andExpect(status().isOk());
            call(HttpMethod.GET, "/api/v1/categories", null, null).andExpect(status().isOk());
            call(HttpMethod.GET, "/api/v1/me", customer.access(), null).andExpect(status().isOk());
        }

        List<Stats> results = List.of(
                benchmark("GET /api/v1/health", () -> call(HttpMethod.GET, "/api/v1/health", null, null)),
                benchmark("GET /api/v1/categories", () -> call(HttpMethod.GET, "/api/v1/categories", null, null)),
                benchmark("GET /api/v1/districts", () -> call(HttpMethod.GET, "/api/v1/districts", null, null)),
                benchmark("GET /api/v1/me (JWT)", () -> call(HttpMethod.GET, "/api/v1/me", customer.access(), null)),
                benchmark("GET /api/v1/requests (JWT+DB)",
                        () -> call(HttpMethod.GET, "/api/v1/requests?scope=active", customer.access(), null))
        );

        log.info("=== PERFORMANCE NFR BENCHMARK (concurrency={}, requests/endpoint={}, threshold p95 < {} ms) ===",
                CONCURRENCY, TOTAL_REQUESTS_PER_ENDPOINT, P95_THRESHOLD_MS);
        for (Stats s : results) {
            log.info(String.format("%-32s | n=%d err=%d | avg=%.1fms p50=%dms p95=%dms p99=%dms max=%dms",
                    s.name(), s.total(), s.errors(), s.avgMs(), s.p50Ms(), s.p95Ms(), s.p99Ms(), s.maxMs()));
            assertThat(s.errors()).as(s.name() + " hata oranı 0 olmalı").isZero();
            assertThat(s.p95Ms()).as(s.name() + " p95 gecikmesi 500 ms altında olmalı").isLessThan(P95_THRESHOLD_MS);
        }
    }

    private Stats benchmark(String name, ThrowingCall action) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
        try {
            List<Callable<Long>> tasks = new ArrayList<>(TOTAL_REQUESTS_PER_ENDPOINT);
            for (int i = 0; i < TOTAL_REQUESTS_PER_ENDPOINT; i++) {
                tasks.add(() -> {
                    long start = System.nanoTime();
                    int code = action.execute().andReturn().getResponse().getStatus();
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                    return code == 200 ? elapsedMs : -1L;
                });
            }
            List<Future<Long>> futures = pool.invokeAll(tasks);
            List<Long> latencies = new ArrayList<>(TOTAL_REQUESTS_PER_ENDPOINT);
            int errors = 0;
            long sum = 0;
            for (Future<Long> f : futures) {
                long ms = f.get();
                if (ms < 0) {
                    errors++;
                } else {
                    latencies.add(ms);
                    sum += ms;
                }
            }
            Collections.sort(latencies);
            double avg = latencies.isEmpty() ? 0.0 : (double) sum / latencies.size();
            return new Stats(
                    name,
                    TOTAL_REQUESTS_PER_ENDPOINT,
                    errors,
                    avg,
                    percentile(latencies, 50),
                    percentile(latencies, 95),
                    percentile(latencies, 99),
                    latencies.isEmpty() ? 0 : latencies.get(latencies.size() - 1));
        } finally {
            pool.shutdownNow();
        }
    }

    private static long percentile(List<Long> sorted, int pct) {
        if (sorted.isEmpty()) {
            return 0L;
        }
        int idx = (int) Math.ceil((pct / 100.0) * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(idx, sorted.size() - 1)));
    }

    @FunctionalInterface
    private interface ThrowingCall {
        org.springframework.test.web.servlet.ResultActions execute() throws Exception;
    }
}

# BiTadilat — Health Check (`/api/v1/health`) & Performance / Load NFR Benchmark Report

> **Date:** 2026-12-09  
> **Scope:** Closes `TEST_PLAN.md` Risk **R4** (*availability/health endpoint & `< 500 ms` latency NFR verification*).  
> **Environment:** Java 21 / Spring Boot 4.1.2 (Embedded Tomcat 11) + PostgreSQL 16.2 (Flyway `V1–V10`) + Spring Security OAuth2 JWT.

---

## 1. `/api/v1/health` & `/health` Endpoint Verification

Added [HealthController.java](../../backend/src/main/java/com/bitadilat/common/HealthController.java) (exposed at both `GET /api/v1/health` and `GET /health`, `permitAll()` in `SecurityConfig`):
- Executes a lightweight `SELECT 1` liveness/readiness query against PostgreSQL and reports `dbLatencyMs`, `uptimeSeconds`, `status` (`UP` / `DEGRADED`), and `database` (`UP` / `DOWN`).
- Returns HTTP `200 OK` when healthy and HTTP `503 Service Unavailable` (without leaking stack traces or internal errors) when the database is unreachable.
- Verified by [HealthControllerTest.java](../../backend/src/test/java/com/bitadilat/common/HealthControllerTest.java) (**2/2 tests PASS** — unauthenticated access and invalid/expired `Authorization` header tolerance).

**Sample Response (`200 OK`):**
```json
{
  "status": "UP",
  "service": "bitadilat-api",
  "database": "UP",
  "dbLatencyMs": 1,
  "uptimeSeconds": 42,
  "timestamp": "2026-12-09T17:51:38Z"
}
```

---

## 2. Live HTTP / Tomcat Concurrent Load Benchmark (`run-nfr-load-test.ps1`)

Executed against the live Spring Boot server (`http://localhost:8090`) with **10 concurrent threads**, **50 requests per endpoint** (**300 total live HTTP requests**), and NFR threshold **`p95 < 500 ms`, `0% errors`**:

| Endpoint | Requests | Errors | Avg (ms) | P50 (ms) | **P95 (ms)** | P99 (ms) | Max (ms) | Throughput (req/s) | NFR Result (`p95 < 500 ms`) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---|
| `GET /api/v1/health` | 50 | 0 | 5.3 | 3.9 | **19.6** | 30.5 | 30.5 | 209.5 | **PASS** |
| `GET /api/v1/categories` | 50 | 0 | 7.5 | 5.4 | **38.3** | 40.7 | 40.7 | 265.7 | **PASS** |
| `GET /api/v1/districts` | 50 | 0 | 7.9 | 6.3 | **15.8** | 19.8 | 19.8 | 237.2 | **PASS** |
| `GET /api/v1/me` (JWT Auth) | 50 | 0 | 12.6 | 11.0 | **28.7** | 39.2 | 39.2 | 236.7 | **PASS** |
| `GET /api/v1/requests?scope=active` (JWT + DB) | 50 | 0 | 26.9 | 19.3 | **73.6** | 84.8 | 84.8 | 193.1 | **PASS** |
| `GET /api/v1/admin/stats` (Admin RBAC + Aggregations) | 50 | 0 | 13.6 | 8.1 | **43.0** | 44.4 | 44.4 | 265.3 | **PASS** |

- **Overall Error Rate:** `0.00%` (`0 / 300`)
- **Worst Observed P95 Latency:** **`73.6 ms`** (more than **6.7x faster** than the `500 ms` NFR threshold)
- **Peak Throughput:** **`265.7 req/s`**

---

## 3. Automated JUnit 5 Concurrency Benchmark (`PerformanceNfrTest.java`)

Executed via `./mvnw test -Dtest=HealthControllerTest,PerformanceNfrTest` (**10 concurrent threads**, **60 requests per endpoint**, **300 total requests**, real PostgreSQL 16):

| Endpoint | Requests | Errors | Avg (ms) | P50 (ms) | **P95 (ms)** | P99 (ms) | Max (ms) | NFR Result |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| `GET /api/v1/health` | 60 | 0 | 3.3 | 3 | **5** | 19 | 19 | **PASS** |
| `GET /api/v1/categories` | 60 | 0 | 7.4 | 6 | **17** | 23 | 23 | **PASS** |
| `GET /api/v1/districts` | 60 | 0 | 24.5 | 14 | **78** | 84 | 84 | **PASS** |
| `GET /api/v1/me` (JWT) | 60 | 0 | 17.5 | 12 | **44** | 51 | 51 | **PASS** |
| `GET /api/v1/requests` (JWT + DB) | 60 | 0 | 29.1 | 18 | **76** | 82 | 82 | **PASS** |

---

## 4. How to Re-Run

1. **Automated JUnit 5 NFR Suite:**
   ```powershell
   cd backend
   .\mvnw.cmd test "-Dtest=HealthControllerTest,PerformanceNfrTest"
   ```
2. **Live HTTP Load Benchmark:**
   ```powershell
   .\backend\scripts\run-nfr-load-test.ps1 -RequestsPerEndpoint 50 -Concurrency 10
   ```
3. **Postman Collection:** Folder **`7. Sağlık Kontrolü (/health) & Performans NFR (< 500 ms)`** in `postman/BiTadilat_Spring_Postman_Collection.json` asserts `pm.response.responseTime < 500` on every request.

# Integration Tests: Live Demo Guide (5-7 minutes)

Turkish version: [INTEGRATION_TEST_DEMO.md](INTEGRATION_TEST_DEMO.md). Full reference (UC and subsystem traceability, bugs found): [docs/deliverables/INTEGRATION_TESTS.md](../deliverables/INTEGRATION_TESTS.md) (in Turkish).

One command, from the repository root (`BiTadilat/`): `scripts/demo-integration-tests.sh` (runs about 30-35 s; 5-7 min with talking).

## 1. Preparation before class

1. PostgreSQL running: `brew services start postgresql@16`; `pg_isready` must say "accepting connections".
2. Craftgate sandbox keys in your shell environment (never print them, never run `env` on a shared screen): `CRAFTGATE_API_KEY`, `CRAFTGATE_SECRET_KEY`. Leave `CRAFTGATE_BASE_URL` unset (defaults to sandbox).
3. **Warm-up run (once, online):** `scripts/demo-integration-tests.sh --no-pause --no-open`. This downloads Maven dependencies and the tree reporter; later runs take about 35 s.
4. Use a large terminal font (16 pt or more) and a wide window (test names are long; very long names are cut with `...`, the HTML report shows them in full).
5. **Panel rehearsal (required, manual):** log into https://sandbox-panel.craftgate.io with your own account, search for one payment number printed at the end of Step 1 of the warm-up run, and note the menu label and which column shows the externalId/conversationId. The script cannot do this and the panel layout was not verified when this guide was written; if you skipped this rehearsal, do not show the panel live, show only the numbers the script prints.
6. Right before: `git status` clean, branch `feature/supabase-media-storage`.

### Checklist

- [ ] `pg_isready` OK
- [ ] `java -version` is 21
- [ ] Keys defined (`[ -n "$CRAFTGATE_API_KEY" ] && echo set`)
- [ ] Internet available (for the sandbox)
- [ ] Warm-up run green
- [ ] Logged into the sandbox panel (https://sandbox-panel.craftgate.io) and found one warm-up payment there
- [ ] Docker not required

## 2. Step by step

| # | Type | On screen | Say |
|---|---|---|---|
| 1 | (repository root) `scripts/demo-integration-tests.sh` | "Pre-checks" (in Turkish): Java, PostgreSQL, keys shown as "defined" (no values), key is not the fake mode, URL is sandbox, temporary DB created | "The script first validates the environment. It never prints the keys, only that they exist. The URL must be the sandbox, so real money cannot move. It creates a throwaway database and drops it at the end." |
| 2 | (automatic) | "Step 1/2: real Craftgate sandbox tests"; 10 tests as a tree, each with a UC number and a check mark | "This layer uses the production Craftgate client against the real sandbox: 3DS init, driving the bank page over HTTP, full and partial refunds, double-refund rejection, card decline, callback signature. It proves the provider really behaves this way." |
| 3 | (automatic) | Summary "10 passed, 0 failed", duration; below it this run's payments: payment number and externalId (`it-it-...`) | "10 passed. These numbers are this run's payments at Craftgate; we will find them in the panel." |
| 4 | Enter | "Press Enter to continue" | (Good moment for the panel, see section 3.) |
| 5 | (automatic) | "Step 2/2: scenario integration tests (WireMock + PostgreSQL)"; 4 classes, 22 tests with UC tags | "Backend and PostgreSQL are real; only Craftgate is replaced by an HTTP-level fake. We exercise what the real sandbox cannot produce: Craftgate returning 500, dropped connections, lost refund responses." |
| 6 | (automatic) | "22 passed, 0 failed", duration | "22 scenarios passed, each checking HTTP, state machines, the ledger and the schedulers together." |
| 7 | (automatic) | "HTML test report": file path; the report opens in the browser | "Here is the HTML test report, per class and per test." |
| 8 | script ends | The path of `docs/deliverables/INTEGRATION_TESTS.md` in the report section, then "Sonuç: Tüm adımlar geçti. Toplam süre ..." (all steps passed, total time) | "That document maps every test to its use case and the subsystem role it verifies." |

Options: `--only sandbox`, `--only scenarios` (no keys or internet needed; the heading still says "Adım 2/2"), `--no-pause`, `--no-open`, `--help`. Exit code: 0 all passed, 1 test failure or failed pre-check, 2 bad option, 130 Ctrl+C.

## 3. Finding the payments in the Craftgate sandbox panel

- Panel address (Craftgate developer docs): **https://sandbox-panel.craftgate.io**. The live panel is `panel.craftgate.io`; do not use it. API keys page: `https://sandbox-panel.craftgate.io/manage/api-credentials`. You log in with your own account; neither the script nor Claude enters the password.
- After login open the payments/transactions list (the menu label may be "Payments" or "Ödemeler" depending on panel version; check once beforehand).
- How to recognise them: each sandbox test's conversationId is `it-<uuid>` and the payment's externalId is `it-it-<uuid>`. At the end of Step 1 the script prints each payment's **payment number** (for example 3315365) and externalId (`it-it-<uuid>`); search by payment number. Card-decline tests create no payment, so there are usually 9 rows. A date filter for today shows the same payments.
- Expected: some payments fully refunded (full-refund tests), some partially refunded, some stuck at 3DS (card decline, wrong SMS tests). Amounts are around 120, 150, 200, 250 TRY.
- Check beforehand which panel column shows the conversationId; if unverified, search by payment number. Each run leaves about 10 records; no real money.

## 4. What the WireMock layer proves

Step 2 replaces Craftgate with WireMock, but no Mockito fake sits in between: the real `CraftgateGateway`, the real SDK and real HTTP are used. It verifies:

- The **request bodies** sent to Craftgate: `3ds-init` carries 1200.00 TRY, conversationId and callbackUrl; refunds carry paymentId and conversationId; the SDK signature header is present.
- **Call count and order**: the refund status is queried before refunding; a dropped refund request is sent exactly once (no double refund).
- Failures we cannot control: 5xx, dropped connections, lost responses. Expected result: the card is not blamed (502), money is neither lost nor sent twice, uncertain state is resolved by the scheduler.
- Security: a forged callback (wrong or missing signature) changes nothing and Craftgate is never asked.

## 5. The 3 bugs the tests found (INTEGRATION_TESTS.md section 4)

1. **Payment requests were sent twice.** The JDK `HttpURLConnection` silently resends a POST whose connection dropped, so a refund reached Craftgate twice. The test went red first (`expected 1, was 2`); fix: `JdkPostRetry.disable()`.
2. **Craftgate 5xx looked like a card decline.** Users saw "try a different card" (402). Now 402 only for recognised card declines, everything else is 502.
3. **A callback without a `hash` field threw an exception** (NullPointerException in SDK 1.0.82). It now returns `false`, with a response identical to a wrong signature.

Extra (a fourth, minor): the `ALREADY_REFUNDED_AT_GATEWAY` note was not written when the refund had already happened at Craftgate.

## 6. Troubleshooting

| Problem | Symptom | Fix |
|---|---|---|
| No internet | Step 1 fails with a connection error (it is red, not skipped) | Continue with `--only scenarios` (no keys or network). Show section 2 of INTEGRATION_TESTS.md as the recorded real run |
| PostgreSQL down | "PostgreSQL'e ulaşılamıyor (localhost:5432)" message, script stops (exit 1) | `brew services start postgresql@16`, rerun |
| Keys missing | "CRAFTGATE_API_KEY / CRAFTGATE_SECRET_KEY tanımlı değil" | Put keys in the environment or use `--only scenarios` |
| Key is `sandbox-demo` | "fake mode" error | A real sandbox key is required |
| Key wrong/revoked | Step 1 tests ✘ with "Ödeme sistemine şu anda ulaşılamıyor" lines below | Regenerate the key on the panel's API credentials page or use `--only scenarios` |
| Maven downloading | Slow compile | The warm-up run should have done this; needs network |
| Report did not open | Warning on the report line | `open backend/target/reports/surefire.html` |
| Script interrupted | Ctrl+C | The temp DB is dropped automatically; if one is left: `psql -l \| grep bitadilat_demo`, then `dropdb` |

## 7. Likely questions

- **Why both a mock and the real sandbox?** The sandbox proves real provider behaviour but cannot be forced into failures (5xx, dropped connections, lost responses). WireMock produces those and checks request bodies, but its response shapes come from the SDK models, so only the real sandbox proves exact compatibility. They complement each other.
- **Is real money spent?** No. The URL must be the sandbox (production code rejects anything else, and the script checks too); cards are test cards.
- **How does CI run it?** Plain `./mvnw test` excludes the real-sandbox group (green without keys or network), includes the 22 WireMock tests, 405 tests total. The tree output and the real sandbox run only in the `-Pcraftgate-it` and `-Pit-demo` profiles, so CI output is unchanged.
- **Is Docker required?** No; a local PostgreSQL and a throwaway database are enough (`TEST_DB_URL`). With Docker running, Testcontainers may be used.
- **Doesn't test data pile up in the sandbox?** About 10 records per run, no real money, recognisable by the `it-` prefix.
- **What is not covered?** See "Known limits" in INTEGRATION_TESTS.md: the real 150 s timeout and the portal-gated failure cards were not tried.

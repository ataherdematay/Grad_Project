package com.bitadilat.it.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.bitadilat.job.JobScheduler;
import com.bitadilat.payment.service.PaymentSweeper;
import com.github.tomakehurst.wiremock.http.Fault;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;

/**
 * 48 saatlik otomatik aktarım. {@code dev} profili açıktır: demo saati ({@code POST /api/v1/dev/jobs/{id}/payment/fast-forward})
 * ve zamanlayıcılar ({@link JobScheduler}, {@link PaymentSweeper}) normal aktarım yolundan çalışır; Craftgate iade kontrolü
 * atlanmaz.
 */
@Tag("integration")
@ActiveProfiles("dev")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        PaymentApiTestBase.CALLBACK_KEY_PROPERTY,
        "spring.datasource.url=${TEST_DB_URL:jdbc:postgresql://localhost:5432/bitadilat_test}",
        "spring.datasource.username=${TEST_DB_USER:${USER}}",
        "spring.datasource.password=${TEST_DB_PASSWORD:}"
})
class PaymentAutoReleaseWireMockTest extends PaymentApiTestBase {

    @Autowired
    JobScheduler jobScheduler;
    @Autowired
    PaymentSweeper sweeper;

    private Paid deliveredJob(String labor, String materials) throws Exception {
        Paid p = payAndLock(openRequestWithOffer(labor, materials));
        deliverWork(p);
        assertThat(jobStatus(p.jobId())).isEqualTo("WORK_FINISHED");
        assertThat(escrowStatusOfJob(p.jobId())).isEqualTo("LOCKED");
        return p;
    }

    private Api.Resp fastForward(Paid p) throws Exception {
        return api.post("/api/v1/dev/jobs/" + p.jobId() + "/payment/fast-forward", p.setup().customer().access(), null);
    }

    @Test
    @DisplayName("[UC09] 48 saat otomatik aktarım (demo saati): aktarımdan önce Craftgate'e iade sorulur, iade yoksa RELEASED_TO_PRO; timeline AUTO_APPROVED → RELEASED_TO_PRO; ikinci çağrı 409")
    void fastForwardReleasesAfterAskingCraftgateAboutRefunds() throws Exception {
        Paid p = deliveredJob("500", "100"); // 600,00 → usta 540,00 / komisyon 60,00
        CraftgateMock.stubReport(p.craftgatePaymentId(), null, null, "NOT_REFUNDED", "600.00");
        CraftgateMock.stubTxRefunds(p.craftgatePaymentId());

        Api.Resp r = fastForward(p);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.json().get("jobStatus").asString()).isEqualTo("COMPLETED");
        assertThat(r.json().get("escrowStatus").asString()).isEqualTo("RELEASED_TO_PRO");
        assertThat(r.json().get("released").asBoolean()).isTrue();

        assertThat(CraftgateMock.countGets("/payment-reporting/v1/payments/" + p.craftgatePaymentId()))
                .as("Craftgate'e iade soruldu").isGreaterThanOrEqualTo(1);
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUNDS) + CraftgateMock.countPosts(CraftgateMock.REFUND_TX)).isZero();
        assertThat(ledger(p.ref(), "PAYOUT")).isEqualByComparingTo("540.00");
        assertThat(ledger(p.ref(), "COMMISSION")).isEqualByComparingTo("60.00");
        assertThat(timelineTypes(p.setup().customer(), p.jobId())).containsSubsequence("WORK_DELIVERED",
                "AUTO_APPROVED", "RELEASED_TO_PRO").doesNotContain("CUSTOMER_APPROVED");
        assertThat(countRows("select count(*) from notifications where user_id = ?::uuid and type = 'PAYOUT_RELEASED'",
                p.setup().pro().id())).isEqualTo(1);
        assertThat(fastForward(p).status()).as("iş artık WORK_FINISHED değil").isEqualTo(409);
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUNDS)).isZero();
    }

    @Test
    @DisplayName("[UC09] 48. saat zamanlayıcısı (JobScheduler): süre dolmadan aktarım yok; dolunca Craftgate kontrolünden sonra iş COMPLETED, emanet RELEASED_TO_PRO")
    void jobSchedulerAutoCompletesOnlyAfterFortyEightHours() throws Exception {
        Paid p = deliveredJob("900", "300"); // 1200,00 → 1080,00 / 120,00
        CraftgateMock.stubReport(p.craftgatePaymentId(), null, null, "NOT_REFUNDED", "1200.00");
        CraftgateMock.stubTxRefunds(p.craftgatePaymentId());
        Instant due = jdbc.queryForObject("select auto_complete_at from jobs where id = ?::uuid", Timestamp.class,
                p.jobId()).toInstant();

        assertThat(jobScheduler.run(due.minus(Duration.ofHours(1))).completed()).isZero();
        assertThat(escrowStatusOfJob(p.jobId())).isEqualTo("LOCKED");
        assertThat(CraftgateMock.countGets("/payment-reporting/v1/payments/" + p.craftgatePaymentId())).isZero();

        assertThat(jobScheduler.run(due.plusSeconds(5)).completed()).isEqualTo(1);
        assertThat(jobStatus(p.jobId())).isEqualTo("COMPLETED");
        assertThat(escrowStatusOfJob(p.jobId())).isEqualTo("RELEASED_TO_PRO");
        assertThat(ledger(p.ref(), "PAYOUT")).isEqualByComparingTo("1080.00");
        assertThat(ledger(p.ref(), "COMMISSION")).isEqualByComparingTo("120.00");
    }

    @Test
    @DisplayName("[UC09, UC13] 48 saat dolduğunda Craftgate'te iade varsa para ustaya AKTARILMAZ: iş COMPLETED, emanet LOCKED + PAYOUT_NEEDS_REVIEW (released=false); admin inceleme listesinde görünür, sweeper dokunmaz")
    void refundSeenAtCraftgateBlocksPayoutAndNeedsReview() throws Exception {
        Paid p = deliveredJob("500", "100");
        long pid = p.craftgatePaymentId();
        CraftgateMock.stubReport(pid, null, null, "PARTIAL_REFUNDED", "600.00");
        CraftgateMock.stubTxRefunds(pid, "250.00"); // panelden elle yapılmış iade

        Api.Resp r = fastForward(p);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.json().get("released").asBoolean()).isFalse();
        assertThat(r.json().get("jobStatus").asString()).isEqualTo("COMPLETED");
        assertThat(r.json().get("errorCode").asString()).isEqualTo("PAYOUT_NEEDS_REVIEW");
        assertThat(r.json().get("pendingAction").asString()).isEqualTo("RELEASE");

        assertThat(escrowStatusOfJob(p.jobId())).isEqualTo("LOCKED");
        assertThat(countRows("select count(*) from payout_ledger where payment_ref = ?", p.ref())).isZero();
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUNDS) + CraftgateMock.countPosts(CraftgateMock.REFUND_TX)).isZero();
        JsonNode detail = job(p.setup().customer(), p.jobId());
        assertThat(detail.get("payment").get("errorCode").asString()).isEqualTo("PAYOUT_NEEDS_REVIEW");

        Account admin = admin();
        Api.Resp review = api.get("/api/v1/admin/payments/review", admin.access());
        assertThat(review.json().get("items")).hasSize(1);
        assertThat(review.json().get("items").get(0).get("errorCode").asString()).isEqualTo("PAYOUT_NEEDS_REVIEW");
        assertThat(api.get("/api/v1/admin/payments/summary", admin.access()).json().get("counts").get("needsReview")
                .asInt()).isEqualTo(1);
        // Admin Craftgate'e sorar: kısmi iade var, ustaya aktarım (RELEASE) çözümü sunulmaz
        Api.Resp check = api.get("/api/v1/admin/payments/" + p.ref() + "/review", admin.access());
        assertThat(check.status()).as(check.body()).isEqualTo(200);
        assertThat(check.json().get("allowedResolutions").toString()).doesNotContain("RELEASE");

        sweeper.run(Instant.now().plus(Duration.ofDays(2)));
        assertThat(escrowStatusOfJob(p.jobId())).isEqualTo("LOCKED");
        assertThat(countRows("select count(*) from payout_ledger where payment_ref = ?", p.ref())).isZero();
        assertThat(countRows("select count(*) from notifications where type = 'PAYOUT_RELEASED'")).isZero();
    }

    @Test
    @DisplayName("[UC09] Müşteri onayında Craftgate yanıt vermiyor: onay yine 200 (iş COMPLETED), aktarım pendingAction=RELEASE ile bekler; sweeper Craftgate düzelince aktarır (PAYOUT_RELEASED + PAYOUT_COMPLETED)")
    void confirmWhileCraftgateDownQueuesPayoutAndSweeperCompletesIt() throws Exception {
        Paid p = deliveredJob("500", "100");
        long pid = p.craftgatePaymentId();
        CraftgateMock.stubReportFault(pid, Fault.CONNECTION_RESET_BY_PEER);

        Api.Resp confirm = api.post("/api/v1/jobs/" + p.jobId() + "/confirm", p.setup().customer().access(), null);
        assertThat(confirm.status()).as(confirm.body()).isEqualTo(200);
        assertThat(jobStatus(p.jobId())).isEqualTo("COMPLETED");
        assertThat(escrowStatusOfJob(p.jobId())).isEqualTo("LOCKED");
        JsonNode detail = job(p.setup().customer(), p.jobId());
        assertThat(detail.get("payment").get("pendingAction").asString()).isEqualTo("RELEASE");
        assertThat(detail.get("payment").get("errorCode").isNull()).isTrue();
        assertThat(countRows("select count(*) from payout_ledger where payment_ref = ?", p.ref())).isZero();

        // Bekleme süresi dolmadan ve Craftgate hâlâ kapalıyken: değişiklik yok, deneme sayılır
        sweeper.run(Instant.now());
        assertThat(escrowStatusOfJob(p.jobId())).isEqualTo("LOCKED");
        sweeper.run(Instant.now().plus(Duration.ofMinutes(10)));
        assertThat(escrowStatusOfJob(p.jobId())).isEqualTo("LOCKED");
        assertThat(jdbc.queryForObject("select refund_attempts from escrow_payment where ref = ?", Integer.class, p.ref()))
                .isGreaterThanOrEqualTo(2);

        // Craftgate düzelir
        CraftgateMock.stubReport(pid, null, null, "NOT_REFUNDED", "600.00");
        CraftgateMock.stubTxRefunds(pid);
        sweeper.run(Instant.now().plus(Duration.ofHours(7)));
        assertThat(escrowStatusOfJob(p.jobId())).isEqualTo("RELEASED_TO_PRO");
        assertThat(ledger(p.ref(), "PAYOUT")).isEqualByComparingTo("540.00");
        assertThat(ledger(p.ref(), "COMMISSION")).isEqualByComparingTo("60.00");
        assertThat(countRows("select count(*) from notifications where user_id = ?::uuid and type = 'PAYOUT_RELEASED'",
                p.setup().pro().id())).isEqualTo(1);
        assertThat(countRows("select count(*) from notifications where user_id = ?::uuid and type = 'PAYOUT_COMPLETED'",
                p.setup().customer().id())).isEqualTo(1);
        List<String> types = timelineTypes(p.setup().customer(), p.jobId());
        assertThat(types).contains("CUSTOMER_APPROVED").endsWith("RELEASED_TO_PRO");
        // Aynı aktarım bir daha yapılmaz
        sweeper.run(Instant.now().plus(Duration.ofDays(1)));
        assertThat(countRows("select count(*) from payout_ledger where payment_ref = ? and kind = 'PAYOUT'", p.ref()))
                .isEqualTo(1);
    }
}

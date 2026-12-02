package com.bitadilat.it.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.bitadilat.it.payment.CraftgateMock.RefundOutcome;
import com.bitadilat.payment.service.PaymentSweeper;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * İptal → iade (outbox), şikayet → bölüşme. Craftgate'e giden iade istekleri (gövde, sıra, sayı) WireMock'ta doğrulanır;
 * Craftgate hata/kopma durumunda sweeper yeniden dener ve Craftgate'e "ne kadar iade edildi" sorulduğu için çifte iade olmaz.
 */
class PaymentRefundAndDisputeWireMockTest extends PaymentApiTestBase {

    @Autowired
    PaymentSweeper sweeper;

    /** Craftgate'e giden istekler, eskiden yeniye: {@code "GET /path"}. */
    private List<String> craftgateCalls() {
        List<ServeEvent> events = new ArrayList<>(CraftgateMock.server().getAllServeEvents());
        Collections.reverse(events);
        List<String> calls = new ArrayList<>();
        for (ServeEvent e : events) {
            calls.add(e.getRequest().getMethod() + " " + e.getRequest().getUrl());
        }
        return calls;
    }

    private JsonNode cancel(Paid p, Account who) throws Exception {
        Api.Resp r = api.post("/api/v1/jobs/" + p.jobId() + "/cancel", who.access(), Map.of("reason", "PLANS_CHANGED"));
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json();
    }

    private Paid paidJob(String labor, String materials) throws Exception {
        return payAndLock(openRequestWithOffer(labor, materials));
    }

    // ─── d) İptal → refund outbox → Craftgate ───────────────────────────────

    @Test
    @DisplayName("[UC11, UC05] Kabul edilen iptal: müşteri iptal eder → Craftgate'e önce iade durumu sorulur, sonra POST /refunds (paymentId, conversationId, PROVIDER) → REFUNDED_TO_CUSTOMER; defter, timeline ve admin özeti tutarlı")
    void cancelledJobIsRefundedThroughCraftgateWithCorrectRequest() throws Exception {
        Paid p = paidJob("500", "100"); // 600,00
        CraftgateMock.stubFullRefund(p.craftgatePaymentId(), "600.00", RefundOutcome.OK);

        JsonNode detail = cancel(p, p.setup().customer());
        assertThat(detail.get("status").asString()).isEqualTo("CANCELLED");
        assertThat(detail.get("payment").get("status").asString()).isEqualTo("REFUNDED_TO_CUSTOMER");
        assertThat(detail.get("payment").get("pendingAction").isNull()).isTrue();
        assertThat(detail.get("payment").get("refundedAmount").decimalValue()).isEqualByComparingTo("600.00");

        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUNDS)).isEqualTo(1);
        JsonNode body = json.readTree(CraftgateMock.posted(CraftgateMock.REFUNDS).get(0).getBodyAsString());
        assertThat(body.get("paymentId").asLong()).isEqualTo(p.craftgatePaymentId());
        assertThat(body.get("conversationId").asString()).isEqualTo(p.conversationId());
        assertThat(body.get("refundDestinationType").asString()).isEqualTo("PROVIDER");
        // İade göndermeden önce Craftgate'e iade durumu sorulur (zaten iade edilmiş mi?)
        List<String> calls = craftgateCalls();
        String report = "GET /payment-reporting/v1/payments/" + p.craftgatePaymentId();
        assertThat(calls).contains(report);
        assertThat(calls.indexOf(report)).isLessThan(calls.indexOf("POST " + CraftgateMock.REFUNDS));

        assertThat(escrowStatusOfRef(p.ref())).isEqualTo("REFUNDED_TO_CUSTOMER");
        assertThat(jdbc.queryForObject("select status from service_requests where id = ?::uuid", String.class,
                p.setup().requestId())).isEqualTo("CANCELLED");
        assertThat(ledger(p.ref(), "REFUND")).isEqualByComparingTo("600.00");
        assertThat(ledger(p.ref(), "PAYOUT")).isEqualByComparingTo("0");
        assertThat(timelineTypes(p.setup().customer(), p.jobId())).containsSubsequence("PAYMENT_LOCKED",
                "REFUND_REQUESTED", "REFUNDED");
        assertThat(countRows("select count(*) from notifications where user_id = ?::uuid and type = 'JOB_CANCELLED'",
                p.setup().pro().id())).isEqualTo(1);

        Api.Resp summary = api.get("/api/v1/admin/payments/summary", admin().access());
        assertThat(summary.json().get("refundedToCustomersTotal").decimalValue()).isEqualByComparingTo("600.00");
        assertThat(summary.json().get("vaultTotal").decimalValue()).isEqualByComparingTo("0");
        assertThat(summary.json().get("counts").get("refunded").asInt()).isEqualTo(1);
        Api.Resp history = api.get("/api/v1/me/payments", p.setup().customer().access());
        assertThat(history.json().get("items").get(0).get("status").asString()).isEqualTo("REFUNDED_TO_CUSTOMER");
        assertThat(history.json().get("items").get(0).get("refundedAmount").decimalValue()).isEqualByComparingTo("600.00");
    }

    @Test
    @DisplayName("[UC11] Craftgate iadeyi 500 ile reddederse iptal yine de geçerli (200, LOCKED + pendingAction=REFUND); sweeper artan aralıkla yeniden dener ve ikinci denemede tek iade gider")
    void refundServerErrorIsRetriedBySweeperWithoutDoubleRefund() throws Exception {
        Paid p = paidJob("500", "100");
        CraftgateMock.stubFullRefund(p.craftgatePaymentId(), "600.00", RefundOutcome.SERVER_ERROR, RefundOutcome.OK);

        JsonNode detail = cancel(p, p.setup().customer());
        assertThat(detail.get("status").asString()).isEqualTo("CANCELLED");
        assertThat(detail.get("payment").get("status").asString()).isEqualTo("LOCKED");
        assertThat(detail.get("payment").get("pendingAction").asString()).isEqualTo("REFUND");
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUNDS)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select refund_attempts from escrow_payment where ref = ?", Integer.class, p.ref()))
                .isEqualTo(1);
        assertThat(ledger(p.ref(), "REFUND")).isEqualByComparingTo("0");
        Api.Resp pendingSummary = api.get("/api/v1/admin/payments/summary", admin().access());
        assertThat(pendingSummary.json().get("counts").get("pendingAction").asInt()).isEqualTo(1);
        assertThat(pendingSummary.json().get("vaultTotal").decimalValue()).isEqualByComparingTo("600.00");

        // Bekleme süresi dolmadan sweeper dokunmaz
        sweeper.run(Instant.now());
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUNDS)).isEqualTo(1);

        // Süre dolunca yeniden dener, bu kez Craftgate başarılı
        sweeper.run(Instant.now().plus(Duration.ofMinutes(10)));
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUNDS)).isEqualTo(2);
        assertThat(escrowStatusOfRef(p.ref())).isEqualTo("REFUNDED_TO_CUSTOMER");
        assertThat(ledger(p.ref(), "REFUND")).isEqualByComparingTo("600.00");
        assertThat(countRows("select count(*) from payout_ledger where payment_ref = ? and kind = 'REFUND'", p.ref()))
                .isEqualTo(1);
        assertThat(countRows("select count(*) from notifications where user_id = ?::uuid and type = 'REFUND_COMPLETED'",
                p.setup().customer().id())).isEqualTo(1);
        // Tamamlanmış iade tekrar çalışan sweeper'da yeniden gönderilmez
        sweeper.run(Instant.now().plus(Duration.ofHours(1)));
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUNDS)).isEqualTo(2);
    }

    @Test
    @DisplayName("[UC11] İade Craftgate'te gerçekleşti ama yanıt kayboldu (bağlantı koptu): sweeper Craftgate'e sorar, FULLY_REFUNDED görür, ikinci POST /refunds GÖNDERMEZ; defter yalnızca bir kez işlenir")
    void refundExecutedButResponseLostIsNeverSentTwice() throws Exception {
        Paid p = paidJob("500", "100");
        String scenario = CraftgateMock.stubFullRefund(p.craftgatePaymentId(), "600.00", RefundOutcome.LOST_AFTER_REFUND);

        JsonNode detail = cancel(p, p.setup().customer());
        // WireMock bağlantı koparma yanıtında senaryo durumunu ilerletmez: Craftgate'in iadeyi işlediğini elle işaretle.
        CraftgateMock.server().setScenarioState(scenario, "REFUNDED");
        assertThat(detail.get("payment").get("status").asString()).isEqualTo("LOCKED");
        assertThat(detail.get("payment").get("pendingAction").asString()).isEqualTo("REFUND");
        // JDK'nın HttpURLConnection'ı koparılan POST'u bir kez kendiliğinden yeniden gönderir (sun.net.http.retryPost):
        // iptal denemesi Craftgate'te 1 veya 2 istek olarak görünebilir; önemli olan sweeper'ın yenisini göndermemesi.
        int sentByCancel = CraftgateMock.countPosts(CraftgateMock.REFUNDS);
        assertThat(sentByCancel).isBetween(1, 2);

        sweeper.run(Instant.now().plus(Duration.ofMinutes(10)));
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUNDS)).as("sweeper ikinci iade isteği göndermemeli")
                .isEqualTo(sentByCancel);
        assertThat(escrowStatusOfRef(p.ref())).isEqualTo("REFUNDED_TO_CUSTOMER");
        assertThat(countRows("select count(*) from payout_ledger where payment_ref = ? and kind = 'REFUND'", p.ref()))
                .isEqualTo(1);
        Api.Resp t = api.get("/api/v1/jobs/" + p.jobId() + "/payment/timeline", admin().access());
        boolean alreadyNote = false;
        for (JsonNode e : t.json().get("events")) {
            alreadyNote |= "ALREADY_REFUNDED_AT_GATEWAY".equals(e.get("note").asString());
        }
        assertThat(alreadyNote).as("REFUNDED olayı ALREADY_REFUNDED_AT_GATEWAY notunu taşımalı").isTrue();
    }

    @Test
    @DisplayName("[UC11] Craftgate'te kısmen iade edilmiş ödeme: yalnızca KALAN tutar kalem iadesiyle (POST /refund-transactions) gönderilir, toplamdan fazlası asla")
    void partiallyRefundedAtCraftgateOnlyRemainderIsSent() throws Exception {
        Paid p = paidJob("500", "100"); // 600,00; panelden elle 250,00 iade edilmiş
        long pid = p.craftgatePaymentId();
        CraftgateMock.stubReport(pid, null, null, "PARTIAL_REFUNDED", "600.00");
        CraftgateMock.stubTxRefunds(pid, "250.00");
        CraftgateMock.stubRetrieve(pid, "SUCCESS", "600.00", p.conversationId(), null);
        CraftgateMock.server().stubFor(com.github.tomakehurst.wiremock.client.WireMock
                .post(com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo(CraftgateMock.REFUND_TX))
                .willReturn(CraftgateMock.json(200, CraftgateMock.txRefundOk(pid, "350.00"))));

        JsonNode detail = cancel(p, p.setup().customer());
        assertThat(detail.get("payment").get("status").asString()).isEqualTo("REFUNDED_TO_CUSTOMER");
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUNDS)).as("tam iade gönderilmemeli").isZero();
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUND_TX)).isEqualTo(1);
        JsonNode body = json.readTree(CraftgateMock.posted(CraftgateMock.REFUND_TX).get(0).getBodyAsString());
        assertThat(body.get("paymentTransactionId").asLong()).isEqualTo(CraftgateMock.txId(pid));
        assertThat(body.get("refundPrice").decimalValue()).isEqualByComparingTo("350.00");
        assertThat(body.get("conversationId").asString()).isEqualTo(p.conversationId());
        assertThat(body.get("refundDestinationType").asString()).isEqualTo("PROVIDER");
        // Müşteri toplamı tam bir kez almış sayılır: defterde tek REFUND satırı, toplam tutarla
        assertThat(ledger(p.ref(), "REFUND")).isEqualByComparingTo("600.00");
    }

    @Test
    @DisplayName("[UC11, UC13] Craftgate'te toplam kadar iade görünüyor ama durum 'tam iade' değil (tutarsız): para GÖNDERİLMEZ, kayıt REFUND_NEEDS_REVIEW ile elle incelemeye düşer ve admin listesinde görünür")
    void inconsistentRefundStateSendsNoMoneyAndGoesToReview() throws Exception {
        Paid p = paidJob("500", "100");
        long pid = p.craftgatePaymentId();
        CraftgateMock.stubReport(pid, null, null, "NOT_REFUNDED", "600.00");
        CraftgateMock.stubTxRefunds(pid, "600.00");

        JsonNode detail = cancel(p, p.setup().customer());
        assertThat(detail.get("status").asString()).isEqualTo("CANCELLED");
        assertThat(detail.get("payment").get("status").asString()).isEqualTo("LOCKED");
        assertThat(detail.get("payment").get("errorCode").asString()).isEqualTo("REFUND_NEEDS_REVIEW");
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUNDS)).isZero();
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUND_TX)).isZero();

        Api.Resp review = api.get("/api/v1/admin/payments/review", admin().access());
        assertThat(review.status()).as(review.body()).isEqualTo(200);
        assertThat(review.json().get("items")).hasSize(1);
        assertThat(review.json().get("items").get(0).get("ref").asString()).isEqualTo(p.ref());
        assertThat(review.json().get("items").get(0).get("errorCode").asString()).isEqualTo("REFUND_NEEDS_REVIEW");
        // Sweeper elle incelemedeki kayda dokunmaz
        sweeper.run(Instant.now().plus(Duration.ofDays(1)));
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUNDS)).isZero();
    }

    // ─── e) Şikayet → DISPUTED → admin kararı ───────────────────────────────

    private record Disputed(Paid paid, String complaintId) {
    }

    /** Teslim edilmiş (WORK_FINISHED) işe müşteri şikayet açar: iş ve emanet DISPUTED. */
    private Disputed disputedJob(String labor, String materials) throws Exception {
        Paid p = paidJob(labor, materials);
        deliverWork(p);
        Api.Resp c = api.post("/api/v1/jobs/" + p.jobId() + "/complaint", p.setup().customer().access(),
                Map.of("reason", "EXTRA_CHARGE", "description", "Teklif dışı ek ücret talep edildi, kabul etmedim."));
        assertThat(c.status()).as(c.body()).isEqualTo(201);
        return new Disputed(p, c.json().get("id").asString());
    }

    private Api.Resp decide(Account admin, Disputed d, String decision) throws Exception {
        return api.post("/api/v1/admin/complaints/" + d.complaintId() + "/decision", admin.access(), Map.of(
                "decision", decision, "note", "Mesajlar ve kanıtlar incelendi, karar bu yönde.",
                "warnPro", false, "suspendPro", false));
    }

    @Test
    @DisplayName("[UC13] Şikayet → DISPUTED → admin %50/%50: Craftgate'e önce iade toplamı sorulur, sonra tam yarısı (HALF_UP 600,50) POST /refund-transactions ile iade edilir → SPLIT_SETTLED; DISPUTED iken inceleme çözümü 409 ESCROW_DISPUTED")
    void complaintThenSplitDecisionSendsHalfRefundToCraftgate() throws Exception {
        Disputed d = disputedJob("901", "300"); // 1201,00 → yarısı 600,50
        Paid p = d.paid();
        long pid = p.craftgatePaymentId();
        assertThat(jobStatus(p.jobId())).isEqualTo("DISPUTED");
        assertThat(escrowStatusOfJob(p.jobId())).isEqualTo("DISPUTED");
        assertThat(jdbc.queryForObject("select auto_complete_at from jobs where id = ?::uuid", java.sql.Timestamp.class,
                p.jobId())).as("itiraz otomatik aktarımı durdurur").isNull();
        Account admin = admin();
        int callsBefore = craftgateCalls().size();

        // DISPUTED iken elle inceleme çözümü para hareketi yapamaz: önce "incelemede değil", kod verilince ESCROW_DISPUTED
        Map<String, Object> resolve = Map.of("resolution", "RETRY_REFUND", "note", "Elle iade denemesi yapılıyor.");
        Api.Resp notInReview = api.post("/api/v1/admin/payments/" + p.ref() + "/resolve", admin.access(), resolve);
        assertThat(notInReview.status()).isEqualTo(409);
        jdbc.update("update escrow_payment set error_code = 'REFUND_NEEDS_REVIEW' where ref = ?", p.ref());
        Api.Resp disputed = api.post("/api/v1/admin/payments/" + p.ref() + "/resolve", admin.access(), resolve);
        assertThat(disputed.status()).isEqualTo(409);
        assertThat(disputed.code()).isEqualTo("ESCROW_DISPUTED");
        assertThat(craftgateCalls()).as("ESCROW_DISPUTED Craftgate'e gitmeden reddedilir").hasSize(callsBefore);
        jdbc.update("update escrow_payment set error_code = null where ref = ?", p.ref());
        assertThat(escrowStatusOfRef(p.ref())).isEqualTo("DISPUTED");

        // Craftgate: henüz iade yok; kalem iadesi kabul edilir
        CraftgateMock.stubReport(pid, null, null, "NOT_REFUNDED", "1201.00");
        CraftgateMock.stubTxRefunds(pid);
        CraftgateMock.stubRetrieve(pid, "SUCCESS", "1201.00", p.conversationId(), null);
        CraftgateMock.server().stubFor(com.github.tomakehurst.wiremock.client.WireMock
                .post(com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo(CraftgateMock.REFUND_TX))
                .willReturn(CraftgateMock.json(200, CraftgateMock.txRefundOk(pid, "600.50"))));

        Api.Resp decision = decide(admin, d, "SPLIT_50_50");
        assertThat(decision.status()).as(decision.body()).isEqualTo(200);

        List<String> calls = craftgateCalls();
        assertThat(calls.indexOf("GET /payment-reporting/v1/payments/" + pid))
                .isLessThan(calls.indexOf("POST " + CraftgateMock.REFUND_TX));
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUND_TX)).isEqualTo(1);
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUNDS)).isZero();
        JsonNode body = json.readTree(CraftgateMock.posted(CraftgateMock.REFUND_TX).get(0).getBodyAsString());
        assertThat(body.get("paymentTransactionId").asLong()).isEqualTo(CraftgateMock.txId(pid));
        assertThat(body.get("refundPrice").decimalValue()).isEqualByComparingTo("600.50");
        assertThat(body.get("conversationId").asString()).isEqualTo(p.conversationId());

        assertThat(escrowStatusOfRef(p.ref())).isEqualTo("SPLIT_SETTLED");
        assertThat(jobStatus(p.jobId())).isEqualTo("RESOLVED");
        assertThat(ledger(p.ref(), "REFUND")).isEqualByComparingTo("600.50");
        assertThat(ledger(p.ref(), "PAYOUT")).isEqualByComparingTo("600.50");
        assertThat(ledger(p.ref(), "COMMISSION")).as("bölüşmede komisyon yok").isEqualByComparingTo("0");
        Api.Resp complaint = api.get("/api/v1/complaints/" + d.complaintId(), p.setup().customer().access());
        assertThat(complaint.json().get("refundAmount").decimalValue()).isEqualByComparingTo("600.50");
        assertThat(complaint.json().get("proAmount").decimalValue()).isEqualByComparingTo("600.50");
        assertThat(timelineTypes(p.setup().customer(), p.jobId())).contains("DISPUTE_OPENED", "SPLIT_SETTLED");

        Api.Resp summary = api.get("/api/v1/admin/payments/summary", admin.access());
        assertThat(summary.json().get("refundedToCustomersTotal").decimalValue()).isEqualByComparingTo("600.50");
        assertThat(summary.json().get("paidToProsTotal").decimalValue()).isEqualByComparingTo("600.50");
        assertThat(summary.json().get("commissionEarnedTotal").decimalValue()).isEqualByComparingTo("0");
        assertThat(summary.json().get("counts").get("split").asInt()).isEqualTo(1);
        // Aynı karar ikinci kez uygulanamaz, Craftgate'e yeni istek gitmez
        assertThat(decide(admin, d, "SPLIT_50_50").status()).isEqualTo(409);
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUND_TX)).isEqualTo(1);
    }

    @Test
    @DisplayName("[UC13] Bölüşme kararında Craftgate kapalı → 502 GATEWAY_ERROR ve HİÇBİR ŞEY değişmez (emanet DISPUTED, defter/denetim satırı yok); Craftgate düzelince karar uygulanır")
    void splitDecisionWhenCraftgateFailsChangesNothing() throws Exception {
        Disputed d = disputedJob("500", "100"); // 600,00 → 300,00
        Paid p = d.paid();
        long pid = p.craftgatePaymentId();
        Account admin = admin();
        CraftgateMock.stubReport(pid, null, null, "NOT_REFUNDED", "600.00");
        CraftgateMock.stubTxRefunds(pid);
        CraftgateMock.stubRetrieve(pid, "SUCCESS", "600.00", p.conversationId(), null);
        CraftgateMock.server().stubFor(com.github.tomakehurst.wiremock.client.WireMock
                .post(com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo(CraftgateMock.REFUND_TX))
                .willReturn(CraftgateMock.json(500, CraftgateMock.error("5000", "Internal error", "UNKNOWN"))));

        Api.Resp failed = decide(admin, d, "SPLIT_50_50");
        assertThat(failed.status()).as(failed.body()).isEqualTo(502);
        assertThat(failed.code()).isEqualTo("GATEWAY_ERROR");
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUND_TX)).isEqualTo(1);
        assertThat(escrowStatusOfRef(p.ref())).isEqualTo("DISPUTED");
        assertThat(jobStatus(p.jobId())).isEqualTo("DISPUTED");
        assertThat(countRows("select count(*) from payout_ledger where payment_ref = ?", p.ref())).isZero();
        assertThat(countRows("select count(*) from admin_actions where action = 'DECIDE_COMPLAINT'")).isZero();
        assertThat(countRows("select count(*) from notifications where type = 'COMPLAINT_DECIDED'")).isZero();

        // Craftgate düzeldi
        CraftgateMock.server().stubFor(com.github.tomakehurst.wiremock.client.WireMock
                .post(com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo(CraftgateMock.REFUND_TX))
                .willReturn(CraftgateMock.json(200, CraftgateMock.txRefundOk(pid, "300.00"))));
        assertThat(decide(admin, d, "SPLIT_50_50").status()).isEqualTo(200);
        assertThat(escrowStatusOfRef(p.ref())).isEqualTo("SPLIT_SETTLED");
        assertThat(ledger(p.ref(), "REFUND")).isEqualByComparingTo("300.00");
        assertThat(countRows("select count(*) from admin_actions where action = 'DECIDE_COMPLAINT'")).isEqualTo(1);
    }

    @Test
    @DisplayName("[UC13] Craftgate'te beklenmeyen iade görünürse (100 TL) bölüşme ve ustaya aktarım kararları 409 ile durur: yeni iade/aktarım yok, emanet DISPUTED kalır")
    void decisionsStopWhenCraftgateShowsUnexpectedRefund() throws Exception {
        Disputed d = disputedJob("500", "100");
        Paid p = d.paid();
        long pid = p.craftgatePaymentId();
        Account admin = admin();
        CraftgateMock.stubReport(pid, null, null, "PARTIAL_REFUNDED", "600.00");
        CraftgateMock.stubTxRefunds(pid, "100.00");

        Api.Resp split = decide(admin, d, "SPLIT_50_50");
        assertThat(split.status()).isEqualTo(409);
        assertThat(split.code()).isEqualTo("ILLEGAL_STATE");
        Api.Resp release = decide(admin, d, "RELEASE_TO_PRO");
        assertThat(release.status()).isEqualTo(409);
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUND_TX)).isZero();
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUNDS)).isZero();
        assertThat(escrowStatusOfRef(p.ref())).isEqualTo("DISPUTED");
        assertThat(countRows("select count(*) from payout_ledger where payment_ref = ?", p.ref())).isZero();
    }
}

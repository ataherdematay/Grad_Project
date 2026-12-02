package com.bitadilat.it.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.bitadilat.payment.service.PaymentSweeper;
import com.github.tomakehurst.wiremock.http.Fault;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * 3DS başarısızlığı, terk, 10 dakikalık yeniden deneme kuralı, geç başarı ve Craftgate kesintisi. Craftgate tarafı
 * WireMock'tur: SDK'nın gerçek HTTP isteği, gerçek yanıt zarfı ve gerçek bağlantı hataları kullanılır.
 */
class PaymentFailureAndRetryWireMockTest extends PaymentApiTestBase {

    @Autowired
    PaymentSweeper sweeper;

    private void ageAttempt(String ref, String interval) {
        jdbc.update("update escrow_payment set created_at = now() - interval '" + interval + "' where ref = ?", ref);
    }

    private JsonNode result(Account who, String ref) throws Exception {
        Api.Resp r = api.get("/api/v1/payments/" + ref, who.access());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json();
    }

    @Test
    @DisplayName("[UC05] 3DS başarısız (banka reddi): FAILED + Craftgate hata grubu mesajı; kart ücreti yok, teklif/talep açık kalır, hemen yeniden denenebilir")
    void bankDeclineMarksFailedAndCustomerCanRetryImmediately() throws Exception {
        Setup s = openRequestWithOffer("500", "100");
        long pid = CraftgateMock.nextPaymentId();
        String ref = startPayment(s, pid)[0];
        String conv = conversationIdOf(ref);

        CraftgateMock.stubRetrieve(pid, "FAILURE", "600.00", conv, "NOT_SUFFICIENT_FUNDS");
        assertThat(bankReturn(conv, pid, "FAILURE", "", true).status()).isEqualTo(303);

        JsonNode r = result(s.customer(), ref);
        assertThat(r.get("status").asString()).isEqualTo("FAILED");
        assertThat(r.get("errorMessage").asString()).contains("bakiyesi");
        assertThat(r.get("jobId").isNull()).isTrue();
        assertThat(CraftgateMock.countPosts(CraftgateMock.COMPLETE)).as("başarısız 3DS tamamlanmaz").isZero();
        assertThat(jdbc.queryForObject("select status from offers where id = ?::uuid", String.class, s.offerId()))
                .isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select status from service_requests where id = ?::uuid", String.class,
                s.requestId())).isEqualTo("OPEN");
        assertThat(countRows("select count(*) from jobs")).isZero();

        // FAILED kayıt yeni denemeyi engellemez (kısmi benzersiz indeks yalnızca INITIALIZED'ı kapsar)
        long pid2 = CraftgateMock.nextPaymentId();
        String ref2 = startPayment(s, pid2)[0];
        assertThat(ref2).isNotEqualTo(ref);
        assertThat(CraftgateMock.countPosts(CraftgateMock.INIT)).isEqualTo(2);
        // Bankada vazgeçme: paymentId boş gelir, Craftgate hâlâ 3DS'te görür → FAILED (genel mesaj)
        CraftgateMock.stubRetrieve(pid2, "INIT_THREEDS", "600.00", conversationIdOf(ref2), null);
        assertThat(bankReturn(conversationIdOf(ref2), 0, "FAILURE", "", true).status()).isEqualTo(303);
        assertThat(escrowStatusOfRef(ref2)).isEqualTo("FAILED");
        assertThat(result(s.customer(), ref2).get("errorMessage").asString()).contains("3D Secure");
    }

    @Test
    @DisplayName("[UC05] 3DS terk: 10 dakikadan genç deneme 409 PAYMENT_IN_PROGRESS (Craftgate'e sorulmaz); 10 dk sonra INIT_THREEDS ise eski deneme FAILED/THREEDS_ABANDONED olur, yeni deneme başlar; CALLBACK_THREEDS ise beklenir")
    void abandonedThreeDsRetryRuleAfterTenMinutes() throws Exception {
        Setup s = openRequestWithOffer("500", "100");
        long pid1 = CraftgateMock.nextPaymentId();
        String ref1 = startPayment(s, pid1)[0];

        // Genç deneme: yeni ödeme bekletilir ve Craftgate'e hiç sorulmaz
        Api.Resp young = initPayment(s.customer(), s.offerId());
        assertThat(young.status()).isEqualTo(409);
        assertThat(young.code()).isEqualTo("PAYMENT_IN_PROGRESS");
        assertThat(CraftgateMock.countGets("/payment/v1/card-payments/" + pid1)).isZero();
        assertThat(CraftgateMock.countPosts(CraftgateMock.INIT)).isEqualTo(1);

        // 11 dakika sonra ama banka dönüşü yolda (CALLBACK_THREEDS): para çekilmiş olabilir → hâlâ bekletilir
        ageAttempt(ref1, "11 minutes");
        CraftgateMock.stubRetrieve(pid1, "CALLBACK_THREEDS", "600.00", conversationIdOf(ref1), null);
        Api.Resp callbackPending = initPayment(s.customer(), s.offerId());
        assertThat(callbackPending.status()).isEqualTo(409);
        assertThat(callbackPending.code()).isEqualTo("PAYMENT_IN_PROGRESS");
        assertThat(escrowStatusOfRef(ref1)).isEqualTo("INITIALIZED");

        // Craftgate yanıt vermiyorsa da bekletilir (belirsizlikte iptal yok)
        CraftgateMock.stubRetrieveFault(pid1, Fault.CONNECTION_RESET_BY_PEER);
        assertThat(initPayment(s.customer(), s.offerId()).status()).isEqualTo(409);
        assertThat(escrowStatusOfRef(ref1)).isEqualTo("INITIALIZED");

        // Craftgate: 3DS bankada hiç bitmedi (INIT_THREEDS) → eski deneme terk edilir, yeni deneme başlar
        CraftgateMock.stubRetrieve(pid1, "INIT_THREEDS", "600.00", conversationIdOf(ref1), null);
        long pid2 = CraftgateMock.nextPaymentId();
        CraftgateMock.stubInit(pid2);
        Api.Resp retry = initPayment(s.customer(), s.offerId());
        assertThat(retry.status()).as(retry.body()).isEqualTo(200);
        assertThat(escrowStatusOfRef(ref1)).isEqualTo("FAILED");
        JsonNode old = result(s.customer(), ref1);
        assertThat(old.get("errorCode").asString()).isEqualTo("THREEDS_ABANDONED");
        assertThat(old.get("errorMessage").asString()).contains("ücret alınmadı");
        assertThat(CraftgateMock.countPosts(CraftgateMock.COMPLETE)).as("terk edilen ödeme tamamlanmaz").isZero();
        assertThat(CraftgateMock.countPosts(CraftgateMock.INIT)).isEqualTo(2);
        assertThat(escrowStatusOfRef(retry.json().get("ref").asString())).isEqualTo("INITIALIZED");
        // Bir talepte tek INITIALIZED kuralı
        assertThat(countRows("select count(*) from escrow_payment where status = 'INITIALIZED'")).isEqualTo(1);
    }

    @Test
    @DisplayName("[UC05] Geç başarı: FAILED(THREEDS_ABANDONED) ödemeye banka başarısı gelirse Craftgate doğrular, ödeme LOCKED olur ve iş açılır (complete3ds çağrılmaz)")
    void lateBankSuccessAfterAbandonmentLocksPaymentAndOpensJob() throws Exception {
        Setup s = openRequestWithOffer("500", "100");
        long pid = CraftgateMock.nextPaymentId();
        String ref = startPayment(s, pid)[0];
        String conv = conversationIdOf(ref);

        // Zamanlayıcı: 3 saat sonra Craftgate hâlâ 3DS'te diyor → terk
        ageAttempt(ref, "3 hours");
        CraftgateMock.stubRetrieve(pid, "INIT_THREEDS", "600.00", conv, null);
        sweeper.run(Instant.now());
        assertThat(escrowStatusOfRef(ref)).isEqualTo("FAILED");
        assertThat(result(s.customer(), ref).get("errorCode").asString()).isEqualTo("THREEDS_ABANDONED");
        assertThat(countRows("select count(*) from jobs")).isZero();

        // Banka sonradan başarı bildirir; Craftgate parayı gerçekten çekmiş görür
        CraftgateMock.stubRetrieve(pid, "SUCCESS", "600.00", conv, null);
        assertThat(bankReturn(conv, pid, "SUCCESS", "WAITING", true).status()).isEqualTo(303);

        JsonNode r = result(s.customer(), ref);
        assertThat(r.get("status").asString()).isEqualTo("LOCKED");
        String jobId = r.get("jobId").asString();
        assertThat(jobStatus(jobId)).isEqualTo("AWAITING_APPOINTMENT");
        assertThat(CraftgateMock.countPosts(CraftgateMock.COMPLETE)).as("terk edilen ödeme bizim tarafımızdan tamamlanmaz").isZero();
        JsonNode timeline = api.get("/api/v1/jobs/" + jobId + "/payment/timeline", s.customer().access()).json();
        boolean lateNote = false;
        for (JsonNode e : timeline.get("events")) {
            if ("PAYMENT_LOCKED".equals(e.get("type").asString())) {
                lateNote = "LATE_SUCCESS".equals(e.get("note").asString());
            }
        }
        assertThat(lateNote).as("PAYMENT_LOCKED olayı LATE_SUCCESS notunu taşımalı").isTrue();
    }

    @Test
    @DisplayName("[UC05] Geç başarı + yarış: talep başka ödemeyle atanmışsa geç gelen para Craftgate'e POST /refunds ile tam iade edilir (REFUNDED_TO_CUSTOMER, REQUEST_ALREADY_ASSIGNED), iş açılmaz")
    void lateSuccessAfterRequestAssignedIsRefundedThroughCraftgate() throws Exception {
        Setup s = openRequestWithOffer("500", "100");
        long pid1 = CraftgateMock.nextPaymentId();
        String ref1 = startPayment(s, pid1)[0];
        String conv1 = conversationIdOf(ref1);

        // Müşteri 11 dk sonra yeniden dener (INIT_THREEDS): ilk deneme terk, ikinci deneme ödenir
        ageAttempt(ref1, "11 minutes");
        CraftgateMock.stubRetrieve(pid1, "INIT_THREEDS", "600.00", conv1, null);
        long pid2 = CraftgateMock.nextPaymentId();
        CraftgateMock.stubInit(pid2);
        String ref2 = initPayment(s.customer(), s.offerId()).json().get("ref").asString();
        String conv2 = conversationIdOf(ref2);
        CraftgateMock.stubComplete(pid2, "SUCCESS", "600.00", conv2, null);
        assertThat(bankReturn(conv2, pid2, "SUCCESS", "WAITING", true).status()).isEqualTo(303);
        assertThat(escrowStatusOfRef(ref2)).isEqualTo("LOCKED");

        // İlk denemenin bankası geç başarı bildirir: para gerçekten çekilmiş
        CraftgateMock.stubRetrieve(pid1, "SUCCESS", "600.00", conv1, null);
        CraftgateMock.stubFullRefund(pid1, "600.00", CraftgateMock.RefundOutcome.OK);
        assertThat(bankReturn(conv1, pid1, "SUCCESS", "WAITING", true).status()).isEqualTo(303);

        assertThat(escrowStatusOfRef(ref1)).isEqualTo("REFUNDED_TO_CUSTOMER");
        assertThat(jdbc.queryForObject("select error_code from escrow_payment where ref = ?", String.class, ref1))
                .isEqualTo("REQUEST_ALREADY_ASSIGNED");
        assertThat(countRows("select count(*) from jobs")).as("yalnızca ikinci ödemenin işi").isEqualTo(1);
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUNDS)).isEqualTo(1);
        JsonNode refundBody = json.readTree(CraftgateMock.posted(CraftgateMock.REFUNDS).get(0).getBodyAsString());
        assertThat(refundBody.get("paymentId").asLong()).isEqualTo(pid1);
        assertThat(refundBody.get("conversationId").asString()).isEqualTo(conv1);
        assertThat(refundBody.get("refundDestinationType").asString()).isEqualTo("PROVIDER");
        assertThat(ledger(ref1, "REFUND")).isEqualByComparingTo("600.00");
        assertThat(ledger(ref2, "REFUND")).isEqualByComparingTo("0");
        assertThat(escrowStatusOfRef(ref2)).as("asıl ödeme etkilenmez").isEqualTo("LOCKED");
    }

    @Test
    @DisplayName("[UC05] Craftgate 5xx / bağlantı kopması (init): uygun hata kodu, ödeme FAILED, iş/teklif/talep tutarlı, Craftgate düzelince yeniden deneme çalışır")
    void craftgateOutageOnInitLeavesNoInconsistentState() throws Exception {
        Setup s = openRequestWithOffer("500", "100");

        Map<String, Runnable> outages = new LinkedHashMap<>();
        outages.put("bağlantı kopması", () -> CraftgateMock.stubInitFault(Fault.CONNECTION_RESET_BY_PEER));
        outages.put("boş yanıt", () -> CraftgateMock.stubInitFault(Fault.EMPTY_RESPONSE));
        outages.put("bozuk yanıt", () -> CraftgateMock.stubInitFault(Fault.MALFORMED_RESPONSE_CHUNK));
        outages.put("HTTP 502 boş gövde", () -> CraftgateMock.stubInitHttp(502, ""));
        outages.put("HTTP 500 HTML gövde", () -> CraftgateMock.stubInitHttp(500, "<html>Internal Server Error</html>"));
        // Craftgate'in kendi sistem hatası (yapılandırılmış gövdeli 5xx) ve banka sistem hatası da kart reddi değildir.
        outages.put("HTTP 500 Craftgate hata gövdesi", () -> CraftgateMock.stubInitHttp(500,
                CraftgateMock.error("5000", "Internal error", "UNKNOWN")));
        outages.put("HTTP 503 grupsuz hata gövdesi", () -> CraftgateMock.stubInitHttp(503,
                "{\"errors\":{\"errorCode\":\"5003\",\"errorDescription\":\"Service unavailable\"}}"));
        outages.put("banka sistem hatası", () -> CraftgateMock.stubInitHttp(400,
                CraftgateMock.error("10096", "System error", "COMMUNICATION_OR_SYSTEM_ERROR")));
        for (Map.Entry<String, Runnable> outage : outages.entrySet()) {
            outage.getValue().run();
            int initsBefore = CraftgateMock.countPosts(CraftgateMock.INIT);
            Api.Resp r = initPayment(s.customer(), s.offerId());
            assertThat(r.status()).as(outage.getKey() + ": " + r.body()).isEqualTo(502);
            assertThat(r.code()).as(outage.getKey()).isEqualTo("GATEWAY_ERROR");
            assertThat(r.body()).as("iç ayrıntı sızmamalı").doesNotContain("Exception").doesNotContain("craftgate.io");
            // JDK HttpURLConnection kopan POST'u kendiliğinden yeniden göndermemeli (sun.net.http.retryPost=false)
            assertThat(CraftgateMock.countPosts(CraftgateMock.INIT) - initsBefore)
                    .as(outage.getKey() + ": Craftgate'e tek 3ds-init isteği").isEqualTo(1);
            assertThat(r.json().get("message").asString()).as(outage.getKey() + ": kart suçlanmaz")
                    .doesNotContain("farklı bir kart");
        }

        assertThat(countRows("select count(*) from escrow_payment where status = 'FAILED'")).isEqualTo(outages.size());
        assertThat(countRows("select count(*) from escrow_payment where status <> 'FAILED'")).isZero();
        assertThat(countRows("select count(*) from jobs")).isZero();
        assertThat(jdbc.queryForObject("select status from offers where id = ?::uuid", String.class, s.offerId()))
                .isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select status from service_requests where id = ?::uuid", String.class,
                s.requestId())).isEqualTo("OPEN");

        // Craftgate düzeldi: aynı teklif için ödeme alınır
        CraftgateMock.stubInit(CraftgateMock.nextPaymentId());
        assertThat(initPayment(s.customer(), s.offerId()).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("[UC05] 3DS başlatmada gerçek kart reddi (Craftgate hata grubu NOT_SUFFICIENT_FUNDS / INVALID_CVC2): 402 PAYMENT_DECLINED + ref, kullanıcı mesajı gruba göre; ödeme FAILED, teklif açık")
    void realCardDeclineOnInitIs402WithRef() throws Exception {
        Setup s = openRequestWithOffer("500", "100");

        CraftgateMock.stubInitHttp(400, CraftgateMock.error("10051", "Not sufficient funds", "NOT_SUFFICIENT_FUNDS"));
        Api.Resp funds = initPayment(s.customer(), s.offerId());
        assertThat(funds.status()).as(funds.body()).isEqualTo(402);
        assertThat(funds.code()).isEqualTo("PAYMENT_DECLINED");
        assertThat(funds.json().get("message").asString()).contains("bakiyesi");
        String ref = funds.json().get("ref").asString();
        assertThat(escrowStatusOfRef(ref)).isEqualTo("FAILED");

        CraftgateMock.stubInitHttp(400, CraftgateMock.error("10084", "Invalid CVC", "INVALID_CVC2"));
        Api.Resp cvc = initPayment(s.customer(), s.offerId());
        assertThat(cvc.status()).as(cvc.body()).isEqualTo(402);
        assertThat(cvc.code()).isEqualTo("PAYMENT_DECLINED");
        assertThat(cvc.json().get("message").asString()).contains("CVC");

        assertThat(CraftgateMock.countPosts(CraftgateMock.INIT)).isEqualTo(2);
        assertThat(countRows("select count(*) from jobs")).isZero();
        assertThat(jdbc.queryForObject("select status from offers where id = ?::uuid", String.class, s.offerId()))
                .isEqualTo("PENDING");
    }

    @Test
    @DisplayName("[UC05] Craftgate banka dönüşünde yanıt vermiyor (complete3ds 5xx + sorgu kopuk): ödeme INITIALIZED kalır (para durumu belirsiz, resultUncertain), iş açılmaz; zamanlayıcı Craftgate düzelince LOCKED yapar")
    void craftgateDownAtCallbackKeepsPaymentUncertainThenSweeperRecovers() throws Exception {
        Setup s = openRequestWithOffer("500", "100");
        long pid = CraftgateMock.nextPaymentId();
        String ref = startPayment(s, pid)[0];
        String conv = conversationIdOf(ref);

        CraftgateMock.stubCompleteHttp(500, CraftgateMock.error("5000", "Internal error", "UNKNOWN"));
        CraftgateMock.stubRetrieveFault(pid, Fault.CONNECTION_RESET_BY_PEER);
        // Kullanıcıya hata sayfası değil, her zaman geri dönüş yönlendirmesi gider
        assertThat(bankReturn(conv, pid, "SUCCESS", "WAITING", true).status()).isEqualTo(303);

        JsonNode uncertain = result(s.customer(), ref);
        assertThat(uncertain.get("status").asString()).isEqualTo("INITIALIZED");
        assertThat(uncertain.get("resultUncertain").asBoolean()).isTrue();
        assertThat(countRows("select count(*) from jobs")).isZero();
        assertThat(jdbc.queryForObject("select status from offers where id = ?::uuid", String.class, s.offerId()))
                .isEqualTo("PENDING");
        // Belirsizken ikinci ödeme açılamaz (çifte çekim yok)
        assertThat(initPayment(s.customer(), s.offerId()).status()).isEqualTo(409);

        // Zamanlayıcı Craftgate hâlâ kapalıyken: hiçbir şey değişmez
        ageAttempt(ref, "45 minutes");
        sweeper.run(Instant.now());
        assertThat(escrowStatusOfRef(ref)).isEqualTo("INITIALIZED");

        // Craftgate düzelir: ödeme başarılı görünür → LOCKED + iş
        CraftgateMock.stubRetrieve(pid, "SUCCESS", "600.00", conv, null);
        sweeper.run(Instant.now().plus(Duration.ofMinutes(1)));
        JsonNode r = result(s.customer(), ref);
        assertThat(r.get("status").asString()).isEqualTo("LOCKED");
        assertThat(r.get("resultUncertain").asBoolean()).isFalse();
        assertThat(jobStatus(r.get("jobId").asString())).isEqualTo("AWAITING_APPOINTMENT");
    }
}

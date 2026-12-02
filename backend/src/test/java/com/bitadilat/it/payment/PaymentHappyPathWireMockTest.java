package com.bitadilat.it.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import com.bitadilat.payment.service.PaymentService;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * Mutlu yol ve sahte banka dönüşü: gerçek HTTP port + gerçek PostgreSQL + Craftgate SDK'sının gerçek HTTP istekleri
 * (WireMock). Uçtan uca zincir: kayıt/giriş → talep → teklif → ödeme → banka dönüşü → kabul → randevu → teslim → onay.
 */
class PaymentHappyPathWireMockTest extends PaymentApiTestBase {

    @Autowired
    PaymentService paymentService;

    @Test
    @DisplayName("[UC01-UC05, UC08-UC09] Mutlu yol: giriş → talep → teklif → 3DS ödeme → callback → LOCKED → teslim → onay → RELEASED_TO_PRO; "
            + "timeline, makbuz, geçmiş ve admin özeti tutarlı; Craftgate'e giden istek gövdeleri doğru")
    void happyPathFromLoginToPayoutAgainstCraftgateWireMock() throws Exception {
        // UC02 + UC04: 900 işçilik + 300 malzeme = 1200,00 TL
        Setup s = openRequestWithOffer("900", "300");
        assertThat(s.total()).isEqualByComparingTo("1200");

        // UC05: ödeme başlatma. İstemci tutar göndermez; sunucu tekliften alır.
        long pid = CraftgateMock.nextPaymentId();
        CraftgateMock.stubInit(pid);
        Api.Resp ok = initPayment(s.customer(), s.offerId());
        assertThat(ok.status()).as(ok.body()).isEqualTo(200);
        String ref = ok.json().get("ref").asString();
        assertThat(ok.json().get("htmlContent").asString()).contains("3D Secure");
        assertThat(escrowStatusOfRef(ref)).isEqualTo("INITIALIZED");

        // Craftgate'e giden 3ds-init isteği (SDK'nın gerçekte gönderdiği HTTP gövdesi)
        List<LoggedRequest> inits = CraftgateMock.posted(CraftgateMock.INIT);
        LoggedRequest sent = inits.get(inits.size() - 1);
        JsonNode body = json.readTree(sent.getBodyAsString());
        String conv = conversationIdOf(ref);
        assertThat(body.get("price").decimalValue()).isEqualByComparingTo("1200.00");
        assertThat(body.get("paidPrice").decimalValue()).isEqualByComparingTo("1200.00");
        assertThat(body.get("walletPrice").decimalValue()).isEqualByComparingTo("0");
        assertThat(body.get("currency").asString()).isEqualTo("TRY");
        assertThat(body.get("paymentPhase").asString()).isEqualTo("AUTH");
        assertThat(body.get("paymentGroup").asString()).isEqualTo("LISTING_OR_SUBSCRIPTION");
        assertThat(body.get("installment").asInt()).isEqualTo(1);
        assertThat(body.get("conversationId").asString()).isEqualTo(conv).isNotBlank();
        assertThat(body.get("externalId").asString()).isEqualTo(ref);
        assertThat(body.get("callbackUrl").asString()).endsWith("/api/payments/3ds/callback");
        assertThat(body.get("items")).hasSize(1);
        assertThat(body.get("items").get(0).get("price").decimalValue()).isEqualByComparingTo("1200.00");
        assertThat(body.get("items").get(0).get("externalId").asString()).isEqualTo(ref);
        assertThat(body.get("card").get("cardNumber").asString()).isEqualTo(CARD_NUMBER);
        // SDK kimlik başlıkları: x-signature = base64(sha256(url + apiKey + secretKey + rnd + gövde))
        assertThat(sent.getHeader("x-api-key")).isEqualTo(API_KEY);
        assertThat(sent.getHeader("x-auth-version")).isEqualTo("v1");
        String expectedSignature = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(
                (CraftgateMock.baseUrl() + CraftgateMock.INIT + API_KEY + SECRET_KEY + sent.getHeader("x-rnd-key")
                        + sent.getBodyAsString()).getBytes(StandardCharsets.UTF_8)));
        assertThat(sent.getHeader("x-signature")).isEqualTo(expectedSignature);
        // Kart numarası veritabanında yok, yalnızca son 4 hane
        assertThat(jdbc.queryForObject("select card_last4 from escrow_payment where ref = ?", String.class, ref))
                .isEqualTo("0001");

        // Banka dönüşü: geçerli imza, completeStatus=WAITING → sunucu Craftgate'ten 3DS'i tamamlar
        CraftgateMock.stubComplete(pid, "SUCCESS", "1200.00", conv, null);
        Api.Resp back = bankReturn(conv, pid, "SUCCESS", "WAITING", true);
        assertThat(back.status()).isEqualTo(303);
        assertThat(back.headers().firstValue("Location").orElse("")).isEqualTo("/api/payments/3ds/done?ref=" + ref);
        assertThat(CraftgateMock.posted(CraftgateMock.COMPLETE)).hasSize(1);
        assertThat(json.readTree(CraftgateMock.posted(CraftgateMock.COMPLETE).get(0).getBodyAsString())
                .get("paymentId").asLong()).isEqualTo(pid);

        // Emanet LOCKED, teklif kabul edildi, iş açıldı
        Api.Resp result = api.get("/api/v1/payments/" + ref, s.customer().access());
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.json().get("status").asString()).isEqualTo("LOCKED");
        assertThat(result.json().get("totalAmount").decimalValue()).isEqualByComparingTo("1200.00");
        assertThat(result.json().get("cardLast4").asString()).isEqualTo("0001");
        String jobId = result.json().get("jobId").asString();
        assertThat(jobStatus(jobId)).isEqualTo("AWAITING_APPOINTMENT");
        assertThat(jdbc.queryForObject("select status from offers where id = ?::uuid", String.class, s.offerId()))
                .isEqualTo("ACCEPTED");
        assertThat(jdbc.queryForObject("select status from service_requests where id = ?::uuid", String.class,
                s.requestId())).isEqualTo("ASSIGNED");
        // Tekrarlanan banka dönüşü ödemeyi yeniden tamamlamaz
        assertThat(bankReturn(conv, pid, "SUCCESS", "WAITING", true).status()).isEqualTo(303);
        assertThat(CraftgateMock.posted(CraftgateMock.COMPLETE)).hasSize(1);
        // Başka biri sonucu göremez
        assertThat(api.get("/api/v1/payments/" + ref, registerAndLogin("Yabancı").access()).status()).isEqualTo(404);

        Paid paid = new Paid(s, ref, jobId, pid, conv);

        // UC06 + UC08: randevu, varış, başlangıç, teslim. Ödeme hâlâ kasada (LOCKED); otomatik aktarım zamanı belli.
        deliverWork(paid);
        assertThat(escrowStatusOfJob(jobId)).isEqualTo("LOCKED");
        Api.Resp timelineBefore = api.get("/api/v1/jobs/" + jobId + "/payment/timeline", s.customer().access());
        assertThat(timelineBefore.json().get("autoReleaseAt").isNull()).isFalse();
        assertThat(timelineBefore.json().get("moneyLocation").asString()).isEqualTo("BITADILAT_VAULT");

        // UC09: müşteri onaylar. Ustaya aktarımdan önce Craftgate'e iade sorulur; iade yok → RELEASED_TO_PRO.
        CraftgateMock.stubReport(pid, null, null, "NOT_REFUNDED", "1200.00");
        CraftgateMock.stubTxRefunds(pid);
        Api.Resp confirm = api.post("/api/v1/jobs/" + jobId + "/confirm", s.customer().access(), null);
        assertThat(confirm.status()).as(confirm.body()).isEqualTo(200);
        assertThat(jobStatus(jobId)).isEqualTo("COMPLETED");
        assertThat(escrowStatusOfJob(jobId)).isEqualTo("RELEASED_TO_PRO");
        assertThat(CraftgateMock.countGets("/payment-reporting/v1/payments/" + pid))
                .as("aktarımdan önce Craftgate'e iade sorulmalı").isGreaterThanOrEqualTo(1);
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUNDS)).isZero();
        assertThat(CraftgateMock.countPosts(CraftgateMock.REFUND_TX)).isZero();
        assertThat(ledger(ref, "PAYOUT")).isEqualByComparingTo("1080.00");
        assertThat(ledger(ref, "COMMISSION")).isEqualByComparingTo("120.00");

        // Timeline (müşteri görünümü): olay sırası ve rol bağımlı alanlar
        List<String> types = timelineTypes(s.customer(), jobId);
        assertThat(types).containsSubsequence("PAYMENT_INITIALIZED", "THREEDS_STARTED", "PAYMENT_LOCKED",
                "WORK_DELIVERED", "CUSTOMER_APPROVED", "RELEASED_TO_PRO");
        JsonNode customerView = api.get("/api/v1/jobs/" + jobId + "/payment/timeline", s.customer().access()).json();
        assertThat(customerView.get("status").asString()).isEqualTo("RELEASED_TO_PRO");
        assertThat(customerView.get("moneyLocation").asString()).isEqualTo("PRO");
        assertThat(customerView.get("provider").asString()).isEqualTo("CRAFTGATE");
        assertThat(customerView.get("craftgatePaymentId").asLong()).isEqualTo(pid);
        assertThat(customerView.get("amounts").get("gross").decimalValue()).isEqualByComparingTo("1200.00");
        assertThat(customerView.get("amounts").get("commission").isNull()).as("müşteri komisyonu görmez").isTrue();
        JsonNode proView = api.get("/api/v1/jobs/" + jobId + "/payment/timeline", s.pro().access()).json();
        assertThat(proView.get("amounts").get("commission").decimalValue()).isEqualByComparingTo("120.00");
        assertThat(proView.get("amounts").get("proNet").decimalValue()).isEqualByComparingTo("1080.00");
        assertThat(proView.get("card").isNull()).as("usta kart bilgisini görmez").isTrue();

        // Makbuz: müşteri görür (200), usta 403
        Api.Resp receipt = api.get("/api/v1/jobs/" + jobId + "/payment/receipt", s.customer().access());
        assertThat(receipt.status()).as(receipt.body()).isEqualTo(200);
        assertThat(receipt.json().get("total").decimalValue()).isEqualByComparingTo("1200.00");
        assertThat(receipt.json().get("netPaid").decimalValue()).isEqualByComparingTo("1200.00");
        assertThat(receipt.json().get("card").get("masked").asString()).isEqualTo("**** **** **** 0001");
        assertThat(receipt.json().get("items")).hasSize(2);
        assertThat(api.get("/api/v1/jobs/" + jobId + "/payment/receipt", s.pro().access()).status()).isEqualTo(403);

        // Ödeme geçmişi
        Api.Resp history = api.get("/api/v1/me/payments", s.customer().access());
        assertThat(history.status()).isEqualTo(200);
        assertThat(history.json().get("items")).hasSize(1);
        assertThat(history.json().get("items").get(0).get("ref").asString()).isEqualTo(ref);
        assertThat(history.json().get("items").get(0).get("status").asString()).isEqualTo("RELEASED_TO_PRO");

        // Admin kasa özeti ve defter
        Account admin = admin();
        Api.Resp summary = api.get("/api/v1/admin/payments/summary", admin.access());
        assertThat(summary.status()).as(summary.body()).isEqualTo(200);
        JsonNode sum = summary.json();
        assertThat(sum.get("vaultTotal").decimalValue()).isEqualByComparingTo("0");
        assertThat(sum.get("paidToProsTotal").decimalValue()).isEqualByComparingTo("1080.00");
        assertThat(sum.get("commissionEarnedTotal").decimalValue()).isEqualByComparingTo("120.00");
        assertThat(sum.get("refundedToCustomersTotal").decimalValue()).isEqualByComparingTo("0");
        assertThat(sum.get("counts").get("released").asInt()).isEqualTo(1);
        // Müşteri admin ucuna giremez
        assertThat(api.get("/api/v1/admin/payments/summary", s.customer().access()).status()).isEqualTo(403);
        Api.Resp ledgerView = api.get("/api/v1/admin/payments?status=RELEASED_TO_PRO", admin.access());
        assertThat(ledgerView.json().get("totals").get("releasedTotal").decimalValue()).isEqualByComparingTo("1080.00");

        // Usta kazancı ve bildirim
        assertThat(countRows("select count(*) from notifications where user_id = ?::uuid and type = 'PAYOUT_RELEASED'",
                s.pro().id())).isEqualTo(1);
        assertThat(api.get("/api/v1/pro/earnings", s.pro().access()).json().get("releasedTotal").decimalValue())
                .isEqualByComparingTo("1080.00");
    }

    @Test
    @DisplayName("[UC05] Banka dönüşünde completeStatus yoksa sonuç Craftgate'ten sorulur (retrievePayment); tutar uyuşmazsa ödeme KİLİTLENMEZ")
    void callbackWithoutCompleteStatusVerifiesWithCraftgateAndRejectsAmountMismatch() throws Exception {
        Setup s = openRequestWithOffer("500", "100"); // 600,00 TL
        long pid = CraftgateMock.nextPaymentId();
        String ref = startPayment(s, pid)[0];
        String conv = conversationIdOf(ref);

        // Craftgate başarılı diyor ama tutar farklı (kayıt 600, Craftgate 1.00): para kasaya alınmaz.
        CraftgateMock.stubRetrieve(pid, "SUCCESS", "1.00", conv, null);
        assertThat(bankReturn(conv, pid, "SUCCESS", "", true).status()).isEqualTo(303);
        assertThat(CraftgateMock.countGets("/payment/v1/card-payments/" + pid)).isGreaterThanOrEqualTo(1);
        assertThat(CraftgateMock.countPosts(CraftgateMock.COMPLETE)).isZero();
        assertThat(escrowStatusOfRef(ref)).isEqualTo("FAILED");
        assertThat(countRows("select count(*) from jobs")).isZero();
        assertThat(jdbc.queryForObject("select status from offers where id = ?::uuid", String.class, s.offerId()))
                .isEqualTo("PENDING");

        // Başka müşterinin conversationId'si (ödeme başarılı ama yanlış kayıt) da kabul edilmez.
        Setup s2 = openRequestWithOffer("500", "100");
        long pid2 = CraftgateMock.nextPaymentId();
        String ref2 = startPayment(s2, pid2)[0];
        CraftgateMock.stubRetrieve(pid2, "SUCCESS", "600.00", "baska-bir-konusma", null);
        bankReturn(conversationIdOf(ref2), pid2, "SUCCESS", "", true);
        assertThat(escrowStatusOfRef(ref2)).isEqualTo("FAILED");
        assertThat(countRows("select count(*) from jobs")).isZero();

        // Doğru tutar ve conversationId ile aynı kayıt akışı kabul edilir
        Setup s3 = openRequestWithOffer("500", "100");
        long pid3 = CraftgateMock.nextPaymentId();
        String ref3 = startPayment(s3, pid3)[0];
        CraftgateMock.stubRetrieve(pid3, "SUCCESS", "600.00", conversationIdOf(ref3), null);
        bankReturn(conversationIdOf(ref3), pid3, "SUCCESS", "", true);
        assertThat(escrowStatusOfRef(ref3)).isEqualTo("LOCKED");
        assertThat(countRows("select count(*) from jobs")).isEqualTo(1);
    }

    @Test
    @DisplayName("[UC05] Sahte callback: yanlış/eksik imza, bilinmeyen conversationId veya uyuşmayan paymentId durumu DEĞİŞTİRMEZ ve Craftgate'e hiç sorulmaz")
    void forgedCallbacksAreRejectedAndStateUnchanged() throws Exception {
        Setup s = openRequestWithOffer("700", "300"); // 1000,00
        long pid = CraftgateMock.nextPaymentId();
        String ref = startPayment(s, pid)[0];
        String conv = conversationIdOf(ref);
        CraftgateMock.stubComplete(pid, "SUCCESS", "1000.00", conv, null);
        CraftgateMock.stubRetrieve(pid, "SUCCESS", "1000.00", conv, null);

        // 1) Yanlış imza
        Api.Resp wrong = bankReturn(conv, pid, "SUCCESS", "WAITING", false);
        assertThat(wrong.status()).isEqualTo(200);
        assertThat(wrong.body()).doesNotContain(ref).contains("locked = false");
        // 2) İmza hiç yok (hash alanı yok): servis istisna atmadan reddeder, yanıt yanlış imzayla birebir aynıdır.
        Map<String, String> noHash = Map.of("status", "SUCCESS", "completeStatus", "WAITING",
                "paymentId", String.valueOf(pid), "conversationId", conv);
        PaymentService.CallbackOutcome outcome = assertDoesNotThrow(() -> paymentService.handleCallback(noHash));
        assertThat(outcome.ref()).isNull();
        assertThat(outcome.locked()).isFalse();
        Api.Resp unsigned = api.postForm("/api/payments/3ds/callback", noHash);
        assertThat(unsigned.status()).isEqualTo(wrong.status());
        assertThat(unsigned.body()).isEqualTo(wrong.body());
        // 3) Geçerli imza ama başka bir ödemenin conversationId'si
        assertThat(bankReturn("kayitsiz-konusma", pid, "SUCCESS", "WAITING", true).status()).isEqualTo(200);
        // 4) Geçerli imza, doğru conversationId, ama başka paymentId
        assertThat(bankReturn(conv, pid + 1, "SUCCESS", "WAITING", true).status()).isEqualTo(200);

        assertThat(escrowStatusOfRef(ref)).isEqualTo("INITIALIZED");
        assertThat(countRows("select count(*) from jobs")).isZero();
        assertThat(jdbc.queryForObject("select status from offers where id = ?::uuid", String.class, s.offerId()))
                .isEqualTo("PENDING");
        assertThat(CraftgateMock.countPosts(CraftgateMock.COMPLETE)).as("sahte callback complete3ds tetiklememeli").isZero();
        assertThat(CraftgateMock.countGets("/payment/v1/card-payments/" + pid)).isZero();

        // Gerçek callback hâlâ çalışır: durum zehirlenmemiş
        assertThat(bankReturn(conv, pid, "SUCCESS", "WAITING", true).status()).isEqualTo(303);
        assertThat(escrowStatusOfRef(ref)).isEqualTo("LOCKED");
        assertThat(countRows("select count(*) from jobs")).isEqualTo(1);
    }

}

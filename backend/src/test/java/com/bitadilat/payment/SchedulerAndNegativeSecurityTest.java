package com.bitadilat.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bitadilat.Wave3TestBase;
import com.bitadilat.job.JobScheduler;
import com.bitadilat.notification.NotificationService;
import com.bitadilat.payment.exception.GatewayException;
import com.bitadilat.payment.gateway.PaymentGateway.GatewayPayment;
import com.bitadilat.payment.gateway.PaymentGateway.RefundState;
import com.bitadilat.payment.gateway.PaymentGateway.Status;
import com.bitadilat.payment.service.PaymentService;
import com.bitadilat.payment.service.PaymentSweeper;
import com.bitadilat.request.ExpiryJob;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

/**
 * Zamanlayıcılar ({@link JobScheduler}, {@link PaymentSweeper}, {@link ExpiryJob}) ve negatif ödeme/güvenlik
 * senaryolarının (geçersiz kart, banka reddi, mükerrer deneme, süresi dolmuş teklif, sahte callback, IDOR,
 * yetkisiz admin erişimi ve parola hız sınırı) uçtan uca entegrasyon testleri.
 */
class SchedulerAndNegativeSecurityTest extends Wave3TestBase {

    @Autowired
    JobScheduler jobScheduler;

    @Autowired
    PaymentSweeper paymentSweeper;

    @Autowired
    ExpiryJob expiryJob;

    // ─── 1. 48 Saat Otomatik Havuz Çözme & 24. Saat Hatırlatma ──────────────

    @Test
    void jobSchedulerSends24hReminderAndAutoReleasesEscrowAfter48Hours() throws Exception {
        Setup s = openRequestWithOffer("1000", "200"); // 1200.00 TL
        String jobId = payAndOpenJob(s);
        schedule(s, jobId);
        startWork(s, jobId);
        finishWork(s, jobId);

        assertThat(jobStatus(jobId)).isEqualTo("WORK_FINISHED");
        assertThat(escrowStatus(jobId)).isEqualTo("LOCKED");

        Instant autoCompleteAt = jdbc.queryForObject(
                "select auto_complete_at from jobs where id = ?::uuid", Timestamp.class, jobId).toInstant();

        // 24. saat (otomatik tamamlamaya 20 saat kala): hatırlatma gider, iş henüz kapanmaz.
        JobScheduler.Result at24h = jobScheduler.run(autoCompleteAt.minus(Duration.ofHours(20)));
        assertThat(at24h.completed()).isZero();
        assertThat(at24h.reminded()).isEqualTo(1);
        assertThat(notifications(s.customer(), NotificationService.AUTO_COMPLETE_REMINDER)).isEqualTo(1);

        // Aynı pencerede ikinci çalışma aynı hatırlatmayı tekrar göndermez.
        JobScheduler.Result repeat = jobScheduler.run(autoCompleteAt.minus(Duration.ofHours(10)));
        assertThat(repeat.reminded()).isZero();

        // 48 saat dolduğunda Craftgate iade kontrolü temizse iş COMPLETED, emanet RELEASED_TO_PRO olur.
        when(gateway.refundState(anyLong())).thenReturn(RefundState.NOT_REFUNDED);
        JobScheduler.Result at48h = jobScheduler.run(autoCompleteAt.plusSeconds(5));
        assertThat(at48h.completed()).isEqualTo(1);
        assertThat(jobStatus(jobId)).isEqualTo("COMPLETED");
        assertThat(escrowStatus(jobId)).isEqualTo("RELEASED_TO_PRO");

        BigDecimal commission = jdbc.queryForObject(
                "select commission from escrow_payment where job_id = ?::uuid", BigDecimal.class, jobId);
        BigDecimal proPayout = jdbc.queryForObject(
                "select pro_payout from escrow_payment where job_id = ?::uuid", BigDecimal.class, jobId);
        assertThat(commission).isEqualByComparingTo("120.00");
        assertThat(proPayout).isEqualByComparingTo("1080.00");
    }

    @Test
    void jobSchedulerDoesNotAutoReleaseWhenDisputeIsOpen() throws Exception {
        Setup s = openRequestWithOffer("800", "200");
        String jobId = payAndOpenJob(s);
        schedule(s, jobId);
        startWork(s, jobId);
        finishWork(s, jobId);

        // Müşteri 48 saat dolmadan şikayet açar -> iş ve havuz DISPUTED olur.
        jobPost(s.customer(), jobId, "/complaint", Map.of(
                "reason", "INCOMPLETE_WORK",
                "description", "İşçilik yarım kaldı, bağlantı noktası hala sızdırıyor.",
                "evidenceIds", List.of()))
                .andExpect(status().isCreated());

        assertThat(jobStatus(jobId)).isEqualTo("DISPUTED");
        assertThat(escrowStatus(jobId)).isEqualTo("DISPUTED");

        // 48 saat geçse bile zamanlayıcı şikayetli işi otomatik kapatmaz ve parayı ustaya aktarmaz.
        JobScheduler.Result res = jobScheduler.run(Instant.now().plus(Duration.ofHours(60)));
        assertThat(res.completed()).isZero();
        assertThat(jobStatus(jobId)).isEqualTo("DISPUTED");
        assertThat(escrowStatus(jobId)).isEqualTo("DISPUTED");
    }

    // ─── 2. PaymentSweeper: Terk Edilmiş 3DS & Öksüz Ödeme İadesi ───────────

    @Test
    void paymentSweeperClosesAbandoned3dsAndRetriesOrphanRefund() throws Exception {
        // A) Terk edilmiş 3DS (2+ saat geçmiş, Craftgate hala IN_PROGRESS diyor -> FAILED)
        Setup s1 = openRequestWithOffer("500", "100");
        String staleRef = initPayment(s1.customer(), s1.offerId());
        Long stalePid = jdbc.queryForObject(
                "select craftgate_payment_id from escrow_payment where ref = ?", Long.class, staleRef);
        String staleCid = jdbc.queryForObject(
                "select conversation_id from escrow_payment where ref = ?", String.class, staleRef);

        when(gateway.retrieve(stalePid)).thenReturn(
                new GatewayPayment(stalePid, Status.IN_PROGRESS, new BigDecimal("600.00"), staleCid, null));

        paymentSweeper.run(Instant.now().plus(PaymentService.ABANDON_AFTER).plus(Duration.ofMinutes(15)));

        String staleStatus = jdbc.queryForObject(
                "select status from escrow_payment where ref = ?", String.class, staleRef);
        assertThat(staleStatus).isEqualTo("FAILED");

        // B) Öksüz LOCKED ödeme (iş açılamamış, error_code dolu) -> sweeper Craftgate üzerinden tam iade yapar.
        Setup s2 = openRequestWithOffer("700", "100");
        String orphanRef = initPayment(s2.customer(), s2.offerId());
        Long orphanPid = jdbc.queryForObject(
                "select craftgate_payment_id from escrow_payment where ref = ?", Long.class, orphanRef);
        jdbc.update("""
                update escrow_payment
                set status = 'LOCKED', locked_at = now(), job_id = null,
                    error_code = 'OFFER_EXPIRED', error_message = 'Teklifin süresi doldu.',
                    result_uncertain = true, refund_attempts = 1, next_refund_attempt_at = now() - interval '1 minute'
                where ref = ?""", orphanRef);

        when(gateway.refundState(orphanPid)).thenReturn(RefundState.NOT_REFUNDED);
        doNothing().when(gateway).refundFully(anyLong(), any());

        paymentSweeper.run(Instant.now().plusSeconds(10));

        String orphanStatus = jdbc.queryForObject(
                "select status from escrow_payment where ref = ?", String.class, orphanRef);
        assertThat(orphanStatus).isEqualTo("REFUNDED_TO_CUSTOMER");
    }

    // ─── 3. ExpiryJob & Süresi Dolmuş Teklifte Ödeme Reddi ──────────────────

    @Test
    void expiryJobExpiresStaleOfferAndBlocksPaymentWith409() throws Exception {
        Setup s = openRequestWithOffer("600", "150");
        // Teklifin valid_until tarihini geçmişe al ve ExpiryJob çalıştır.
        jdbc.update("update offers set valid_until = now() - interval '10 minutes' where id = ?::uuid", s.offerId());

        ExpiryJob.Result expired = expiryJob.run(Instant.now());
        assertThat(expired.offers()).isGreaterThanOrEqualTo(1);

        String offerStatus = jdbc.queryForObject("select status from offers where id = ?::uuid", String.class, s.offerId());
        assertThat(offerStatus).isEqualTo("EXPIRED");

        initPaymentRaw(s.customer(), s.offerId(), newKey())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OFFER_EXPIRED"));
    }

    // ─── 4. Negatif Ödeme Senaryoları & Callback İmza Koruması ──────────────

    @Test
    void negativePaymentScenariosInvalidCardDeclinedDuplicateAndBadCallback() throws Exception {
        Setup s = openRequestWithOffer("900", "100");

        // 4A. Geçersiz kart numarası (Luhn hatası) -> 400 INVALID_CARD
        Map<String, Object> badCard = initBody(s.offerId(), newKey());
        badCard.put("cardNumber", "4111111111111112");
        call(HttpMethod.POST, "/api/v1/payments/3ds/init", s.customer().access(), badCard)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CARD"));

        // 4B. Banka reddi (Craftgate GatewayException) -> 402 PAYMENT_DECLINED
        when(gateway.init3ds(any())).thenThrow(new GatewayException("Yetersiz bakiye.", false));
        initPaymentRaw(s.customer(), s.offerId(), newKey())
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.code").value("PAYMENT_DECLINED"));

        // Gateway'i tekrar normale al
        reset(gateway);
        stubGateway();

        // 4C. Mükerrer attemptKey -> 409 DUPLICATE_ATTEMPT
        String duplicateKey = newKey();
        String ref = body(initPaymentRaw(s.customer(), s.offerId(), duplicateKey)
                .andExpect(status().isOk())).get("ref").asString();
        initPaymentRaw(s.customer(), s.offerId(), duplicateKey)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_ATTEMPT"));

        // 4D. Sahte / imzasız 3DS callback -> ödeme LOCKED olmaz, INITIALIZED kalır.
        when(gateway.isCallbackAuthentic(any())).thenReturn(false);
        callback(ref);
        String statusAfterFakeCb = jdbc.queryForObject(
                "select status from escrow_payment where ref = ?", String.class, ref);
        assertThat(statusAfterFakeCb).isEqualTo("INITIALIZED");
    }

    // ─── 5. Güvenlik: IDOR, Yetkisiz Admin Erişimi ve Parola Hız Sınırı ─────

    @Test
    void securityGuardsEnforceIdorAdminRoleAndPasswordRateLimiting() throws Exception {
        Setup s = openRequestWithOffer("750", "250");
        Account attacker = register();

        // 5A. IDOR: Başka müşterinin teklifine ödeme başlatma -> 404 NOT_FOUND
        initPaymentRaw(attacker, s.offerId(), newKey())
                .andExpect(status().isNotFound());

        // 5B. Rol koruması: Normal müşteri admin ödeme defterine erişemez -> 403 FORBIDDEN
        call(HttpMethod.GET, "/api/v1/admin/payments", attacker.access(), null)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // 5C. Hız sınırı (PasswordCheckLimiter): 5 hatalı şifreden sonra 6. denemede 429 TOO_MANY_ATTEMPTS
        Map<String, Object> wrongPw = Map.of("currentPassword", "YanlisSifre999!", "newPassword", "YeniParola123");
        for (int i = 0; i < 5; i++) {
            call(HttpMethod.POST, "/api/v1/me/password", attacker.access(), wrongPw)
                    .andExpect(status().isBadRequest());
        }
        call(HttpMethod.POST, "/api/v1/me/password", attacker.access(), wrongPw)
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("TOO_MANY_ATTEMPTS"));
    }
}

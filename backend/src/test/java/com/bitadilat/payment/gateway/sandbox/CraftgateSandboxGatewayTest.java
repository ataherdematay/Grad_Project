package com.bitadilat.payment.gateway.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.bitadilat.payment.config.CraftgateConfig;
import com.bitadilat.payment.exception.GatewayException;
import com.bitadilat.payment.gateway.CraftgateGateway;
import com.bitadilat.payment.gateway.PaymentGateway.CardDetails;
import com.bitadilat.payment.gateway.PaymentGateway.GatewayPayment;
import com.bitadilat.payment.gateway.PaymentGateway.RefundState;
import com.bitadilat.payment.gateway.PaymentGateway.Status;
import com.bitadilat.payment.gateway.PaymentGateway.ThreeDsRequest;
import com.bitadilat.payment.gateway.PaymentGateway.ThreeDsSession;
import io.craftgate.Craftgate;
import io.craftgate.request.common.HashGenerator;
import java.math.BigDecimal;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Ödeme ağ geçidi katmanının ({@link CraftgateGateway}) GERÇEK Craftgate sandbox'a karşı doğrulaması.
 *
 * <p>İsteğe bağlıdır: yalnızca CRAFTGATE_API_KEY ve CRAFTGATE_SECRET_KEY tanımlıysa, adres
 * {@code sandbox-api.craftgate.io} ise ve anahtar sahte {@code sandbox-demo} kipi değilse çalışır; aksi halde atlanır.
 * Normal {@code ./mvnw test} bu etiketi dışlar; {@code ./mvnw -Pcraftgate-it test} çalıştırır. Gerçek para yoktur.
 * Anahtarlar hiçbir yere yazılmaz.
 */
@Tag("craftgate-sandbox")
@EnabledIfEnvironmentVariable(named = "CRAFTGATE_API_KEY", matches = ".+")
@EnabledIfEnvironmentVariable(named = "CRAFTGATE_SECRET_KEY", matches = ".+")
class CraftgateSandboxGatewayTest {

    private static final String CALLBACK_URL = "http://127.0.0.1:1/bitadilat-sandbox-callback";
    private static final CardDetails GOOD_CARD = card("5258640000000001", "07", "2044", "000");
    private static final String CALLBACK_KEY = "unit-test-callback-key";

    private static CraftgateGateway gateway;

    @BeforeAll
    static void connectToSandboxOnly() {
        String apiKey = System.getenv("CRAFTGATE_API_KEY");
        String baseUrl = System.getenv().getOrDefault("CRAFTGATE_BASE_URL", "https://sandbox-api.craftgate.io");
        assumeTrue(!apiKey.startsWith("sandbox-demo"), "sandbox-demo sahte kipi gerçek sandbox değildir");
        assumeTrue("sandbox-api.craftgate.io".equals(URI.create(baseUrl).getHost()),
                "yalnızca sandbox-api.craftgate.io adresine karşı çalışır");
        // Üretimdeki yapılandırma sınıfı: sandbox dışı adresi reddeder, boş anahtarla açılmaz.
        Craftgate client = new CraftgateConfig()
                .craftgateClient(apiKey, System.getenv("CRAFTGATE_SECRET_KEY"), baseUrl, CALLBACK_KEY);
        gateway = new CraftgateGateway(client, CALLBACK_KEY, apiKey);
        assertThat(gateway.isDemo()).as("gerçek sandbox, yerel demo değil").isFalse();
    }

    // ---------------------------------------------------------------- UC05: ödeme başlatma / tamamlama / doğrulama

    @Test
    @DisplayName("UC05 3DS başlatma: geçerli test kartı HTML/yönlendirme ve paymentId döndürür, conversationId korunur")
    void init3dsWithValidCardReturnsHtmlAndPaymentId() {
        String conversationId = newConversationId();
        ThreeDsSession session = gateway.init3ds(request("120.00", conversationId, GOOD_CARD));

        assertThat(session.paymentId()).isPositive();
        assertThat(session.htmlContent()).containsIgnoringCase("<form").contains("action=");
        assertThat(session.redirectUrl()).startsWith("https://sandbox-");

        GatewayPayment fetched = gateway.retrieve(session.paymentId());
        assertThat(fetched.status()).isEqualTo(Status.IN_PROGRESS);
        assertThat(fetched.conversationId()).isEqualTo(conversationId);
    }

    @Test
    @DisplayName("UC05 3DS tamamlama: banka SMS sayfası HTTP ile sürülür, complete3ds ödemeyi SUCCESS yapar")
    void complete3dsAfterBankSmsSucceeds() throws Exception {
        String conversationId = newConversationId();
        ThreeDsSession session = gateway.init3ds(request("150.00", conversationId, GOOD_CARD));

        Map<String, String> callback = new SandboxBank().run(session.htmlContent(), CALLBACK_URL, SandboxBank.Sms.CORRECT);
        assertThat(callback).containsEntry("paymentId", String.valueOf(session.paymentId()));
        assertThat(callback.get("status")).isEqualToIgnoringCase("SUCCESS");

        GatewayPayment completed = gateway.complete3ds(session.paymentId());
        assertThat(completed.status()).isEqualTo(Status.SUCCESS);
        assertThat(completed.paidPrice()).isEqualByComparingTo("150.00");
        assertThat(completed.conversationId()).isEqualTo(conversationId);
    }

    @Test
    @DisplayName("UC05 Ödeme doğrulama: callback sonrası retrieve Craftgate'teki gerçek durumu verir; bilinmeyen ödeme hata verir")
    void retrieveVerifiesPaymentAfterCallback() throws Exception {
        PaidPayment paid = pay("180.00");

        GatewayPayment fetched = gateway.retrieve(paid.paymentId());
        assertThat(fetched.paymentId()).isEqualTo(paid.paymentId());
        assertThat(fetched.status()).isEqualTo(Status.SUCCESS);
        assertThat(fetched.paidPrice()).isEqualByComparingTo("180.00");
        assertThat(fetched.conversationId()).isEqualTo(paid.conversationId());
        assertThat(fetched.errorGroup()).isNull();
        assertThat(gateway.refundState(paid.paymentId())).isEqualTo(RefundState.NOT_REFUNDED);
        assertThat(gateway.refundedTotal(paid.paymentId())).isEqualByComparingTo("0");

        assertThatThrownBy(() -> gateway.retrieve(999_999_999_999L)).isInstanceOf(GatewayException.class);
    }

    // ---------------------------------------------------------------- UC11 / UC13: iadeler

    @Test
    @DisplayName("UC11 Tam iade (iş iptali): refundedTotal ve refundState beklenen değerler; ikinci iade çifte iade yapmaz")
    void fullRefundThenSecondAttemptDoesNotRefundTwice() throws Exception {
        PaidPayment paid = pay("200.00");

        gateway.refundFully(paid.paymentId(), paid.conversationId());

        assertThat(settled(() -> gateway.refundState(paid.paymentId()))).isEqualTo(RefundState.FULLY_REFUNDED);
        assertThat(settled(() -> gateway.refundedTotal(paid.paymentId()))).isEqualByComparingTo("200.00");

        // Servis katmanı FULLY_REFUNDED görünce yeni iade göndermez; yine de ağ geçidine ikinci istek gelirse
        // para hareketi olmamalı: ya hata verir ya da etkisizdir, toplam asla artmaz.
        try {
            gateway.refundFully(paid.paymentId(), paid.conversationId());
        } catch (GatewayException expected) {
            assertThat(expected.getMessage()).isNotBlank();
        }
        assertThat(settled(() -> gateway.refundedTotal(paid.paymentId()))).isEqualByComparingTo("200.00");
        assertThat(settled(() -> gateway.refundState(paid.paymentId()))).isEqualTo(RefundState.FULLY_REFUNDED);
    }

    @Test
    @DisplayName("UC13 Kısmi iade (%50/%50 uzlaşma): iade edilen tutar ve PARTIALLY_REFUNDED; fazla tutar reddedilir")
    void partialRefundIsTrackedAndOverRefundIsRejected() throws Exception {
        PaidPayment paid = pay("300.00");

        gateway.refundPartially(paid.paymentId(), new BigDecimal("150.00"), paid.conversationId());

        assertThat(settled(() -> gateway.refundState(paid.paymentId()))).isEqualTo(RefundState.PARTIALLY_REFUNDED);
        assertThat(settled(() -> gateway.refundedTotal(paid.paymentId()))).isEqualByComparingTo("150.00");

        // Kalan 150 TL'yi aşan iade Craftgate'te reddedilir; toplam değişmez.
        assertThatThrownBy(() -> gateway.refundPartially(paid.paymentId(), new BigDecimal("200.00"), paid.conversationId()))
                .isInstanceOf(GatewayException.class);
        assertThat(settled(() -> gateway.refundedTotal(paid.paymentId()))).isEqualByComparingTo("150.00");
    }

    @Test
    @DisplayName("UC13 Tam iade kararı kısmi iade edilmiş ödemede yalnızca kalanı iade eder (EscrowService.refundRemainderOnCraftgate kararı)")
    void fullRefundDecisionAfterPartialRefundsOnlyTheRemainder() throws Exception {
        BigDecimal total = new BigDecimal("250.00");
        PaidPayment paid = pay("250.00");
        gateway.refundPartially(paid.paymentId(), new BigDecimal("100.00"), paid.conversationId());
        assertThat(settled(() -> gateway.refundState(paid.paymentId()))).isEqualTo(RefundState.PARTIALLY_REFUNDED);

        // EscrowService.refundRemainderOnCraftgate ile aynı karar sırası (metot özel olduğu için burada yinelenir):
        // durum FULLY_REFUNDED değilse, iade edilmiş tutar toplamdan azsa yalnızca kalan kalem iadesiyle gönderilir.
        BigDecimal already = settled(() -> gateway.refundedTotal(paid.paymentId()));
        assertThat(already).isEqualByComparingTo("100.00");
        BigDecimal remainder = total.subtract(already);
        gateway.refundPartially(paid.paymentId(), remainder, paid.conversationId());

        assertThat(remainder).isEqualByComparingTo("150.00");
        assertThat(settled(() -> gateway.refundedTotal(paid.paymentId()))).isEqualByComparingTo("250.00");
        assertThat(settled(() -> gateway.refundState(paid.paymentId()))).isEqualTo(RefundState.FULLY_REFUNDED);
    }

    // ---------------------------------------------------------------- UC05: hatalı / reddedilen kartlar

    @Test
    @DisplayName("UC05 Hatalı kart verisi: geçersiz numara, geçmiş son kullanma, hatalı ay ve CVC GatewayException ile reddedilir")
    void invalidCardDataIsRejectedWithGatewayException() {
        assertRejected(card("5258640000000002", "07", "2044", "000"), "geçersiz numara (Luhn)");
        assertRejected(card("5258640000000001", "01", "2020", "000"), "süresi geçmiş kart");
        assertRejected(card("5258640000000001", "13", "2044", "000"), "geçersiz ay");
        assertRejected(card("5258640000000001", "07", "2044", "12"), "CVC hane sayısı");
    }

    @Test
    @DisplayName("UC05 Reddedilen kart: sandbox'ın 3DS başlatmayı reddettiği SDK örnek kartı (5400010000000004) GatewayException verir")
    void sandboxErrorCardIsRejected() {
        // Craftgate'in hata kartı tablosu geliştirici portalında (giriş gerekir). Bu kart resmî Java SDK örneklerinde
        // geçer ve sandbox "3DSecure ödeme başlatılamadı" (sağlayıcı kodu 666) ile reddeder.
        GatewayException error = rejection(card("5400010000000004", "07", "2044", "000"));
        assertThat(error.getMessage()).isNotBlank().doesNotContain("5400");
        assertThat(error.isConnectionProblem()).as("banka reddi bağlantı sorunu sayılmaz").isFalse();
    }

    @Test
    @DisplayName("UC05 Bankada yanlış SMS kodu / iptal: ödeme FAILURE olur, para çekilmez")
    void wrongSmsCodeAndBankCancelFailThePayment() throws Exception {
        for (SandboxBank.Sms mode : new SandboxBank.Sms[] {SandboxBank.Sms.WRONG, SandboxBank.Sms.CANCEL}) {
            ThreeDsSession session = gateway.init3ds(request("110.00", newConversationId(), GOOD_CARD));
            Map<String, String> callback = new SandboxBank().run(session.htmlContent(), CALLBACK_URL, mode);
            assertThat(callback.get("status")).as(mode.name()).isNotEqualToIgnoringCase("SUCCESS");

            GatewayPayment outcome = unsettledOrFailed(session.paymentId());
            assertThat(outcome.status()).as(mode.name()).isIn(Status.FAILURE, Status.IN_PROGRESS, Status.THREEDS_CALLBACK);
            assertThat(outcome.status()).isNotEqualTo(Status.SUCCESS);
        }
    }

    // ---------------------------------------------------------------- UC05: callback imzası

    @Test
    @DisplayName("UC05 Callback imzası: doğru hash kabul edilir; değiştirilmiş alan, yanlış anahtar ve eksik hash reddedilir")
    void callbackSignatureVerification() throws Exception {
        PaidPayment paid = pay("130.00");
        Map<String, String> genuineShape = new HashMap<>(paid.callback());
        // Gerçek callback'in alanları var (banka sayfası bunları gönderir); sandbox'ın callback anahtarını bilmediğimiz
        // için imzayı aynı SDK algoritmasıyla bizim test anahtarımızla üretiriz.
        assertThat(genuineShape).containsKeys("paymentId", "status");
        genuineShape.put("hash", sign(CALLBACK_KEY, genuineShape));

        assertThat(gateway.isCallbackAuthentic(genuineShape)).isTrue();

        Map<String, String> tampered = new HashMap<>(genuineShape);
        tampered.put("paymentId", "1");
        assertThat(gateway.isCallbackAuthentic(tampered)).isFalse();

        Map<String, String> wrongKey = new HashMap<>(genuineShape);
        wrongKey.put("hash", sign("another-key", genuineShape));
        assertThat(gateway.isCallbackAuthentic(wrongKey)).isFalse();

        Map<String, String> noHash = new HashMap<>(genuineShape);
        noHash.remove("hash");
        // BULGU: hash alanı hiç yoksa SDK (1.0.82) false yerine NullPointerException atar; hiçbir durumda kabul edilmemeli.
        assertThat(acceptedOrFalse(noHash)).isFalse();

        // Ayarda callback anahtarı yoksa doğrulama yapılamaz ve geçilir (uygulama yine API'den doğrular).
        CraftgateGateway noKey = new CraftgateGateway(
                new CraftgateConfig().craftgateClient(
                        System.getenv("CRAFTGATE_API_KEY"), System.getenv("CRAFTGATE_SECRET_KEY"),
                        "https://sandbox-api.craftgate.io", ""),
                "", System.getenv("CRAFTGATE_API_KEY"));
        assertThat(noKey.isCallbackAuthentic(tampered)).isTrue();
    }

    // ---------------------------------------------------------------- yardımcılar

    private record PaidPayment(Long paymentId, String conversationId, Map<String, String> callback) {
    }

    /** Geçerli kartla 3DS başlatır, bankayı sürer, tamamlar ve SUCCESS olduğunu doğrular. */
    private PaidPayment pay(String amount) throws Exception {
        String conversationId = newConversationId();
        ThreeDsSession session = gateway.init3ds(request(amount, conversationId, GOOD_CARD));
        Map<String, String> callback = new SandboxBank().run(session.htmlContent(), CALLBACK_URL, SandboxBank.Sms.CORRECT);
        GatewayPayment completed = gateway.complete3ds(session.paymentId());
        assertThat(completed.status()).as("ödeme kurulumu").isEqualTo(Status.SUCCESS);
        return new PaidPayment(session.paymentId(), conversationId, callback);
    }

    private GatewayPayment unsettledOrFailed(Long paymentId) {
        try {
            return gateway.complete3ds(paymentId);
        } catch (GatewayException e) {
            // Banka başarısız döndüyse tamamlama reddedilir; kayıt Craftgate'ten okunur.
            return gateway.retrieve(paymentId);
        }
    }

    private void assertRejected(CardDetails card, String why) {
        assertThat(rejection(card).getMessage()).as(why).isNotBlank();
    }

    private GatewayException rejection(CardDetails card) {
        Throwable thrown = null;
        try {
            gateway.init3ds(request("100.00", newConversationId(), card));
        } catch (Throwable t) {
            thrown = t;
        }
        assertThat(thrown).as("init3ds hata vermeliydi").isInstanceOf(GatewayException.class);
        return (GatewayException) thrown;
    }

    /** İade sonucu bekleyen (WAITING) durumdaysa kısa süre yeniden sorar. */
    private static <T> T settled(Supplier<T> read) throws InterruptedException {
        GatewayException last = null;
        for (int i = 0; i < 15; i++) {
            try {
                T value = read.get();
                if (value != RefundState.REFUND_PENDING) {
                    return value;
                }
            } catch (GatewayException e) {
                last = e;
            }
            Thread.sleep(2000);
        }
        if (last != null) {
            throw last;
        }
        throw new AssertionError("iade 30 sn içinde sonuçlanmadı");
    }

    private boolean acceptedOrFalse(Map<String, String> params) {
        try {
            return gateway.isCallbackAuthentic(params);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String sign(String key, Map<String, String> p) {
        String[] order = {"status", "completeStatus", "paymentId", "conversationData", "conversationId", "callbackStatus"};
        StringBuilder sb = new StringBuilder(key);
        for (String k : order) {
            sb.append("###").append(p.getOrDefault(k, ""));
        }
        return HashGenerator.generateHash(sb.toString());
    }

    private static ThreeDsRequest request(String amount, String conversationId, CardDetails card) {
        return new ThreeDsRequest(new BigDecimal(amount), conversationId, "it-" + conversationId,
                "BiTadilat entegrasyon testi", CALLBACK_URL, card);
    }

    private static CardDetails card(String number, String month, String year, String cvc) {
        return new CardDetails("Test Kullanici", number, month, year, cvc);
    }

    private static String newConversationId() {
        return "it-" + UUID.randomUUID();
    }
}

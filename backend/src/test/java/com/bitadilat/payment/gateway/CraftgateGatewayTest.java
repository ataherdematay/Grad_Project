package com.bitadilat.payment.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bitadilat.payment.gateway.PaymentGateway.RefundState;
import com.bitadilat.payment.gateway.PaymentGateway.Status;
import io.craftgate.Craftgate;
import io.craftgate.adapter.PaymentAdapter;
import io.craftgate.adapter.PaymentReportingAdapter;
import io.craftgate.model.PaymentRefundStatus;
import io.craftgate.model.PaymentStatus;
import io.craftgate.model.RefundStatus;
import io.craftgate.response.PaymentResponse;
import io.craftgate.response.ReportingPaymentRefundResponse;
import io.craftgate.response.ReportingPaymentResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Craftgate SDK yanıtlarının servis katmanının kararlarına eşlenmesi (SDK 1.0.82). */
class CraftgateGatewayTest {

    private static final long PAYMENT_ID = 77L;

    private PaymentAdapter payment;
    private PaymentReportingAdapter reporting;
    private CraftgateGateway gateway;

    @BeforeEach
    void setUp() {
        Craftgate craftgate = mock(Craftgate.class);
        payment = mock(PaymentAdapter.class);
        reporting = mock(PaymentReportingAdapter.class);
        when(craftgate.payment()).thenReturn(payment);
        when(craftgate.paymentReporting()).thenReturn(reporting);
        gateway = new CraftgateGateway(craftgate, "");
    }

    private Status retrieved(PaymentStatus status) {
        PaymentResponse response = new PaymentResponse();
        response.setId(PAYMENT_ID);
        response.setPaymentStatus(status);
        when(payment.retrievePayment(PAYMENT_ID)).thenReturn(response);
        return gateway.retrieve(PAYMENT_ID).status();
    }

    @Test
    void threeDsNotCompletedIsInProgressButWaitingIsStillProcessingAtTheBank() {
        assertThat(retrieved(PaymentStatus.INIT_THREEDS)).isEqualTo(Status.IN_PROGRESS);
        assertThat(retrieved(PaymentStatus.CALLBACK_THREEDS)).isEqualTo(Status.THREEDS_CALLBACK);
        // WAITING: tamamlama gönderilmiş, banka sonucu bekleniyor. Para çekilebilir; "3DS terk edildi" sayılmamalı.
        assertThat(retrieved(PaymentStatus.WAITING)).isNotEqualTo(Status.IN_PROGRESS);
        assertThat(retrieved(PaymentStatus.SUCCESS)).isEqualTo(Status.SUCCESS);
        assertThat(retrieved(PaymentStatus.FAILURE)).isEqualTo(Status.FAILURE);
    }

    private RefundState refundState(PaymentRefundStatus status, RefundStatus... refunds) {
        ReportingPaymentResponse report = new ReportingPaymentResponse();
        report.setId(PAYMENT_ID);
        report.setRefundStatus(status);
        report.setRefunds(java.util.Arrays.stream(refunds).map(s -> {
            ReportingPaymentRefundResponse r = new ReportingPaymentRefundResponse();
            r.setStatus(s);
            return r;
        }).toList());
        when(reporting.retrievePayment(PAYMENT_ID)).thenReturn(report);
        return gateway.refundState(PAYMENT_ID);
    }

    @Test
    void onlyFullyRefundedCountsAsFullyRefunded() {
        assertThat(refundState(PaymentRefundStatus.FULLY_REFUNDED, RefundStatus.SUCCESS))
                .isEqualTo(RefundState.FULLY_REFUNDED);
        // %50/%50 uzlaşma veya elle yapılmış kısmi iade tam iade sayılmaz.
        assertThat(refundState(PaymentRefundStatus.PARTIAL_REFUNDED, RefundStatus.SUCCESS))
                .isEqualTo(RefundState.PARTIALLY_REFUNDED);
        assertThat(refundState(PaymentRefundStatus.NOT_REFUNDED)).isEqualTo(RefundState.NOT_REFUNDED);
        assertThat(refundState(PaymentRefundStatus.NO_REFUND)).isEqualTo(RefundState.NOT_REFUNDED);
        assertThat(refundState(null)).isEqualTo(RefundState.NOT_REFUNDED);
        // Başarısız iade kaydı iade sayılmaz.
        assertThat(refundState(PaymentRefundStatus.NOT_REFUNDED, RefundStatus.FAILURE))
                .isEqualTo(RefundState.NOT_REFUNDED);
    }

    @Test
    void aRefundStillWaitingAtCraftgateIsNotReportedAsNotRefunded() {
        // Önceki iade isteği zaman aşımına düştü ama Craftgate kabul etti, banka sonucu bekleniyor: ikinci iade
        // gönderilmemeli.
        assertThat(refundState(PaymentRefundStatus.NOT_REFUNDED, RefundStatus.WAITING))
                .isNotEqualTo(RefundState.NOT_REFUNDED);
        // Toplam durum henüz güncellenmemiş ama başarılı iade kaydı var: "iade yok" denmez.
        assertThat(refundState(PaymentRefundStatus.NOT_REFUNDED, RefundStatus.SUCCESS))
                .isNotEqualTo(RefundState.NOT_REFUNDED);
    }

    /** İade hatasında admin kart ödemesi metnini ("farklı bir kart deneyin") değil, iade metnini görür. */
    @Test
    void refundFailureShowsARefundMessageNotACardPaymentMessage() {
        io.craftgate.exception.CraftgateException rejected = new io.craftgate.exception.CraftgateException(
                "4010", "Ödeme önceden iptal edilmiştir", "PAYMENT_ALREADY_CANCELLED");
        when(payment.refundPayment(org.mockito.ArgumentMatchers.any())).thenThrow(rejected);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> gateway.refundFully(PAYMENT_ID, "c"))
                .isInstanceOf(com.bitadilat.payment.exception.GatewayException.class)
                .hasMessage(CraftgateGateway.REFUND_FAILED)
                .hasMessageNotContaining("kart");
        when(reporting.retrievePayment(PAYMENT_ID)).thenThrow(rejected);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> gateway.refundedTotal(PAYMENT_ID))
                .hasMessage(CraftgateGateway.REFUND_STATUS_UNKNOWN);
    }

    /**
     * Hata 1: hash alanı olmayan callback. SDK (1.0.82) is3DSecureCallbackVerified içinde NullPointerException atıyordu;
     * imzasız callback sahte callback gibi reddedilmeli (false), istisna yayılmamalı. Gerçek SDK nesnesi kullanılır
     * (ağ çağrısı yok).
     */
    @Test
    void callbackWithoutHashIsRejectedNotThrown() {
        CraftgateGateway signed = new CraftgateGateway(
                new Craftgate("k", "s", "https://sandbox-api.craftgate.io"), "callback-key");
        java.util.Map<String, String> params = new java.util.HashMap<>(java.util.Map.of(
                "status", "SUCCESS", "completeStatus", "WAITING", "paymentId", "1", "conversationId", "c"));
        assertThat(signed.isCallbackAuthentic(params)).isFalse();
        params.put("hash", "");
        assertThat(signed.isCallbackAuthentic(params)).isFalse();
        params.put("hash", "0".repeat(64));
        assertThat(signed.isCallbackAuthentic(params)).isFalse();
    }

    private com.bitadilat.payment.exception.GatewayException initFailure(io.craftgate.exception.CraftgateException e) {
        org.mockito.Mockito.doThrow(e).when(payment).init3DSPayment(org.mockito.ArgumentMatchers.any());
        Throwable t = org.assertj.core.api.Assertions.catchThrowable(() -> gateway.init3ds(
                new PaymentGateway.ThreeDsRequest(new java.math.BigDecimal("100.00"), "conv", "ref", "item",
                        "http://localhost/cb", new PaymentGateway.CardDetails("A B", "5258640000000001", "12", "2044",
                        "000"))));
        assertThat(t).isInstanceOf(com.bitadilat.payment.exception.GatewayException.class);
        return (com.bitadilat.payment.exception.GatewayException) t;
    }

    /**
     * Hata 2: Craftgate HTTP 5xx + yapılandırılmış hata gövdesi ({"errors":{"errorGroup":"UNKNOWN"}}) kart reddi değildir
     * (402 değil 502); "farklı kart deneyin" denmez. Yalnızca tanınan kart/banka reddi grupları kart reddidir.
     */
    @Test
    void onlyRealCardDeclineGroupsAreCardDeclines() {
        var system = initFailure(new io.craftgate.exception.CraftgateException("5000", "Internal error", "UNKNOWN"));
        assertThat(system.isCardDeclined()).isFalse();
        assertThat(system.isConnectionProblem()).isFalse();
        assertThat(system.getMessage()).doesNotContain("kart");

        var noGroup = initFailure(new io.craftgate.exception.CraftgateException("5000", "Internal error", null));
        assertThat(noGroup.isCardDeclined()).isFalse();
        var bankSystem = initFailure(new io.craftgate.exception.CraftgateException(
                "10096", "System error", "COMMUNICATION_OR_SYSTEM_ERROR"));
        assertThat(bankSystem.isCardDeclined()).isFalse();
        var connection = initFailure(new io.craftgate.exception.CraftgateException(new java.io.IOException("reset")));
        assertThat(connection.isCardDeclined()).isFalse();
        assertThat(connection.isConnectionProblem()).isTrue();

        var funds = initFailure(new io.craftgate.exception.CraftgateException(
                "10051", "Not sufficient funds", "NOT_SUFFICIENT_FUNDS"));
        assertThat(funds.isCardDeclined()).isTrue();
        assertThat(funds.getMessage()).contains("bakiyesi");
        var cvc = initFailure(new io.craftgate.exception.CraftgateException("10084", "Invalid CVC", "INVALID_CVC2"));
        assertThat(cvc.isCardDeclined()).isTrue();
        // Gerçek sandbox'ta banka reddi grupsuz gelir ama sağlayıcı (banka) kodu taşır: 4350 + providerCode 666.
        var bank = initFailure(new io.craftgate.exception.CraftgateException(
                "4350", "3DSecure ödeme başlatılamadı", null, "666", "declined"));
        assertThat(bank.isCardDeclined()).isTrue();
        var bankDown = initFailure(new io.craftgate.exception.CraftgateException(
                "4350", "x", "ISSUER_OR_SWITCH_INOPERATIVE", "91", "issuer down"));
        assertThat(bankDown.isCardDeclined()).isFalse();
    }

    /**
     * "sandbox-demo" API anahtarı önekli sahte (bellek içi) kip: Craftgate'e hiç gitmez, timeline'da DEMO görünür.
     * Prod'da bu önek ProdConfigValidator ile reddedilir (ProdReadinessUnitTest).
     */
    @Test
    void demoModeIsOnlyEnabledByTheSandboxDemoKeyPrefixAndNeverCallsCraftgate() {
        Craftgate craftgate = mock(Craftgate.class);
        assertThat(new CraftgateGateway(craftgate, "", "real-key").isDemo()).isFalse();
        assertThat(new CraftgateGateway(craftgate, "", "").isDemo()).isFalse();
        CraftgateGateway demo = new CraftgateGateway(craftgate, "", "sandbox-demo-local");
        assertThat(demo.isDemo()).isTrue();
        PaymentGateway.ThreeDsSession session = demo.init3ds(new PaymentGateway.ThreeDsRequest(
                new java.math.BigDecimal("100.00"), "conv-1", "ref-1", "item", "http://localhost/cb",
                new PaymentGateway.CardDetails("A B", "5258640000000001", "12", "2044", "000")));
        assertThat(session.htmlContent()).contains("conv-1");
        assertThat(demo.retrieve(session.paymentId()).status()).isEqualTo(Status.SUCCESS);
        org.mockito.Mockito.verifyNoInteractions(craftgate);
    }
}

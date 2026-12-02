package com.bitadilat.it.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Sahte Craftgate (WireMock). Craftgate SDK'sının gerçekten gönderdiği HTTP isteklerini yakalar ve Craftgate'in gerçek
 * yanıt zarfıyla ({@code {"data": ...}} veya {@code {"errors": ...}}) cevap verir. Alan adları SDK model sınıflarından
 * alınmıştır (io.craftgate 1.0.82). JVM başına tek sunucu vardır; her test {@link #reset()} ile temizler.
 */
final class CraftgateMock {

    static final String INIT = "/payment/v1/card-payments/3ds-init";
    static final String COMPLETE = "/payment/v1/card-payments/3ds-complete";
    static final String REFUNDS = "/payment/v1/refunds";
    static final String REFUND_TX = "/payment/v1/refund-transactions";

    private static final WireMockServer SERVER = start();
    private static final AtomicLong PAYMENT_IDS = new AtomicLong(710_000);

    private CraftgateMock() {
    }

    private static WireMockServer start() {
        WireMockServer s = new WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());
        s.start();
        Runtime.getRuntime().addShutdownHook(new Thread(s::stop));
        return s;
    }

    static WireMockServer server() {
        return SERVER;
    }

    static String baseUrl() {
        return "http://127.0.0.1:" + SERVER.port();
    }

    static void reset() {
        SERVER.resetAll();
    }

    static long nextPaymentId() {
        return PAYMENT_IDS.incrementAndGet();
    }

    /** Kalem (paymentTransaction) kimliği: ödeme başına tek kalem. */
    static long txId(long paymentId) {
        return paymentId * 10 + 1;
    }

    static String data(String json) {
        return "{\"data\":" + json + "}";
    }

    static String error(String code, String description, String group) {
        return "{\"errors\":{\"errorCode\":\"" + code + "\",\"errorDescription\":\"" + description
                + "\",\"errorGroup\":\"" + group + "\"}}";
    }

    static ResponseDefinitionBuilder json(int status, String body) {
        return aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body);
    }

    // ─── Ödeme (card-payments) ──────────────────────────────────────────────

    /** 3DS başlatma: Craftgate, banka sayfasını base64 HTML olarak döner. */
    static StubMapping stubInit(long paymentId) {
        String html = Base64.getEncoder().encodeToString(
                "<html><body><form id=\"bank\">3D Secure</form></body></html>".getBytes(StandardCharsets.UTF_8));
        return SERVER.stubFor(post(urlEqualTo(INIT)).willReturn(json(200, data(
                "{\"htmlContent\":\"" + html + "\",\"paymentId\":" + paymentId
                        + ",\"paymentStatus\":\"INIT_THREEDS\"}"))));
    }

    static StubMapping stubInitHttp(int httpStatus, String body) {
        return SERVER.stubFor(post(urlEqualTo(INIT)).willReturn(json(httpStatus, body)));
    }

    static StubMapping stubInitFault(Fault fault) {
        return SERVER.stubFor(post(urlEqualTo(INIT)).willReturn(aResponse().withFault(fault)));
    }

    /** Ödeme sorgusu ({@code retrievePayment}). {@code errorGroup} yalnızca FAILURE için verilir. */
    static StubMapping stubRetrieve(long paymentId, String paymentStatus, String paidPrice, String conversationId,
                                    String errorGroup) {
        return SERVER.stubFor(get(urlEqualTo("/payment/v1/card-payments/" + paymentId))
                .willReturn(json(200, data(paymentJson(paymentId, paymentStatus, paidPrice, conversationId, errorGroup)))));
    }

    static StubMapping stubRetrieveFault(long paymentId, Fault fault) {
        return SERVER.stubFor(get(urlEqualTo("/payment/v1/card-payments/" + paymentId))
                .willReturn(aResponse().withFault(fault)));
    }

    static StubMapping stubRetrieveHttp(long paymentId, int httpStatus, String body) {
        return SERVER.stubFor(get(urlEqualTo("/payment/v1/card-payments/" + paymentId))
                .willReturn(json(httpStatus, body)));
    }

    /** 3DS tamamlama ({@code complete3DSPayment}). */
    static StubMapping stubComplete(long paymentId, String paymentStatus, String paidPrice, String conversationId,
                                    String errorGroup) {
        return SERVER.stubFor(post(urlEqualTo(COMPLETE))
                .withRequestBody(equalToJson("{\"paymentId\":" + paymentId + "}", true, true))
                .willReturn(json(200, data(paymentJson(paymentId, paymentStatus, paidPrice, conversationId, errorGroup)))));
    }

    static StubMapping stubCompleteHttp(int httpStatus, String body) {
        return SERVER.stubFor(post(urlEqualTo(COMPLETE)).willReturn(json(httpStatus, body)));
    }

    static String paymentJson(long paymentId, String paymentStatus, String paidPrice, String conversationId,
                              String errorGroup) {
        String error = errorGroup == null ? ""
                : ",\"paymentError\":{\"errorCode\":\"10051\",\"errorDescription\":\"declined\",\"errorGroup\":\""
                        + errorGroup + "\"}";
        return "{\"id\":" + paymentId + ",\"price\":" + paidPrice + ",\"paidPrice\":" + paidPrice
                + ",\"walletPrice\":0,\"currency\":\"TRY\",\"installment\":1,\"conversationId\":\"" + conversationId
                + "\",\"paymentType\":\"CARD_PAYMENT\",\"paymentGroup\":\"LISTING_OR_SUBSCRIPTION\","
                + "\"paymentStatus\":\"" + paymentStatus + "\",\"paymentPhase\":\"AUTH\",\"isThreeDS\":true,"
                + "\"lastFourDigits\":\"0001\",\"cardBrand\":\"Master Card\",\"cardType\":\"CREDIT_CARD\","
                + "\"paymentTransactions\":[{\"id\":" + txId(paymentId) + ",\"name\":\"BiTadilat hizmet bedeli\","
                + "\"price\":" + paidPrice + ",\"paidPrice\":" + paidPrice
                + ",\"transactionStatus\":\"WAITING_FOR_APPROVAL\"}]" + error + "}";
    }

    // ─── İade ve iade raporu ────────────────────────────────────────────────

    /**
     * Rapor ({@code paymentReporting().retrievePayment}): iade durumu ve payment düzeyindeki iadeler. {@code refundStatus}
     * NOT_REFUNDED / PARTIAL_REFUNDED / FULLY_REFUNDED; {@code refundAmounts} her biri SUCCESS iade tutarı. {@code scenario}
     * verilirse yalnızca o senaryo durumundayken geçerlidir.
     */
    static StubMapping stubReport(long paymentId, String scenario, String whenState, String refundStatus,
                                  String paidPrice, String... refundAmounts) {
        StringBuilder refunds = new StringBuilder();
        for (int i = 0; i < refundAmounts.length; i++) {
            refunds.append(i == 0 ? "" : ",").append("{\"id\":").append(9000 + i)
                    .append(",\"status\":\"SUCCESS\",\"paymentId\":").append(paymentId)
                    .append(",\"refundPrice\":").append(refundAmounts[i]).append("}");
        }
        String body = data("{\"id\":" + paymentId + ",\"paidPrice\":" + paidPrice + ",\"price\":" + paidPrice
                + ",\"paymentStatus\":\"SUCCESS\",\"refundStatus\":\"" + refundStatus + "\",\"refunds\":[" + refunds
                + "],\"paymentTransactions\":[{\"id\":" + txId(paymentId) + ",\"price\":" + paidPrice
                + ",\"paidPrice\":" + paidPrice + "}]}");
        var mapping = get(urlEqualTo("/payment-reporting/v1/payments/" + paymentId)).willReturn(json(200, body));
        if (scenario != null) {
            return SERVER.stubFor(mapping.inScenario(scenario).whenScenarioStateIs(whenState));
        }
        return SERVER.stubFor(mapping);
    }

    static StubMapping stubReportFault(long paymentId, Fault fault) {
        return SERVER.stubFor(get(urlEqualTo("/payment-reporting/v1/payments/" + paymentId))
                .willReturn(aResponse().withFault(fault)));
    }

    /** Kalem düzeyindeki iadeler ({@code retrievePaymentTransactionRefunds}). */
    static StubMapping stubTxRefunds(long paymentId, String... refundAmounts) {
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < refundAmounts.length; i++) {
            items.append(i == 0 ? "" : ",").append("{\"id\":").append(9500 + i)
                    .append(",\"status\":\"SUCCESS\",\"paymentTransactionId\":").append(txId(paymentId))
                    .append(",\"refundPrice\":").append(refundAmounts[i]).append("}");
        }
        return SERVER.stubFor(get(urlEqualTo("/payment-reporting/v1/payments/" + paymentId + "/transactions/"
                + txId(paymentId) + "/refunds"))
                .willReturn(json(200, data("{\"items\":[" + items + "],\"page\":0,\"size\":10}"))));
    }

    static String refundOk(long paymentId, String price) {
        return data("{\"id\":9900,\"status\":\"SUCCESS\",\"refundType\":\"REFUND\",\"currency\":\"TRY\",\"paymentId\":"
                + paymentId + ",\"refundPrice\":" + price + ",\"refundDestinationType\":\"PROVIDER\"}");
    }

    static String txRefundOk(long paymentId, String price) {
        return data("{\"id\":9901,\"status\":\"SUCCESS\",\"currency\":\"TRY\",\"paymentId\":" + paymentId
                + ",\"paymentTransactionId\":" + txId(paymentId) + ",\"refundPrice\":" + price
                + ",\"refundDestinationType\":\"PROVIDER\"}");
    }


    /** Tam iade isteğinin ({@code POST /payment/v1/refunds}) sıradaki yanıtı. */
    enum RefundOutcome {
        /** Craftgate 500 döner, para hareket etmez. */
        SERVER_ERROR,
        /** Craftgate iadeyi yapar ve SUCCESS döner. */
        OK,
        /** Craftgate iadeyi yapar ama yanıt istemciye ulaşmaz (bağlantı kopar): para gitti, bizde bilgi yok. */
        LOST_AFTER_REFUND
    }

    /**
     * Bir ödemenin tam iadesi için durum makinesi (WireMock senaryosu). Her {@code POST /refunds} çağrısı sıradaki
     * sonucu verir. İade yapılana kadar rapor NOT_REFUNDED, yapıldıktan sonra FULLY_REFUNDED döner. Senaryo adı döner.
     */
    static String stubFullRefund(long paymentId, String total, RefundOutcome... script) {
        String scenario = "refund-" + paymentId;
        for (int i = 0; i < script.length; i++) {
            String state = i == 0 ? com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED : "S" + i;
            RefundOutcome outcome = script[i];
            String next = outcome == RefundOutcome.SERVER_ERROR ? "S" + (i + 1) : "REFUNDED";
            ResponseDefinitionBuilder response = switch (outcome) {
                case SERVER_ERROR -> json(500, error("5000", "Internal error", "UNKNOWN"));
                case OK -> json(200, refundOk(paymentId, total));
                case LOST_AFTER_REFUND -> aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER);
            };
            SERVER.stubFor(post(urlEqualTo(REFUNDS)).inScenario(scenario).whenScenarioStateIs(state)
                    .willReturn(response).willSetStateTo(next));
            stubReport(paymentId, scenario, state, "NOT_REFUNDED", total);
        }
        if (script[script.length - 1] == RefundOutcome.SERVER_ERROR) {
            throw new IllegalArgumentException("Senaryo OK veya LOST_AFTER_REFUND ile bitmeli");
        }
        stubReport(paymentId, scenario, "REFUNDED", "FULLY_REFUNDED", total);
        stubTxRefunds(paymentId);
        return scenario;
    }

    // ─── Gönderilen isteklerin denetimi ─────────────────────────────────────

    static List<LoggedRequest> posted(String path) {
        return SERVER.findAll(postRequestedFor(urlPathEqualTo(path)));
    }

    static List<LoggedRequest> fetched(String path) {
        return SERVER.findAll(getRequestedFor(urlPathEqualTo(path)));
    }

    static int countPosts(String path) {
        return posted(path).size();
    }

    static int countGets(String path) {
        return fetched(path).size();
    }
}

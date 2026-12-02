package com.bitadilat.it.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.bitadilat.payment.TestDatabaseConfig;
import io.craftgate.Craftgate;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.Year;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Ödeme alt sistemi entegrasyon testlerinin ortak zemini. Uygulama gerçek Spring bağlamı, gerçek PostgreSQL ve gerçek
 * HTTP portuyla açılır; gerçek Craftgate SDK'sı sahte Craftgate'e ({@link CraftgateMock}, WireMock) bağlanır. Testler
 * API'yi gerçek HTTP ile çağırır; Craftgate'in "banka dönüşü" isteği (callback) gerçek imza algoritmasıyla üretilir.
 *
 * <p>Neden {@code @Primary Craftgate}: {@code CraftgateConfig} sandbox dışı bir adresle uygulamayı hiç başlatmaz
 * (yalnızca {@code sandbox-} ile başlayan sunucu adı kabul edilir). Üretim koduna dokunmadan SDK'nın kendisi (gerçek
 * {@code io.craftgate.Craftgate}, gerçek HTTP istemcisi, gerçek imza başlıkları) WireMock adresine yönlendirilir.
 */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        PaymentApiTestBase.CALLBACK_KEY_PROPERTY})
@Import({TestDatabaseConfig.class, PaymentApiTestBase.CraftgateAtWireMock.class})
abstract class PaymentApiTestBase {

    static final String CALLBACK_KEY = "it-callback-key";
    static final String CALLBACK_KEY_PROPERTY = "craftgate.callback-key=" + CALLBACK_KEY;
    static final String PASSWORD = "Parola123";
    static final String CARD_NUMBER = "5258640000000001";
    static final String API_KEY = "test-api-key";
    static final String SECRET_KEY = "test-secret-key";

    private static final AtomicLong SEQ = new AtomicLong(Math.abs(System.nanoTime()) % 7_000_000L);

    @TestConfiguration(proxyBeanMethods = false)
    static class CraftgateAtWireMock {
        @Bean
        @Primary
        Craftgate craftgateAtWireMock() {
            // Sabit sahte anahtarlar: ortamda CRAFTGATE_API_KEY tanımlı olsa bile gerçek anahtar bu testlere girmez.
            return new Craftgate(API_KEY, SECRET_KEY, CraftgateMock.baseUrl());
        }
    }

    @LocalServerPort
    protected int port;
    @Autowired
    protected JdbcTemplate jdbc;
    @Autowired
    protected ObjectMapper json;

    protected Api api;

    protected record Account(String id, String email, String access) {
    }

    /** Müşteri, usta, talep ve ustanın bekleyen teklifi. */
    protected record Setup(Account customer, Account pro, String requestId, String offerId, String publicCode,
                           BigDecimal total) {
    }

    /** Ödemesi alınmış (LOCKED) iş. */
    protected record Paid(Setup setup, String ref, String jobId, long craftgatePaymentId, String conversationId) {
    }

    @BeforeEach
    void resetWorld() {
        CraftgateMock.reset();
        api = new Api(port, json);
        jdbc.execute("TRUNCATE TABLE service_requests, pro_profiles, notifications CASCADE");
        jdbc.execute("TRUNCATE TABLE admin_actions, escrow_payment, escrow_event, payout_ledger");
    }

    // ─── Kimlik ─────────────────────────────────────────────────────────────

    /** Kayıt (UC01) ve ardından giriş: dönen erişim jetonu ile çalışılır. */
    protected Account registerAndLogin(String fullName) throws Exception {
        long n = SEQ.incrementAndGet();
        String email = "it" + n + "@example.test";
        String digits = String.format("%07d", n % 10_000_000L);
        String phone = "0532 " + digits.substring(0, 3) + " " + digits.substring(3, 5) + " " + digits.substring(5);
        Api.Resp reg = api.post("/api/v1/auth/register", null, Map.of("fullName", fullName, "email", email,
                "phone", phone, "password", PASSWORD, "wantsPro", false, "kvkkAccepted", true, "termsAccepted", true));
        assertThat(reg.status()).as("register: " + reg.body()).isEqualTo(201);
        Api.Resp login = api.post("/api/v1/auth/login", null, Map.of("identifier", email, "password", PASSWORD));
        assertThat(login.status()).as("login: " + login.body()).isEqualTo(200);
        return new Account(reg.json().get("user").get("id").asString(), email,
                login.json().get("accessToken").asString());
    }

    /** Onaylı usta: kayıtlı kullanıcı + onaylı profil (admin başvuru akışı bu testlerin konusu değildir). */
    protected Account approvedPro(String business) throws Exception {
        Account a = registerAndLogin("Usta Test");
        jdbc.update("insert into pro_profiles (user_id, business_name, experience_years, review_status, approved_at, "
                + "rating_avg, rating_count, completed_jobs) values (?::uuid, ?, 5, 'APPROVED', now(), 4.50, 10, 20)",
                a.id(), business);
        jdbc.update("insert into pro_categories (pro_id, category_id) values (?::uuid, 'plumbing')", a.id());
        jdbc.update("insert into pro_districts (pro_id, district_id) values (?::uuid, ?)", a.id(), districtId("Kadıköy"));
        return a;
    }

    protected Account admin() throws Exception {
        Account a = registerAndLogin("Yönetici Test");
        jdbc.update("update users set is_admin = true where id = ?::uuid", a.id());
        return a;
    }

    protected int districtId(String name) {
        return jdbc.queryForObject("select id from districts where name = ?", Integer.class, name);
    }

    // ─── Talep → teklif ─────────────────────────────────────────────────────

    /** UC02 + UC04: müşteri talep açar, usta teklif verir. Toplam tutar = işçilik + malzeme. */
    protected Setup openRequestWithOffer(String labor, String materials) throws Exception {
        Account customer = registerAndLogin("Ali Yılmaz");
        Api.Resp address = api.post("/api/v1/me/addresses", customer.access(), Map.of("label", "Ev",
                "districtId", districtId("Kadıköy"), "neighborhood", "Caferağa",
                "lineFull", "Moda Cad. No: 14 Daire: 5", "doorNote", "Zil: Yılmaz"));
        assertThat(address.status()).as(address.body()).isEqualTo(201);

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("categoryId", "plumbing");
        req.put("urgency", "URGENT");
        req.put("title", "Banyo lavabo altı su kaçağı");
        req.put("description", "Lavabo altındaki sifondan su damlıyor, dolabın içi ıslandı.");
        req.put("addressId", address.json().get("id").asString());
        req.put("photoIds", List.of());
        req.put("answers", List.of(Map.of("questionKey", "since", "answer", "today")));
        Api.Resp request = api.post("/api/v1/requests", customer.access(), req);
        assertThat(request.status()).as(request.body()).isEqualTo(201);
        String requestId = request.json().get("id").asString();

        Account pro = approvedPro("Test Tesisat " + UUID.randomUUID().toString().substring(0, 4));
        Instant from = Instant.now().plus(1, ChronoUnit.DAYS);
        Map<String, Object> offer = new LinkedHashMap<>();
        offer.put("laborAmount", new BigDecimal(labor));
        offer.put("materialsAmount", new BigDecimal(materials));
        offer.put("arrivalFrom", from.toString());
        offer.put("arrivalTo", from.plus(3, ChronoUnit.HOURS).toString());
        offer.put("warrantyMonths", 6);
        offer.put("note", "Entegrasyon testi teklifi");
        offer.put("items", List.of());
        Api.Resp sent = api.post("/api/v1/pro/requests/" + requestId + "/offers", pro.access(), offer);
        assertThat(sent.status()).as(sent.body()).isEqualTo(201);
        return new Setup(customer, pro, requestId, sent.json().get("id").asString(),
                request.json().get("publicCode").asString(), new BigDecimal(labor).add(new BigDecimal(materials)));
    }

    // ─── Ödeme ──────────────────────────────────────────────────────────────

    protected Map<String, Object> cardBody(String offerId, String attemptKey) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("offerId", offerId);
        m.put("attemptKey", attemptKey);
        m.put("cardHolderName", "Ali Yılmaz");
        m.put("cardNumber", CARD_NUMBER);
        m.put("expireMonth", "12");
        m.put("expireYear", String.valueOf(Year.now().getValue() + 2));
        m.put("cvc", "987");
        return m;
    }

    protected Api.Resp initPayment(Account customer, String offerId) throws Exception {
        return api.post("/api/v1/payments/3ds/init", customer.access(), cardBody(offerId, UUID.randomUUID().toString()));
    }

    /** Craftgate'e giden son 3DS init isteğinin gövdesi (SDK'nın gerçekte gönderdiği JSON). */
    protected JsonNode lastInitRequest() {
        List<com.github.tomakehurst.wiremock.verification.LoggedRequest> all = CraftgateMock.posted(CraftgateMock.INIT);
        assertThat(all).as("Craftgate init isteği").isNotEmpty();
        return json.readTree(all.get(all.size() - 1).getBodyAsString());
    }

    protected String conversationIdOf(String ref) {
        return jdbc.queryForObject("select conversation_id from escrow_payment where ref = ?", String.class, ref);
    }

    protected String escrowStatusOfRef(String ref) {
        return jdbc.queryForObject("select status from escrow_payment where ref = ?", String.class, ref);
    }

    /** init: init stub'ı kurar, müşteri ödemeyi başlatır; dönen {ref, paymentId}. */
    protected String[] startPayment(Setup s, long craftgatePaymentId) throws Exception {
        CraftgateMock.stubInit(craftgatePaymentId);
        Api.Resp r = initPayment(s.customer(), s.offerId());
        assertThat(r.status()).as("init: " + r.body()).isEqualTo(200);
        return new String[] {r.json().get("ref").asString(), String.valueOf(craftgatePaymentId)};
    }

    /** Banka dönüşü: Craftgate'in gerçek imza algoritmasıyla (SHA-256, "###" ayraçlı) geçerli hash. */
    protected Api.Resp bankReturn(String conversationId, long paymentId, String status, String completeStatus,
                                  boolean validHash) throws Exception {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("status", status);
        form.put("completeStatus", completeStatus);
        form.put("paymentId", paymentId == 0 ? "" : String.valueOf(paymentId));
        form.put("conversationData", "");
        form.put("conversationId", conversationId);
        form.put("callbackStatus", status);
        form.put("hash", validHash ? callbackHash(form) : "0".repeat(64));
        return api.postForm("/api/payments/3ds/callback", form);
    }

    /** {@code key###status###completeStatus###paymentId###conversationData###conversationId###callbackStatus}. */
    static String callbackHash(Map<String, String> p) {
        String data = CALLBACK_KEY + "###" + p.getOrDefault("status", "") + "###" + p.getOrDefault("completeStatus", "")
                + "###" + p.getOrDefault("paymentId", "") + "###" + p.getOrDefault("conversationData", "")
                + "###" + p.getOrDefault("conversationId", "") + "###" + p.getOrDefault("callbackStatus", "");
        return sha256Hex(data);
    }

    static String sha256Hex(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Mutlu başlangıç: init → geçerli imzalı banka dönüşü (completeStatus=WAITING) → Craftgate'ten tamamlama → emanet
     * LOCKED, teklif kabul, iş açıldı (AWAITING_APPOINTMENT).
     */
    protected Paid payAndLock(Setup s) throws Exception {
        long pid = CraftgateMock.nextPaymentId();
        String ref = startPayment(s, pid)[0];
        String conv = conversationIdOf(ref);
        CraftgateMock.stubComplete(pid, "SUCCESS", s.total().toPlainString(), conv, null);
        CraftgateMock.stubRetrieve(pid, "SUCCESS", s.total().toPlainString(), conv, null);
        Api.Resp back = bankReturn(conv, pid, "SUCCESS", "WAITING", true);
        assertThat(back.status()).as("callback").isEqualTo(303);
        Api.Resp result = api.get("/api/v1/payments/" + ref, s.customer().access());
        assertThat(result.json().get("status").asString()).as(result.body()).isEqualTo("LOCKED");
        return new Paid(s, ref, result.json().get("jobId").asString(), pid, conv);
    }

    // ─── İş akışı ───────────────────────────────────────────────────────────

    protected void scheduleWork(Paid p) throws Exception {
        Instant from = Instant.now().plus(1, ChronoUnit.DAYS);
        Api.Resp proposed = api.post("/api/v1/jobs/" + p.jobId() + "/appointment/proposals",
                p.setup().customer().access(),
                Map.of("slotFrom", from.toString(), "slotTo", from.plus(2, ChronoUnit.HOURS).toString()));
        assertThat(proposed.status()).as(proposed.body()).isEqualTo(200);
        String pid = proposed.json().get("appointment").get("pendingProposal").get("id").asString();
        assertThat(api.post("/api/v1/jobs/" + p.jobId() + "/appointment/proposals/" + pid + "/accept",
                p.setup().pro().access(), null).status()).isEqualTo(200);
    }

    protected void startAndFinishWork(Paid p) throws Exception {
        String pro = p.setup().pro().access();
        assertThat(api.post("/api/v1/jobs/" + p.jobId() + "/arrived", pro, null).status()).isEqualTo(200);
        assertThat(api.post("/api/v1/jobs/" + p.jobId() + "/start", pro, null).status()).isEqualTo(200);
        Api.Resp done = api.post("/api/v1/jobs/" + p.jobId() + "/finish", pro,
                Map.of("note", "İş tamamlandı, her şey çalışıyor.", "photoIds", List.of()));
        assertThat(done.status()).as(done.body()).isEqualTo(200);
    }

    /** Randevu → varış → başlangıç → teslim (WORK_FINISHED). */
    protected void deliverWork(Paid p) throws Exception {
        scheduleWork(p);
        startAndFinishWork(p);
    }

    protected JsonNode job(Account viewer, String jobId) throws Exception {
        Api.Resp r = api.get("/api/v1/jobs/" + jobId, viewer.access());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json();
    }

    protected String escrowStatusOfJob(String jobId) {
        return jdbc.queryForObject("select status from escrow_payment where job_id = ?::uuid", String.class, jobId);
    }

    protected String jobStatus(String jobId) {
        return jdbc.queryForObject("select status from jobs where id = ?::uuid", String.class, jobId);
    }

    protected BigDecimal ledger(String ref, String kind) {
        return jdbc.queryForObject("select coalesce(sum(amount), 0) from payout_ledger where payment_ref = ? and kind = ?",
                BigDecimal.class, ref, kind);
    }

    protected long countRows(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    protected List<String> timelineTypes(Account viewer, String jobId) throws Exception {
        Api.Resp r = api.get("/api/v1/jobs/" + jobId + "/payment/timeline", viewer.access());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        r.json().get("events").forEach(e -> out.add(e.get("type").asString()));
        return out;
    }

    // ─── HTTP istemcisi ─────────────────────────────────────────────────────

    /** Gerçek porta giden küçük HTTP istemcisi (yönlendirmeler izlenmez: callback 303'ü görülebilsin). */
    static final class Api {
        private final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5)).build();
        private final String base;
        private final ObjectMapper mapper;

        Api(int port, ObjectMapper mapper) {
            this.base = "http://127.0.0.1:" + port;
            this.mapper = mapper;
        }

        record Resp(int status, String body, java.net.http.HttpHeaders headers, ObjectMapper mapper) {
            JsonNode json() {
                return mapper.readTree(body);
            }

            String code() {
                return json().get("code").asString();
            }
        }

        Resp get(String path, String bearer) throws Exception {
            return send(builder(path, bearer).GET().build());
        }

        Resp post(String path, String bearer, Object payload) throws Exception {
            HttpRequest.Builder b = builder(path, bearer);
            if (payload == null) {
                return send(b.POST(HttpRequest.BodyPublishers.noBody()).build());
            }
            return send(b.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload))).build());
        }

        Resp postForm(String path, Map<String, String> form) throws Exception {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, String> e : form.entrySet()) {
                if (sb.length() > 0) {
                    sb.append('&');
                }
                sb.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
                        .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            }
            return send(builder(path, null).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(sb.toString())).build());
        }

        private HttpRequest.Builder builder(String path, String bearer) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(60));
            if (bearer != null) {
                b.header("Authorization", "Bearer " + bearer);
            }
            return b;
        }

        private Resp send(HttpRequest request) throws Exception {
            HttpResponse<String> r = client.send(request, HttpResponse.BodyHandlers.ofString());
            return new Resp(r.statusCode(), r.body(), r.headers(), mapper);
        }
    }
}

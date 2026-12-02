# BiTadilat — Entegrasyon Testleri (Ödeme Ağ Geçidi ve Alt Sistem Rolleri)

Tarih: 3 Aralık 2026. Kod tabanı: `feature/supabase-media-storage`, birleştirme `6a4db08` (entegrasyon dalı `fa37376`). Plan: `TEST_PLAN.md`. Senaryo izlenebilirliği: `TEST_CASES.md`.

Bu belge iki şeyi gösterir: (1) ödeme ağ geçidi API'si (Craftgate) için entegrasyon testlerinin nasıl kurulduğu; (2) her testin hangi RAD kullanım senaryosunu (UC) ve hangi alt sistemin rolünü doğruladığı.

## 1. Strateji

Alt sistemler: **BE** backend API (Spring Boot), **GW** ağ geçidi adaptörü (`CraftgateGateway` + Craftgate Java SDK 1.0.82), **DB** PostgreSQL, **SW** zamanlayıcılar (ödeme süpürücüsü ve `JobScheduler`). Ödeme senaryosunda her biri ayrı bir rol oynar: BE kuralları ve yetkiyi uygular, GW dış sağlayıcıyla konuşur, DB defteri ve durumu kalıcı tutar, SW yarım kalan işleri sonlandırır.

Hedef, her senaryoda bu rollerin doğrulanmasıdır. Bunun için iki katman vardır; ikisi de gerçek HTTP ve gerçek SDK kullanır.

| Katman | Ne çalışır | Ne doğrular | Sayı |
|---|---|---|---|
| A. Gerçek Craftgate sandbox | Üretimdeki `CraftgateConfig.craftgateClient` ile kurulmuş gerçek istemci, `sandbox-api.craftgate.io` adresine gerçek istek | Sağlayıcının gerçek davranışı: 3DS başlatma/tamamlama, ödeme sorgusu, tam ve kısmi iade, çift iade reddi, kart reddi, callback imzası. Yani GW rolünün gerçek sağlayıcıyla uyumu | 10 test |
| B. Backend + PostgreSQL + WireMock | `@SpringBootTest(RANDOM_PORT)`, gerçek PostgreSQL, gerçek `CraftgateGateway`, gerçek SDK; Craftgate yerine HTTP düzeyinde WireMock | Tüm zincir: BE uçları, GW'nin gönderdiği istek gövdeleri ve imza başlığı, DB defteri, SW yeniden denemeleri; sağlayıcının kontrol edilemeyen hataları (5xx, kopan bağlantı, kaybolan yanıt) | 22 test |

**Neden `PaymentGateway` sahtesi (Mockito) yerine HTTP düzeyinde taklit.** Mevcut birim ve API testleri `PaymentGateway` arayüzünü Mockito ile sahteler; bu, adaptörün SDK ile kurduğu isteği, yanıt eşlemesini, hata sınıflandırmasını ve JDK taşıma katmanının davranışını sınamaz. B katmanında sahte olan yalnızca ağın öbür ucudur: WireMock, Craftgate'in gerçek zarfını (`{"data":...}` / `{"errors":...}`) ve yollarını (`/payment/v1/card-payments/3ds-init`, `3ds-complete`, `/payment/v1/refunds`, `/payment/v1/refund-transactions`, `/payment-reporting/v1/payments/{id}`) taklit eder. Bu sayede şunlar test edilebilir ve gerçek sandbox'ta üretilemeyen durumlar elde edilir: yanıt kaybolan iade, 5xx, bağlantı kopması, çift istek sayısı. Banka dönüşü (callback) imzası SDK'dan bağımsız hesaplanır, böylece imza kontrolü bozulursa test kırılır (mutasyonla doğrulandı).

**Katmanlar neden ikisi birden.** WireMock yanıt şekillerini SDK model sınıflarından türetir; gerçek sağlayıcıyla birebir olduğunu yalnızca A katmanı kanıtlar. A katmanı ise sağlayıcıyı hata durumuna zorlayamaz; onu B katmanı yapar.

**Sandbox paketi anahtarsız atlanır.** `CraftgateSandboxGatewayTest` sınıfı `CRAFTGATE_API_KEY` ve `CRAFTGATE_SECRET_KEY` ortam değişkenleri yoksa atlanır (10 test "skipped"). `@BeforeAll` ayrıca anahtar `sandbox-demo` ise veya sunucu `sandbox-api.craftgate.io` değilse atlar. Normal `./mvnw test` koşusunda `craftgate-sandbox` grubu `excludedGroups` ile dışlanır; bu yüzden anahtarsız bir makinede ve CI'da paket yeşil kalır, gerçek ağa çıkmaz. B katmanı ise hiçbir zaman gerçek anahtar kullanmaz ve gerçek ağa çıkmaz: Craftgate kullanan tek bean olan `CraftgateGateway`, sabit sahte anahtarlı `@Primary` bir `io.craftgate.Craftgate` ile WireMock adresine bağlanır (`CraftgateConfig.requireSandbox` yalnızca `sandbox-` ile başlayan adresleri kabul ettiği için üretim koduna dokunmadan).

### Komutlar

```bash
# B katmanı (normal paketin parçası; sandbox grubu dışarıda). Docker yoksa geçici yerel veritabanı:
createdb bitadilat_it_tmp
cd backend && TEST_DB_URL=jdbc:postgresql://localhost:5432/bitadilat_it_tmp ./mvnw -q -B test
dropdb bitadilat_it_tmp

# Yalnızca WireMock senaryo paketi
cd backend && ./mvnw -B test -Dtest='com.bitadilat.it.payment.*'

# A katmanı: gerçek sandbox (CRAFTGATE_API_KEY ve CRAFTGATE_SECRET_KEY ortamda tanımlı olmalı)
cd backend && ./mvnw -B -Pcraftgate-it test -Dgroups=craftgate-sandbox
```

Anahtar değerleri depoya, belgeye ve günlüğe yazılmaz. Sandbox her koşuda yaklaşık 10 ödeme/iade kaydı üretir (gerçek para yoktur).

**Canlı gösterim.** İki paket tek komutla, ön kontrol, geçici veritabanı, okunur ağaç çıktısı (UC numaralı test adları) ve HTML raporla: `scripts/demo-integration-tests.sh` (depo kökünden; `--only sandbox|scenarios`, `--no-pause`, `--no-open`). Adım adım sunum rehberi: [docs/demo/INTEGRATION_TEST_DEMO.md](../demo/INTEGRATION_TEST_DEMO.md) ([English](../demo/INTEGRATION_TEST_DEMO.en.md)).

## 2. Son koşu sonuçları (3 Aralık 2026)

| Paket | Komut | Sonuç | Süre |
|---|---|---|---|
| Tüm backend (A katmanı dışarıda; B katmanı dahil) | `./mvnw -q -B test`, geçici yerel PostgreSQL | **405 test, 0 hata, 0 başarısız, 0 atlanan**; çıkış kodu 0 | 102 sn (duvar saati) |
| Gerçek Craftgate sandbox | `./mvnw -B -Pcraftgate-it test -Dgroups=craftgate-sandbox` | **10 test, 0 hata, 0 başarısız, 0 atlanan**; BUILD SUCCESS | 9,6 sn test, 12 sn toplam |

405 sayısı 22 WireMock entegrasyon testini içerir; sandbox testleri bu sayıya girmez. Anahtarsız koşuda sandbox sınıfının 10 testi atlanır.

## 3. İzlenebilirlik: entegrasyon testi, UC, alt sistem rolü

Test adları `@DisplayName` metinlerinin başıdır (kaynakta tam metin vardır). Sonuç sütunu 3 Aralık 2026 koşusudur.

### 3.1 A katmanı: gerçek sandbox (`payment/gateway/sandbox/CraftgateSandboxGatewayTest`)

| # | Test (`@DisplayName`) | UC | Alt sistem ve doğrulanan rol | Beklenen | Gerçek |
|---|---|---|---|---|---|
| A1 | UC05 3DS başlatma: geçerli test kartı HTML/yönlendirme ve paymentId döndürür, conversationId korunur | UC05 | GW: 3DS başlatma isteğini gerçek sağlayıcı kabul eder | HTML formu, paymentId, conversationId aynen, durum IN_PROGRESS | Geçti, 2026-12-03 |
| A2 | UC05 3DS tamamlama: banka SMS sayfası HTTP ile sürülür, complete3ds ödemeyi SUCCESS yapar | UC05 | GW: 3DS tamamlama; banka sayfası HTTP ile sürülür | complete3ds SUCCESS, paidPrice 150,00 | Geçti, 2026-12-03 |
| A3 | UC05 Ödeme doğrulama: callback sonrası retrieve Craftgate'teki gerçek durumu verir; bilinmeyen ödeme hata verir | UC05 | GW: callback sonrası sağlayıcıdan durum doğrulama | SUCCESS, tutar ve conversationId doğru, refundState NOT_REFUNDED; bilinmeyen ödeme GatewayException | Geçti, 2026-12-03 |
| A4 | UC11 Tam iade (iş iptali): refundedTotal ve refundState beklenen değerler; ikinci iade çifte iade yapmaz | UC11 | GW: tam iade; çift iade sağlayıcıda reddedilir | FULLY_REFUNDED, refundedTotal 200,00; ikinci iade 4010 ile reddedilir, toplam artmaz | Geçti, 2026-12-03 |
| A5 | UC13 Kısmi iade (%50/%50 uzlaşma): iade edilen tutar ve PARTIALLY_REFUNDED; fazla tutar reddedilir | UC13 | GW: kısmi iade ve tutar sınırı | PARTIALLY_REFUNDED, toplam 150; kalanı aşan iade 4053 ile reddedilir | Geçti, 2026-12-03 |
| A6 | UC13 Tam iade kararı kısmi iade edilmiş ödemede yalnızca kalanı iade eder (EscrowService.refundRemainderOnCraftgate kararı) | UC13 | GW: kısmi iade sonrası kalan iadesi | Kalan 150 iade, toplam 250, FULLY_REFUNDED | Geçti, 2026-12-03 |
| A7 | UC05 Hatalı kart verisi: geçersiz numara, geçmiş son kullanma, hatalı ay ve CVC GatewayException ile reddedilir | UC05 | GW: sağlayıcı hatasının `GatewayException`'a eşlenmesi | Her dört durumda GatewayException | Geçti, 2026-12-03 |
| A8 | UC05 Reddedilen kart: sandbox'ın 3DS başlatmayı reddettiği SDK örnek kartı (5400010000000004) GatewayException verir | UC05 | GW: kart reddinin bağlantı hatasından ayrılması | GatewayException, `cardDeclined`, sağlayıcı kodu 666 | Geçti, 2026-12-03 |
| A9 | UC05 Bankada yanlış SMS kodu / iptal: ödeme FAILURE olur, para çekilmez | UC05 | GW: başarısız 3DS sonucu | Callback durumu SUCCESS değil; complete3ds 4351 ile reddeder | Geçti, 2026-12-03 |
| A10 | UC05 Callback imzası: doğru hash kabul edilir; değiştirilmiş alan, yanlış anahtar ve eksik hash reddedilir | UC05 | GW: callback imza doğrulaması (güvenlik) | Doğru hash kabul; diğer üçü `false`, istisna yok; anahtar tanımsızsa geçilir | Geçti, 2026-12-03 |

### 3.2 B katmanı: backend + PostgreSQL + WireMock (`it/payment/`)

Roller: BE, GW, DB, SW (bkz. 1). Tüm testler gerçek HTTP ile çağırır; DB sütunu "defter/durum satırları" demektir.

| # | Sınıf: test (`@DisplayName` başı) | UC | Alt sistem ve doğrulanan rol | Beklenen | Gerçek |
|---|---|---|---|---|---|
| B1 | `PaymentHappyPathWireMockTest`: [UC01-UC05, UC08-UC09] Mutlu yol: giriş → talep → teklif → 3DS ödeme → callback → LOCKED → teslim → onay → RELEASED_TO_PRO; timeline, makbuz, geçmiş ve admin özeti tutarlı; Craftgate'e giden istek gövdeleri doğru | UC01, UC02, UC04, UC05, UC06, UC08, UC09 | BE: tüm zincir ve rol bazlı gizleme. GW: 3ds-init gövdesi (1200,00 TRY, conversationId, callbackUrl), SDK imza başlığı, 3ds-complete, aktarım öncesi iade sorgusu. DB: defter 1080/120 | İade POST'u yok; defter, makbuz, geçmiş, admin özeti ve kazanç tutarlı | Geçti, 2026-12-03 |
| B2 | `PaymentHappyPathWireMockTest`: [UC05] Banka dönüşünde completeStatus yoksa sonuç Craftgate'ten sorulur (retrievePayment); tutar uyuşmazsa ödeme KİLİTLENMEZ | UC05 | GW: sağlayıcıdan doğrulama. BE: tutar/conversationId denetimi | Uyuşmazlıkta LOCKED olmaz | Geçti, 2026-12-03 |
| B3 | `PaymentHappyPathWireMockTest`: [UC05] Sahte callback: yanlış/eksik imza, bilinmeyen conversationId veya uyuşmayan paymentId durumu DEĞİŞTİRMEZ ve Craftgate'e hiç sorulmaz | UC05 | BE: callback imza ve eşleştirme güvenliği. DB: durum değişmez | Durum INITIALIZED, Craftgate'e istek yok; sonra gerçek callback çalışır; eksik hash yanıtı yanlış imzayla birebir aynı | Geçti, 2026-12-03 |
| B4 | `PaymentFailureAndRetryWireMockTest`: [UC05] 3DS başarısız (banka reddi): FAILED + Craftgate hata grubu mesajı; kart ücreti yok, teklif/talep açık kalır, hemen yeniden denenebilir | UC05 | BE+GW: ret eşleme. DB: FAILED, teklif/talep açık | FAILED ve grup mesajı; yeniden deneme mümkün | Geçti, 2026-12-03 |
| B5 | `PaymentFailureAndRetryWireMockTest`: [UC05] 3DS terk: 10 dakikadan genç deneme 409 PAYMENT_IN_PROGRESS (Craftgate'e sorulmaz); 10 dk sonra INIT_THREEDS ise eski deneme FAILED/THREEDS_ABANDONED olur, yeni deneme başlar; CALLBACK_THREEDS ise beklenir | UC05 | BE: yeniden deneme kuralı. GW: gereksiz sorgu yok | <10 dk 409; 10 dk sonra kurala göre yeni deneme veya bekleme; complete3ds çağrılmaz | Geçti, 2026-12-03 |
| B6 | `PaymentFailureAndRetryWireMockTest`: [UC05] Geç başarı: FAILED(THREEDS_ABANDONED) ödemeye banka başarısı gelirse Craftgate doğrular, ödeme LOCKED olur ve iş açılır (complete3ds çağrılmaz) | UC05 | SW: süpürücü 2 saat sonra terk eder. GW: geç başarıyı doğrular. DB: LOCKED, iş, LATE_SUCCESS notu | LOCKED ve tek iş | Geçti, 2026-12-03 |
| B7 | `PaymentFailureAndRetryWireMockTest`: [UC05] Geç başarı + yarış: talep başka ödemeyle atanmışsa geç gelen para Craftgate'e POST /refunds ile tam iade edilir (REFUNDED_TO_CUSTOMER, REQUEST_ALREADY_ASSIGNED), iş açılmaz | UC05 | GW: yarış iadesi (paymentId, conversationId, PROVIDER). DB: tek iş | REFUNDED_TO_CUSTOMER, REQUEST_ALREADY_ASSIGNED | Geçti, 2026-12-03 |
| B8 | `PaymentFailureAndRetryWireMockTest`: [UC05] Craftgate 5xx / bağlantı kopması (init): uygun hata kodu, ödeme FAILED, iş/teklif/talep tutarlı, Craftgate düzelince yeniden deneme çalışır | UC05 | GW: hata sınıflandırma (kopma, boş/bozuk yanıt, 502, 503, 500 HTML, banka sistem grubu). BE: kart suçlanmaz | 502 GATEWAY_ERROR; her durumda tek `3ds-init` isteği; iş yok, teklif PENDING, talep OPEN | Geçti, 2026-12-03 |
| B9 | `PaymentFailureAndRetryWireMockTest`: [UC05] 3DS başlatmada gerçek kart reddi (Craftgate hata grubu NOT_SUFFICIENT_FUNDS / INVALID_CVC2): 402 PAYMENT_DECLINED + ref, kullanıcı mesajı gruba göre; ödeme FAILED, teklif açık | UC05 | GW+BE: kart reddinin 5xx'ten ayrılması | 402 PAYMENT_DECLINED + ref, gruba göre mesaj | Geçti, 2026-12-03 |
| B10 | `PaymentFailureAndRetryWireMockTest`: [UC05] Craftgate banka dönüşünde yanıt vermiyor (complete3ds 5xx + sorgu kopuk): ödeme INITIALIZED kalır (para durumu belirsiz, resultUncertain), iş açılmaz; zamanlayıcı Craftgate düzelince LOCKED yapar | UC05 | BE: belirsiz sonuç, ikinci ödeme 409. SW: düzelince LOCKED ve iş | INITIALIZED/resultUncertain, sonra LOCKED | Geçti, 2026-12-03 |
| B11 | `PaymentRefundAndDisputeWireMockTest`: [UC11, UC05] Kabul edilen iptal: müşteri iptal eder → Craftgate'e önce iade durumu sorulur, sonra POST /refunds (paymentId, conversationId, PROVIDER) → REFUNDED_TO_CUSTOMER; defter, timeline ve admin özeti tutarlı | UC11, UC05 | BE: outbox. GW: iade durumu sorgusu, sonra iade. DB: defter, timeline, bildirim | REFUNDED_TO_CUSTOMER; tek iade POST'u; tüm görünümler tutarlı | Geçti, 2026-12-03 |
| B12 | `PaymentRefundAndDisputeWireMockTest`: [UC11] Craftgate iadeyi 500 ile reddederse iptal yine de geçerli (200, LOCKED + pendingAction=REFUND); sweeper artan aralıkla yeniden dener ve ikinci denemede tek iade gider | UC11 | SW: artan aralıkla yeniden deneme. DB: tek defter satırı | 10 dk sonra yeniden dener; toplam 2 POST, REFUND_COMPLETED | Geçti, 2026-12-03 |
| B13 | `PaymentRefundAndDisputeWireMockTest`: [UC11] İade Craftgate'te gerçekleşti ama yanıt kayboldu (bağlantı koptu): sweeper Craftgate'e sorar, FULLY_REFUNDED görür, ikinci POST /refunds GÖNDERMEZ; defter yalnızca bir kez işlenir | UC11 | GW+SW: kaybolan yanıtta çift iade yok. DB: tek defter satırı | Tam 1 `POST /refunds`; ALREADY_REFUNDED_AT_GATEWAY notu | Geçti, 2026-12-03 |
| B14 | `PaymentRefundAndDisputeWireMockTest`: [UC11] Craftgate'te kısmen iade edilmiş ödeme: yalnızca KALAN tutar kalem iadesiyle (POST /refund-transactions) gönderilir, toplamdan fazlası asla | UC11 | GW: kalan hesabı. DB: defterde toplam 600 | Yalnızca kalan 350,00 gönderilir | Geçti, 2026-12-03 |
| B15 | `PaymentRefundAndDisputeWireMockTest`: [UC11] Craftgate'te toplam kadar iade görünüyor ama durum 'tam iade' değil (tutarsız): para GÖNDERİLMEZ, kayıt REFUND_NEEDS_REVIEW ile elle incelemeye düşer ve admin listesinde görünür | UC11 | GW+BE: tutarsızlıkta güvenli duruş. SW: dokunmaz | İade yok, REFUND_NEEDS_REVIEW, admin listesinde | Geçti, 2026-12-03 |
| B16 | `PaymentRefundAndDisputeWireMockTest`: [UC13] Şikayet → DISPUTED → admin %50/%50: Craftgate'e önce iade toplamı sorulur, sonra tam yarısı (HALF_UP 600,50) POST /refund-transactions ile iade edilir → SPLIT_SETTLED; DISPUTED iken inceleme çözümü 409 ESCROW_DISPUTED | UC13 | BE: şikayet, DISPUTED, admin kararı, çifte karar 409. GW: iade toplamı sorgusu, sonra iade. DB: defter REFUND 600,50 + PAYOUT 600,50, komisyon yok | SPLIT_SETTLED, şikayet RESOLVED, ikinci karar 409 | Geçti, 2026-12-03 |
| B17 | `PaymentRefundAndDisputeWireMockTest`: [UC13] Bölüşme kararında Craftgate kapalı → 502 GATEWAY_ERROR ve HİÇBİR ŞEY değişmez (emanet DISPUTED, defter/denetim satırı yok); Craftgate düzelince karar uygulanır | UC13 | BE+GW: kısmi uygulama yok. DB: değişmez | 502; düzelince uygulanır | Geçti, 2026-12-03 |
| B18 | `PaymentRefundAndDisputeWireMockTest`: [UC13] Craftgate'te beklenmeyen iade görünürse (100 TL) bölüşme ve ustaya aktarım kararları 409 ile durur: yeni iade/aktarım yok, emanet DISPUTED kalır | UC13 | GW: beklenmeyen iade tespiti. BE: 409 | Para hareketi yok | Geçti, 2026-12-03 |
| B19 | `PaymentAutoReleaseWireMockTest`: [UC09] 48 saat otomatik aktarım (demo saati): aktarımdan önce Craftgate'e iade sorulur, iade yoksa RELEASED_TO_PRO; timeline AUTO_APPROVED → RELEASED_TO_PRO; ikinci çağrı 409 | UC09 | BE: demo saati. GW: aktarım öncesi iade sorgusu. DB: 540/60 | RELEASED_TO_PRO; ikinci çağrı 409 | Geçti, 2026-12-03 |
| B20 | `PaymentAutoReleaseWireMockTest`: [UC09] 48. saat zamanlayıcısı (JobScheduler): süre dolmadan aktarım yok; dolunca Craftgate kontrolünden sonra iş COMPLETED, emanet RELEASED_TO_PRO | UC09 | SW: `JobScheduler`. GW: kontrol. DB: 1080/120 | 48 saatten önce istek yok; sonra COMPLETED/RELEASED | Geçti, 2026-12-03 |
| B21 | `PaymentAutoReleaseWireMockTest`: [UC09] 48 saat dolduğunda Craftgate'te iade varsa para ustaya AKTARILMAZ: iş COMPLETED, emanet LOCKED + PAYOUT_NEEDS_REVIEW (released=false); admin inceleme listesinde görünür, sweeper dokunmaz | UC09 | GW+BE: iadeli ödemeye aktarım yok. SW: dokunmaz | COMPLETED + LOCKED + PAYOUT_NEEDS_REVIEW; admin özeti needsReview=1 | Geçti, 2026-12-03 |
| B22 | `PaymentAutoReleaseWireMockTest`: [UC09] Müşteri onayında Craftgate yanıt vermiyor: onay yine 200 (iş COMPLETED), aktarım pendingAction=RELEASE ile bekler; sweeper Craftgate düzelince aktarır (PAYOUT_RELEASED + PAYOUT_COMPLETED) | UC09 | BE: onay kesintiden etkilenmez. SW: geri çekilmeyle dener | 200; düzelince tek PAYOUT | Geçti, 2026-12-03 |

Not: UC13 bu projede RAD'daki "şikayet hakemliği"dir; `PAYOUT_NEEDS_REVIEW` ve `REFUND_NEEDS_REVIEW` şikayet değil inceleme durumlarıdır. UC12 usta profili doğrulamasıdır ve bu paketlerde yalnızca veri hazırlığı için kullanılır.

Alt sistem bazında özet: **GW** 32 testin tamamında; **BE** B1-B22 (HTTP uçları, durum makineleri, güvenlik); **DB** B1, B3, B6, B7, B11-B13, B16, B17, B19-B22 (defter, durum, tek satır kuralı); **SW** B6, B10, B12, B13, B15, B20-B22 (süpürücü ve zamanlayıcı).

## 4. Testlerin bulduğu ve düzeltilen hatalar

| # | Bulunan hata | Kanıtlayan test | Düzeltme |
|---|---|---|---|
| 1 | **Ödeme isteği iki kez gidiyordu.** JDK `HttpURLConnection` (SDK'nın taşıma katmanı), bağlantısı kopan bir POST'u bir kez kendiliğinden yeniden gönderir (`sun.net.http.retryPost`). Kopan iade isteği Craftgate'e 2 kez ulaşıyordu | B12/B13 ve B8 sıkılaştırıldı: önce kırmızı (`expected 1, was 2`), düzeltmeden sonra iptal iadesinde tam 1 `POST /refunds`, init'te her kopma türü için tam 1 `3ds-init` | `JdkPostRetry.disable()`; `BitadilatApplication.main` ilk satırı ve main'siz bağlamlar için `CraftgateConfig` statik bloğu |
| 2 | **Craftgate 5xx'i kart reddi olarak görünüyordu.** Yapılandırılmış hata gövdeli 5xx, kullanıcıya 402 PAYMENT_DECLINED ("farklı bir kart deneyin") olarak dönüyordu | B8 (her kesinti türü için 502 + GATEWAY_ERROR) ve B9 (gerçek kart reddi 402) | `GatewayException.cardDeclined`: 402 yalnızca tanınan kart reddi grubunda (`PaymentErrorMessages.isCardDecline`) ya da bankanın kendi sağlayıcı koduyla (gerçek sandbox'ta 666) gelen retlerde; diğerleri 502. API_V1.md güncellendi |
| 3 | **`hash` alanı olmayan callback istisna fırlatıyordu.** `isCallbackAuthentic`, SDK 1.0.82'de NullPointerException atıyordu; her sahte istek ERROR günlüğüne iz yazdırıyordu | A10, B3 | Hash yoksa ya da boşsa `false`; testler `handleCallback`'in istisna atmadığını ve yanıtın yanlış imzayla aynı olduğunu doğrular |
| 4 | (not) `EscrowService`, iade Craftgate'te zaten yapılmışsa `ALREADY_REFUNDED_AT_GATEWAY` notunu yazmıyordu (yalnızca öksüz ödeme ve admin MARK_REFUNDED yolları yazıyordu) | B13 | `EscrowService.refundFully` ve `refundRemainderOnCraftgate` artık "zaten tam iade" bilgisini döner ve notu yazar |

Test denetiminde zayıf doğrulamalar da sıkılaştırıldı: `isIn(402, 502)` ve `isBetween(1, 2)` gibi hatayı kabul eden iddialar kesin değerlere çevrildi; NPE'yi yutan yardımcı kaldırıldı.

## 5. Bilinen sınırlar

- **Hata kartı tablosu portal arkasında.** Craftgate'in test kartı hata tablosu geliştirici portalında oturum arkasındadır; belgelenmiş "yetersiz bakiye", "çalıntı kart" kartları sandbox'ta denenmedi. Kullanılan ret senaryoları: doğrulama hataları, resmî SDK örneğindeki ret kartı ve bankada yanlış SMS/iptal. `PaymentErrorMessages` grup eşlemesi (NOT_SUFFICIENT_FUNDS vb.) gerçek sandbox'ta değil yalnızca B9'da WireMock ile doğrulandı.
- **Gerçek 150 sn zaman aşımı test edilmedi.** SDK okuma zaman aşımı sabit 150 sn'dir; testler aynı `IOException` yolunu kullanan bağlantı kopması ve boş yanıtla yetinir.
- **Grupsuz kart verisi hataları 502 olur.** Gerçek sandbox'ta kart numarası/CVC/son kullanma hataları `errorGroup` ve sağlayıcı kodu olmadan gelir; yeni kurala göre 502 alırlar ve mesaj "sistem"den bahseder. Pratikte `CardValidator` bunları Craftgate'ten önce 400 INVALID_CARD ile yakalar. Kök neden: SDK HTTP durum kodunu dışarı vermez.
- WireMock yanıt şekilleri SDK model sınıflarından türetilmiştir; birebir uyum yalnızca A katmanının kapsadığı yollar için kanıtlıdır. `refundedTotal` hem ödeme hem kalem düzeyindeki iadeleri toplar; Craftgate tam iadeyi iki düzeyde de listelerse çift sayım olabilir, gerçek yanıtla doğrulanmadı.
- Ortamda `CRAFTGATE_API_KEY` tanımlıysa Spring gevşek bağlama kuralı test `application.properties` değerini ezer; anahtar `sandbox-demo` ile başlarsa normal testler demo kipine geçer. Sızıntı görülmedi (sandbox günlüğünde ve Surefire raporlarında anahtar yok); öneri: testlerde bu değerleri sabitlemek.
- Prototip kanalı (`PaymentService.init3ds`, yalnızca dev) her ağ geçidi hatasını hâlâ 402 yapar.
- Her sandbox koşusu sağlayıcıda kayıt bırakır; kalan elle senaryolar (S1-S3, S9) için `TEST_PLAN.md` bölüm 6.

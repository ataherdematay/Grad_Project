# Entegrasyon Testleri: Canlı Gösterim Rehberi (5-7 dakika)

İngilizce sürüm: [INTEGRATION_TEST_DEMO.en.md](INTEGRATION_TEST_DEMO.en.md). Ayrıntılı belge (UC ve alt sistem izlenebilirliği, bulunan hatalar): [docs/deliverables/INTEGRATION_TESTS.md](../deliverables/INTEGRATION_TESTS.md).

Tek komut, depo kök dizininde (`BiTadilat/`): `scripts/demo-integration-tests.sh` (toplam yaklaşık 30-35 sn koşar; konuşma süresiyle 5-7 dk).

## 1. Derse gelmeden önce hazırlık

1. PostgreSQL açık olsun: `brew services start postgresql@16`, sonra `pg_isready` "accepting connections" desin.
2. Craftgate sandbox anahtarları kabuğunuzun ortamında olsun (değerleri ekrana yazdırmayın, ekran paylaşımında `env` çalıştırmayın): `CRAFTGATE_API_KEY`, `CRAFTGATE_SECRET_KEY`. `CRAFTGATE_BASE_URL` tanımsız kalsın (varsayılan sandbox).
3. **Isınma koşusu (bir kez, internetli ortamda):** `scripts/demo-integration-tests.sh --no-pause --no-open`. Maven bağımlılıkları ve tree-reporter indirilir; sonraki koşu 35 sn civarıdır.
4. Terminal yazı tipini büyütün (en az 16 pt), pencereyi geniş açın (test adları uzun; çok uzun adlar `...` ile kısalır, tam adı HTML raporda görünür).
5. **Panel provası (zorunlu, elle):** tarayıcıda https://sandbox-panel.craftgate.io adresine kendi hesabınızla giriş yapın; ısınma koşusunun Adım 1 sonunda yazdığı bir Ödeme Numarasını panelde arayıp bulun; menü adını ve externalId/conversationId'nin hangi sütunda göründüğünü not alın. Betik bu adımı yapamaz ve panelin görünümü bu rehberi yazarken doğrulanmamıştır; bu prova yapılmadıysa sunumda panel gösterimine girmeyin, yalnızca betiğin yazdığı numaraları gösterin.
6. Sunumdan hemen önce `git status` temiz, dal `feature/supabase-media-storage`.

### Kontrol listesi

- [ ] `pg_isready` tamam
- [ ] `java -version` 21
- [ ] Anahtarlar tanımlı (`[ -n "$CRAFTGATE_API_KEY" ] && echo tanımlı`)
- [ ] İnternet var (sandbox için)
- [ ] Isınma koşusu yeşil
- [ ] Sandbox paneline giriş yapıldı (https://sandbox-panel.craftgate.io) ve ısınma koşusunun bir ödemesi panelde bulundu
- [ ] Docker kapalı olabilir (gerekmez)

## 2. Adım adım akış

| # | Ne yazılır | Ekranda ne görülür | Hocaya ne söylenir |
|---|---|---|---|
| 1 | (depo kökünde) `scripts/demo-integration-tests.sh` | "Ön kontroller": Java, PostgreSQL, anahtarlar "tanımlı" (değer yok), anahtar sahte kip değil, adres sandbox, geçici DB oluşturuldu | "Betik önce ortamı doğruluyor. Anahtarları hiç yazdırmıyor, yalnızca tanımlı olduğunu söylüyor. Adres sandbox olmak zorunda; gerçek para hareketi imkansız. Test için geçici bir veritabanı açtı, sonunda silecek." |
| 2 | (otomatik) | "Adım 1/2: Gerçek Craftgate sandbox testleri"; 10 test ağaç halinde, her biri UC numarasıyla ✔ | "Bu katman üretimdeki Craftgate istemcisiyle gerçek sandbox'a konuşuyor: 3DS başlatma, banka sayfasını HTTP ile geçme, tam ve kısmi iade, çift iade reddi, kart reddi, callback imzası. Sağlayıcının gerçekten böyle davrandığının kanıtı bu." |
| 3 | (otomatik) | Özet: "10 geçti, 0 kaldı", süre; altında bu koşunun ödemeleri: Ödeme Numarası ve externalId (`it-it-...`) | "10 test geçti. Aşağıdaki numaralar bu koşunun Craftgate'teki ödemeleri; birazdan panelde bulacağız." |
| 4 | Enter | "Enter tuşuna basın, devam edelim..." | (Panel gösterimi için burada durulabilir, bkz. bölüm 3.) |
| 5 | (otomatik) | "Adım 2/2: Senaryo bazlı entegrasyon testleri (WireMock + PostgreSQL)"; 4 sınıf, 22 test, UC etiketli | "Burada backend ve PostgreSQL gerçek; yalnızca Craftgate yerine HTTP düzeyinde sahte sunucu var. Gerçek sandbox'ta üretemeyeceğimiz durumları deniyoruz: Craftgate 500 verirse, bağlantı kopar, iade yanıtı kaybolursa ne olur." |
| 6 | (otomatik) | "22 geçti, 0 kaldı", süre | "22 senaryo geçti. Her biri HTTP, durum makinesi, defter ve zamanlayıcıyı birlikte doğruluyor." |
| 7 | (otomatik) | "HTML test raporu": dosya yolu; tarayıcıda rapor açılır | "Bu da tarayıcıda test raporu. Sonuçlar tek yerde, sınıf ve test bazında." |
| 8 | Enter yok; betik biter | Rapor bölümünde `docs/deliverables/INTEGRATION_TESTS.md` yolu, en sonda "Sonuç: Tüm adımlar geçti. Toplam süre ..." | "Her testin hangi kullanım senaryosunu ve hangi alt sistemin rolünü doğruladığı bu belgede tablo olarak var." |

Seçenekler: `--only sandbox` (yalnızca gerçek), `--only scenarios` (yalnızca WireMock, anahtar ve internet gerekmez; başlık yine "Adım 2/2" der), `--no-pause`, `--no-open`, `--help`. Çıkış kodu: 0 hepsi geçti, 1 test başarısız veya ön kontrol hatası, 2 hatalı seçenek, 130 Ctrl+C.

## 3. Craftgate sandbox panelinde ödemeleri bulma

- Panel adresi (Craftgate geliştirici dokümanı): **https://sandbox-panel.craftgate.io**. Canlı panel `panel.craftgate.io` adresindedir; ona girmeyin. API anahtarları sayfası: `https://sandbox-panel.craftgate.io/manage/api-credentials`. Giriş sizin kendi hesabınızladır; şifreyi betik veya Claude girmez.
- Giriş sonrası ödemeler/işlemler listesine gidin (menü adı panel sürümüne göre "Ödemeler" ya da "Payments" olabilir; önceden bir kez bakıp not alın).
- Tanıma yolu: her sandbox testinin conversationId değeri `it-<uuid>`, ödemenin externalId değeri `it-it-<uuid>` biçimindedir. Betik Adım 1 sonunda her ödeme için **Ödeme Numarası** (ör. 3315365) ve externalId (`it-it-<uuid>`) yazar; listede Ödeme Numarası ile arayın, en güvenlisi budur. Kart reddi testleri ödeme oluşturmadığından listede genelde 9 satır olur. Tarih/saat filtresi (bugün) ile de aynı ödemeler çıkar.
- Beklenen görünüm: bazı ödemeler "iade edilmiş" (tam iade testleri) ya da "kısmen iade" (kısmi iade testleri), bazıları 3DS aşamasında yarım kalmış (kart reddi, yanlış SMS testleri). Tutarlar 120, 150, 200, 250 TL civarıdır.
- Not: conversationId'nin panelde hangi sütunda göründüğünü önceden doğrulayın; doğrulanmadıysa ödeme numarasıyla arayın. Sandbox her koşuda yaklaşık 10 kayıt bırakır, gerçek para yoktur.

## 4. WireMock katmanı neyi kanıtlar

Adım 2'de Craftgate yerine WireMock vardır, ama araya Mockito sahtesi girmez: gerçek `CraftgateGateway`, gerçek SDK ve gerçek HTTP kullanılır. Böylece şunlar doğrulanır:

- Craftgate'e giden **istek gövdesi**: `3ds-init` gövdesinde 1200,00 TRY, conversationId, callbackUrl; iade çağrısında paymentId, conversationId. SDK imza başlığı.
- Çağrı **sayısı ve sırası**: iade göndermeden önce Craftgate'e iade durumu sorulur; kopan iade isteği tam 1 kez gider (çifte iade yok).
- Kontrol edemeyeceğimiz hatalar: 5xx, kopan bağlantı, kaybolan yanıt. Beklenen sonuç: kart suçlanmaz (502), para sessizce kaybolmaz ya da iki kez gitmez, belirsiz durum zamanlayıcıyla düzelir.
- Güvenlik: sahte callback (yanlış/eksik imza) durumu değiştirmez ve Craftgate'e hiç sorulmaz.

## 5. Testlerin bulduğu 3 hata (INTEGRATION_TESTS.md bölüm 4)

1. **Ödeme isteği iki kez gidiyordu.** JDK `HttpURLConnection`, bağlantısı kopan POST'u kendiliğinden bir kez daha gönderiyordu; iade Craftgate'e 2 kez ulaşıyordu. Test önce kırmızı (`expected 1, was 2`), düzeltme `JdkPostRetry.disable()`.
2. **Craftgate 5xx'i kart reddi gibi görünüyordu.** Kullanıcı "farklı kart deneyin" (402) görüyordu. Artık 402 yalnızca tanınan kart reddinde, diğerleri 502.
3. **`hash` alanı olmayan callback istisna fırlatıyordu** (SDK 1.0.82'de NullPointerException). Artık `false` döner, yanıt yanlış imzayla aynıdır.

Ek (dördüncü, not): zaten Craftgate'te iade edilmiş ödemede `ALREADY_REFUNDED_AT_GATEWAY` notu yazılmıyordu.

## 6. Olası sorunlar ve çözümleri

| Sorun | Belirti | Çözüm |
|---|---|---|
| İnternet yok | Adım 1 başarısız (bağlantı hatası); sandbox testleri atlanmaz, kırmızı olur | `--only scenarios` ile devam edin: anahtar ve ağ gerekmez. Sunumda "gerçek katman kayıtlı koşusu" olarak INTEGRATION_TESTS.md bölüm 2'yi gösterin |
| PostgreSQL kapalı | "PostgreSQL'e ulaşılamıyor (localhost:5432)" mesajı, betik durur (çıkış 1) | `brew services start postgresql@16`, sonra tekrar |
| Anahtar yok | "CRAFTGATE_API_KEY / CRAFTGATE_SECRET_KEY tanımlı değil" | Anahtarları ortama verin (kabuk profili) ya da `--only scenarios` |
| Anahtar `sandbox-demo` | "sahte kip" hatası | Gerçek sandbox anahtarı gerekir |
| Anahtar yanlış/iptal edilmiş | Adım 1'de testler ✘, altında "Ödeme sistemine şu anda ulaşılamıyor" satırları | Paneldeki API anahtarları sayfasından anahtarı yenileyin ya da `--only scenarios` |
| Maven ilk kez indiriyor | Derleme uzun sürer | Isınma koşusu yapılmalıydı; ağ gerekir |
| Rapor açılmadı | Rapor satırında uyarı | Yolu elle açın: `open backend/target/reports/surefire.html` |
| Betik yarıda kesildi | Ctrl+C | Geçici veritabanı otomatik silinir; kalan olursa `psql -l \| grep bitadilat_demo` ile bakıp `dropdb` yapın |

## 7. Olası hoca soruları

- **Neden hem mock hem gerçek sandbox?** Gerçek sandbox sağlayıcının gerçek davranışını kanıtlar ama onu hataya zorlayamayız (5xx, kopma, kaybolan yanıt). WireMock bunları üretir ve istek gövdelerini doğrular; ama yanıt şekilleri SDK'dan türetildiği için birebir uyumu yalnızca gerçek sandbox kanıtlar. İkisi birbirini tamamlar.
- **Gerçek para harcanıyor mu?** Hayır. Adres sandbox olmak zorunda (üretim kodu `sandbox-` dışını reddeder, betik de kontrol eder); test kartları sahte.
- **CI'da nasıl koşuyor?** Normal `./mvnw test`: gerçek sandbox grubu dışlanır (anahtarsız ve ağsız yeşil), 22 WireMock testi dahildir, toplam 405 test. Gerçek sandbox ve ağaç çıktısı yalnızca `-Pcraftgate-it` ve `-Pit-demo` profillerinde açılır; CI çıktısı değişmez.
- **Docker gerekli mi?** Hayır; yerel PostgreSQL ve geçici veritabanı yeterli (`TEST_DB_URL`). Docker açıksa Testcontainers kullanılabilir.
- **Test verisi sandbox'ta birikmiyor mu?** Her koşu yaklaşık 10 kayıt bırakır; gerçek para yok, sorun değil. Kayıtlar `it-` önekiyle tanınır.
- **Testler neyi bulmadı/neyi kapsamıyor?** Bölüm 5 "Bilinen sınırlar" (INTEGRATION_TESTS.md): 150 sn gerçek zaman aşımı ve portal arkasındaki hata kartları denenmedi.

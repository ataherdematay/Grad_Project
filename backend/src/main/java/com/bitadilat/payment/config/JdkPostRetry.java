package com.bitadilat.payment.config;

/**
 * Craftgate SDK'sı (1.0.82) {@code java.net.HttpURLConnection} kullanır. JDK, yanıtı okunamadan kopan bir POST'u
 * varsayılan olarak bir kez kendiliğinden yeniden gönderir ({@code sun.net.http.retryPost=true}). Para hareketi yapan
 * POST'larda (3DS başlatma/tamamlama, iade) bu, isteğin Craftgate'e iki kez gitmesi demektir; belirsiz sonucu zaten
 * uygulama (Craftgate'e sorarak) yönetir. Bu yüzden otomatik yeniden deneme kapatılır.
 *
 * <p>JDK bu ayarı {@code sun.net.www.http.HttpClient} sınıfı ilk yüklendiğinde bir kez okur; bu nedenle ilk HTTP
 * bağlantısından önce çağrılmalıdır: {@code BitadilatApplication.main} ilk satırda, ayrıca {@link CraftgateConfig}
 * sınıf yüklenirken (main'siz açılan bağlamlar, ör. testler) çağırır. Ayar JVM genelidir ve yalnızca POST'un
 * otomatik tekrarını kapatır.
 */
public final class JdkPostRetry {

    public static final String PROPERTY = "sun.net.http.retryPost";

    private JdkPostRetry() {
    }

    public static void disable() {
        System.setProperty(PROPERTY, "false");
    }
}

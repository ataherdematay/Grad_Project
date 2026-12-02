package com.bitadilat.payment.gateway.sandbox;

import java.io.IOException;
import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Craftgate sandbox'ının sahte 3D Secure banka sayfalarını tarayıcı olmadan HTTP ile sürer: init yanıtındaki
 * otomatik gönderilen formu yollar, SMS sayfasındaki 6 haneli kodu okuyup girer ve son adımda banka sayfasının
 * callback adresine göndereceği alanları ({@code status}, {@code paymentId}, {@code hash} ...) yakalar.
 * Callback adresine hiçbir istek gitmez; alanlar yakalanıp çağırana verilir.
 */
final class SandboxBank {

    /** Bankanın SMS adımında ne yapılacağı. */
    enum Sms {
        /** Sayfada yazan kodu gir. */
        CORRECT,
        /** Yanlış kod gir. */
        WRONG,
        /** İptal düğmesine bas. */
        CANCEL
    }

    private static final Pattern FORM = Pattern.compile("<form\\b[^>]*\\baction\\s*=\\s*\"([^\"]*)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern INPUT = Pattern.compile("<input\\b[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern SMS_CODE = Pattern.compile("\\((\\d{6})\\)");

    private final HttpClient http = HttpClient.newBuilder()
            .cookieHandler(new CookieManager())
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(20))
            .build();

    /** @return banka sayfasından callback adresine gönderilecek alanlar */
    Map<String, String> run(String initHtml, String callbackUrl, Sms sms) throws IOException, InterruptedException {
        String html = initHtml;
        for (int step = 0; step < 10; step++) {
            Matcher form = FORM.matcher(html);
            if (!form.find()) {
                throw new IllegalStateException("Banka sayfasında form yok (adım " + step + ")");
            }
            String action = unescape(form.group(1));
            Map<String, String> fields = fields(html);
            if (action.startsWith(callbackUrl)) {
                return fields;
            }
            if (fields.containsKey("smsCode")) {
                Matcher code = SMS_CODE.matcher(html);
                if (!code.find()) {
                    throw new IllegalStateException("SMS sayfasında kod bulunamadı");
                }
                switch (sms) {
                    case CORRECT -> fields.put("smsCode", code.group(1));
                    case WRONG -> fields.put("smsCode", "000000");
                    case CANCEL -> fields.put("isCancel", "1");
                }
            }
            HttpResponse<String> response = post(action, fields);
            while (response.statusCode() / 100 == 3) {
                String location = response.headers().firstValue("location").orElseThrow();
                URI next = URI.create(action).resolve(location);
                if (next.toString().startsWith(callbackUrl)) {
                    return query(next);
                }
                response = http.send(HttpRequest.newBuilder(next).timeout(Duration.ofSeconds(30)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                action = next.toString();
            }
            html = response.body();
        }
        throw new IllegalStateException("Banka akışı 10 adımda callback adresine ulaşmadı");
    }

    private HttpResponse<String> post(String action, Map<String, String> fields) throws IOException, InterruptedException {
        StringBuilder body = new StringBuilder();
        fields.forEach((k, v) -> {
            if (body.length() > 0) {
                body.append('&');
            }
            body.append(URLEncoder.encode(k, StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(v, StandardCharsets.UTF_8));
        });
        return http.send(HttpRequest.newBuilder(URI.create(action))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Map<String, String> fields(String html) {
        Map<String, String> fields = new LinkedHashMap<>();
        Matcher input = INPUT.matcher(html);
        while (input.find()) {
            String tag = input.group();
            String name = attr(tag, "name");
            if (name != null) {
                String value = attr(tag, "value");
                fields.put(name, value == null ? "" : unescape(value));
            }
        }
        return fields;
    }

    private static String attr(String tag, String name) {
        Matcher m = Pattern.compile("\\s" + name + "\\s*=\\s*\"([^\"]*)\"", Pattern.CASE_INSENSITIVE).matcher(tag);
        return m.find() ? m.group(1) : null;
    }

    private static Map<String, String> query(URI uri) {
        Map<String, String> params = new LinkedHashMap<>();
        String raw = uri.getRawQuery();
        if (raw != null) {
            for (String pair : raw.split("&")) {
                String[] kv = pair.split("=", 2);
                params.put(java.net.URLDecoder.decode(kv[0], StandardCharsets.UTF_8),
                        kv.length > 1 ? java.net.URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
            }
        }
        return params;
    }

    private static String unescape(String s) {
        return s.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">");
    }
}

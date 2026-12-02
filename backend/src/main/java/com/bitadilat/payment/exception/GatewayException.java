package com.bitadilat.payment.exception;

import lombok.Getter;

/**
 * Craftgate çağrısı başarısız oldu. Mesaj kullanıcıya gösterilebilir, teknik ayrıntı loglanır.
 *
 * <p>{@code connectionProblem}: Craftgate'e ulaşılamadı, işlemin sonucu bilinmiyor. {@code cardDeclined}: Craftgate
 * yanıt verdi ve hata gerçek bir kart/banka reddi (bakiye, limit, hatalı kart, banka onaylamadı...). Kart ödemesi
 * başlatılırken yalnızca kart reddi 402 {@code PAYMENT_DECLINED}; diğer her hata (bağlantı, Craftgate sistem hatası,
 * tanınmayan hata grubu) 502 {@code GATEWAY_ERROR} olur.
 */
@Getter
public class GatewayException extends RuntimeException {

    private final boolean connectionProblem;
    private final boolean cardDeclined;

    public GatewayException(String message, boolean connectionProblem) {
        this(message, connectionProblem, false);
    }

    public GatewayException(String message, boolean connectionProblem, boolean cardDeclined) {
        super(message);
        this.connectionProblem = connectionProblem;
        this.cardDeclined = cardDeclined && !connectionProblem;
    }
}

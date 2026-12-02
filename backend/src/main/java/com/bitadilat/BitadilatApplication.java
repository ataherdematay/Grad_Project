package com.bitadilat;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class BitadilatApplication {

    public static void main(String[] args) {
        // İlk HTTP bağlantısından önce: JDK kopan POST'u (Craftgate iadesi dahil) kendiliğinden yeniden göndermesin.
        com.bitadilat.payment.config.JdkPostRetry.disable();
        SpringApplication.run(BitadilatApplication.class, args);
    }
}

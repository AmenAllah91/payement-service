// PaymentProperties.java
package com.example.payment_microservice.config;

import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@RequiredArgsConstructor
@ConfigurationProperties(prefix = "payment")
public class PaymentProperties {
  private final Stripe stripe = new Stripe();
  private final Flouci flouci = new Flouci();
  private final ClicToPay clictopay = new ClicToPay();

  @Data public static class Stripe {
    private String secretKey;
    private String webhookSecret;
    private String successUrl;
    private String cancelUrl;
  }
  @Data public static class Flouci {
    private String baseUrl = "https://developers.flouci.com/api/v2";
  }
  /** ClicToPay (SMT): the product's configuration says test or live ("testMode"); the addresses are set here. */
  @Data public static class ClicToPay {
    private String liveBaseUrl = "https://ipay.clictopay.com/payment/rest";
    private String testBaseUrl = "https://test.clictopay.com/payment/rest";
    /** Language of the ClicToPay payment page (fr, en, ar). */
    private String language = "fr";
  }
}

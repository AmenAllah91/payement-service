package com.example.payment_microservice.service.gateways;

import com.example.payment_microservice.domain.PaymentTransaction;
import com.example.payment_microservice.dto.*;
import com.example.payment_microservice.feign.YosalesFeign;
import com.example.payment_microservice.repositories.PaymentTransactionRepository;
import com.example.payment_microservice.service.PaymentGatewayHandler;
import com.example.payment_microservice.service.TokenService;
import com.example.payment_microservice.config.PaymentProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;

@Service
@Slf4j
@RequiredArgsConstructor
public class FlouciHandler implements PaymentGatewayHandler {

    /** Gateway type of the transactions this handler created; it never touches another one. */
    public static final String GATEWAY = "FLOUCI";

    /** Neither paid nor refused: a person must look at it at Flouci (same state as a held ClicToPay payment). */
    public static final String ON_HOLD = ClicToPayHandler.ON_HOLD;

    private final PaymentProperties paymentProperties;
    private final PaymentTransactionRepository paymentTransactionRepository;
    private final YosalesFeign yosalesFeign;
    private final TokenService tokenService;
    private final ObjectMapper objectMapper;
    private final WebClient.Builder webClientBuilder;

    @Override
    public PaymentResponseDto initiatePayment(PaymentRequestDto request) throws Exception {
        try {
            validateRequest(request);

            String appPublic = request.getClientId() != null ? request.getClientId() : request.getApiKey();
            String appSecret = request.getClientSecret() != null ? request.getClientSecret() : request.getApiKey();

            if (appPublic == null || appSecret == null) {
                throw new IllegalArgumentException("Flouci public token (clientId) and private token (clientSecret) are required");
            }

            long millimes = amountInMillimes(request);
            FlouciPaymentRequest body = paymentBody(request, millimes);

            WebClient webClient = webClientBuilder
                    .baseUrl(paymentProperties.getFlouci().getBaseUrl())
                    .build();

            FlouciResponse res = webClient.post()
                    .uri("/generate_payment")
                    .header("Authorization", "Bearer " + appPublic + ":" + appSecret)
                    .bodyValue(body)
                    .retrieve()
                    .onStatus(HttpStatusCode::isError, r -> r.bodyToMono(String.class)
                            .flatMap(err -> Mono.error(new RuntimeException("Flouci API error: " + err))))
                    .bodyToMono(FlouciResponse.class)
                    .block();

            if (res == null || res.getResult() == null || !res.getResult().isSuccess()) {
                throw new RuntimeException("Flouci API returned an unsuccessful status");
            }

            log.info("Flouci payment initiated: payment_id={}", res.getResult().getPaymentId());

            PaymentTransaction tx = PaymentTransaction.builder()
                    .paymentId(request.getPaymentId()) // YoSales payment ID
                    .transactionId(res.getResult().getPaymentId()) // Flouci payment_id
                    .gatewayType(GATEWAY)
                    .status("PENDING")
                    .amount(BigDecimal.valueOf(millimes, 3))
                    .amountMillimes(millimes)
                    .currency(request.getCurrency() != null ? request.getCurrency() : "TND")
                    .description(request.getDescription())
                    .invoiceId(request.getInvoiceId())
                    .returnUrl(request.getReturnUrl())
                    .customerId(request.getUserId())
                    .build();

            paymentTransactionRepository.save(tx);

            return new PaymentResponseDto(
                    res.getResult().getPaymentId(),
                    res.getResult().getLink(),
                    "PENDING",
                    "Redirect to Flouci Checkout"
            );

        } catch (Exception e) {
            log.error("Error initiating Flouci payment", e);
            throw new Exception("Error initiating Flouci payment: " + e.getMessage(), e);
        }
    }

    /**
     * The body of a Flouci payment page. 2026-12-17: no client_id. At Flouci, client_id creates a "binding" (a saved
     * card), an advanced payment Flouci enables only on request: the production app answered
     * advanced_payments_not_enabled to every payment, and no payment page opened. The saved card of Flouci is not used.
     */
    static FlouciPaymentRequest paymentBody(PaymentRequestDto request, long millimes) {
        FlouciPaymentRequest body = new FlouciPaymentRequest();
        body.setAmount(millimes);
        body.setSuccessLink(request.getSuccesUrl());
        body.setFailLink(request.getFailUrl());
        body.setAcceptCard(true);
        body.setWebhook(request.getWebhookUrl());
        body.setDeveloperTrackingId(request.getPaymentId().toString());
        body.setImageUrl(request.getBrandLogo());
        return body;
    }

    private void validateRequest(PaymentRequestDto request) {
        if (request.getPaymentId() == null) {
            throw new IllegalArgumentException("paymentId is required");
        }
        if (request.getInvoiceId() == null) {
            throw new IllegalArgumentException("invoiceId is required");
        }
        boolean hasMillimes = request.getAmountMillimes() != null && request.getAmountMillimes() > 0;
        if (!hasMillimes && (request.getAmount() == null || request.getAmount() <= 0)) {
            throw new IllegalArgumentException("Valid amount is required");
        }
        if (request.getUserId() == null || request.getUserId().isEmpty()) {
            throw new IllegalArgumentException("userId is required");
        }
    }

    /**
     * A Flouci webhook: only its payment id is used, the payment is read again at Flouci. Audit P5 (2026-10-26):
     * handled while Flouci waits for the answer; a failure is thrown (answered 500) so that it can be sent again.
     */
    @Override
    public void handleWebhook(String payload) throws Exception {
        log.info("Flouci webhook received: payload={}", payload);
        String flouciPaymentId = null;

        if (payload != null && payload.trim().startsWith("{")) {
            JsonNode rootNode = objectMapper.readTree(payload);
            if (rootNode.has("details") && rootNode.get("details").has("order_number")) {
                flouciPaymentId = rootNode.get("details").get("order_number").asText();
            }
        } else if (payload != null) {
            flouciPaymentId = payload.trim();
        }

        if (flouciPaymentId == null || flouciPaymentId.isEmpty()) {
            log.error("Flouci webhook payload missing details.order_number / payment ID");
            return;
        }

        Optional<PaymentTransaction> txOpt = paymentTransactionRepository.findByTransactionId(flouciPaymentId);
        if (txOpt.isEmpty()) {
            log.error("Transaction not found for Flouci payment_id: {}", flouciPaymentId);
            return;
        }

        PaymentTransaction tx = txOpt.get();
        verifyAndCompletePayment(tx);
        if (GATEWAY.equals(tx.getGatewayType()) && "VERIFIED".equals(tx.getStatus())) {
            // Paid at Flouci but YoSales did not get the confirmation: sent again with the event (and by YoSales).
            throw new IllegalStateException("Flouci payment " + flouciPaymentId + " is paid but not confirmed to YoSales yet");
        }
    }

    /**
     * The return link of the coach: the payment is read at Flouci. Audit 2026-10-26: answers false when it could not be
     * read (Flouci or YoSales did not answer), so that the coach is not told it failed when it may be paid.
     */
    public boolean handleWebhookSync(String paymentId) {
        try {
            log.info("Flouci synchronous webhook verification for paymentId={}", paymentId);
            Optional<PaymentTransaction> txOpt = paymentTransactionRepository.findByTransactionId(paymentId);
            if (txOpt.isPresent()) {
                verifyAndCompletePayment(txOpt.get());
                // Audit 2026-12-01: ON_HOLD is not a known result either (the return page waits, never "failed").
                return !ON_HOLD.equals(txOpt.get().getStatus());
            }
            log.error("Transaction not found for Flouci payment_id: {}", paymentId);
            return true;
        } catch (Exception e) {
            log.error("Error in Flouci synchronous webhook verification", e);
            return false;
        }
    }

    private boolean verifyAndCompletePayment(PaymentTransaction tx) throws Exception {
        if (!GATEWAY.equals(tx.getGatewayType())) {
            // A Flouci webhook or return link naming another gateway's transaction: ignored, never confirmed.
            log.warn("Flouci verification refused for transaction {} of gateway {}", tx.getTransactionId(), tx.getGatewayType());
            return false;
        }
        Map<String, Object> credentials = getBillingCredentials(tx.getInvoiceId());

        String appPublic = (String) credentials.get("appToken");
        if (appPublic == null) appPublic = (String) credentials.get("clientId");
        if (appPublic == null) appPublic = (String) credentials.get("publicKey");

        String appSecret = (String) credentials.get("appSecret");
        if (appSecret == null) appSecret = (String) credentials.get("clientSecret");
        if (appSecret == null) appSecret = (String) credentials.get("secretKey");
        if (appSecret == null) appSecret = (String) credentials.get("apiKey");

        if (appPublic == null || appSecret == null) {
            log.error("Flouci credentials missing for invoiceId: {}", tx.getInvoiceId());
            throw new IllegalStateException("Flouci credentials missing");
        }

        WebClient webClient = webClientBuilder
                .baseUrl(paymentProperties.getFlouci().getBaseUrl())
                .build();

        FlouciVerificationResponse res = webClient.get()
                .uri("/verify_payment/" + tx.getTransactionId())
                .header("Authorization", "Bearer " + appPublic + ":" + appSecret)
                .retrieve()
                .onStatus(HttpStatusCode::isError, r -> r.bodyToMono(String.class)
                        .flatMap(err -> Mono.error(new IllegalStateException("Flouci API error: " + err))))
                .bodyToMono(FlouciVerificationResponse.class)
                .block();

        if (res == null || !res.isSuccess() || res.getResult() == null) {
            log.error("Failed to verify payment with Flouci for transaction: {}", tx.getTransactionId());
            throw new IllegalStateException("Invalid response from Flouci");
        }

        String status = res.getResult().getStatus();
        log.info("Flouci verification status for payment_id {}: {}", tx.getTransactionId(), status);

        if ("SUCCESS".equalsIgnoreCase(status)) {
            tx.setGatewayResponse(objectMapper.writeValueAsString(res));
            if (ON_HOLD.equals(tx.getStatus())) {
                tx.setFailureReason(null); // was waiting for a person (status Flouci did not explain): now paid
            }
            // Paid at Flouci. The transaction is COMPLETED only once YoSales accepted the confirmation; until then it
            // stays VERIFIED and the confirmation is sent again on the next webhook or status check (SUB-10).
            if (!"COMPLETED".equals(tx.getStatus())) {
                tx.setStatus("VERIFIED");
            }
            paymentTransactionRepository.save(tx);
            return confirmToYoSales(tx, "SUCCESS", res.getResult().getAmount());
        } else if ("FAILURE".equalsIgnoreCase(status) || "EXPIRED".equalsIgnoreCase(status)) {
            tx.setStatus("FAILED");
            tx.setFailureReason("Flouci transaction status: " + status);
            tx.setGatewayResponse(objectMapper.writeValueAsString(res));
            paymentTransactionRepository.save(tx);
            log.info("Flouci payment failed: {} status={}", tx.getTransactionId(), status);
            // Audit 2026-11-27: why (refused, or page left open too long), kept in the history of the invoice.
            confirmToYoSales(tx, "FAILED", res.getResult().getAmount(),
                    "EXPIRED".equalsIgnoreCase(status) ? "Expired at Flouci (payment page left without paying)" : "Refused at Flouci");
            return false;
        } else if (PREAUTH_SUCCESS.equalsIgnoreCase(status) || SYSTEM_FAILURE.equalsIgnoreCase(status)) {
            putOnHold(tx, status.toUpperCase(), res);
            return false;
        } else {
            log.info("Flouci payment is still pending: {}", tx.getTransactionId());
            return false;
        }
    }

    static final String PREAUTH_SUCCESS = "PREAUTH_SUCCESS";
    static final String SYSTEM_FAILURE = "SYSTEM_FAILURE";

    /**
     * Audit 2026-12-01: two statuses the Flouci documentation lists without explaining them. PREAUTH_SUCCESS: money held
     * (a pre-authorisation, which this service never asks for) but not taken. SYSTEM_FAILURE: an error at Flouci; the
     * money may or may not have been taken. Neither is a payment nor a refusal, so nothing is sent to YoSales: the
     * transaction is ON_HOLD, every reconciliation reads it again (applied as soon as Flouci answers SUCCESS, FAILURE or
     * EXPIRED), YoSales shows it to a person and closes it after 7 days, and the coach's return page waits instead of
     * offering to pay again. A payment already confirmed or refused by YoSales is never changed.
     */
    private void putOnHold(PaymentTransaction tx, String status, FlouciVerificationResponse res) throws Exception {
        if ("COMPLETED".equals(tx.getStatus()) || "REJECTED".equals(tx.getStatus())) {
            log.error("Flouci answers {} for payment {} already {}: a person must check it in the Flouci dashboard",
                    status, tx.getTransactionId(), tx.getStatus());
            return;
        }
        tx.setStatus(ON_HOLD);
        tx.setFailureReason("Flouci status " + status + ": " + (PREAUTH_SUCCESS.equals(status)
                ? "money held (pre-authorisation), not taken"
                : "error at Flouci, the money may have been taken") + ". A person must check it in the Flouci dashboard.");
        tx.setGatewayResponse(objectMapper.writeValueAsString(res));
        paymentTransactionRepository.save(tx);
        log.error("Flouci payment {} (invoice {}) is {}: neither paid nor refused, a person must check it in the Flouci "
                + "dashboard", tx.getTransactionId(), tx.getInvoiceId(), status);
    }

    /**
     * Audit 2026-12-01: the notification of Flouci (see WebhookController). Answers the state of the transaction once the
     * payment was read again at Flouci (COMPLETED, VERIFIED, FAILED, REJECTED, ON_HOLD or PENDING), or null when it is
     * not a Flouci transaction of this service. COMPLETED and REJECTED are final and never asked again.
     */
    public String handleNotification(String flouciPaymentId) throws Exception {
        boolean known = paymentTransactionRepository.findByTransactionId(flouciPaymentId)
                .filter(tx -> GATEWAY.equals(tx.getGatewayType()))
                .isPresent();
        return known ? reconcile(flouciPaymentId) : null;
    }

    @Override
    public Boolean verifyCredentials(Map<String, Object> credentials) {
        String appPublic = (String) credentials.get("appPublic")   ;
        if (appPublic == null) appPublic = (String) credentials.get("appToken");
        if (appPublic == null) appPublic = (String) credentials.get("clientId");

        String appSecret = (String) credentials.get("appSecret");
        if (appSecret == null) appSecret = (String) credentials.get("clientSecret");
        if (appSecret == null) appSecret = (String) credentials.get("secretKey");
        if (appSecret == null) appSecret = (String) credentials.get("appSecret");

        if (appPublic == null || appSecret == null) {
            log.warn("Flouci credentials missing appPublic or appSecret");
            return false;
        }

        try {
            WebClient webClient = webClientBuilder
                    .baseUrl(paymentProperties.getFlouci().getBaseUrl())
                    .build();

            FlouciPaymentRequest body = new FlouciPaymentRequest();
            body.setAmount(100L); // 100 millimes (0.1 TND)
            body.setSuccessLink("https://example.com/success");
            body.setFailLink("https://example.com/fail");
            body.setWebhook("https://example.com/webhook");
            body.setDeveloperTrackingId("verify_credentials_test");

            FlouciResponse res = webClient.post()
                    .uri("/generate_payment")
                    .header("Authorization", "Bearer " + appPublic + ":" + appSecret)
                    .bodyValue(body)
                    .retrieve()
                    .onStatus(HttpStatusCode::isError, r -> r.bodyToMono(String.class)
                            .flatMap(err -> Mono.error(new RuntimeException("Flouci API error: " + err))))
                    .bodyToMono(FlouciResponse.class)
                    .block();

            log.info("Flouci credentials verified successfully: {}", res);
            return res != null && res.getResult() != null && res.getResult().isSuccess();

        } catch (WebClientResponseException.Unauthorized e) {
            log.error("Flouci credentials invalid - unauthorized", e);
            return false;
        } catch (Exception e) {
            log.error("Flouci credential verification failed", e);
            return false;
        }
    }

    @Override
    public Boolean getPaymentStatusByInvoiceId(String transactionId) throws Exception {
        PaymentTransaction paymentTransaction = paymentTransactionRepository
                .findByTransactionId(transactionId)
                .orElseThrow(() -> new IllegalArgumentException("Payment transaction not found for invoiceId: " + transactionId));

        if ("COMPLETED".equals(paymentTransaction.getStatus())) {
            return true;
        }
        if ("REJECTED".equals(paymentTransaction.getStatus())) {
            // YoSales refused this payment (amount / invoice mismatch): needs a human, not another automatic try.
            return false;
        }

        return verifyAndCompletePayment(paymentTransaction);
    }


    /**
     * SUB-52: checks the transaction at Flouci and applies the result as a webhook would (confirmation to YoSales,
     * sent again if it was lost). COMPLETED and REJECTED are final and never queried again. Safe to repeat.
     */
    @Override
    public String reconcile(String transactionId) throws Exception {
        PaymentTransaction tx = paymentTransactionRepository.findByTransactionId(transactionId)
                .orElseThrow(() -> new IllegalArgumentException("Payment transaction not found: " + transactionId));
        if (!"COMPLETED".equals(tx.getStatus()) && !"REJECTED".equals(tx.getStatus())) {
            verifyAndCompletePayment(tx);
        }
        return tx.getStatus();
    }

    private Map<String, Object> getBillingCredentials(Long invoiceId) {
        return yosalesFeign.getBillingInfoByInvoiceIdAndGateway(
                "Bearer " + tokenService.getServiceAccountToken(),
                invoiceId,
                "FLOUCI"
        );
    }

    /** Exact amount in millimes: the value sent by YoSales, or the legacy whole-dinar amount x 1000. */
    static long amountInMillimes(PaymentRequestDto request) {
        if (request.getAmountMillimes() != null && request.getAmountMillimes() > 0) {
            return request.getAmountMillimes();
        }
        return request.getAmount() * 1000;
    }

    boolean confirmToYoSales(PaymentTransaction tx, String status, Long verifiedMillimes) {
        return confirmToYoSales(tx, status, verifiedMillimes, null);
    }

    /**
     * Sends the verified result to YoSales (SUB-10). YoSales checks the amount against the invoice and ignores a
     * confirmation it already applied, so this can be called again safely. {@code failureCode}: why it failed (kept in
     * the history of the invoice); null otherwise.
     */
    boolean confirmToYoSales(PaymentTransaction tx, String status, Long verifiedMillimes, String failureCode) {
        PaymentConfirmationRequest body = new PaymentConfirmationRequest(tx.getInvoiceId(), tx.getPaymentId(),
                tx.getTransactionId(), status, verifiedMillimes, tx.getCurrency());
        body.setFailureCode(failureCode);
        try {
            Map<String, String> answer = yosalesFeign.confirmPayment("Bearer " + tokenService.getServiceAccountToken(), body);
            log.info("YoSales answer for Flouci payment {} ({}): {}", tx.getTransactionId(), status, answer);
            if ("SUCCESS".equals(status)) {
                tx.setStatus("COMPLETED");
                tx.setCompletedAt(java.time.LocalDateTime.now());
                paymentTransactionRepository.save(tx);
                return true;
            }
            return false;
        } catch (feign.FeignException.Conflict refused) {
            // Money may have been received but YoSales did not apply it: this needs a human (refund or fix).
            log.error("YoSales refused the confirmation of Flouci payment {}: {}", tx.getTransactionId(), refused.contentUTF8());
            if ("SUCCESS".equals(status)) {
                tx.setStatus("REJECTED");
                tx.setFailureReason("YoSales refused the confirmation: " + refused.contentUTF8());
                paymentTransactionRepository.save(tx);
            }
            return false;
        } catch (Exception e) {
            log.error("Could not send the confirmation of Flouci payment {} to YoSales, it will be sent again",
                    tx.getTransactionId(), e);
            return false;
        }
    }
}

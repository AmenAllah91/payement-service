package com.example.payment_microservice.service.gateways;

import com.example.payment_microservice.config.PaymentProperties;
import com.example.payment_microservice.domain.PaymentTransaction;
import com.example.payment_microservice.dto.PaymentConfirmationRequest;
import com.example.payment_microservice.dto.PaymentRequestDto;
import com.example.payment_microservice.dto.PaymentResponseDto;
import com.example.payment_microservice.feign.YosalesFeign;
import com.example.payment_microservice.repositories.PaymentTransactionRepository;
import com.example.payment_microservice.service.PaymentGatewayHandler;
import com.example.payment_microservice.service.TokenService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/**
 * ClicToPay (SMT, Tunisia) used directly, on the same principle as Flouci: the coach pays on the ClicToPay page
 * (link), in TND; the payment is read again at ClicToPay on the return link, on the notification and by the
 * reconciliation (SUB-52), then confirmed to YoSales by the single confirmation path (SUB-10).
 * <p>
 * API (REST, form posts): {@code register.do} creates the order and answers {@code orderId} + {@code formUrl};
 * {@code getOrderStatusExtended.do} answers {@code orderStatus} (2 = paid) and the amount in millimes. Credentials of
 * the merchant API user ({@code userName}, {@code password}) and {@code testMode} come from the YoSales configuration
 * of the product, never from a request of the coach.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class ClicToPayHandler implements PaymentGatewayHandler {

    /** Gateway type of the transactions this handler created; it never touches another one. */
    public static final String GATEWAY = "CLICTOPAY";
    /** ISO 4217 numeric code of the Tunisian dinar, the only currency ClicToPay charges here. */
    static final String TND_NUMERIC = "788";
    /** An order id that cannot exist: used to test the credentials without creating an order. */
    static final String PROBE_ORDER_ID = "00000000-0000-0000-0000-000000000000";

    private final PaymentProperties paymentProperties;
    private final PaymentTransactionRepository paymentTransactionRepository;
    private final YosalesFeign yosalesFeign;
    private final TokenService tokenService;
    private final ObjectMapper objectMapper;
    private final WebClient.Builder webClientBuilder;

    /** What ClicToPay says of an order, reduced to what YoSales needs. */
    enum OrderState { PAID, PENDING, FAILED }

    @Override
    public PaymentResponseDto initiatePayment(PaymentRequestDto request) throws Exception {
        try {
            validateRequest(request);
            String userName = request.getClientId();
            String password = request.getClientSecret();
            if (isBlank(userName) || isBlank(password)) {
                throw new IllegalArgumentException("ClicToPay userName (clientId) and password (clientSecret) are required");
            }
            String currency = request.getCurrency() == null ? "TND" : request.getCurrency().trim().toUpperCase();
            if (!"TND".equals(currency)) {
                throw new IllegalArgumentException("ClicToPay charges in TND only, not " + currency);
            }
            long millimes = FlouciHandler.amountInMillimes(request);

            MultiValueMap<String, String> form = credentials(userName, password);
            form.add("orderNumber", orderNumber(request.getPaymentId(), System.currentTimeMillis()));
            form.add("amount", String.valueOf(millimes));
            form.add("currency", TND_NUMERIC);
            form.add("returnUrl", request.getSuccesUrl());
            form.add("failUrl", request.getFailUrl() != null ? request.getFailUrl() : request.getSuccesUrl());
            form.add("description", request.getDescription() != null ? request.getDescription() : "Invoice #" + request.getInvoiceId());
            form.add("language", language());

            JsonNode res = call(Boolean.TRUE.equals(request.getTestMode()), "register.do", form);
            String orderId = text(res, "orderId");
            String formUrl = text(res, "formUrl");
            if (errorCode(res) != 0 || isBlank(orderId) || isBlank(formUrl)) {
                throw new IllegalStateException("ClicToPay refused the order: " + errorOf(res));
            }
            log.info("ClicToPay order created: orderId={}, paymentId={}", orderId, request.getPaymentId());

            PaymentTransaction tx = PaymentTransaction.builder()
                    .paymentId(request.getPaymentId())
                    .transactionId(orderId)
                    .gatewayType(GATEWAY)
                    .status("PENDING")
                    .amount(BigDecimal.valueOf(millimes, 3))
                    .amountMillimes(millimes)
                    .currency("TND")
                    .description(request.getDescription())
                    .invoiceId(request.getInvoiceId())
                    .returnUrl(request.getReturnUrl())
                    .customerId(request.getUserId())
                    .build();
            paymentTransactionRepository.save(tx);

            return new PaymentResponseDto(orderId, formUrl, "PENDING", "Redirect to ClicToPay");
        } catch (Exception e) {
            log.error("Error initiating ClicToPay payment: {}", e.getMessage());
            throw new Exception("Error initiating ClicToPay payment: " + e.getMessage(), e);
        }
    }

    /**
     * A notification (or any post naming an order): only the order id is used, the order is read again at ClicToPay.
     * Accepts the raw id, a form or query string with {@code mdOrder} / {@code orderId}, or a JSON body with them.
     */
    @Override
    public void handleWebhook(String payload) throws Exception {
        String orderId = orderIdOf(payload);
        if (orderId == null) {
            log.error("ClicToPay notification without order id");
            return;
        }
        Optional<PaymentTransaction> txOpt = paymentTransactionRepository.findByTransactionId(orderId);
        if (txOpt.isEmpty()) {
            log.error("Transaction not found for ClicToPay orderId: {}", orderId);
            return;
        }
        PaymentTransaction tx = txOpt.get();
        verifyAndCompletePayment(tx);
        if (GATEWAY.equals(tx.getGatewayType()) && "VERIFIED".equals(tx.getStatus())) {
            // Paid at ClicToPay but YoSales did not get the confirmation: answered 500 so that it is sent again.
            throw new IllegalStateException("ClicToPay order " + orderId + " is paid but not confirmed to YoSales yet");
        }
    }

    /**
     * The return link of the coach: the order is read at ClicToPay. Answers false when it could not be read (ClicToPay
     * or YoSales did not answer), so that the coach is not told it failed when it may be paid.
     */
    public boolean handleReturn(String orderId) {
        try {
            Optional<PaymentTransaction> txOpt = paymentTransactionRepository.findByTransactionId(orderId);
            if (txOpt.isPresent()) {
                verifyAndCompletePayment(txOpt.get());
            } else {
                log.error("Transaction not found for ClicToPay orderId: {}", orderId);
            }
            return true;
        } catch (Exception e) {
            log.error("Error while reading the ClicToPay order {} on the return link: {}", orderId, e.getMessage());
            return false;
        }
    }

    boolean verifyAndCompletePayment(PaymentTransaction tx) throws Exception {
        if (!GATEWAY.equals(tx.getGatewayType())) {
            log.warn("ClicToPay verification refused for transaction {} of gateway {}", tx.getTransactionId(), tx.getGatewayType());
            return false;
        }
        Map<String, Object> credentials = getBillingCredentials(tx.getInvoiceId());
        String userName = string(credentials, "userName");
        String password = string(credentials, "password");
        if (isBlank(userName) || isBlank(password)) {
            log.error("ClicToPay credentials missing for invoiceId: {}", tx.getInvoiceId());
            throw new IllegalStateException("ClicToPay credentials missing");
        }

        MultiValueMap<String, String> form = credentials(userName, password);
        form.add("orderId", tx.getTransactionId());
        form.add("language", language());
        JsonNode res = call(isTestMode(credentials.get("testMode")), "getOrderStatusExtended.do", form);
        if (errorCode(res) != 0) {
            throw new IllegalStateException("ClicToPay could not read order " + tx.getTransactionId() + ": " + errorOf(res));
        }

        Integer orderStatus = orderStatus(res);
        OrderState state = stateOf(orderStatus);
        Long amount = longOrNull(res, "amount");
        log.info("ClicToPay order {}: orderStatus={} -> {}", tx.getTransactionId(), orderStatus, state);

        if (state == OrderState.PAID) {
            String currency = text(res, "currency");
            if (currency != null && !TND_NUMERIC.equals(currency)) {
                // Never confirmed in another currency: YoSales would read millimes that are not millimes.
                throw new IllegalStateException("ClicToPay order " + tx.getTransactionId() + " is in currency " + currency);
            }
            tx.setGatewayResponse(objectMapper.writeValueAsString(res));
            if (!"COMPLETED".equals(tx.getStatus())) {
                tx.setStatus("VERIFIED");
            }
            paymentTransactionRepository.save(tx);
            return confirmToYoSales(tx, "SUCCESS", amount);
        }
        if (state == OrderState.FAILED) {
            if ("COMPLETED".equals(tx.getStatus()) || "REJECTED".equals(tx.getStatus())) {
                // Reversed or refunded after it was confirmed: a human handles it (YoSales refunds are manual).
                log.warn("ClicToPay order {} is now in status {} after it was {}", tx.getTransactionId(), orderStatus, tx.getStatus());
                return false;
            }
            tx.setStatus("FAILED");
            tx.setFailureReason("ClicToPay orderStatus " + orderStatus + " " + nullToEmpty(text(res, "actionCodeDescription")));
            tx.setGatewayResponse(objectMapper.writeValueAsString(res));
            paymentTransactionRepository.save(tx);
            confirmToYoSales(tx, "FAILED", amount);
            return false;
        }
        if (orderStatus != null && orderStatus == 1) {
            // Held but not captured: the merchant account is in two-phase mode, which this integration does not use.
            log.warn("ClicToPay order {} is only pre-authorised (two-phase payments must be off on the merchant account)",
                    tx.getTransactionId());
        }
        return false;
    }

    @Override
    public Boolean verifyCredentials(Map<String, Object> credentials) {
        String userName = string(credentials, "userName");
        String password = string(credentials, "password");
        if (isBlank(userName) || isBlank(password)) {
            log.warn("ClicToPay credentials missing userName or password");
            return false;
        }
        try {
            MultiValueMap<String, String> form = credentials(userName, password);
            form.add("orderId", PROBE_ORDER_ID);
            form.add("language", language());
            JsonNode res = call(isTestMode(credentials.get("testMode")), "getOrderStatusExtended.do", form);
            int code = errorCode(res);
            // 0 or 6 ("unknown order"): the user was accepted. 5: access denied (wrong user or password).
            boolean valid = code == 0 || code == 6;
            if (!valid) {
                log.warn("ClicToPay credentials refused: {}", errorOf(res));
            }
            return valid;
        } catch (Exception e) {
            log.error("ClicToPay credential verification failed: {}", e.getMessage());
            return false;
        }
    }

    @Override
    public Boolean getPaymentStatusByInvoiceId(String transactionId) throws Exception {
        PaymentTransaction tx = paymentTransactionRepository.findByTransactionId(transactionId)
                .orElseThrow(() -> new IllegalArgumentException("Payment transaction not found: " + transactionId));
        if ("COMPLETED".equals(tx.getStatus())) {
            return true;
        }
        if ("REJECTED".equals(tx.getStatus())) {
            return false;
        }
        return verifyAndCompletePayment(tx);
    }

    /** SUB-52: the order read again at ClicToPay and applied; COMPLETED and REJECTED are final. Safe to repeat. */
    @Override
    public String reconcile(String transactionId) throws Exception {
        PaymentTransaction tx = paymentTransactionRepository.findByTransactionId(transactionId)
                .orElseThrow(() -> new IllegalArgumentException("Payment transaction not found: " + transactionId));
        if (!"COMPLETED".equals(tx.getStatus()) && !"REJECTED".equals(tx.getStatus())) {
            verifyAndCompletePayment(tx);
        }
        return tx.getStatus();
    }

    /**
     * ClicToPay {@code orderStatus}: 2 paid; 0 created, 1 pre-authorised, 5 3-D Secure in progress = not paid yet;
     * 3 reversed, 4 refunded, 6 declined = failed. Unknown = pending (read again later).
     */
    static OrderState stateOf(Integer orderStatus) {
        if (orderStatus == null) {
            return OrderState.PENDING;
        }
        return switch (orderStatus) {
            case 2 -> OrderState.PAID;
            case 3, 4, 6 -> OrderState.FAILED;
            default -> OrderState.PENDING;
        };
    }

    /**
     * Order number unique at ClicToPay (32 characters at most): the YoSales payment id plus the time in base 36, so
     * that two environments sharing a merchant account (ids starting at 1 in each base) never collide.
     */
    static String orderNumber(Long paymentId, long nowMillis) {
        return paymentId + "-" + Long.toString(nowMillis, 36);
    }

    /** The order id of a notification or return payload (raw id, {@code mdOrder=} / {@code orderId=}, or JSON). */
    String orderIdOf(String payload) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        String text = payload.trim();
        try {
            if (text.startsWith("{")) {
                JsonNode node = objectMapper.readTree(text);
                String id = text(node, "mdOrder");
                return id != null ? id : text(node, "orderId");
            }
        } catch (Exception e) {
            return null;
        }
        if (text.contains("=")) {
            String id = queryValue(text, "mdOrder");
            return id != null ? id : queryValue(text, "orderId");
        }
        return text;
    }

    /** Value of a parameter in a query or form string ({@code a=1&b=2}); also after a {@code ?} glued in a value. */
    public static String queryValue(String query, String key) {
        if (query == null) {
            return null;
        }
        for (String part : query.split("[&?]")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).trim().equals(key)) {
                String value = java.net.URLDecoder.decode(part.substring(eq + 1), java.nio.charset.StandardCharsets.UTF_8).trim();
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }

    /** One form post to the ClicToPay REST API; the answer is JSON (read as text: its content type varies). */
    protected JsonNode call(boolean testMode, String method, MultiValueMap<String, String> form) throws Exception {
        String base = testMode ? paymentProperties.getClictopay().getTestBaseUrl() : paymentProperties.getClictopay().getLiveBaseUrl();
        String body = webClientBuilder.baseUrl(base).build()
                .post()
                .uri("/" + method)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_PLAIN, MediaType.ALL)
                .body(BodyInserters.fromFormData(form))
                .retrieve()
                .onStatus(HttpStatusCode::isError, r -> r.bodyToMono(String.class).defaultIfEmpty("")
                        .flatMap(err -> Mono.error(new IllegalStateException("ClicToPay HTTP error on " + method + ": " + err))))
                .bodyToMono(String.class)
                .block(Duration.ofSeconds(30));
        if (body == null || body.isBlank()) {
            throw new IllegalStateException("Empty answer from ClicToPay on " + method);
        }
        return objectMapper.readTree(body);
    }

    private static MultiValueMap<String, String> credentials(String userName, String password) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("userName", userName);
        form.add("password", password);
        return form;
    }

    private String language() {
        String language = paymentProperties.getClictopay().getLanguage();
        return isBlank(language) ? "fr" : language;
    }

    private Map<String, Object> getBillingCredentials(Long invoiceId) {
        return yosalesFeign.getBillingInfoByInvoiceIdAndGateway(
                "Bearer " + tokenService.getServiceAccountToken(), invoiceId, GATEWAY);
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
        if (isBlank(request.getSuccesUrl())) {
            throw new IllegalArgumentException("successUrl is required (the ClicToPay return link of the product)");
        }
    }

    /** {@code errorCode} of an answer: absent or empty = 0 (success). */
    static int errorCode(JsonNode res) {
        String code = res == null ? null : text(res, "errorCode");
        if (code == null) {
            code = res == null ? null : text(res, "ErrorCode");
        }
        if (isBlank(code)) {
            return 0;
        }
        try {
            return Integer.parseInt(code.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static Integer orderStatus(JsonNode res) {
        Long status = longOrNull(res, "orderStatus");
        if (status == null) {
            status = longOrNull(res, "OrderStatus");
        }
        return status == null ? null : status.intValue();
    }

    private static String errorOf(JsonNode res) {
        if (res == null) {
            return "no answer";
        }
        String message = text(res, "errorMessage");
        if (message == null) {
            message = text(res, "ErrorMessage");
        }
        return "errorCode=" + errorCode(res) + (message == null ? "" : " " + message);
    }

    static String text(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) {
            return null;
        }
        String value = node.get(field).asText();
        return value == null || value.isBlank() ? null : value.trim();
    }

    static Long longOrNull(JsonNode node, String field) {
        String value = text(node, field);
        if (value == null) {
            return null;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static boolean isTestMode(Object value) {
        return value instanceof Boolean b ? b : value != null && "true".equalsIgnoreCase(value.toString().trim());
    }

    private static String string(Map<String, Object> map, String key) {
        Object value = map == null ? null : map.get(key);
        return value == null ? null : value.toString();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /**
     * Sends the verified result to YoSales (SUB-10). YoSales checks the amount against the invoice and ignores a
     * confirmation it already applied, so this can be called again safely.
     */
    boolean confirmToYoSales(PaymentTransaction tx, String status, Long verifiedMillimes) {
        PaymentConfirmationRequest body = new PaymentConfirmationRequest(tx.getInvoiceId(), tx.getPaymentId(),
                tx.getTransactionId(), status, verifiedMillimes, tx.getCurrency());
        try {
            Map<String, String> answer = yosalesFeign.confirmPayment("Bearer " + tokenService.getServiceAccountToken(), body);
            log.info("YoSales answer for ClicToPay order {} ({}): {}", tx.getTransactionId(), status, answer);
            if ("SUCCESS".equals(status)) {
                tx.setStatus("COMPLETED");
                tx.setCompletedAt(java.time.LocalDateTime.now());
                paymentTransactionRepository.save(tx);
                return true;
            }
            return false;
        } catch (feign.FeignException.Conflict refused) {
            log.error("YoSales refused the confirmation of ClicToPay order {}: {}", tx.getTransactionId(), refused.contentUTF8());
            if ("SUCCESS".equals(status)) {
                tx.setStatus("REJECTED");
                tx.setFailureReason("YoSales refused the confirmation: " + refused.contentUTF8());
                paymentTransactionRepository.save(tx);
            }
            return false;
        } catch (Exception e) {
            log.error("Could not send the confirmation of ClicToPay order {} to YoSales, it will be sent again",
                    tx.getTransactionId(), e);
            return false;
        }
    }
}

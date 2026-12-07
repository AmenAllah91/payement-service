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

    /** ClicToPay {@code orderStatus} of an order only pre-authorised (amount held, not deposited). */
    static final int PRE_AUTHORISED = 1;
    /** ClicToPay {@code orderStatus} of an order whose 3-D Secure check is still in progress. */
    static final int THREE_DS_IN_PROGRESS = 5;
    /** ClicToPay {@code orderStatus} of a reversed order (cancelled after the authorisation). */
    static final int REVERSED = 3;
    /** ClicToPay {@code orderStatus} of a refunded order. */
    static final int REFUNDED_AT_CLICTOPAY = 4;

    /**
     * Audit 2026-11-27: transaction pre-authorised at ClicToPay whose deposit was refused: the coach's money is held,
     * the invoice is not paid. Read again (and deposited) by every reconciliation; YoSales shows it to a person.
     */
    public static final String ON_HOLD = "ON_HOLD";
    /** Audit 2026-11-27: refunded or reversed at ClicToPay after it was received, and reported to YoSales. Final. */
    public static final String REFUNDED = "REFUNDED";

    /** What ClicToPay says of an order, reduced to what YoSales needs. */
    enum OrderState { PAID, PENDING, FAILED }

    /** What ClicToPay said of an order ({@code orderStatus}, null when unknown) and whether it was confirmed paid. */
    record Verification(OrderState state, Integer orderStatus, boolean confirmed) {
        /** Still in progress at ClicToPay (3-D Secure, or money held): not a failure, the result comes later. */
        boolean inProgress() {
            return state == OrderState.PENDING && orderStatus != null
                    && (orderStatus == PRE_AUTHORISED || orderStatus == THREE_DS_IN_PROGRESS);
        }

        /** Refunded or reversed at ClicToPay. */
        boolean refunded() {
            return orderStatus != null && (orderStatus == REVERSED || orderStatus == REFUNDED_AT_CLICTOPAY);
        }
    }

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
            String params = orderParams(request);
            if (params != null) {
                form.add("jsonParams", params);
            }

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
        Verification verification = verify(tx);
        if (GATEWAY.equals(tx.getGatewayType()) && "VERIFIED".equals(tx.getStatus())) {
            // Paid at ClicToPay but YoSales did not get the confirmation: answered 500 so that it is sent again.
            throw new IllegalStateException("ClicToPay order " + orderId + " is paid but not confirmed to YoSales yet");
        }
        if (verification.state() == OrderState.FAILED && verification.refunded()
                && ("COMPLETED".equals(tx.getStatus()) || "REJECTED".equals(tx.getStatus()))) {
            // Refunded at ClicToPay but YoSales was not told: answered 500 so that the notification is sent again.
            throw new IllegalStateException("ClicToPay order " + orderId + " was refunded but YoSales was not told yet");
        }
    }

    /**
     * The return link of the coach: the order is read at ClicToPay. Answers false when the result is not known yet: the
     * order could not be read (ClicToPay or YoSales did not answer), or the payment is still in progress at ClicToPay
     * (3-D Secure, or money held). The coach is then not told it failed when it may be paid (and would pay again).
     */
    public boolean handleReturn(String orderId) {
        try {
            Optional<PaymentTransaction> txOpt = paymentTransactionRepository.findByTransactionId(orderId);
            if (txOpt.isPresent()) {
                return !verify(txOpt.get()).inProgress();
            }
            log.error("Transaction not found for ClicToPay orderId: {}", orderId);
            return true;
        } catch (Exception e) {
            log.error("Error while reading the ClicToPay order {} on the return link: {}", orderId, e.getMessage());
            return false;
        }
    }

    boolean verifyAndCompletePayment(PaymentTransaction tx) throws Exception {
        return verify(tx).confirmed();
    }

    /** The order read again at ClicToPay and applied: confirmed to YoSales when paid, failed, refunded, or still pending. */
    Verification verify(PaymentTransaction tx) throws Exception {
        if (!GATEWAY.equals(tx.getGatewayType())) {
            log.warn("ClicToPay verification refused for transaction {} of gateway {}", tx.getTransactionId(), tx.getGatewayType());
            return new Verification(OrderState.PENDING, null, false);
        }
        Map<String, Object> credentials = getBillingCredentials(tx.getInvoiceId());
        String userName = string(credentials, "userName");
        String password = string(credentials, "password");
        if (isBlank(userName) || isBlank(password)) {
            log.error("ClicToPay credentials missing for invoiceId: {}", tx.getInvoiceId());
            throw new IllegalStateException("ClicToPay credentials missing");
        }
        boolean testMode = isTestMode(credentials.get("testMode"));

        JsonNode res = readOrder(testMode, userName, password, tx.getTransactionId());
        Integer orderStatus = orderStatus(res);
        if (orderStatus != null && orderStatus == PRE_AUTHORISED) {
            res = depositHeld(tx, testMode, userName, password, res);
            orderStatus = orderStatus(res);
        }
        OrderState state = stateOf(orderStatus);
        Long amount = paidAmount(res);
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
                tx.setFailureReason(null); // a held amount deposited since (ON_HOLD) is no longer a problem
            }
            paymentTransactionRepository.save(tx);
            return new Verification(state, orderStatus, confirmToYoSales(tx, "SUCCESS", amount));
        }
        Verification result = new Verification(state, orderStatus, false);
        if (state == OrderState.FAILED) {
            if (REFUNDED.equals(tx.getStatus())) {
                return result; // already reported to YoSales
            }
            if ("COMPLETED".equals(tx.getStatus()) || "REJECTED".equals(tx.getStatus())) {
                if (result.refunded()) {
                    // Audit 2026-11-27: refunded or reversed after it was received. YoSales records it; an administrator
                    // decides what happens to the subscription (refunds are never automatic in YoSales).
                    tx.setGatewayResponse(objectMapper.writeValueAsString(res));
                    reportRefund(tx, orderStatus, amount);
                } else {
                    log.warn("ClicToPay order {} is now in status {} after it was {}", tx.getTransactionId(), orderStatus, tx.getStatus());
                }
                return result;
            }
            String reason = failureText(orderStatus, res);
            tx.setStatus("FAILED");
            tx.setFailureReason(reason);
            tx.setGatewayResponse(objectMapper.writeValueAsString(res));
            paymentTransactionRepository.save(tx);
            // Audit 2026-11-27: why, so that the history of the invoice answers the coach ("insufficient funds"...).
            confirmToYoSales(tx, "FAILED", amount, reason);
        }
        return result;
    }

    /**
     * Audit 2026-11-27: extra fields of the order ({@code jsonParams}), kept by ClicToPay with it: the coach's email (the
     * bank can send its receipt there) and the YoSales invoice, so that the order is found from either side. Null when
     * there is nothing to add.
     */
    String orderParams(PaymentRequestDto request) {
        Map<String, String> params = new java.util.LinkedHashMap<>();
        if (!isBlank(request.getEmail())) {
            params.put("email", request.getEmail().trim());
        }
        if (request.getInvoiceId() != null) {
            params.put("invoiceId", String.valueOf(request.getInvoiceId()));
        }
        if (params.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(params);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Audit 2026-11-27: the amount really taken, in millimes: {@code paymentAmountInfo.depositedAmount} when ClicToPay
     * gives it, else the amount of the order. A partial deposit is then refused by YoSales (amount of the invoice) and
     * kept "to refund" for a person, instead of paying the invoice.
     */
    static Long paidAmount(JsonNode res) {
        JsonNode info = res == null ? null : res.get("paymentAmountInfo");
        Long deposited = info == null ? null : longOrNull(info, "depositedAmount");
        return deposited != null && deposited > 0 ? deposited : longOrNull(res, "amount");
    }

    /** {@code getOrderStatusExtended.do}: the order as ClicToPay knows it; an answer with an error code is thrown. */
    private JsonNode readOrder(boolean testMode, String userName, String password, String orderId) throws Exception {
        MultiValueMap<String, String> form = credentials(userName, password);
        form.add("orderId", orderId);
        form.add("language", language());
        JsonNode res = call(testMode, "getOrderStatusExtended.do", form);
        if (errorCode(res) != 0) {
            throw new IllegalStateException("ClicToPay could not read order " + orderId + ": " + errorOf(res));
        }
        return res;
    }

    /**
     * Audit 2026-11-27: an order only pre-authorised (orderStatus 1: the merchant account is in two-phase mode, which
     * this integration does not ask for) holds the coach's money without paying the invoice, and the coach was told it
     * failed. The amount held is deposited at once ({@code deposit.do}, the amount of the order), then the order is read
     * again. When ClicToPay refuses, the transaction is ON_HOLD: every reconciliation tries again, YoSales shows it to a
     * person, and the hold ends by itself at the bank if nobody deposits it.
     */
    private JsonNode depositHeld(PaymentTransaction tx, boolean testMode, String userName, String password, JsonNode held)
            throws Exception {
        Long amount = longOrNull(held, "amount");
        MultiValueMap<String, String> form = credentials(userName, password);
        form.add("orderId", tx.getTransactionId());
        form.add("amount", String.valueOf(amount != null ? amount : 0L)); // 0 = the whole amount held
        form.add("language", language());
        String refusal;
        try {
            JsonNode deposit = call(testMode, "deposit.do", form);
            if (errorCode(deposit) == 0) {
                log.warn("ClicToPay order {} was only pre-authorised: the amount held was deposited (turn two-phase "
                        + "payments off on the merchant account)", tx.getTransactionId());
                return readOrder(testMode, userName, password, tx.getTransactionId());
            }
            refusal = errorOf(deposit);
        } catch (Exception e) {
            refusal = e.getMessage();
        }
        log.error("ClicToPay order {} is pre-authorised but the deposit failed ({}): the coach's money is held, a person "
                + "must deposit or reverse it at ClicToPay", tx.getTransactionId(), refusal);
        tx.setStatus(ON_HOLD);
        tx.setFailureReason("Pre-authorised at ClicToPay, deposit failed: " + refusal);
        tx.setGatewayResponse(objectMapper.writeValueAsString(held));
        paymentTransactionRepository.save(tx);
        return held;
    }

    /**
     * Audit 2026-11-27: tells YoSales that a payment it received was refunded or reversed at ClicToPay. The transaction
     * becomes REFUNDED once YoSales has it; otherwise it is told again on the next notification.
     */
    private void reportRefund(PaymentTransaction tx, Integer orderStatus, Long amount) {
        String what = orderStatus != null && orderStatus == REVERSED ? "reversed" : "refunded";
        PaymentConfirmationRequest body = new PaymentConfirmationRequest(tx.getInvoiceId(), tx.getPaymentId(),
                tx.getTransactionId(), REFUNDED, amount, tx.getCurrency());
        body.setFailureCode(what.toUpperCase());
        try {
            Map<String, String> answer = yosalesFeign.confirmPayment("Bearer " + tokenService.getServiceAccountToken(), body);
            log.warn("ClicToPay order {} was {} at ClicToPay after it was {}: YoSales told ({})", tx.getTransactionId(), what,
                    tx.getStatus(), answer);
            tx.setFailureReason(what + " at ClicToPay (orderStatus " + orderStatus + ") after it was " + tx.getStatus());
            tx.setStatus(REFUNDED);
            paymentTransactionRepository.save(tx);
        } catch (Exception e) {
            log.error("Could not tell YoSales that ClicToPay order {} was {}, it will be sent again", tx.getTransactionId(), what, e);
        }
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
        if ("REJECTED".equals(tx.getStatus()) || REFUNDED.equals(tx.getStatus())) {
            return false;
        }
        return verifyAndCompletePayment(tx);
    }

    /**
     * SUB-52: the order read again at ClicToPay and applied; COMPLETED, REJECTED and REFUNDED are final. Safe to repeat.
     * ON_HOLD (audit 2026-11-27): money held at ClicToPay, deposited again at each call; YoSales shows it to a person.
     */
    @Override
    public String reconcile(String transactionId) throws Exception {
        PaymentTransaction tx = paymentTransactionRepository.findByTransactionId(transactionId)
                .orElseThrow(() -> new IllegalArgumentException("Payment transaction not found: " + transactionId));
        if (!isFinal(tx.getStatus())) {
            verifyAndCompletePayment(tx);
        }
        return tx.getStatus();
    }

    /** A transaction ClicToPay can no longer change for YoSales: confirmed, refused by YoSales, or refunded. */
    static boolean isFinal(String status) {
        return "COMPLETED".equals(status) || "REJECTED".equals(status) || REFUNDED.equals(status);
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
        Answer answer = webClientBuilder.baseUrl(base).build()
                .post()
                .uri("/" + method)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_PLAIN, MediaType.ALL)
                .body(BodyInserters.fromFormData(form))
                .exchangeToMono(r -> r.bodyToMono(String.class).defaultIfEmpty("").map(b -> new Answer(r.statusCode().value(), b)))
                .block(Duration.ofSeconds(30));
        return answerOf(answer == null ? 0 : answer.status(), answer == null ? null : answer.body(), method);
    }

    /** HTTP status and body of a ClicToPay answer. */
    record Answer(int status, String body) {
    }

    /**
     * Test 2026-11-27 on test.clictopay.com: ClicToPay answers its errors with HTTP 400 and the JSON of the error
     * ({@code {"errorCode":5,"errorMessage":...}}), not 200. An error answer that carries its {@code errorCode} is
     * therefore read like any answer (the callers decide: 5 refused, 6 unknown order...); an HTTP error without it
     * (proxy, 5xx page) is thrown, to be tried again.
     */
    JsonNode answerOf(int status, String body, String method) throws Exception {
        if (body == null || body.isBlank()) {
            throw new IllegalStateException("Empty answer from ClicToPay on " + method + " (HTTP " + status + ")");
        }
        JsonNode json;
        try {
            json = objectMapper.readTree(body);
        } catch (Exception notJson) {
            throw new IllegalStateException("ClicToPay HTTP " + status + " on " + method + ": " + body.substring(0, Math.min(300, body.length())));
        }
        boolean error = status >= 400 || status == 0;
        if (error && (json == null || (!json.has("errorCode") && !json.has("ErrorCode")))) {
            throw new IllegalStateException("ClicToPay HTTP " + status + " on " + method + ": " + body.substring(0, Math.min(300, body.length())));
        }
        if (error && errorCode(json) == 0) {
            // An HTTP error that says "no error": never read as a success (an order paid, credentials accepted).
            throw new IllegalStateException("ClicToPay HTTP " + status + " on " + method + " with errorCode 0");
        }
        return json;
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

    /**
     * Audit 2026-11-27: why ClicToPay did not take the payment, in words the support can repeat to the coach: what the
     * order became, the text of the bank ({@code actionCodeDescription}, in the page language) and its code.
     */
    static String failureText(Integer orderStatus, JsonNode res) {
        String what = orderStatus == null ? "Not paid"
                : switch (orderStatus) {
                    case 6 -> "Declined";
                    case REVERSED -> "Reversed";
                    case REFUNDED_AT_CLICTOPAY -> "Refunded";
                    default -> "Not paid";
                };
        String description = text(res, "actionCodeDescription");
        String actionCode = text(res, "actionCode");
        StringBuilder reason = new StringBuilder(what).append(" at ClicToPay");
        if (description != null) {
            reason.append(": ").append(description);
        }
        reason.append(" (orderStatus ").append(orderStatus);
        if (actionCode != null) {
            reason.append(", actionCode ").append(actionCode);
        }
        return reason.append(')').toString();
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

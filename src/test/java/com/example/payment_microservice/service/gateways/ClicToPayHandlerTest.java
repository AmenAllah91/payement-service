package com.example.payment_microservice.service.gateways;

import com.example.payment_microservice.config.PaymentProperties;
import com.example.payment_microservice.domain.PaymentTransaction;
import com.example.payment_microservice.dto.PaymentConfirmationRequest;
import com.example.payment_microservice.dto.PaymentRequestDto;
import com.example.payment_microservice.dto.PaymentResponseDto;
import com.example.payment_microservice.feign.YosalesFeign;
import com.example.payment_microservice.repositories.PaymentTransactionRepository;
import com.example.payment_microservice.service.TokenService;
import com.example.payment_microservice.web.WebhookControllerAccess;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.client.WebClient;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** ClicToPay used directly, same principle as Flouci: link, verification at ClicToPay, confirmation to YoSales. */
class ClicToPayHandlerTest {

    private final PaymentTransactionRepository repository = mock(PaymentTransactionRepository.class);
    private final YosalesFeign yosales = mock(YosalesFeign.class);
    private final TokenService tokens = mock(TokenService.class);
    private final ObjectMapper json = new ObjectMapper();

    /** Answers of ClicToPay by method, and the calls made (test mode, method, form). */
    private final Map<String, String> answers = new HashMap<>();
    /** Answers given once each, in order, before {@link #answers} (an order read twice: held, then deposited). */
    private final Map<String, java.util.Deque<String>> nextAnswers = new HashMap<>();
    private final List<Object[]> calls = new ArrayList<>();
    private ClicToPayHandler handler;

    @BeforeEach
    void setUp() {
        handler = new ClicToPayHandler(new PaymentProperties(), repository, yosales, tokens, json, mock(WebClient.Builder.class)) {
            @Override
            protected JsonNode call(boolean testMode, String method, MultiValueMap<String, String> form) throws Exception {
                calls.add(new Object[]{testMode, method, form});
                java.util.Deque<String> queued = nextAnswers.get(method);
                if (queued != null && !queued.isEmpty()) {
                    return json.readTree(queued.poll());
                }
                return json.readTree(answers.getOrDefault(method, "{}"));
            }
        };
        when(tokens.getServiceAccountToken()).thenReturn("service-token");
        when(yosales.getBillingInfoByInvoiceIdAndGateway(anyString(), anyLong(), eq("CLICTOPAY")))
                .thenReturn(Map.of("userName", "merchant-api", "password", "secret", "testMode", true));
    }

    private PaymentRequestDto request() {
        PaymentRequestDto r = new PaymentRequestDto();
        r.setPaymentId(44L);
        r.setInvoiceId(47L);
        r.setAmountMillimes(6667L);
        r.setCurrency("TND");
        r.setUserId("28");
        r.setClientId("merchant-api");
        r.setClientSecret("secret");
        r.setTestMode(true);
        r.setSuccesUrl("https://pay.example/api/webhooks/3/clictopay?invoiceId=47");
        r.setFailUrl("https://pay.example/api/webhooks/3/clictopay?invoiceId=47");
        r.setReturnUrl("https://app.example");
        r.setEmail("coach@example.test");
        return r;
    }

    private PaymentTransaction pending() {
        return PaymentTransaction.builder().id(1L).paymentId(44L).transactionId("order-uuid").invoiceId(47L)
                .gatewayType("CLICTOPAY").status("PENDING").currency("TND").amount(new BigDecimal("6.667"))
                .amountMillimes(6667L).customerId("28").build();
    }

    @Test
    @SuppressWarnings("unchecked")
    void anOrderIsCreatedInMillimesAndTndAndTheCoachGetsTheClicToPayPage() throws Exception {
        answers.put("register.do", "{\"orderId\":\"order-uuid\",\"formUrl\":\"https://test.clictopay.com/payment/merchants/x/payment_fr.html?mdOrder=order-uuid\"}");

        PaymentResponseDto res = handler.initiatePayment(request());

        assertThat(res.getPaymentId()).isEqualTo("order-uuid");
        assertThat(res.getRedirectUrl()).contains("mdOrder=order-uuid");
        Object[] call = calls.get(0);
        assertThat(call[0]).isEqualTo(true);
        assertThat(call[1]).isEqualTo("register.do");
        MultiValueMap<String, String> form = (MultiValueMap<String, String>) call[2];
        assertThat(form.getFirst("amount")).isEqualTo("6667");
        assertThat(form.getFirst("currency")).isEqualTo("788");
        assertThat(form.getFirst("orderNumber")).startsWith("44-");
        assertThat(form.getFirst("returnUrl")).endsWith("invoiceId=47");
        // Audit 2026-11-27: kept with the order at ClicToPay (receipt to the coach, search from the bank side).
        assertThat(json.readTree(form.getFirst("jsonParams")).get("email").asText()).isEqualTo("coach@example.test");
        assertThat(json.readTree(form.getFirst("jsonParams")).get("invoiceId").asText()).isEqualTo("47");

        ArgumentCaptor<PaymentTransaction> saved = ArgumentCaptor.forClass(PaymentTransaction.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().getGatewayType()).isEqualTo("CLICTOPAY");
        assertThat(saved.getValue().getTransactionId()).isEqualTo("order-uuid");
        assertThat(saved.getValue().getAmountMillimes()).isEqualTo(6667L);
    }

    @Test
    void aRefusedOrderIsAnErrorAndNothingIsSaved() {
        answers.put("register.do", "{\"errorCode\":\"5\",\"errorMessage\":\"Access denied\"}");

        assertThatThrownBy(() -> handler.initiatePayment(request())).hasMessageContaining("errorCode=5");
        verify(repository, never()).save(any());
    }

    @Test
    void anotherCurrencyThanTheDinarIsRefused() {
        PaymentRequestDto usd = request();
        usd.setCurrency("USD");
        assertThatThrownBy(() -> handler.initiatePayment(usd)).hasMessageContaining("TND only");
        assertThat(calls).isEmpty();
    }

    @Test
    void aPaidOrderIsConfirmedToYoSalesWithTheAmountReadAtClicToPay() throws Exception {
        PaymentTransaction tx = pending();
        when(repository.findByTransactionId("order-uuid")).thenReturn(Optional.of(tx));
        answers.put("getOrderStatusExtended.do", "{\"errorCode\":\"0\",\"orderStatus\":2,\"amount\":6667,\"currency\":\"788\"}");
        when(yosales.confirmPayment(anyString(), any())).thenReturn(Map.of("outcome", "CONFIRMED"));

        assertThat(handler.reconcile("order-uuid")).isEqualTo("COMPLETED");

        ArgumentCaptor<PaymentConfirmationRequest> body = ArgumentCaptor.forClass(PaymentConfirmationRequest.class);
        verify(yosales).confirmPayment(eq("Bearer service-token"), body.capture());
        assertThat(body.getValue().getStatus()).isEqualTo("SUCCESS");
        assertThat(body.getValue().getAmountMillimes()).isEqualTo(6667L);
        assertThat(body.getValue().getPaymentId()).isEqualTo(44L);
    }

    @Test
    void aDeclinedOrderIsFailed() throws Exception {
        PaymentTransaction tx = pending();
        when(repository.findByTransactionId("order-uuid")).thenReturn(Optional.of(tx));
        answers.put("getOrderStatusExtended.do", "{\"errorCode\":\"0\",\"orderStatus\":6,\"amount\":6667,\"actionCode\":116,"
                + "\"actionCodeDescription\":\"Fonds insuffisants\"}");

        assertThat(handler.reconcile("order-uuid")).isEqualTo("FAILED");
        ArgumentCaptor<PaymentConfirmationRequest> body = ArgumentCaptor.forClass(PaymentConfirmationRequest.class);
        verify(yosales).confirmPayment(anyString(), body.capture());
        assertThat(body.getValue().getStatus()).isEqualTo("FAILED");
        // Audit 2026-11-27: the reason reaches the history of the invoice, so that the support can answer the coach.
        assertThat(body.getValue().getFailureCode())
                .isEqualTo("Declined at ClicToPay: Fonds insuffisants (orderStatus 6, actionCode 116)");
        assertThat(tx.getFailureReason()).isEqualTo(body.getValue().getFailureCode());
        assertThat(ClicToPayHandler.failureText(6, json.createObjectNode())).isEqualTo("Declined at ClicToPay (orderStatus 6)");
    }

    @Test
    void anOrderNotPaidYetStaysPendingAndNothingIsSent() throws Exception {
        PaymentTransaction tx = pending();
        when(repository.findByTransactionId("order-uuid")).thenReturn(Optional.of(tx));
        answers.put("getOrderStatusExtended.do", "{\"errorCode\":\"0\",\"orderStatus\":0}");

        assertThat(handler.reconcile("order-uuid")).isEqualTo("PENDING");
        verify(yosales, never()).confirmPayment(anyString(), any());
    }

    @Test
    void anOrderOfAnotherGatewayIsNeverConfirmed() throws Exception {
        PaymentTransaction flouci = pending();
        flouci.setGatewayType("FLOUCI");
        when(repository.findByTransactionId("order-uuid")).thenReturn(Optional.of(flouci));

        handler.handleWebhook("mdOrder=order-uuid&operation=deposited&status=1");

        assertThat(calls).isEmpty();
        verify(yosales, never()).confirmPayment(anyString(), any());
    }

    @Test
    void aPaidOrderNotYetAcceptedByYoSalesAsksForTheNotificationAgain() {
        PaymentTransaction tx = pending();
        when(repository.findByTransactionId("order-uuid")).thenReturn(Optional.of(tx));
        answers.put("getOrderStatusExtended.do", "{\"errorCode\":\"0\",\"orderStatus\":2,\"amount\":6667,\"currency\":\"788\"}");
        when(yosales.confirmPayment(anyString(), any())).thenThrow(new RuntimeException("YoSales down"));

        assertThatThrownBy(() -> handler.handleWebhook("order-uuid")).isInstanceOf(IllegalStateException.class);
        assertThat(tx.getStatus()).isEqualTo("VERIFIED");
    }

    @Test
    void theCredentialsAreAcceptedWhenClicToPayOnlySaysTheOrderIsUnknown() {
        answers.put("getOrderStatusExtended.do", "{\"errorCode\":\"6\",\"errorMessage\":\"Unknown order\"}");
        assertThat(handler.verifyCredentials(Map.of("userName", "u", "password", "p", "testMode", "true"))).isTrue();
        assertThat(calls.get(0)[0]).isEqualTo(true);

        answers.put("getOrderStatusExtended.do", "{\"errorCode\":\"5\",\"errorMessage\":\"Access denied\"}");
        assertThat(handler.verifyCredentials(Map.of("userName", "u", "password", "bad"))).isFalse();
        assertThat(handler.verifyCredentials(Map.of("userName", "u"))).isFalse();
    }

    @Test
    void orderStatesAndOrderNumbers() {
        assertThat(ClicToPayHandler.stateOf(2)).isEqualTo(ClicToPayHandler.OrderState.PAID);
        assertThat(ClicToPayHandler.stateOf(0)).isEqualTo(ClicToPayHandler.OrderState.PENDING);
        assertThat(ClicToPayHandler.stateOf(1)).isEqualTo(ClicToPayHandler.OrderState.PENDING);
        assertThat(ClicToPayHandler.stateOf(5)).isEqualTo(ClicToPayHandler.OrderState.PENDING);
        assertThat(ClicToPayHandler.stateOf(3)).isEqualTo(ClicToPayHandler.OrderState.FAILED);
        assertThat(ClicToPayHandler.stateOf(4)).isEqualTo(ClicToPayHandler.OrderState.FAILED);
        assertThat(ClicToPayHandler.stateOf(6)).isEqualTo(ClicToPayHandler.OrderState.FAILED);
        assertThat(ClicToPayHandler.stateOf(null)).isEqualTo(ClicToPayHandler.OrderState.PENDING);
        String number = ClicToPayHandler.orderNumber(123456789L, System.currentTimeMillis());
        assertThat(number).startsWith("123456789-").hasSizeLessThanOrEqualTo(32);
    }

    /** Audit 2026-11-27: the amount really deposited is the one confirmed (a partial deposit never pays the invoice). */
    @Test
    void theAmountConfirmedIsTheOneReallyDeposited() throws Exception {
        PaymentTransaction tx = pending();
        when(repository.findByTransactionId("order-uuid")).thenReturn(Optional.of(tx));
        answers.put("getOrderStatusExtended.do", "{\"errorCode\":\"0\",\"orderStatus\":2,\"amount\":6667,\"currency\":\"788\","
                + "\"paymentAmountInfo\":{\"paymentState\":\"DEPOSITED\",\"approvedAmount\":6667,\"depositedAmount\":5000}}");
        when(yosales.confirmPayment(anyString(), any())).thenReturn(Map.of("outcome", "REJECTED"));

        handler.reconcile("order-uuid");

        ArgumentCaptor<PaymentConfirmationRequest> body = ArgumentCaptor.forClass(PaymentConfirmationRequest.class);
        verify(yosales).confirmPayment(anyString(), body.capture());
        assertThat(body.getValue().getAmountMillimes()).isEqualTo(5000L);
        assertThat(ClicToPayHandler.paidAmount(json.readTree("{\"amount\":6667}"))).isEqualTo(6667L);
    }

    /**
     * Test of 2026-11-27 on test.clictopay.com: errors come with HTTP 400 and their JSON. They are read (the credentials
     * check relies on code 6 "unknown order"); an HTTP error without a ClicToPay error code is thrown.
     */
    @Test
    void anErrorAnswerOfClicToPayIsReadNotThrown() throws Exception {
        String real = "{\"errorCode\":5,\"errorMessage\":\"Required request parameter [userName] is missing\",\"success\":false,"
                + "\"error\":{\"code\":\"5\",\"description\":\"Required request parameter [userName] is missing\"}}";
        assertThat(ClicToPayHandler.errorCode(handler.answerOf(400, real, "getOrderStatusExtended.do"))).isEqualTo(5);
        assertThat(ClicToPayHandler.errorCode(handler.answerOf(400, "{\"errorCode\":6,\"errorMessage\":\"Order not found\"}",
                "getOrderStatusExtended.do"))).isEqualTo(6);
        assertThat(handler.answerOf(200, "{\"errorCode\":\"0\",\"orderStatus\":2}", "getOrderStatusExtended.do").get("orderStatus").asInt())
                .isEqualTo(2);

        assertThatThrownBy(() -> handler.answerOf(502, "<html>Bad gateway</html>", "register.do")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> handler.answerOf(500, "{\"message\":\"boom\"}", "register.do")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> handler.answerOf(400, "{\"errorCode\":0}", "getOrderStatusExtended.do")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> handler.answerOf(200, "", "register.do")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void validCredentialsAnsweredWithAnHttpErrorAreStillAccepted() {
        // What the credentials check sees once the 400 body is read: code 6 (unknown order) = user accepted.
        answers.put("getOrderStatusExtended.do", "{\"errorCode\":6,\"errorMessage\":\"Order not found\",\"success\":false}");
        assertThat(handler.verifyCredentials(Map.of("userName", "u", "password", "p", "testMode", true))).isTrue();
    }

    private List<String> methodsCalled() {
        return calls.stream().map(c -> (String) c[1]).toList();
    }

    @Test
    @SuppressWarnings("unchecked")
    void anOrderOnlyPreAuthorisedIsDepositedThenConfirmed() throws Exception {
        PaymentTransaction tx = pending();
        when(repository.findByTransactionId("order-uuid")).thenReturn(Optional.of(tx));
        nextAnswers.put("getOrderStatusExtended.do", new java.util.ArrayDeque<>(List.of(
                "{\"errorCode\":\"0\",\"orderStatus\":1,\"amount\":6667,\"currency\":\"788\"}",
                "{\"errorCode\":\"0\",\"orderStatus\":2,\"amount\":6667,\"currency\":\"788\"}")));
        answers.put("deposit.do", "{\"errorCode\":\"0\",\"errorMessage\":\"Success\"}");
        when(yosales.confirmPayment(anyString(), any())).thenReturn(Map.of("outcome", "CONFIRMED"));

        assertThat(handler.reconcile("order-uuid")).isEqualTo("COMPLETED");

        assertThat(methodsCalled()).containsExactly("getOrderStatusExtended.do", "deposit.do", "getOrderStatusExtended.do");
        MultiValueMap<String, String> deposit = (MultiValueMap<String, String>) calls.get(1)[2];
        assertThat(deposit.getFirst("orderId")).isEqualTo("order-uuid");
        assertThat(deposit.getFirst("amount")).isEqualTo("6667");
        ArgumentCaptor<PaymentConfirmationRequest> body = ArgumentCaptor.forClass(PaymentConfirmationRequest.class);
        verify(yosales).confirmPayment(anyString(), body.capture());
        assertThat(body.getValue().getStatus()).isEqualTo("SUCCESS");
        assertThat(body.getValue().getAmountMillimes()).isEqualTo(6667L);
    }

    @Test
    void anAmountHeldThatClicToPayRefusesToDepositIsOnHoldAndTheCoachIsNotToldItFailed() {
        PaymentTransaction tx = pending();
        when(repository.findByTransactionId("order-uuid")).thenReturn(Optional.of(tx));
        answers.put("getOrderStatusExtended.do", "{\"errorCode\":\"0\",\"orderStatus\":1,\"amount\":6667}");
        answers.put("deposit.do", "{\"errorCode\":\"7\",\"errorMessage\":\"System error\"}");

        assertThat(handler.handleReturn("order-uuid")).isFalse(); // not known yet: the return page waits

        assertThat(tx.getStatus()).isEqualTo(ClicToPayHandler.ON_HOLD);
        assertThat(tx.getFailureReason()).contains("deposit failed").contains("errorCode=7");
        verify(yosales, never()).confirmPayment(anyString(), any());
        assertThat(WebhookControllerAccess.returnPath(tx, false)).startsWith("/payment/success?invoiceId=47");
        assertThat(ClicToPayHandler.isFinal(ClicToPayHandler.ON_HOLD)).isFalse(); // read (and deposited) again later
    }

    @Test
    void aPaymentStillInThreeDSecureIsNotAFailureOnTheReturnLink() {
        PaymentTransaction tx = pending();
        when(repository.findByTransactionId("order-uuid")).thenReturn(Optional.of(tx));
        answers.put("getOrderStatusExtended.do", "{\"errorCode\":\"0\",\"orderStatus\":5}");

        assertThat(handler.handleReturn("order-uuid")).isFalse();
        assertThat(WebhookControllerAccess.returnPath(tx, false)).startsWith("/payment/success?invoiceId=47");

        answers.put("getOrderStatusExtended.do", "{\"errorCode\":\"0\",\"orderStatus\":0}"); // left the page without paying
        assertThat(handler.handleReturn("order-uuid")).isTrue();
        assertThat(WebhookControllerAccess.returnPath(tx, true)).startsWith("/payment/failed?error=not_completed&invoiceId=47");
    }

    @Test
    void aPaymentRefundedAtClicToPayAfterItWasConfirmedIsReportedToYoSalesOnce() throws Exception {
        PaymentTransaction tx = pending();
        tx.setStatus("COMPLETED");
        when(repository.findByTransactionId("order-uuid")).thenReturn(Optional.of(tx));
        answers.put("getOrderStatusExtended.do", "{\"errorCode\":\"0\",\"orderStatus\":4,\"amount\":6667,\"currency\":\"788\"}");
        when(yosales.confirmPayment(anyString(), any())).thenReturn(Map.of("outcome", "REFUND_REPORTED"));

        handler.handleWebhook("mdOrder=order-uuid&operation=refunded&status=1");

        ArgumentCaptor<PaymentConfirmationRequest> body = ArgumentCaptor.forClass(PaymentConfirmationRequest.class);
        verify(yosales).confirmPayment(anyString(), body.capture());
        assertThat(body.getValue().getStatus()).isEqualTo("REFUNDED");
        assertThat(body.getValue().getFailureCode()).isEqualTo("REFUNDED");
        assertThat(body.getValue().getPaymentId()).isEqualTo(44L);
        assertThat(tx.getStatus()).isEqualTo(ClicToPayHandler.REFUNDED);
        assertThat(handler.reconcile("order-uuid")).isEqualTo(ClicToPayHandler.REFUNDED); // final: not read again

        handler.handleWebhook("mdOrder=order-uuid&operation=refunded&status=1"); // the notification sent again
        verify(yosales, times(1)).confirmPayment(anyString(), any());
    }

    @Test
    void aRefundYoSalesDidNotGetAsksForTheNotificationAgain() {
        PaymentTransaction tx = pending();
        tx.setStatus("COMPLETED");
        when(repository.findByTransactionId("order-uuid")).thenReturn(Optional.of(tx));
        answers.put("getOrderStatusExtended.do", "{\"errorCode\":\"0\",\"orderStatus\":3,\"amount\":6667}");
        when(yosales.confirmPayment(anyString(), any())).thenThrow(new RuntimeException("YoSales down"));

        assertThatThrownBy(() -> handler.handleWebhook("order-uuid")).isInstanceOf(IllegalStateException.class);
        assertThat(tx.getStatus()).isEqualTo("COMPLETED");
    }

    @Test
    void theOrderIdIsFoundOnTheReturnLinkWhateverWayClicToPayAddsIt() {
        assertThat(WebhookControllerAccess.clicToPayOrderId("abc", "47")).isEqualTo("abc");
        assertThat(WebhookControllerAccess.clicToPayOrderId(null, "47?orderId=abc")).isEqualTo("abc");
        assertThat(WebhookControllerAccess.clicToPayOrderId(null, "47")).isNull();
        assertThat(WebhookControllerAccess.clicToPayOrderId(" ", null)).isNull();
    }
}

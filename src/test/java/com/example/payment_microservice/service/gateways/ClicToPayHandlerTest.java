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
    private final List<Object[]> calls = new ArrayList<>();
    private ClicToPayHandler handler;

    @BeforeEach
    void setUp() {
        handler = new ClicToPayHandler(new PaymentProperties(), repository, yosales, tokens, json, mock(WebClient.Builder.class)) {
            @Override
            protected JsonNode call(boolean testMode, String method, MultiValueMap<String, String> form) throws Exception {
                calls.add(new Object[]{testMode, method, form});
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
        answers.put("getOrderStatusExtended.do", "{\"errorCode\":\"0\",\"orderStatus\":6,\"amount\":6667,\"actionCodeDescription\":\"Declined\"}");

        assertThat(handler.reconcile("order-uuid")).isEqualTo("FAILED");
        ArgumentCaptor<PaymentConfirmationRequest> body = ArgumentCaptor.forClass(PaymentConfirmationRequest.class);
        verify(yosales).confirmPayment(anyString(), body.capture());
        assertThat(body.getValue().getStatus()).isEqualTo("FAILED");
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

    @Test
    void theOrderIdIsFoundOnTheReturnLinkWhateverWayClicToPayAddsIt() {
        assertThat(WebhookControllerAccess.clicToPayOrderId("abc", "47")).isEqualTo("abc");
        assertThat(WebhookControllerAccess.clicToPayOrderId(null, "47?orderId=abc")).isEqualTo("abc");
        assertThat(WebhookControllerAccess.clicToPayOrderId(null, "47")).isNull();
        assertThat(WebhookControllerAccess.clicToPayOrderId(" ", null)).isNull();
    }
}

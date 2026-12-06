package com.example.payment_microservice.web;

import com.example.payment_microservice.config.PaymentProperties;
import com.example.payment_microservice.domain.PaymentTransaction;
import com.example.payment_microservice.dto.FlouciVerificationResponse;
import com.example.payment_microservice.dto.PaymentConfirmationRequest;
import com.example.payment_microservice.feign.YosalesFeign;
import com.example.payment_microservice.repositories.PaymentTransactionRepository;
import com.example.payment_microservice.service.PaymentGatewayHandler;
import com.example.payment_microservice.service.TokenService;
import com.example.payment_microservice.service.factory.PaymentGatewayFactory;
import com.example.payment_microservice.service.gateways.FlouciHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Audit Flouci 2026-12-01: the notification of Flouci has its own link and is answered 200 (the return link answered a
 * redirect, so Flouci sent it 5 times), and the two statuses the Flouci documentation does not explain
 * (PREAUTH_SUCCESS, SYSTEM_FAILURE) put the payment on hold for a person instead of leaving it "pending".
 */
class FlouciNotificationTest {

    private final PaymentTransactionRepository repository = mock(PaymentTransactionRepository.class);
    private final YosalesFeign yosales = mock(YosalesFeign.class);
    private final TokenService tokens = mock(TokenService.class);
    private final WebClient.Builder webClient = mock(WebClient.Builder.class);
    private WebhookController controller;
    private PaymentTransaction tx;

    @BeforeEach
    void setUp() {
        FlouciHandler flouci = new FlouciHandler(new PaymentProperties(), repository, yosales, tokens, new ObjectMapper(), webClient);
        Map<String, PaymentGatewayHandler> beans = Map.of("flouciHandler", flouci);
        controller = new WebhookController(yosales, new PaymentGatewayFactory(beans), repository, tokens);
        when(tokens.getServiceAccountToken()).thenReturn("service-token");
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        when(yosales.getBillingInfoByInvoiceIdAndGateway(anyString(), eq(47L), eq("FLOUCI")))
                .thenReturn(Map.of("appToken", "public", "appSecret", "private"));
        when(yosales.confirmPayment(anyString(), any())).thenReturn(Map.of("outcome", "CONFIRMED"));
        tx = tx("flouci-44", "FLOUCI", "PENDING");
        when(repository.findByTransactionId("flouci-44")).thenReturn(Optional.of(tx));
    }

    @Test
    void aPaidPaymentIsConfirmedAndAnswered200() {
        atFlouci("SUCCESS");

        var answer = controller.handleFlouciNotification(8L, "flouci-44");

        assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(tx.getStatus()).isEqualTo("COMPLETED");
        ArgumentCaptor<PaymentConfirmationRequest> sent = ArgumentCaptor.forClass(PaymentConfirmationRequest.class);
        verify(yosales).confirmPayment(anyString(), sent.capture());
        assertThat(sent.getValue().getStatus()).isEqualTo("SUCCESS");
    }

    @Test
    void aPaidPaymentYoSalesDidNotGetIsAskedAgainThenAnswered200() {
        atFlouci("SUCCESS");
        when(yosales.confirmPayment(anyString(), any()))
                .thenThrow(new RuntimeException("YoSales unreachable"))
                .thenReturn(Map.of("outcome", "CONFIRMED"));

        assertThat(controller.handleFlouciNotification(8L, "flouci-44").getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(tx.getStatus()).isEqualTo("VERIFIED");

        assertThat(controller.handleFlouciNotification(8L, "flouci-44").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(tx.getStatus()).isEqualTo("COMPLETED");
    }

    @Test
    void aRefusedPaymentIsAnswered200() {
        atFlouci("FAILURE");

        assertThat(controller.handleFlouciNotification(8L, "flouci-44").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(tx.getStatus()).isEqualTo("FAILED");
    }

    @Test
    void aNotificationSentAgainForAConfirmedPaymentDoesNotAskFlouciAgain() {
        tx.setStatus("COMPLETED");

        assertThat(controller.handleFlouciNotification(8L, "flouci-44").getStatusCode()).isEqualTo(HttpStatus.OK);
        verifyNoInteractions(webClient);
        verify(yosales, never()).confirmPayment(anyString(), any());
    }

    @Test
    void anUnknownOrForeignPaymentIsAnswered200WithoutAnything() {
        PaymentTransaction stripe = tx("cs_test_44", "STRIPE", "PENDING");
        when(repository.findByTransactionId("cs_test_44")).thenReturn(Optional.of(stripe));

        assertThat(controller.handleFlouciNotification(8L, "nope").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(controller.handleFlouciNotification(8L, "cs_test_44").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(stripe.getStatus()).isEqualTo("PENDING");
        verifyNoInteractions(webClient);
        verify(yosales, never()).confirmPayment(anyString(), any());
    }

    @Test
    void aNotificationWithoutPaymentIdIsRefused() {
        assertThat(controller.handleFlouciNotification(8L, null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(controller.handleFlouciNotification(8L, " ").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void whenFlouciCannotBeReadTheNotificationIsAskedAgain() {
        when(yosales.getBillingInfoByInvoiceIdAndGateway(anyString(), eq(47L), eq("FLOUCI"))).thenThrow(new RuntimeException("YoSales down"));

        assertThat(controller.handleFlouciNotification(8L, "flouci-44").getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(tx.getStatus()).isEqualTo("PENDING");
    }

    @Test
    void aSystemFailureAtFlouciIsOnHoldForAPersonNotAFailure() {
        atFlouci("SYSTEM_FAILURE");

        assertThat(controller.handleFlouciNotification(8L, "flouci-44").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(tx.getStatus()).isEqualTo(FlouciHandler.ON_HOLD);
        assertThat(tx.getFailureReason()).contains("SYSTEM_FAILURE").contains("Flouci dashboard");
        verify(yosales, never()).confirmPayment(anyString(), any()); // neither paid nor refused for YoSales
    }

    @Test
    void aPreAuthorisationIsOnHoldForAPerson() {
        atFlouci("PREAUTH_SUCCESS");

        assertThat(controller.handleFlouciNotification(8L, "flouci-44").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(tx.getStatus()).isEqualTo(FlouciHandler.ON_HOLD);
        assertThat(tx.getFailureReason()).contains("PREAUTH_SUCCESS").contains("held");
        verify(yosales, never()).confirmPayment(anyString(), any());
    }

    @Test
    void aPaymentOnHoldIsConfirmedOnceFlouciSaysPaid() {
        atFlouci("SYSTEM_FAILURE", "SUCCESS");

        controller.handleFlouciNotification(8L, "flouci-44");
        assertThat(tx.getStatus()).isEqualTo(FlouciHandler.ON_HOLD);

        // The next reconciliation of YoSales (or a notification sent again) reads it again.
        controller.handleFlouciNotification(8L, "flouci-44");
        assertThat(tx.getStatus()).isEqualTo("COMPLETED");
        assertThat(tx.getFailureReason()).isNull();
    }

    @Test
    void theReturnPageWaitsForAPaymentOnHoldInsteadOfSayingFailed() {
        atFlouci("SYSTEM_FAILURE");

        var answer = controller.handleFlouciRedirect(8L, "flouci-44", "47");

        assertThat(answer.getHeaders().getLocation().toString()).contains("/payment/success?invoiceId=47");
        assertThat(tx.getStatus()).isEqualTo(FlouciHandler.ON_HOLD);
    }

    @Test
    void theReturnLinkStillSaysFailedForARefusedPayment() {
        atFlouci("FAILURE");

        var answer = controller.handleFlouciRedirect(8L, "flouci-44", "47");

        assertThat(answer.getHeaders().getLocation().toString()).contains("/payment/failed?error=not_completed&invoiceId=47");
    }

    @Test
    void aConfirmedPaymentIsNeverPutOnHold() {
        tx.setStatus("COMPLETED");
        atFlouci("SYSTEM_FAILURE");

        // The old notification path (POST) reads the payment again whatever its state.
        controller.handleWebhook(8L, "flouci", "{\"details\":{\"order_number\":\"flouci-44\"}}", null, Map.of());

        assertThat(tx.getStatus()).isEqualTo("COMPLETED");
    }

    /** What Flouci answers to the verification of the payment, one answer per call. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void atFlouci(String... statuses) {
        WebClient client = mock(WebClient.class);
        WebClient.RequestHeadersUriSpec uri = mock(WebClient.RequestHeadersUriSpec.class);
        WebClient.RequestHeadersSpec headers = mock(WebClient.RequestHeadersSpec.class);
        WebClient.ResponseSpec response = mock(WebClient.ResponseSpec.class);
        when(webClient.baseUrl(anyString())).thenReturn(webClient);
        when(webClient.build()).thenReturn(client);
        when(client.get()).thenReturn(uri);
        when(uri.uri(anyString())).thenReturn(headers);
        when(headers.header(anyString(), anyString())).thenReturn(headers);
        when(headers.retrieve()).thenReturn(response);
        when(response.onStatus(any(), any())).thenReturn(response);
        Mono[] answers = Arrays.stream(statuses).map(s -> Mono.just(verification(s))).toArray(Mono[]::new);
        if (answers.length == 1) {
            when(response.bodyToMono(FlouciVerificationResponse.class)).thenReturn(answers[0]);
        } else {
            when(response.bodyToMono(FlouciVerificationResponse.class))
                    .thenReturn(answers[0], Arrays.copyOfRange(answers, 1, answers.length));
        }
    }

    private static FlouciVerificationResponse verification(String status) {
        FlouciVerificationResponse answer = new FlouciVerificationResponse();
        answer.setSuccess(true);
        answer.setResult(new FlouciVerificationResponse.Result());
        answer.getResult().setStatus(status);
        answer.getResult().setAmount(1700L);
        return answer;
    }

    private static PaymentTransaction tx(String id, String gateway, String status) {
        return PaymentTransaction.builder().id(1L).paymentId(44L).transactionId(id).invoiceId(47L).gatewayType(gateway)
                .status(status).currency("TND").amount(new BigDecimal("1.700")).amountMillimes(1700L).customerId("28").build();
    }
}

package com.example.payment_microservice.web;

/** Gives the tests of other packages the package-private helpers of {@link WebhookController}. */
public final class WebhookControllerAccess {

    private WebhookControllerAccess() {
    }

    public static String clicToPayOrderId(String orderId, String invoiceId) {
        return WebhookController.clicToPayOrderId(orderId, invoiceId);
    }
}

package com.example.payment_microservice.web;

import com.example.payment_microservice.domain.PaymentTransaction;
import com.example.payment_microservice.feign.YosalesFeign;
import com.example.payment_microservice.repositories.PaymentTransactionRepository;
import com.example.payment_microservice.service.PaymentGatewayHandler;
import com.example.payment_microservice.service.TokenService;
import com.example.payment_microservice.service.factory.PaymentGatewayFactory;
import com.example.payment_microservice.service.gateways.ClicToPayHandler;
import com.example.payment_microservice.service.gateways.FlouciHandler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api/webhooks")
@RequiredArgsConstructor
@Slf4j
public class WebhookController {

    private final YosalesFeign yosalesFeign;
    private final PaymentGatewayFactory gatewayFactory;
    private final PaymentTransactionRepository paymentTransactionRepository;
    private final TokenService tokenService;

    /** Where the coach lands after paying (was hard-coded to localhost:4200). */
    @org.springframework.beans.factory.annotation.Value("${app.frontend-url:http://localhost:4200}")
    private String frontendBaseUrl;

    /**
     * Generic webhook handler for POST-based webhooks (Flouci, Stripe). Only the payment methods the service supports
     * are accepted: any other one (PayPal and Konnect were removed) is refused at once, nothing is processed.
     * Audit P5 (2026-10-26): handled before answering (it used to be answered 200 at once and handled in the
     * background, so a failure was lost): 200 once handled, 400 for a refused signature, 500 when it must be sent again.
     */
    @PostMapping("/{productId}/{gatewayType}")
    public ResponseEntity<String> handleWebhook(
            @PathVariable Long productId,
            @PathVariable String gatewayType,
            @RequestBody String payload,
            @RequestHeader(value = "Stripe-Signature", required = false) String stripeSignature,
            @RequestHeader Map<String, String> headers) {

        long startTime = System.currentTimeMillis();

        Optional<PaymentGatewayHandler> supported = supportedHandler(gatewayType);
        if (supported.isEmpty()) {
            log.warn("Webhook refused: unsupported gateway {} (productId={})", gatewayType, productId);
            return ResponseEntity
                    .status(HttpStatus.NOT_FOUND)
                    .contentType(MediaType.TEXT_PLAIN)
                    .body("Unsupported payment gateway");
        }
        PaymentGatewayHandler handler = supported.get();

        log.info("Webhook received: productId={}, gateway={}", productId, gatewayType);
        try {
            PaymentGatewayHandler.WebhookOutcome outcome = handler.handleWebhook(payload, stripeSignature, productId);
            log.info("Webhook {} for gateway {} in {}ms", outcome, gatewayType, System.currentTimeMillis() - startTime);
            if (outcome == PaymentGatewayHandler.WebhookOutcome.REJECTED) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST).contentType(MediaType.TEXT_PLAIN).body("Rejected");
            }
            return ResponseEntity.status(HttpStatus.OK).contentType(MediaType.TEXT_PLAIN).body("OK");
        } catch (Exception e) {
            // The gateway sends the event again; handling it twice is harmless (state read again, YoSales idempotent).
            log.error("Webhook processing error for gateway {}: it will be sent again", gatewayType, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).contentType(MediaType.TEXT_PLAIN).body("Retry");
        }
    }

    @GetMapping("/{productId}/flouci")
    public ResponseEntity<?> handleFlouciRedirect(
            @PathVariable Long productId,
            @RequestParam(value = "payment_id", required = false) String paymentIdParam,
            @RequestParam(value = "invoiceId", required = false) String invoiceIdParam) {

        String paymentId = flouciPaymentId(paymentIdParam, invoiceIdParam);
        if (paymentId == null) {
            log.error("Flouci redirect without payment_id: productId={}, invoiceId={}", productId, invoiceIdParam);
            return redirectToFrontend("/payment/failed?error=transaction_not_found");
        }
        try {
            log.info("Flouci redirect webhook: productId={}, paymentId={}", productId, paymentId);
            PaymentGatewayHandler handler = gatewayFactory.getHandler("FLOUCI");

            boolean checked = true;
            if (handler instanceof FlouciHandler) {
                checked = ((FlouciHandler) handler).handleWebhookSync(paymentId);
            } else {
                handler.handleWebhook(paymentId);
            }

            // Only a Flouci transaction answers a Flouci return link.
            Optional<PaymentTransaction> txOpt = paymentTransactionRepository.findByTransactionId(paymentId)
                    .filter(tx -> FlouciHandler.GATEWAY.equals(tx.getGatewayType()));
            if (txOpt.isPresent()) {
                // Audit MP5: back to the front of the product of this payment. VERIFIED = paid at Flouci, YoSales
                // confirmation pending (it is retried): the coach did pay. Not read (Flouci or YoSales down, audit
                // 2026-10-26) or ON_HOLD (audit 2026-12-01): the page that asks the status, not "failed" for a coach who
                // may have paid (and would pay again). SUB-23: "failed" carries the invoice to offer "try again".
                return redirectAfterReturn(txOpt.get(), checked);
            }
            return redirectToFrontend("/payment/failed?error=transaction_not_found");

        } catch (Exception e) {
            log.error("Flouci redirect handler error", e);
            return redirectToFrontend("/payment/failed?error=server_error");
        }
    }

    /**
     * Notification of Flouci (audit 2026-12-01): a GET with {@code ?payment_id=&success=}, sent once the payment is final
     * and sent again (5 times) until it is answered 2xx. It used to come on the return link, which answers a redirect,
     * so Flouci sent every notification again. Only the payment id is used: the payment is read again at Flouci.
     * 200 once the result is applied (paid, failed, or left to a person), 500 when it must be sent again (Flouci or
     * YoSales did not answer, or the payment is not final yet at Flouci).
     */
    @GetMapping("/{productId}/flouci/notify")
    public ResponseEntity<String> handleFlouciNotification(
            @PathVariable Long productId,
            @RequestParam(value = "payment_id", required = false) String paymentIdParam) {
        if (paymentIdParam == null || paymentIdParam.isBlank()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).contentType(MediaType.TEXT_PLAIN).body("Missing payment_id");
        }
        String paymentId = paymentIdParam.trim();
        try {
            log.info("Flouci notification: productId={}, paymentId={}", productId, paymentId);
            PaymentGatewayHandler handler = gatewayFactory.getHandler(FlouciHandler.GATEWAY);
            String state = handler instanceof FlouciHandler flouci ? flouci.handleNotification(paymentId) : handler.reconcile(paymentId);
            if (state == null) {
                // Not a Flouci payment of this service: sending it again would not change that.
                log.warn("Flouci notification for an unknown payment {} (productId={})", paymentId, productId);
                return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body("Unknown payment");
            }
            if ("VERIFIED".equals(state) || "PENDING".equals(state)) {
                log.warn("Flouci notification for payment {} not settled yet ({}): asked again", paymentId, state);
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).contentType(MediaType.TEXT_PLAIN).body("Retry");
            }
            return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body("OK");
        } catch (Exception e) {
            log.error("Flouci notification error for payment {}: it will be sent again", paymentId, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).contentType(MediaType.TEXT_PLAIN).body("Retry");
        }
    }

    /**
     * Return link of ClicToPay (the {@code returnUrl} / {@code failUrl} of the order, the success and failure links of
     * the product's ClicToPay configuration in YoSales). ClicToPay adds {@code orderId} after YoSales'
     * {@code ?invoiceId=X}; the order is read again at ClicToPay, never trusted from the link.
     */
    @GetMapping("/{productId}/clictopay")
    public ResponseEntity<?> handleClicToPayReturn(
            @PathVariable Long productId,
            @RequestParam(value = "orderId", required = false) String orderIdParam,
            @RequestParam(value = "invoiceId", required = false) String invoiceIdParam) {

        String orderId = clicToPayOrderId(orderIdParam, invoiceIdParam);
        if (orderId == null) {
            log.error("ClicToPay return without orderId: productId={}, invoiceId={}", productId, invoiceIdParam);
            return redirectToFrontend("/payment/failed?error=transaction_not_found");
        }
        try {
            log.info("ClicToPay return: productId={}, orderId={}", productId, orderId);
            PaymentGatewayHandler handler = gatewayFactory.getHandler(ClicToPayHandler.GATEWAY);
            boolean checked = !(handler instanceof ClicToPayHandler) || ((ClicToPayHandler) handler).handleReturn(orderId);
            Optional<PaymentTransaction> txOpt = paymentTransactionRepository.findByTransactionId(orderId)
                    .filter(tx -> ClicToPayHandler.GATEWAY.equals(tx.getGatewayType()));
            if (txOpt.isPresent()) {
                return redirectAfterReturn(txOpt.get(), checked);
            }
            return redirectToFrontend("/payment/failed?error=transaction_not_found");
        } catch (Exception e) {
            log.error("ClicToPay return handler error", e);
            return redirectToFrontend("/payment/failed?error=server_error");
        }
    }

    /**
     * Notification of ClicToPay (callback set on the merchant account by the bank, GET with {@code mdOrder}). Only the
     * order id is used: the order is read again at ClicToPay. 200 once handled, 500 when it must be sent again.
     */
    @GetMapping("/{productId}/clictopay/notify")
    public ResponseEntity<String> handleClicToPayNotification(
            @PathVariable Long productId,
            @RequestParam(value = "mdOrder", required = false) String mdOrder,
            @RequestParam(value = "orderId", required = false) String orderId) {
        String id = mdOrder != null && !mdOrder.isBlank() ? mdOrder.trim() : orderId == null ? null : orderId.trim();
        if (id == null || id.isEmpty()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).contentType(MediaType.TEXT_PLAIN).body("Missing mdOrder");
        }
        try {
            log.info("ClicToPay notification: productId={}, orderId={}", productId, id);
            gatewayFactory.getHandler(ClicToPayHandler.GATEWAY).handleWebhook(id);
            return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body("OK");
        } catch (Exception e) {
            log.error("ClicToPay notification error for order {}: it will be sent again", id, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).contentType(MediaType.TEXT_PLAIN).body("Retry");
        }
    }

    /**
     * Same answer as the Flouci return link: success (paid, or result not known yet), else failed with the invoice.
     * Not known yet: not read (gateway or YoSales down), or still in progress at ClicToPay (3-D Secure, money held, audit
     * 2026-11-27). The return page asks the status until it is known, instead of "failed" for a coach who may have paid
     * (and would pay again).
     */
    static String returnPath(PaymentTransaction tx, boolean checked) {
        String status = tx.getStatus();
        if ("COMPLETED".equals(status) || "VERIFIED".equals(status)
                || (!checked && ("PENDING".equals(status) || ClicToPayHandler.ON_HOLD.equals(status)))) {
            return "/payment/success?invoiceId=" + tx.getInvoiceId();
        }
        return "/payment/failed?error=not_completed&invoiceId=" + tx.getInvoiceId();
    }

    private ResponseEntity<?> redirectAfterReturn(PaymentTransaction tx, boolean checked) {
        return redirectTo(frontOf(tx), returnPath(tx, checked));
    }

    /** The ClicToPay order id of a return link: its own parameter, or glued to YoSales' invoiceId ({@code 57?orderId=}). */
    static String clicToPayOrderId(String orderId, String invoiceId) {
        if (orderId != null && !orderId.isBlank()) {
            return orderId.trim();
        }
        return invoiceId == null ? null : ClicToPayHandler.queryValue(invoiceId, "orderId");
    }

    /**
     * The Flouci payment id of a return link. YoSales already puts {@code ?invoiceId=X} on the link, so Flouci may add
     * its id as {@code &payment_id=} or glue it as {@code ?invoiceId=X?payment_id=}: both are read.
     */
    static String flouciPaymentId(String paymentId, String invoiceId) {
        if (paymentId != null && !paymentId.isBlank()) {
            return paymentId.trim();
        }
        if (invoiceId != null && invoiceId.contains("payment_id=")) {
            String glued = invoiceId.substring(invoiceId.indexOf("payment_id=") + "payment_id=".length());
            int end = glued.indexOf('&');
            glued = end >= 0 ? glued.substring(0, end) : glued;
            return glued.isBlank() ? null : glued.trim();
        }
        return null;
    }

    private Optional<PaymentGatewayHandler> supportedHandler(String gatewayType) {
        try {
            return Optional.of(gatewayFactory.getHandler(gatewayType.toUpperCase()));
        } catch (IllegalArgumentException unsupported) {
            return Optional.empty();
        }
    }

    /** The front given by YoSales for the product of the transaction, else the default address of the service. */
    private String frontOf(PaymentTransaction tx) {
        String returnUrl = tx.getReturnUrl();
        return returnUrl == null || returnUrl.isBlank() ? frontendBaseUrl : returnUrl;
    }

    private ResponseEntity<?> redirectToFrontend(String path) {
        return redirectTo(frontendBaseUrl, path);
    }

    private ResponseEntity<?> redirectTo(String front, String path) {
        String frontendUrl = front + path;
        return ResponseEntity
                .status(HttpStatus.FOUND)
                .location(URI.create(frontendUrl))
                .build();
    }
}

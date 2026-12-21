package com.dominaite.merchant;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * The Dominaite merchant API client. Build one per API key with {@link #builder()} and share it:
 * it is thread-safe and holds no per-request state.
 *
 * <p>Every method is synchronous and signs its request with HMAC-SHA256. The SDK reads no
 * environment variables and sends no telemetry.
 */
public final class DominaiteClient {

    /** The sandbox merchant API. Use it with your sandbox keys. */
    public static final String SANDBOX_BASE_URL = "https://api.staging.dominaite.com/payments";

    /** The production merchant API. Use it with your live keys. */
    public static final String PRODUCTION_BASE_URL = "https://api.dominaite.com/payments";

    /** The default per-request timeout. Cold starts outside production can take 10+ seconds. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(45);

    /** The default number of retries after the first attempt. */
    public static final int DEFAULT_MAX_RETRIES = 2;

    /** The wait before the first retry is random between 0 and this. It doubles for each retry. */
    public static final Duration RETRY_BASE_DELAY = Duration.ofMillis(500);

    /** The longest wait between two attempts. */
    public static final Duration RETRY_MAX_DELAY = Duration.ofSeconds(8);

    /** The SDK version, also sent in the User-Agent. */
    public static final String VERSION = "0.8.0";

    public static final String SESSIONS_PATH = "/merchant-api/checkout/sessions";
    public static final String PING_PATH = "/merchant-api/ping";
    public static final String INTEGRATION_CONTRACT_PATH = "/merchant-api/integration/contract";
    public static final String PAYMENT_METHODS_PATH = "/merchant-api/payment-methods";
    public static final String PAYMENTS_PATH = "/merchant-api/payments";
    public static final String PLANS_PATH = "/merchant-api/plans";
    public static final String AGREEMENTS_PATH = "/merchant-api/agreements";
    public static final String WEBHOOKS_PATH = "/merchant-api/webhooks";
    public static final String TRANSACTIONS_PATH = "/merchant-api/transactions";
    public static final String TERMINAL_PAYMENTS_PATH = "/merchant-api/terminal-payments";

    /**
     * The default overall limit of {@link #waitForTerminalPayment(String)}: 90 seconds for the app
     * on the terminal to take the request, 300 seconds for the result, and a margin. The limit is
     * checked between reads, so one read can run past it.
     */
    public static final Duration DEFAULT_TERMINAL_PAYMENT_WAIT = Duration.ofMillis(400_000);

    /** The longest hold the terminal payment read accepts. A larger {@code waitSeconds} is refused. */
    public static final int TERMINAL_PAYMENT_MAX_WAIT_SECONDS = 25;

    /** A long poll gets this much time on top of its wait, so a small client timeout never cuts it. */
    private static final Duration LONG_POLL_MARGIN = Duration.ofSeconds(10);
    /** A read that returns sooner than this without a final status is followed by a short pause. */
    private static final Duration TERMINAL_PAYMENT_MIN_POLL = Duration.ofSeconds(1);
    private static final int TERMINAL_PAYMENT_TID_MAX_CODE_POINTS = 50;
    private static final int TERMINAL_PAYMENT_REFERENCE_MAX_CODE_POINTS = 64;
    /** Keeps the deadline arithmetic of the wait helper far from a long overflow. */
    private static final Duration LONGEST_WAIT = Duration.ofDays(3650);

    private static final String KEY_ID_PREFIX = "dmk_";
    private static final String SECRET_PREFIX = "dms_";
    private static final Pattern ID_SEGMENT = Pattern.compile("^[A-Za-z0-9_-]{1,100}$");
    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");
    private static final Pattern PAYMENT_METHOD_ID = Pattern.compile("^(?i)pm_[0-9a-f]{32}$");
    private static final Pattern UUID_TEXT = Pattern.compile(
        "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

    private final String keyId;
    private final String secret;
    private final String baseUrl;
    private final Duration timeout;
    private final String userAgent;
    private final HttpClient http;
    private final Diagnostics diagnostics;
    private final int maxRetries;
    private final Sleeper sleeper;
    private final DoubleSupplier random;
    private final LongSupplier nanoTime;

    private DominaiteClient(Builder b) {
        if (b.keyId == null || !b.keyId.startsWith(KEY_ID_PREFIX)) {
            throw new ValidationException("keyId must start with dmk_");
        }
        if (b.secret == null || !b.secret.startsWith(SECRET_PREFIX)) {
            throw new ValidationException("secret must start with dms_");
        }
        this.keyId = b.keyId;
        this.secret = b.secret;

        String base = b.baseUrl == null ? "" : b.baseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        // There is no default base URL. A fallback to production would turn an unset environment
        // variable into sandbox keys sent to production.
        if (base.isEmpty()) {
            throw new ValidationException("baseUrl is required. Use " + SANDBOX_BASE_URL
                + " for the sandbox or " + PRODUCTION_BASE_URL + " for production.");
        }
        requireEncryptedTransport(base);
        this.baseUrl = base;

        if (b.timeout == null || b.timeout.isZero() || b.timeout.isNegative()) {
            throw new ValidationException("timeout must be positive");
        }
        this.timeout = b.timeout;

        String suffix = b.userAgentSuffix == null ? "" : b.userAgentSuffix.trim();
        for (int i = 0; i < suffix.length(); i++) {
            char c = suffix.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new ValidationException("userAgentSuffix must not contain control characters");
            }
        }
        String product = "dominaite-java/" + VERSION + " (java " + System.getProperty("java.version", "unknown") + ")";
        this.userAgent = suffix.isEmpty() ? product : product + " " + suffix;

        this.diagnostics = new Diagnostics(b.onWarning, b.onDebug);

        if (b.maxRetries < 0) {
            throw new ValidationException("maxRetries must be 0 or more");
        }
        this.maxRetries = b.maxRetries;
        this.sleeper = b.sleeper != null ? b.sleeper : delay -> Thread.sleep(delay.toMillis());
        this.random = b.random != null ? b.random : () -> ThreadLocalRandom.current().nextDouble();
        this.nanoTime = b.nanoTime != null ? b.nanoTime : System::nanoTime;

        // The API never redirects. Following a 3xx would replay a signed request at whatever
        // host the redirect names, so the client the SDK builds never follows one.
        this.http = b.httpClient != null
            ? b.httpClient
            : HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(this.timeout)
                .build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /** The retries after the first attempt of a GET or a POST with an idempotency key. */
    public int getMaxRetries() {
        return maxRetries;
    }

    /** The API this client calls, without a trailing slash. */
    public String getBaseUrl() {
        return baseUrl;
    }

    /**
     * The User-Agent this client sends: {@code dominaite-java/<version> (java <java.version>)},
     * then the {@link Builder#userAgentSuffix suffix} when set.
     */
    public String getUserAgent() {
        return userAgent;
    }

    /** A description with the secret redacted. */
    @Override
    public String toString() {
        return "DominaiteClient{keyId=" + keyId + ", baseUrl=" + baseUrl + ", secret=[REDACTED]}";
    }

    // ---------------------------------------------------------------- ping and contract

    /**
     * Checks the credentials and the clock. Every key can call it.
     *
     * @return the merchant id and the clock skew
     */
    public PingResponse ping() {
        PingResponse ping = retrying("ping", () -> {
            Reply reply = send("GET", PING_PATH, "", "", "");
            reply.failOnError();
            return reply.read(reply.payload(), PingResponse.class, "ping");
        });
        diagnostics.clockSkew(ping.getClockSkewSeconds());
        return ping;
    }

    /**
     * Reads the public contract of the API: version, status and event values, consent wording
     * versions. Every key can call it.
     */
    public IntegrationContract getIntegrationContract() {
        return retrying("getIntegrationContract", () -> {
            Reply reply = send("GET", INTEGRATION_CONTRACT_PATH, "", "", "");
            return reply.read(reply.readObject("integration contract"), IntegrationContract.class, "integration contract");
        });
    }

    // ---------------------------------------------------------------- checkout sessions

    /**
     * Opens a checkout session. Needs the {@code payments} scope.
     *
     * @param request the session; the idempotency key is required
     * @return the session to hand to the widget
     * @throws RefusalException when the API answers {@code success: false}
     * @throws StorefrontException when the storefront configuration refuses the session
     */
    public CheckoutSession createCheckoutSession(CheckoutSessionRequest request) {
        return retrying("createCheckoutSession", checkoutAttempt(request));
    }

    /** Checks and serializes the request once. Each run of the step is one attempt. */
    private Step<CheckoutSession> checkoutAttempt(CheckoutSessionRequest request) {
        Objects.requireNonNull(request, "request");
        String key = IdempotencyKeys.validate(request.getIdempotencyKey());
        validateMoney(request.getAmount(), request.getCurrency(), request.getOrderReference(),
            Boolean.TRUE.equals(request.getVerifyOnly()));
        String body = Json.body(request, request.getExtra());

        return () -> withKey(key, () -> {
            Reply reply = send("POST", SESSIONS_PATH, "", body, key);
            // The storefront codes arrive as a real HTTP 409 or 400. They are configuration,
            // not input, so they get their own type.
            if (reply.status >= 400) {
                StorefrontException storefront = reply.status < 500 ? reply.storefrontRefusal() : null;
                throw reply.tag(storefront != null ? storefront : reply.rejection());
            }

            // Create is the nested shape: an inner success next to checkout.
            JsonNode payload = reply.payload();
            JsonNode checkout = payload.get("checkout");
            boolean succeeded = payload.path("success").isBoolean() && payload.path("success").asBoolean();
            if (succeeded && checkout != null && checkout.isObject()) {
                return reply.read(checkout, CheckoutSession.class, "checkout object");
            }

            // A storefront mismatch on an idempotent replay comes back as a 200 refusal.
            StorefrontException replayStorefront = reply.storefrontRefusal();
            if (replayStorefront != null) {
                throw reply.tag(replayStorefront);
            }

            // A replay refusal names the transaction the key collided with.
            String code = Json.text(payload, "errorCode");
            String message = Json.text(payload, "errorMessage");
            throw reply.tag(new RefusalException(
                reply.status,
                code != null ? code : "UNKNOWN",
                message != null ? message : "The checkout session was refused.",
                Json.text(payload, "transactionId"),
                reply.envelope));
        });
    }

    /**
     * Opens a checkout session with its own retry count and base delay, in place of the
     * client's. It retries what the client retries, with the same idempotency key.
     *
     * @param request the session; the idempotency key is required
     * @param attempts total attempts including the first; at least 1
     * @param baseDelay the longest wait before the first retry; it doubles each retry
     * @return the session
     * @deprecated {@link #createCheckoutSession} retries by itself. Set the count with
     *     {@link Builder#maxRetries(int)}.
     */
    @Deprecated
    public CheckoutSession createCheckoutSessionWithRetry(
            CheckoutSessionRequest request, int attempts, Duration baseDelay) {
        Objects.requireNonNull(baseDelay, "baseDelay");
        if (attempts < 1) {
            throw new ValidationException("attempts must be at least 1");
        }
        return retrying("createCheckoutSessionWithRetry", attempts - 1, baseDelay, checkoutAttempt(request));
    }

    /**
     * {@link #createCheckoutSessionWithRetry(CheckoutSessionRequest, int, Duration)} with 3 attempts from 500 ms.
     *
     * @deprecated {@link #createCheckoutSession} retries by itself.
     */
    @Deprecated
    public CheckoutSession createCheckoutSessionWithRetry(CheckoutSessionRequest request) {
        return createCheckoutSessionWithRetry(request, 3, RETRY_BASE_DELAY);
    }

    /**
     * Reads the status of a payment.
     *
     * @param transactionId the payment UUID from the session or a charge
     * @return the status
     */
    public CheckoutStatus getStatus(String transactionId) {
        String path = SESSIONS_PATH + "/" + normalizeTransactionId(transactionId);
        return retrying("getStatus", () -> {
            Reply reply = send("GET", path, "", "", "");
            reply.failOnError();
            return reply.read(reply.payload(), CheckoutStatus.class, "status");
        });
    }

    // ---------------------------------------------------------------- stored payment methods

    /**
     * Charges a stored payment method. A provider decline is a result, not an exception: the
     * charge comes back with status {@code failed}.
     *
     * @param paymentMethodId the stored payment method id from the status read
     * @param request the charge; the idempotency key is required
     * @return the charge, also when declined
     * @throws ChargeException when the charge is refused with a code
     */
    public PaymentMethodCharge chargePaymentMethod(String paymentMethodId, ChargeRequest request) {
        Objects.requireNonNull(request, "request");
        String id = normalizePaymentMethodId(paymentMethodId);
        String key = IdempotencyKeys.validate(request.getIdempotencyKey());
        validateMoney(request.getAmount(), request.getCurrency(), request.getOrderReference(), false);
        String body = Json.body(request, request.getExtra());
        String path = PAYMENT_METHODS_PATH + "/" + id + "/charges";

        return retrying("chargePaymentMethod", () -> withKey(key, () -> {
            Reply reply = send("POST", path, "", body, key);
            // 201 (200 on a replay): the charge was placed, whatever its status. 402: the
            // provider declined; the charge is in the body with status failed.
            PaymentMethodCharge charge = reply.charge();
            if (charge != null && (reply.success() || reply.status == 402)) {
                return charge;
            }
            if (reply.status >= 400) {
                String code = reply.errorCode();
                // A 404 with a code is a charge refusal too: PAYMENT_METHOD_NOT_FOUND or
                // AGREEMENT_NOT_FOUND.
                if (code != null && reply.status != 400 && ownsCode(reply.status, code, ErrorCodes.CHARGE)) {
                    String message = reply.errorMessage();
                    throw reply.tag(new ChargeException(
                        reply.status, code, message != null ? message : "The charge was refused.", charge, reply.envelope));
                }
                throw reply.tag(reply.rejection());
            }
            throw reply.tag(new ApiException(
                reply.status, null, "The Dominaite API answered the charge without a charge body.", reply.envelope));
        }));
    }

    /**
     * Revokes a stored payment method. It cannot be charged after this.
     *
     * @param paymentMethodId the stored payment method id
     * @throws RevokeException when the revoke is refused with a code
     */
    public void revokePaymentMethod(String paymentMethodId) {
        String path = PAYMENT_METHODS_PATH + "/" + normalizePaymentMethodId(paymentMethodId);
        // DELETE signs an empty idempotency key and an empty body, exactly like GET.
        Reply reply = send("DELETE", path, "", "", "");
        if (reply.status < 400) {
            return;
        }
        String code = reply.errorCode();
        // A 404 is an unknown id, with a generic code.
        if (code != null && reply.status != 400 && reply.status != 404
                && ownsCode(reply.status, code, ErrorCodes.REVOKE)) {
            String message = reply.errorMessage();
            throw reply.tag(new RevokeException(
                reply.status, code, message != null ? message : "The revoke was refused.", reply.envelope));
        }
        throw reply.tag(reply.rejection());
    }

    // ---------------------------------------------------------------- refunds

    /**
     * Refunds a payment, in full or in part.
     *
     * @param transactionId the payment UUID. With a payments key, the id a checkout session or a
     *     charge returned. With a terminal key, the {@link TerminalPaymentTransaction#getId()} of
     *     a terminal payment you started with {@link #createTerminalPayment}. Each key sees only
     *     its own kind: the other kind answers 404 {@code PAYMENT_NOT_FOUND}, and so does a
     *     terminal sale until its read shows the transaction
     * @param request the refund; the idempotency key is required
     * @return the refund; poll it with {@link #getRefund} until it is terminal
     * @throws RefundException when the refund is refused with a code
     * @throws InsufficientScopeException 403 {@code INSUFFICIENT_SCOPE} for a key that can call no
     *     refund route, such as a reporting key. A payments key and a terminal key can call it
     */
    public Refund createRefund(String transactionId, RefundRequest request) {
        Objects.requireNonNull(request, "request");
        String id = normalizeTransactionId(transactionId);
        String key = IdempotencyKeys.validate(request.getIdempotencyKey());
        if (request.getAmount() != null && request.getAmount() <= 0) {
            throw new ValidationException("amount must be a positive integer in MINOR units (e.g. 2500 for 25.00 EUR), "
                + "or null to refund everything still refundable");
        }
        String body = Json.body(request, request.getExtra());
        String path = PAYMENTS_PATH + "/" + id + "/refunds";

        return retrying("createRefund", () -> withKey(key, () -> send("POST", path, "", body, key).readRefund()));
    }

    /**
     * Reads one refund of a payment. {@code PAYMENT_NOT_FOUND} means no payment of the kind your
     * key refunds with this id. A terminal key can call it, like the other two refund methods.
     */
    public Refund getRefund(String transactionId, String refundId) {
        String path = PAYMENTS_PATH + "/" + normalizeTransactionId(transactionId) + "/refunds/"
            + normalizeHandle(refundId, "refundId must be the Refund.getRefundId() from createRefund");
        return retrying("getRefund", () -> send("GET", path, "", "", "").readRefund());
    }

    /**
     * Lists the refunds of a payment, with the refunded and the refundable amount.
     * {@code PAYMENT_NOT_FOUND} means no payment of the kind your key refunds with this id. A
     * terminal key can call it, like the other two refund methods.
     */
    public RefundList listRefunds(String transactionId) {
        String path = PAYMENTS_PATH + "/" + normalizeTransactionId(transactionId) + "/refunds";
        return retrying("listRefunds", () -> send("GET", path, "", "", "").readRefundList());
    }

    // ---------------------------------------------------------------- terminal payments

    /**
     * Starts a card payment on one of your terminals from your register. Answers the new payment,
     * status {@code pending} (HTTP 201), or the same payment on a replay (HTTP 200). Nothing is
     * charged yet: the Dominaite POS app on the terminal has 90 seconds to take the request, then
     * the customer pays on the terminal. Follow it with {@link #waitForTerminalPayment(String)}.
     *
     * <p>It needs a terminal key (scope {@code terminal-payments}). The idempotency key is
     * required and signed: derive it from your sale (the receipt or basket id) and its attempt
     * number, never at random per call. A retry of the same attempt (network error, 5xx) sends the
     * same key. A new attempt uses the next number. The same key with the same body answers the
     * same payment and never starts a second one, so the client retries this call after a network failure or a 5xx without a code of the route.
     * The one exception is {@code IDENTITY_UNAVAILABLE} (503): it is the route's own answer and
     * is never sent again, and a new attempt needs a new key. A new key always starts a new
     * payment.
     *
     * @param request the sale; the idempotency key is required
     * @return the new payment
     * @throws TerminalPaymentException when the gateway answered with a code: {@code TERMINAL_BUSY}
     *     (409, retryable with the SAME key), {@code TERMINAL_NOT_FOUND},
     *     {@code TERMINAL_NOT_IN_POS_MODE}, {@code TERMINAL_PAYMENT_CURRENCY_MISMATCH},
     *     {@code IDEMPOTENCY_KEY_REUSED}, and {@code TERMINAL_PAYMENT_NO_DEVICE},
     *     {@code TERMINAL_PAYMENT_MULTIPLE_DEVICES}, {@code TERMINAL_PAYMENT_DEVICE_OFFLINE} or
     *     {@code IDENTITY_UNAVAILABLE}, where the request was cancelled and a retry needs a NEW key
     * @throws PermissionException 403 {@code TERMINAL_PAYMENTS_NOT_ENABLED}, or
     *     {@link InsufficientScopeException} for a key without the scope
     */
    public TerminalPayment createTerminalPayment(TerminalPaymentRequest request) {
        Objects.requireNonNull(request, "request");
        String key = IdempotencyKeys.validate(request.getIdempotencyKey());
        validateTerminalPayment(request);
        String body = Json.body(request, request.getExtra());

        // IDENTITY_UNAVAILABLE on a 503 is the route's own answer: the request was cancelled and a
        // retry needs a new key, so it is a TerminalPaymentException and the client never retries
        // it. SERVICE_UNAVAILABLE on a 503 is a TransportException, retried with the same key.
        return retrying("createTerminalPayment", () -> withKey(key, () ->
            send("POST", TERMINAL_PAYMENTS_PATH, "", body, key).readTerminalPayment()));
    }

    /**
     * Reads one terminal payment at once. Only a read carries
     * {@link TerminalPayment#getTransaction()}, the linked payment record, and only once it is
     * linked. The status is an open string: an unrecognised one comes back as it was sent.
     *
     * @param id the id {@link #createTerminalPayment} returned
     * @throws TerminalPaymentException {@code TERMINAL_PAYMENT_NOT_FOUND} (404) for an id that is
     *     not yours, or at another location than your key's
     */
    public TerminalPayment getTerminalPayment(String id) {
        String path = terminalPaymentPath(id);
        // A GET signs the path WITHOUT the query string, an EMPTY idempotency key and an EMPTY body.
        return retrying("getTerminalPayment", () -> send("GET", path, "", "", "").readTerminalPayment());
    }

    /**
     * Reads one terminal payment and holds the answer for up to {@code waitSeconds} until the
     * status is final. The answer comes early when the status changes, and otherwise with the
     * status as it is when the wait ends. This call is not cut by a small client
     * {@link Builder#timeout}: it waits at least {@code waitSeconds} plus 10 seconds.
     *
     * @param id the id {@link #createTerminalPayment} returned
     * @param waitSeconds a whole number from 0 to {@link #TERMINAL_PAYMENT_MAX_WAIT_SECONDS}
     * @throws ValidationException when {@code waitSeconds} is outside that range
     * @see #getTerminalPayment(String)
     */
    public TerminalPayment getTerminalPayment(String id, int waitSeconds) {
        String path = terminalPaymentPath(id);
        if (waitSeconds < 0 || waitSeconds > TERMINAL_PAYMENT_MAX_WAIT_SECONDS) {
            throw new ValidationException(
                "waitSeconds must be a whole number from 0 to " + TERMINAL_PAYMENT_MAX_WAIT_SECONDS);
        }
        String query = "waitSeconds=" + waitSeconds;
        Duration longPoll = Duration.ofSeconds(waitSeconds).plus(LONG_POLL_MARGIN);
        Duration callTimeout = longPoll.compareTo(timeout) > 0 ? longPoll : timeout;
        return retrying("getTerminalPayment", () ->
            send("GET", path, query, "", "", callTimeout).readTerminalPayment());
    }

    /** {@link #waitForTerminalPayment(String, Duration)} with {@link #DEFAULT_TERMINAL_PAYMENT_WAIT}. */
    public TerminalPayment waitForTerminalPayment(String id) {
        return waitForTerminalPayment(id, DEFAULT_TERMINAL_PAYMENT_WAIT);
    }

    /**
     * Reads a terminal payment with the long poll, again and again, until its status is one of
     * {@link TerminalPaymentStatuses#FINAL}, and returns that payment.
     *
     * <p>A final status is a result, never an exception: {@code approved}, {@code declined},
     * {@code cancelled}, {@code expired} and {@code unknown} all return. {@code unknown} means the
     * terminal may have charged the card and we do not know yet. Do not charge the customer again
     * by any other way (another request, another terminal, cash) until you know. It can still
     * move to {@code approved} or {@code declined}: read it again later with
     * {@link #getTerminalPayment(String)}.
     *
     * <p>The limit is checked between reads, so one read can run past it: a long poll holds up to
     * 25 seconds, and the client's retries on a network error or a 5xx add more. If the limit
     * passes first, the last payment read is returned with a status that is not final: check
     * {@link TerminalPayment#isFinal()} before you act on it. A status this SDK does not know
     * counts as not final.
     *
     * <p>An exception thrown here does not mean the payment failed: it may still be live on the
     * terminal. Read it again, and never start a second one for the sale. An interrupt of the
     * calling thread restores the interrupt flag and throws a {@link TransportException}.
     *
     * @param id the id {@link #createTerminalPayment} returned
     * @param giveUpAfter the overall limit, 0 or more. Zero reads once. It is checked between
     *     reads, so one read can run past it
     * @return the payment with a final status, or the last payment read when the limit passed
     */
    public TerminalPayment waitForTerminalPayment(String id, Duration giveUpAfter) {
        String normalized = normalizeUuid(id, TERMINAL_PAYMENT_ID_MESSAGE);
        if (giveUpAfter == null || giveUpAfter.isNegative()) {
            throw new ValidationException("giveUpAfter must be a duration of 0 or more");
        }
        Duration limit = giveUpAfter.compareTo(LONGEST_WAIT) > 0 ? LONGEST_WAIT : giveUpAfter;
        long deadline = nanoTime.getAsLong() + limit.toNanos();
        while (true) {
            long started = nanoTime.getAsLong();
            long remainingNanos = Math.max(0, deadline - started);
            long remainingSeconds = (remainingNanos + 999_999_999L) / 1_000_000_000L;
            int waitSeconds = (int) Math.min(TERMINAL_PAYMENT_MAX_WAIT_SECONDS, remainingSeconds);
            TerminalPayment payment = getTerminalPayment(normalized, waitSeconds);
            long now = nanoTime.getAsLong();
            if (payment.isFinal() || now - deadline >= 0) {
                return payment;
            }
            // A read that came back at once without a final status must not turn into a tight loop.
            long tookNanos = now - started;
            if (tookNanos < TERMINAL_PAYMENT_MIN_POLL.toNanos()) {
                pause(Duration.ofNanos(Math.min(TERMINAL_PAYMENT_MIN_POLL.toNanos(), deadline - now)));
            }
        }
    }

    // ---------------------------------------------------------------- plans

    /** Creates a subscription plan. The idempotency key is required. */
    public Plan createPlan(CreatePlanRequest request) {
        Objects.requireNonNull(request, "request");
        String key = IdempotencyKeys.validate(request.getIdempotencyKey());
        // An unset amount is 0, which the gateway refuses. Fail before sending.
        if (request.getAmount() <= 0) {
            throw new ValidationException("amount must be a positive integer in MINOR units (e.g. 999 for 9.99 EUR)");
        }
        String body = Json.body(request, request.getExtra());
        return retrying("createPlan", () -> withKey(key, () -> {
            Reply reply = send("POST", PLANS_PATH, "", body, key);
            return reply.read(reply.readObject("plan"), Plan.class, "plan");
        }));
    }

    /** Lists your plans. */
    public List<Plan> listPlans() {
        return retrying("listPlans", () -> {
            Reply reply = send("GET", PLANS_PATH, "", "", "");
            return reply.readList(reply.readArray("plan list"), Plan.class, "plan");
        });
    }

    /** Reads one plan. */
    public Plan getPlan(String planId) {
        String path = planPath(planId);
        return retrying("getPlan", () -> {
            Reply reply = send("GET", path, "", "", "");
            return reply.read(reply.readObject("plan"), Plan.class, "plan");
        });
    }

    /**
     * Changes a plan's name, trial days or cancel URL. The gateway takes no idempotency key on
     * PATCH, so the SDK signs an empty one and sends no header.
     */
    public Plan updatePlan(String planId, UpdatePlanRequest request) {
        Objects.requireNonNull(request, "request");
        String path = planPath(planId);
        String body = Json.body(request, request.getExtra());
        if ("{}".equals(body)) {
            throw new ValidationException("Set at least one of name, trialDays or cancelUrl");
        }
        Reply reply = send("PATCH", path, "", body, "");
        return reply.read(reply.readObject("plan"), Plan.class, "plan");
    }

    /** Archives a plan. Agreements on it keep running. */
    public void deletePlan(String planId) {
        send("DELETE", planPath(planId), "", "", "").readNothing();
    }

    // ---------------------------------------------------------------- agreements

    /** Creates a subscription agreement for one payer. The idempotency key is required. */
    public Agreement createAgreement(CreateAgreementRequest request) {
        Objects.requireNonNull(request, "request");
        String key = IdempotencyKeys.validate(request.getIdempotencyKey());
        String body = Json.body(request, request.getExtra());
        return retrying("createAgreement", () -> withKey(key, () -> {
            Reply reply = send("POST", AGREEMENTS_PATH, "", body, key);
            return reply.read(reply.readObject("agreement"), Agreement.class, "agreement");
        }));
    }

    /** Reads one agreement. */
    public Agreement getAgreement(String agreementId) {
        String path = agreementPath(agreementId);
        return retrying("getAgreement", () -> {
            Reply reply = send("GET", path, "", "", "");
            return reply.read(reply.readObject("agreement"), Agreement.class, "agreement");
        });
    }

    /** Cancels an agreement. No charge runs after this. */
    public void cancelAgreement(String agreementId) {
        send("DELETE", agreementPath(agreementId), "", "", "").readNothing();
    }

    // ---------------------------------------------------------------- webhook endpoints

    /**
     * Registers a webhook endpoint. Needs the {@code webhooks:manage} scope. The answer is the
     * only place the signing secret appears: store it.
     *
     * <p>The client never retries this call. A replay of a create that already succeeded
     * answers without the secret, so an automatic retry could lose it. On a
     * {@link TransportException}, retry with the same key. If the answer has no secret
     * ({@link WebhookEndpoint#getSecret()} is null), delete that endpoint and create it again
     * with a new key.
     */
    public WebhookEndpoint createWebhookEndpoint(CreateWebhookEndpointRequest request) {
        Objects.requireNonNull(request, "request");
        String key = IdempotencyKeys.validate(request.getIdempotencyKey());
        String body = Json.body(request, request.getExtra());
        return withKey(key, () -> {
            Reply reply = send("POST", WEBHOOKS_PATH, "", body, key);
            return reply.read(reply.readObject("webhook endpoint"), WebhookEndpoint.class, "webhook endpoint");
        });
    }

    /** Lists your webhook endpoints. Needs the {@code webhooks:manage} scope. */
    public List<WebhookEndpoint> listWebhookEndpoints() {
        return retrying("listWebhookEndpoints", () -> {
            Reply reply = send("GET", WEBHOOKS_PATH, "", "", "");
            return reply.readList(reply.readArray("webhook endpoint list"), WebhookEndpoint.class, "webhook endpoint");
        });
    }

    /** Deletes a webhook endpoint. Needs the {@code webhooks:manage} scope. */
    public void deleteWebhookEndpoint(String webhookId) {
        String id = normalizeUuid(webhookId,
            "webhookId must be the WebhookEndpoint.getId() from createWebhookEndpoint or listWebhookEndpoints");
        send("DELETE", WEBHOOKS_PATH + "/" + id, "", "", "").readNothing();
    }

    // ---------------------------------------------------------------- transactions

    /**
     * Lists your online payments in a time window, oldest first, one page at a time. Needs the
     * {@code transactions:read} scope. The query is in the URL only: the signed path is
     * {@code /merchant-api/transactions} without it.
     *
     * @param request the window, the filters and the cursor
     * @return one page; {@link TransactionPage#getNextCursor()} is null on the last page
     */
    public TransactionPage listTransactions(ListTransactionsRequest request) {
        Objects.requireNonNull(request, "request");
        if (request.getFrom() == null || request.getTo() == null) {
            throw new ValidationException("from and to are required: ISO 8601 UTC, e.g. 2026-10-01T00:00:00Z");
        }
        String query = transactionQuery(request);
        return retrying("listTransactions", () -> {
            Reply reply = send("GET", TRANSACTIONS_PATH, query, "", "");
            JsonNode data = reply.readObject("transaction page");
            TransactionPage page = reply.read(data, TransactionPage.class, "transaction page");
            JsonNode items = data.get("items");
            if (items != null && items.isArray()) {
                List<TransactionItem> rows = page.getItems();
                for (int i = 0; i < rows.size(); i++) {
                    rows.get(i).setRaw(items.get(i));
                }
            }
            return page;
        });
    }

    static String transactionQuery(ListTransactionsRequest request) {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("from", Json.formatInstant(request.getFrom()));
        parameters.put("to", Json.formatInstant(request.getTo()));
        if (request.getSettledFrom() != null) {
            parameters.put("settledFrom", request.getSettledFrom().format(DateTimeFormatter.ISO_LOCAL_DATE));
        }
        if (request.getSettledTo() != null) {
            parameters.put("settledTo", request.getSettledTo().format(DateTimeFormatter.ISO_LOCAL_DATE));
        }
        if (request.getStatus() != null) {
            parameters.put("status", request.getStatus());
        }
        if (request.getLimit() != null) {
            parameters.put("limit", request.getLimit().toString());
        }
        if (request.getCursor() != null) {
            parameters.put("cursor", request.getCursor());
        }
        for (Map.Entry<String, String> field : request.getExtra().entrySet()) {
            parameters.putIfAbsent(field.getKey(), field.getValue());
        }
        StringBuilder query = new StringBuilder();
        for (Map.Entry<String, String> parameter : parameters.entrySet()) {
            if (query.length() > 0) {
                query.append('&');
            }
            query.append(escape(parameter.getKey())).append('=').append(escape(parameter.getValue()));
        }
        return query.toString();
    }

    /** RFC 3986 percent-encoding: every byte but the unreserved characters. A space is %20. */
    static String escape(String value) {
        StringBuilder out = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~') {
                out.append((char) c);
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                    .append(Character.toUpperCase(Character.forDigit(c & 0x0f, 16)));
            }
        }
        return out.toString();
    }

    // ---------------------------------------------------------------- transport

    /**
     * Refuses a base URL that would put the signed request on the wire in clear text. Plain
     * {@code http://} is allowed only for localhost, 127.0.0.1 and ::1, for local mock servers.
     */
    private static void requireEncryptedTransport(String baseUrl) {
        URI uri;
        try {
            uri = new URI(baseUrl);
        } catch (URISyntaxException e) {
            throw new ValidationException("baseUrl is not a valid URL: " + baseUrl);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (scheme.equals("https")) {
            return;
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        if (scheme.equals("http") && (host.equals("localhost") || host.equals("127.0.0.1") || host.equals("::1"))) {
            return;
        }
        throw new ValidationException("baseUrl must use https:// (http:// is allowed only for localhost, "
            + "127.0.0.1 and ::1). Anywhere else it would send your key id, signature and request body "
            + "in clear text.");
    }

    private Reply send(String method, String path, String query, String body, String idempotencyKey) {
        return send(method, path, query, body, idempotencyKey, timeout);
    }

    /** One attempt. {@code callTimeout} replaces the client's timeout for this call only. */
    private Reply send(String method, String path, String query, String body, String idempotencyKey,
            Duration callTimeout) {
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        // The signed path is the canonical path only: never the base URL's own prefix, never
        // the query string.
        String signature = RequestSigner.sign(new SignatureInput(secret, timestamp, method, path, idempotencyKey, body));

        URI uri;
        try {
            uri = URI.create(query.isEmpty() ? baseUrl + path : baseUrl + path + "?" + query);
        } catch (IllegalArgumentException e) {
            throw new ValidationException("baseUrl is not a valid URL: " + baseUrl);
        }
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
            .timeout(callTimeout)
            // Some edges block requests without a real User-Agent, so always send one.
            .header("User-Agent", userAgent)
            .header("X-Api-Key-Id", keyId)
            .header("X-Timestamp", timestamp)
            .header("X-Signature", signature);
        // No Idempotency-Key header when the signature has an empty one.
        if (!idempotencyKey.isEmpty()) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        // The exact bytes that were hashed above. GET and DELETE send no body.
        if (!body.isEmpty()) {
            request.header("Content-Type", "application/json");
            request.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        } else {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        }

        HttpResponse<String> response;
        long started = System.nanoTime();
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException e) {
            diagnostics.request(method, path, null, System.nanoTime() - started, null, idempotencyKey);
            throw new TransportException(
                "The Dominaite API did not answer in time; retry with the same idempotency key.", null, null, e);
        } catch (IOException e) {
            diagnostics.request(method, path, null, System.nanoTime() - started, null, idempotencyKey);
            throw new TransportException("Could not reach the Dominaite API: " + e.getMessage(), null, null, e);
        } catch (InterruptedException e) {
            diagnostics.request(method, path, null, System.nanoTime() - started, null, idempotencyKey);
            Thread.currentThread().interrupt();
            throw new TransportException("The call to the Dominaite API was interrupted.", null, null, e);
        }

        int status = response.statusCode();
        // Every response, success or error, can carry the request id and the SDK notice.
        String headerRequestId = response.headers().firstValue(Diagnostics.REQUEST_ID_HEADER).orElse(null);
        diagnostics.request(method, path, status, System.nanoTime() - started, headerRequestId, idempotencyKey);
        diagnostics.notice(response.headers().firstValue(Diagnostics.NOTICE_HEADER).orElse(null));
        // The API never redirects. A 3xx is a hard error, never retried.
        if (status >= 300 && status < 400) {
            ApiException redirect = new ApiException(status, null,
                "The Dominaite API returned an unexpected redirect response; the Dominaite API never redirects.", null);
            redirect.setRequestId(Reply.headerValue(headerRequestId));
            throw redirect;
        }
        // A revoke answers 204 with no body, and no body is not a parse failure.
        if (status == 204) {
            return new Reply(status, Json.MAPPER.createObjectNode(), null, headerRequestId);
        }

        String raw = response.body() == null ? "" : response.body();
        // A 429 means the same thing whoever sent it, the API or an edge in front of it.
        if (status == 429) {
            Duration retryAfter = readRetryAfter(response.headers().firstValue("Retry-After").orElse(null));
            JsonNode envelope = tryParseObject(raw);
            Reply reply = new Reply(status, envelope != null ? envelope : Json.MAPPER.createObjectNode(), retryAfter,
                headerRequestId);
            throw reply.tag(reply.rejection());
        }

        JsonNode envelope = tryParseObject(raw);
        if (envelope == null) {
            DominaiteException unreadable = status >= 500
                ? new TransportException("The Dominaite API is unavailable (HTTP " + status
                    + "); retry with the same idempotency key.", status, null, null)
                : new ApiException(status, null, "The Dominaite API returned a non-JSON response.", null);
            unreadable.setRequestId(Reply.headerValue(headerRequestId));
            throw unreadable;
        }

        Reply reply = new Reply(status, envelope, null, headerRequestId);
        // Credentials and permissions are refused the same way on every route.
        if (status == 401 || status == 403) {
            throw reply.tag(reply.rejection());
        }
        return reply;
    }

    private static JsonNode tryParseObject(String raw) {
        try {
            JsonNode node = Json.MAPPER.readTree(raw);
            return node != null && node.isObject() ? node : null;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /** Retry-After is delta seconds or an HTTP date. A date in the past is zero. */
    static Duration readRetryAfter(String header) {
        if (header == null || header.trim().isEmpty()) {
            return null;
        }
        String value = header.trim();
        try {
            long seconds = Long.parseLong(value);
            return seconds < 0 ? null : Duration.ofSeconds(seconds);
        } catch (NumberFormatException notSeconds) {
            try {
                Duration wait = Duration.between(Instant.now(),
                    ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
                return wait.isNegative() ? Duration.ZERO : wait;
            } catch (DateTimeParseException notADate) {
                return null;
            }
        }
    }

    // ---------------------------------------------------------------- validation

    private static void validateMoney(long amount, String currency, String orderReference, boolean verifyOnly) {
        // The gateway refuses a verify-only session with any amount but 0: the platform sets
        // the verification amount.
        if (verifyOnly && amount != 0) {
            throw new ValidationException("Leave amount at 0 with verifyOnly: the platform sets the verification amount");
        }
        if (amount <= 0 && !verifyOnly) {
            throw new ValidationException("amount must be a positive integer in MINOR units (e.g. 2500 for 25.00 EUR)");
        }
        if (currency == null || currency.trim().isEmpty()) {
            throw new ValidationException("Missing required parameter: currency");
        }
        if (!CURRENCY.matcher(currency).matches()) {
            throw new ValidationException("currency must be a 3-letter upper case ISO 4217 code, e.g. EUR");
        }
        if (orderReference == null || orderReference.trim().isEmpty()) {
            throw new ValidationException("Missing required parameter: orderReference");
        }
        if (orderReference.length() > 100) {
            throw new ValidationException("orderReference must be at most 100 characters");
        }
    }

    private static String normalizeTransactionId(String transactionId) {
        return normalizeUuid(transactionId,
            "transactionId must be the payment UUID returned by createCheckoutSession or a charge");
    }

    private static final String TERMINAL_PAYMENT_ID_MESSAGE =
        "id must be the terminal payment id returned by createTerminalPayment";

    private static String terminalPaymentPath(String id) {
        // The gateway signs the id in lowercase hyphenated form.
        return TERMINAL_PAYMENTS_PATH + "/" + normalizeUuid(id, TERMINAL_PAYMENT_ID_MESSAGE);
    }

    private static void validateTerminalPayment(TerminalPaymentRequest request) {
        String tid = request.getTid();
        if (tid == null || tid.trim().isEmpty()) {
            throw new ValidationException("tid must be the terminal's TID, a non-empty string");
        }
        if (tid.codePointCount(0, tid.length()) > TERMINAL_PAYMENT_TID_MAX_CODE_POINTS) {
            throw new ValidationException("tid must be at most " + TERMINAL_PAYMENT_TID_MAX_CODE_POINTS + " characters");
        }
        if (request.getAmount() <= 0) {
            throw new ValidationException(
                "amount must be a positive integer in MINOR units (e.g. 2500 for 25.00 EUR)");
        }
        if (request.getCurrency() == null || !CURRENCY.matcher(request.getCurrency()).matches()) {
            throw new ValidationException("currency must be a three-letter uppercase ISO 4217 code, e.g. EUR");
        }
        String reference = request.getReference();
        if (reference != null
                && reference.codePointCount(0, reference.length()) > TERMINAL_PAYMENT_REFERENCE_MAX_CODE_POINTS) {
            throw new ValidationException(
                "reference must be at most " + TERMINAL_PAYMENT_REFERENCE_MAX_CODE_POINTS + " characters");
        }
    }

    private static String normalizeUuid(String value, String message) {
        String normalized = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        if (!UUID_TEXT.matcher(normalized).matches()) {
            throw new ValidationException(message);
        }
        return normalized;
    }

    private static String normalizePaymentMethodId(String paymentMethodId) {
        String id = normalizeHandle(paymentMethodId,
            "paymentMethodId must be the StoredPaymentMethod id from getStatus");
        // The gateway signs the lowercase public id, so an id typed in upper case would fail
        // the signature check.
        return PAYMENT_METHOD_ID.matcher(id).matches() ? id.toLowerCase(Locale.ROOT) : id;
    }

    private static String normalizeHandle(String id, String what) {
        String trimmed = id == null ? "" : id.trim();
        if (!ID_SEGMENT.matcher(trimmed).matches()) {
            throw new ValidationException(what + " (letters, digits, _ or -, at most 100 characters)");
        }
        return trimmed;
    }

    private static String planPath(String planId) {
        return PLANS_PATH + "/" + normalizeHandle(planId, "planId must be the Plan.getId() from createPlan");
    }

    private static String agreementPath(String agreementId) {
        return AGREEMENTS_PATH + "/"
            + normalizeHandle(agreementId, "agreementId must be the Agreement.getId() from createAgreement");
    }

    /**
     * True when a coded refusal belongs to the route's own error type. A 5xx belongs to it only
     * with one of the route's codes. A 5xx with a generic code, such as {@code INTERNAL_ERROR},
     * is a {@link TransportException} that keeps the code.
     */
    private static boolean ownsCode(int status, String code, List<String> routeCodes) {
        return status < 500 || routeCodes.contains(code);
    }

    /** Runs a step and stamps the idempotency key on any SDK error it throws. */
    private static <T> T withKey(String key, Step<T> step) {
        try {
            return step.run();
        } catch (DominaiteException error) {
            if (error.getIdempotencyKey() == null) {
                error.setIdempotencyKey(key);
            }
            throw error;
        }
    }

    // ---------------------------------------------------------------- retries

    private <T> T retrying(String method, Step<T> attempt) {
        return retrying(method, maxRetries, RETRY_BASE_DELAY, attempt);
    }

    /**
     * Runs one attempt, then up to {@code retries} more while the failure is retryable. Each
     * attempt sends the same path, idempotency key and body bytes, with a fresh timestamp and
     * signature.
     */
    private <T> T retrying(String method, int retries, Duration baseDelay, Step<T> attempt) {
        for (int retry = 0; ; retry++) {
            try {
                return attempt.run();
            } catch (DominaiteException error) {
                if (retry >= retries || !retries(error)) {
                    throw error;
                }
                diagnostics.retrying(method, error, retry + 2, retries + 1);
                sleep(backoff(retry, baseDelay, random.getAsDouble()), error);
            }
        }
    }

    /**
     * The failures the client retries: a transport failure (also a 5xx without a code of the
     * route) and {@code PAYMENT_PROCESSING_UNAVAILABLE}. Never a 429, and never a 5xx code the
     * route owns, such as {@code CHARGE_OUTCOME_UNKNOWN}.
     */
    static boolean retries(DominaiteException error) {
        if (error instanceof RateLimitedException) {
            return false;
        }
        return error instanceof TransportException || ErrorCodes.PAYMENT_PROCESSING_UNAVAILABLE.equals(error.getCode());
    }

    /**
     * Full jitter: a random wait from 0 up to {@code baseDelay * 2^retry}, and never more than
     * {@link #RETRY_MAX_DELAY}. {@code random} is in [0, 1).
     */
    static Duration backoff(int retry, Duration baseDelay, double random) {
        long ceiling = Math.max(0, baseDelay.toMillis());
        long cap = RETRY_MAX_DELAY.toMillis();
        for (int i = 0; i < retry && ceiling < cap; i++) {
            ceiling *= 2;
        }
        return Duration.ofMillis((long) (random * Math.min(ceiling, cap)));
    }

    /**
     * Waits before the next attempt. An interrupt restores the interrupt flag and throws a
     * {@link TransportException} caused by {@code failure}, with its status, code, idempotency
     * key and request id, so the caller can still retry with the same key.
     */
    private void sleep(Duration delay, DominaiteException failure) {
        try {
            sleeper.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            TransportException interrupted = new TransportException(
                "The retry wait was interrupted.",
                failure.getHttpStatus(), failure.getCode(), failure);
            interrupted.addSuppressed(e);
            interrupted.setIdempotencyKey(failure.getIdempotencyKey());
            interrupted.setRequestId(failure.getRequestId());
            throw interrupted;
        }
    }

    /**
     * Waits between two reads of the terminal payment wait. An interrupt restores the interrupt
     * flag and throws a {@link TransportException}: the payment may still be live on the terminal.
     */
    private void pause(Duration delay) {
        try {
            sleeper.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransportException("The wait for the terminal payment was interrupted. The payment may "
                + "still be live on the terminal: read it again, and never start a second one for the sale.",
                null, null, e);
        }
    }

    /** Waits between two attempts. Tests swap it for one that records the waits. */
    @FunctionalInterface
    interface Sleeper {
        void sleep(Duration delay) throws InterruptedException;
    }

    @FunctionalInterface
    private interface Step<T> {
        T run();
    }

    // ---------------------------------------------------------------- reply

    /** One parsed response: the status, the envelope, and the reads every route shares. */
    private static final class Reply {

        final int status;
        final JsonNode envelope;
        final Duration retryAfter;
        private final String requestId;

        Reply(int status, JsonNode envelope, Duration retryAfter, String headerRequestId) {
            this.status = status;
            this.envelope = envelope;
            this.retryAfter = retryAfter;
            // Production sends the request id only in the body. The header wins when both are there.
            String header = headerValue(headerRequestId);
            this.requestId = header != null ? header : Json.text(envelope.get("metadata"), "requestId");
        }

        static String headerValue(String header) {
            if (header == null || header.trim().isEmpty()) {
                return null;
            }
            return header.trim();
        }

        boolean success() {
            JsonNode success = envelope.get("success");
            return success != null && success.isBoolean() && success.asBoolean();
        }

        JsonNode data() {
            JsonNode data = envelope.get("data");
            return data != null && data.isObject() ? data : null;
        }

        /** The data object, or the envelope itself for the flat reads (ping, status). */
        JsonNode payload() {
            JsonNode data = data();
            return data != null ? data : envelope;
        }

        String errorCode() {
            String code = Json.text(envelope.get("error"), "code");
            return code != null ? code : Json.text(payload(), "errorCode");
        }

        String errorMessage() {
            String message = Json.text(envelope.get("error"), "message");
            return message != null ? message : Json.text(payload(), "errorMessage");
        }

        <E extends DominaiteException> E tag(E error) {
            error.setRequestId(requestId);
            return error;
        }

        void failOnError() {
            if (status >= 400) {
                throw tag(rejection());
            }
        }

        JsonNode readObject(String what) {
            failOnError();
            JsonNode data = data();
            if (data == null) {
                throw tag(new ApiException(status, null, "The Dominaite API answered without a " + what + " body.", envelope));
            }
            return data;
        }

        JsonNode readArray(String what) {
            failOnError();
            JsonNode data = envelope.get("data");
            if (data == null || !data.isArray()) {
                throw tag(new ApiException(status, null, "The Dominaite API answered without a " + what + " body.", envelope));
            }
            return data;
        }

        void readNothing() {
            failOnError();
        }

        <T> T read(JsonNode node, Class<T> type, String what) {
            T value;
            try {
                value = Json.MAPPER.treeToValue(node, type);
            } catch (JsonProcessingException | IllegalArgumentException e) {
                throw tag(new ApiException(status, null, "The Dominaite API returned an unexpected " + what + " response.", envelope));
            }
            if (value == null) {
                throw tag(new ApiException(status, null, "The Dominaite API returned an unexpected " + what + " response.", envelope));
            }
            setRaw(value, node);
            if (value instanceof ApiResult) {
                ((ApiResult) value).setRequestId(requestId);
            }
            return value;
        }

        <T> List<T> readList(JsonNode array, Class<T> type, String what) {
            List<T> items = new ArrayList<>();
            for (JsonNode item : array) {
                items.add(read(item, type, what));
            }
            return Collections.unmodifiableList(items);
        }

        PaymentMethodCharge charge() {
            JsonNode data = data();
            if (data == null || Json.text(data, "chargeId") == null) {
                return null;
            }
            return read(data, PaymentMethodCharge.class, "charge");
        }

        Refund readRefund() {
            if (status >= 400) {
                String code = errorCode();
                if (status < 500 && code != null) {
                    String message = errorMessage();
                    throw tag(new RefundException(status, code, message != null ? message : "The refund was refused.", envelope));
                }
                throw tag(rejection());
            }
            JsonNode data = data();
            if (data == null || Json.text(data, "refundId") == null) {
                throw tag(new ApiException(status, null, "The Dominaite API answered the refund without a refund body.", envelope));
            }
            return read(data, Refund.class, "refund");
        }

        RefundList readRefundList() {
            if (status >= 400) {
                String code = errorCode();
                if (status < 500 && code != null) {
                    String message = errorMessage();
                    throw tag(new RefundException(status, code, message != null ? message : "The refund list was refused.", envelope));
                }
                throw tag(rejection());
            }
            JsonNode data = data();
            JsonNode refunds = data == null ? null : data.get("refunds");
            if (refunds == null || !refunds.isArray()) {
                throw tag(new ApiException(status, null,
                    "The Dominaite API answered the refund list without a refund list body.", envelope));
            }
            RefundList list = read(data, RefundList.class, "refund list");
            for (int i = 0; i < list.getRefunds().size(); i++) {
                list.getRefunds().get(i).setRaw(refunds.get(i));
                list.getRefunds().get(i).setRequestId(requestId);
            }
            return list;
        }

        TerminalPayment readTerminalPayment() {
            if (status >= 400) {
                String code = errorCode();
                // A coded 4xx of the route, and IDENTITY_UNAVAILABLE on its own 503. Any other 5xx
                // is a TransportException the client retries (SERVICE_UNAVAILABLE), and a 404 with
                // no code (terminal payments switched off for the platform) is a plain ApiException.
                if (code != null && ErrorCodes.TERMINAL_PAYMENT.contains(code)
                        && (status < 500 || ErrorCodes.IDENTITY_UNAVAILABLE.equals(code))) {
                    String message = errorMessage();
                    throw tag(new TerminalPaymentException(status, code,
                        message != null ? message : "The terminal payment request was refused.", envelope));
                }
                throw tag(rejection());
            }
            JsonNode data = data();
            if (data == null || Json.text(data, "id") == null || Json.text(data, "status") == null) {
                throw tag(new ApiException(status, null,
                    "The Dominaite API answered the terminal payment without a payment body.", envelope));
            }
            return read(data, TerminalPayment.class, "terminal payment");
        }

        StorefrontException storefrontRefusal() {
            String code = errorCode();
            if (code == null || !ErrorCodes.STOREFRONT.contains(code)) {
                return null;
            }
            String message = errorMessage();
            return new StorefrontException(status, code,
                message != null ? message : "The storefront refused the checkout session.",
                Json.text(payload(), "transactionId"), envelope);
        }

        DominaiteException rejection() {
            String code = errorCode();
            String message = errorMessage();
            DominaiteException error;
            if (status >= 500) {
                error = new TransportException("The Dominaite API is unavailable (HTTP " + status
                    + "); retry with the same idempotency key.", status, code, null);
            } else if (status == 401) {
                error = new AuthenticationException(
                    code != null ? code : "UNAUTHORIZED",
                    message != null ? message : "Authentication failed - check your key id, secret, and server clock.",
                    status);
            } else if (status == 403) {
                error = forbidden(code, message);
            } else if (status == 429) {
                error = new RateLimitedException(code,
                    message != null ? message : "Too many requests (HTTP 429). Wait, then retry with the same idempotency key.",
                    retryAfter);
            } else {
                error = new ApiException(status, code, message != null ? message : "Request rejected", envelope);
            }
            return tag(error);
        }

        private static PermissionException forbidden(String code, String message) {
            if (ErrorCodes.INSUFFICIENT_SCOPE.equals(code)) {
                String text = message != null ? message : "This API key does not have the scope this route requires";
                while (text.endsWith(".")) {
                    text = text.substring(0, text.length() - 1);
                }
                return new InsufficientScopeException(text + ". Use an API key that has this scope.");
            }
            if (ErrorCodes.VERIFY_ONLY_NOT_ENABLED.equals(code)) {
                return new PermissionException(code, "Verify-only sessions are not enabled for this account. "
                    + "We switch it on for your account. Contact Dominaite support to ask for it.");
            }
            if (ErrorCodes.TERMINAL_PAYMENTS_NOT_ENABLED.equals(code)) {
                return new PermissionException(code, "Terminal payments are not switched on for the terminal's "
                    + "location. Nothing was created. An Owner or Admin of your account switches them on in "
                    + "the location's settings.");
            }
            return new PermissionException(code != null ? code : "FORBIDDEN",
                message != null ? message : "This API key is not allowed to make this call (HTTP 403).");
        }

        private static void setRaw(Object value, JsonNode node) {
            if (value instanceof PingResponse) {
                ((PingResponse) value).setRaw(node);
            } else if (value instanceof IntegrationContract) {
                ((IntegrationContract) value).setRaw(node);
            } else if (value instanceof CheckoutSession) {
                ((CheckoutSession) value).setRaw(node);
            } else if (value instanceof CheckoutStatus) {
                ((CheckoutStatus) value).setRaw(node);
            } else if (value instanceof PaymentMethodCharge) {
                ((PaymentMethodCharge) value).setRaw(node);
            } else if (value instanceof Refund) {
                ((Refund) value).setRaw(node);
            } else if (value instanceof RefundList) {
                ((RefundList) value).setRaw(node);
            } else if (value instanceof TerminalPayment) {
                ((TerminalPayment) value).setRaw(node);
            } else if (value instanceof Plan) {
                ((Plan) value).setRaw(node);
            } else if (value instanceof Agreement) {
                ((Agreement) value).setRaw(node);
            } else if (value instanceof WebhookEndpoint) {
                ((WebhookEndpoint) value).setRaw(node);
            } else if (value instanceof TransactionPage) {
                ((TransactionPage) value).setRaw(node);
            }
        }
    }

    // ---------------------------------------------------------------- builder

    /** Builds a {@link DominaiteClient}. keyId, secret and baseUrl are required. */
    public static final class Builder {

        private String keyId;
        private String secret;
        private String baseUrl;
        private Duration timeout = DEFAULT_TIMEOUT;
        private String userAgentSuffix;
        private HttpClient httpClient;
        private Consumer<String> onWarning;
        private Consumer<String> onDebug;
        private int maxRetries = DEFAULT_MAX_RETRIES;
        private Sleeper sleeper;
        private DoubleSupplier random;
        private LongSupplier nanoTime;

        private Builder() {
        }

        /** Your API key id ({@code dmk_...}). */
        public Builder keyId(String keyId) {
            this.keyId = keyId;
            return this;
        }

        /** Your API secret ({@code dms_...}). Server-side only. */
        public Builder secret(String secret) {
            this.secret = secret;
            return this;
        }

        /**
         * The API to call: {@link #SANDBOX_BASE_URL}, {@link #PRODUCTION_BASE_URL} or your own
         * value. Required: {@link Builder#build()} throws {@link ValidationException} when it is
         * null, empty or blank. It must be {@code https://}; {@code http://} is accepted only for
         * localhost, 127.0.0.1 and ::1. Trailing slashes are trimmed. The base URL's own prefix
         * is never part of the signed path.
         */
        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /**
         * Receives the SDK's warnings: a deprecation notice from the API (once per distinct
         * notice), each automatic retry, and a ping clock skew over 60 seconds. Without a hook they go to {@code System.getLogger("com.dominaite.merchant")}
         * at WARNING. An exception from the hook is dropped, never thrown at the caller.
         */
        public Builder onWarning(Consumer<String> onWarning) {
            this.onWarning = onWarning;
            return this;
        }

        /**
         * Switches the debug log on: one line per HTTP request with the method, the path, the
         * status, the time in milliseconds, the {@code Dominaite-Request-Id} response header and
         * the idempotency key. Off when unset. A line never holds the secret, the signature, a
         * cashier token or a body. An exception from the hook is dropped.
         */
        public Builder onDebug(Consumer<String> onDebug) {
            this.onDebug = onDebug;
            return this;
        }

        /**
         * The timeout of one attempt. Defaults to 45 seconds. With retries, a call can take up
         * to {@code (maxRetries + 1) x timeout}, plus the waits between the attempts.
         */
        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        /**
         * How many times the client retries a failed call after the first attempt. Defaults to
         * {@link #DEFAULT_MAX_RETRIES}; 0 sends every call once. The client retries GET calls
         * and POST calls with an idempotency key, never webhook endpoint create, PATCH or
         * DELETE. It retries transport failures (a timeout, a network error, a 5xx without a code
         * of the route) and {@code PAYMENT_PROCESSING_UNAVAILABLE}, never a 429. Every attempt reuses the idempotency key. The wait before retry
         * {@code n} (from 0) is random between 0 and {@code 500 ms x 2^n}, at most 8 seconds.
         * A negative value fails {@link #build()} with {@link ValidationException}.
         */
        public Builder maxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        Builder sleeper(Sleeper sleeper) {
            this.sleeper = sleeper;
            return this;
        }

        Builder random(DoubleSupplier random) {
            this.random = random;
            return this;
        }

        /** The clock of the limit of {@link DominaiteClient#waitForTerminalPayment}. Tests swap it. */
        Builder nanoTime(LongSupplier nanoTime) {
            this.nanoTime = nanoTime;
            return this;
        }

        /**
         * Appended to the User-Agent after one space. It helps Dominaite support find your calls
         * in the logs. Trimmed; blank means none. A control character fails {@link #build()} with
         * {@link ValidationException}.
         */
        public Builder userAgentSuffix(String userAgentSuffix) {
            this.userAgentSuffix = userAgentSuffix;
            return this;
        }

        /**
         * Your own HttpClient, for a proxy or an executor of your own. Build it with
         * {@code followRedirects(HttpClient.Redirect.NEVER)}: a client that follows a 3xx
         * replays your signed request at whatever host the redirect names.
         */
        public Builder httpClient(HttpClient httpClient) {
            this.httpClient = httpClient;
            return this;
        }

        public DominaiteClient build() {
            return new DominaiteClient(this);
        }
    }
}

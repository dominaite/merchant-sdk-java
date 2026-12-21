package com.dominaite.merchant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Register payments: create, read and the wait helper, against a local mock and the vendored
 * {@code terminalPayments} block of the contract.
 */
class TerminalPaymentTest {

    static final String ID = "3f2b8c1e-9a4d-4e6f-8b7a-1c2d3e4f5a6b";
    static final String SALE_KEY = "terminal-receipt-1042-10100-EUR";
    static final String PENDING = payment("pending");

    static String payment(String status) {
        return "{\"id\":\"" + ID + "\",\"status\":\"" + status + "\",\"tid\":\"T0001234\",\"amount\":10100,"
            + "\"currency\":\"EUR\",\"reference\":\"receipt-1042\",\"terminalReference\":\"TP0123456789ABCDEF\","
            + "\"createdAt\":\"2026-12-01T10:00:00Z\",\"expiresAt\":\"2026-12-01T10:01:30Z\"}";
    }

    static TerminalPaymentRequest sale() {
        return TerminalPaymentRequest.builder().tid("T0001234").amount(10100).currency("EUR")
            .reference("receipt-1042").idempotencyKey(SALE_KEY).build();
    }

    static JsonNode contract() throws IOException {
        return ContractTest.fixture("terminal-payments-contract.json");
    }

    private final List<Duration> waits = Collections.synchronizedList(new ArrayList<>());

    // create

    @Test
    void createPostsTheSaleToThePathWithASignedIdempotencyKey() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondData(201, PENDING);

            TerminalPayment created = server.client().createTerminalPayment(sale());

            assertEquals(ID, created.getId());
            assertEquals("pending", created.getStatus());
            assertEquals(1, server.requests().size());
            MockServer.Recorded sent = server.last();
            assertEquals("POST", sent.method);
            assertEquals(contract().get("createPath").asText(), sent.canonicalPath());
            assertEquals(DominaiteClient.TERMINAL_PAYMENTS_PATH, sent.canonicalPath());
            assertEquals("{\"tid\":\"T0001234\",\"amount\":10100,\"currency\":\"EUR\",\"reference\":\"receipt-1042\"}",
                sent.body);
            assertEquals(SALE_KEY, sent.header("Idempotency-Key"));
            assertEquals(sent.expectedSignature(), sent.header("X-Signature"));
        }
    }

    @Test
    void aReplayOfTheSameKeyAnswersTheSamePaymentWithTheSameBytes() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondData(201, PENDING).respondData(200, PENDING);
            DominaiteClient client = server.client();

            TerminalPayment first = client.createTerminalPayment(sale());
            TerminalPayment replay = client.createTerminalPayment(sale());

            assertEquals(first.getId(), replay.getId());
            assertEquals(server.requests().get(0).body, server.requests().get(1).body);
            assertEquals(SALE_KEY, server.requests().get(1).header("Idempotency-Key"));
        }
    }

    @Test
    void aCancelledPaymentExposesItsCancelReasonOnCreateReplayAndRead() throws Exception {
        String cancelled = "{\"id\":\"" + ID + "\",\"status\":\"cancelled\",\"tid\":\"T0001234\","
            + "\"amount\":10100,\"currency\":\"EUR\",\"terminalReference\":\"TP0123456789ABCDEF\","
            + "\"createdAt\":\"2026-12-01T10:00:00Z\",\"expiresAt\":\"2026-12-01T10:01:30Z\","
            + "\"cancelReason\":\"TERMINAL_PAYMENT_DEVICE_OFFLINE\"}";
        try (MockServer server = new MockServer()) {
            server.respondData(201, cancelled).respondData(200, cancelled).respondData(200, cancelled)
                .respondData(200, payment("pending"))
                .respondData(200, cancelled.replace("TERMINAL_PAYMENT_DEVICE_OFFLINE", "SOMETHING_NEW"));
            DominaiteClient client = server.client();

            assertEquals("TERMINAL_PAYMENT_DEVICE_OFFLINE", client.createTerminalPayment(sale()).getCancelReason());
            TerminalPayment replay = client.createTerminalPayment(sale());
            assertEquals("TERMINAL_PAYMENT_DEVICE_OFFLINE", replay.getCancelReason());
            TerminalPayment read = client.getTerminalPayment(ID);
            assertEquals("TERMINAL_PAYMENT_DEVICE_OFFLINE", read.getCancelReason());
            assertTrue(read.isFinal());

            assertNull(client.getTerminalPayment(ID).getCancelReason());
            assertEquals("SOMETHING_NEW", client.getTerminalPayment(ID).getCancelReason());
        }
    }

    @Test
    void createReadsEveryFieldAndLeavesAbsentOnesNull() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondData(201, "{\"id\":\"" + ID + "\",\"status\":\"pending\",\"tid\":\"T1\",\"amount\":5,"
                + "\"currency\":\"HUF\",\"terminalReference\":\"TPX\",\"createdAt\":\"2026-12-01T10:00:00Z\","
                + "\"expiresAt\":\"2026-12-01T10:01:30Z\",\"futureField\":1}");

            TerminalPayment created = server.client().createTerminalPayment(sale());

            assertEquals(5, created.getAmount());
            assertEquals("HUF", created.getCurrency());
            assertEquals("TPX", created.getTerminalReference());
            assertEquals(Instant.parse("2026-12-01T10:01:30Z"), created.getExpiresAt());
            assertNull(created.getReference());
            assertNull(created.getClaimedAt());
            assertNull(created.getCompletedAt());
            assertNull(created.getResult());
            assertNull(created.getTransaction());
            assertNull(created.getCancelReason());
            assertEquals("req-ok", created.getRequestId());
            assertEquals(1, created.getRaw().get("futureField").asInt());
        }
    }

    @Test
    void createSendsNothingWhenTheRequestIsInvalid() throws Exception {
        try (MockServer server = new MockServer()) {
            DominaiteClient client = server.client();
            TerminalPaymentRequest.Builder ok = sale().toBuilder();

            assertThrows(ValidationException.class, () -> client.createTerminalPayment(ok.tid(" ").build()));
            assertThrows(ValidationException.class,
                () -> client.createTerminalPayment(ok.tid("x".repeat(51)).build()));
            assertThrows(ValidationException.class, () -> client.createTerminalPayment(ok.tid("T1").amount(0).build()));
            assertThrows(ValidationException.class,
                () -> client.createTerminalPayment(ok.amount(10100).currency("eur").build()));
            assertThrows(ValidationException.class,
                () -> client.createTerminalPayment(ok.currency("EUR").reference("r".repeat(65)).build()));
            assertThrows(ValidationException.class,
                () -> client.createTerminalPayment(ok.reference("r").idempotencyKey(null).build()));
            assertEquals(0, server.requests().size());
        }
    }

    // read

    @Test
    void readBuildsTheWaitSecondsQueryAndDoesNotSignIt() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondData(200, payment("claimed")).respondData(200, payment("claimed"));
            DominaiteClient client = server.client();

            // The id is signed in lowercase, whatever case the caller passes.
            client.getTerminalPayment(ID.toUpperCase(), 20);
            MockServer.Recorded long1 = server.last();
            assertEquals("GET", long1.method);
            assertEquals("waitSeconds=20", long1.query);
            assertEquals("/merchant-api/terminal-payments/" + ID, long1.canonicalPath());
            assertEquals("", long1.body);
            assertNull(long1.header("Idempotency-Key"));
            assertEquals(long1.expectedSignature(), long1.header("X-Signature"));

            client.getTerminalPayment(ID);
            assertNull(server.last().query);
            assertEquals(server.last().expectedSignature(), server.last().header("X-Signature"));
        }
    }

    @Test
    void readCarriesTheResultAndTheLinkedTransaction() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondData(200, "{\"id\":\"" + ID + "\",\"status\":\"approved\",\"tid\":\"T1\",\"amount\":10100,"
                + "\"currency\":\"EUR\",\"terminalReference\":\"TPX\",\"createdAt\":\"2026-12-01T10:00:00Z\","
                + "\"expiresAt\":\"2026-12-01T10:01:30Z\",\"claimedAt\":\"2026-12-01T10:00:05Z\","
                + "\"completedAt\":\"2026-12-01T10:00:40Z\",\"result\":{\"resultCode\":\"00\","
                + "\"authorizationCode\":\"A1\",\"maskedPan\":\"411111******1111\",\"cardScheme\":\"VISA\","
                + "\"terminalTransactionId\":\"tt-1\",\"message\":\"OK\"},\"transaction\":{\"id\":\"tx-1\","
                + "\"status\":\"succeeded\",\"linkedAt\":\"2026-12-01T10:00:41Z\"}}")
                .respondData(200, "{\"id\":\"" + ID + "\",\"status\":\"unknown\",\"result\":{}}");
            DominaiteClient client = server.client();

            TerminalPayment approved = client.getTerminalPayment(ID);

            assertTrue(approved.isApproved());
            assertTrue(approved.isFinal());
            assertEquals("VISA", approved.getResult().getCardScheme());
            assertEquals("411111******1111", approved.getResult().getMaskedPan());
            assertEquals("tx-1", approved.getTransaction().getId());
            assertEquals("succeeded", approved.getTransaction().getStatus());
            assertEquals(Instant.parse("2026-12-01T10:00:41Z"), approved.getTransaction().getLinkedAt());
            assertEquals(Instant.parse("2026-12-01T10:00:40Z"), approved.getCompletedAt());

            // An unknown the terminal never reported has an empty result, not none.
            TerminalPayment unknown = client.getTerminalPayment(ID);
            assertNotNull(unknown.getResult());
            assertNull(unknown.getResult().getCardScheme());
            assertNull(unknown.getTransaction());
        }
    }

    @Test
    void readRefusesABadIdOrWaitBeforeSendingAnything() throws Exception {
        try (MockServer server = new MockServer()) {
            DominaiteClient client = server.client();

            assertThrows(ValidationException.class, () -> client.getTerminalPayment("not-a-uuid"));
            assertThrows(ValidationException.class, () -> client.getTerminalPayment(null, 5));
            assertThrows(ValidationException.class, () -> client.getTerminalPayment(ID, 26));
            assertThrows(ValidationException.class, () -> client.getTerminalPayment(ID, -1));
            assertThrows(ValidationException.class, () -> client.waitForTerminalPayment(ID, Duration.ofSeconds(-1)));
            assertThrows(ValidationException.class, () -> client.waitForTerminalPayment("nope"));
            assertEquals(0, server.requests().size());
        }
    }

    @Test
    void theLongPollIsNotCutByASmallClientTimeout() throws Exception {
        try (MockServer server = new MockServer()) {
            // The client gives up after 300 ms, the server answers after 1.2 s.
            server.respondDataLate(1200, 200, payment("approved")).respondDataLate(1200, 200, payment("approved"));
            DominaiteClient client = server.builder().timeout(Duration.ofMillis(300)).maxRetries(0).build();

            assertEquals("approved", client.getTerminalPayment(ID, 1).getStatus());
            // A read without a wait keeps the client's timeout.
            assertThrows(TransportException.class, () -> client.getTerminalPayment(ID));
        }
    }

    // wait

    @Test
    void waitLoopsUntilAFinalStatusAndReturnsUnknownWithoutRaising() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondData(200, payment("pending")).respondData(200, payment("claimed"))
                .respondData(200, payment("unknown"));

            TerminalPayment result = server.client().waitForTerminalPayment(ID);

            assertEquals("unknown", result.getStatus());
            assertTrue(result.isFinal());
            assertEquals(3, server.requests().size());
            for (MockServer.Recorded read : server.requests()) {
                assertEquals("waitSeconds=25", read.query);
            }
        }
    }

    @Test
    void everyFinalStatusEndsTheWaitAsAResult() throws Exception {
        for (String status : TerminalPaymentStatuses.FINAL) {
            try (MockServer server = new MockServer()) {
                server.respondData(200, payment(status));

                assertEquals(status, server.client().waitForTerminalPayment(ID).getStatus());
                assertEquals(1, server.requests().size(), status);
            }
        }
    }

    @Test
    void waitStopsAtItsLimitAndReturnsTheLastPaymentRead() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondData(200, payment("claimed")).respondData(200, payment("claimed"))
                .respondData(200, payment("claimed")).respondData(200, payment("approved"));
            // Every look at the clock moves it by 10 seconds.
            long[] clock = {0};
            DominaiteClient client = server.builder().nanoTime(() -> clock[0] += 10_000_000_000L).build();

            TerminalPayment last = client.waitForTerminalPayment(ID, Duration.ofSeconds(50));

            assertEquals("claimed", last.getStatus());
            assertFalse(last.isFinal());
            // The limit shrinks the long poll, and a limit that has passed still reads once more.
            List<String> queries = new ArrayList<>();
            server.requests().forEach(read -> queries.add(read.query));
            assertEquals(List.of("waitSeconds=25", "waitSeconds=20", "waitSeconds=0"), queries);
        }
    }

    @Test
    void aLimitOfZeroReadsOnce() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondData(200, payment("pending"));

            assertEquals("pending", server.client().waitForTerminalPayment(ID, Duration.ZERO).getStatus());
            assertEquals(1, server.requests().size());
            assertEquals("waitSeconds=0", server.last().query);
        }
    }

    @Test
    void aReadThatReturnsAtOnceIsFollowedByAShortPause() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondData(200, payment("pending")).respondData(200, payment("claimed"))
                .respondData(200, payment("declined"));
            // A clock that never moves: every read looks instant.
            DominaiteClient client = server.builder().nanoTime(() -> 0L).sleeper(waits::add).build();

            assertEquals("declined", client.waitForTerminalPayment(ID).getStatus());
            assertEquals(List.of(Duration.ofSeconds(1), Duration.ofSeconds(1)), waits);
        }
    }

    @Test
    void aReadThatFailsInTheMiddlePropagatesItsError() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondData(200, payment("claimed"))
                .respondError(404, "TERMINAL_PAYMENT_NOT_FOUND", "No such payment");

            TerminalPaymentException error = assertThrows(TerminalPaymentException.class,
                () -> server.client().waitForTerminalPayment(ID));

            assertEquals(ErrorCodes.TERMINAL_PAYMENT_NOT_FOUND, error.getCode());
            assertEquals(Integer.valueOf(404), error.getHttpStatus());
        }
    }

    @Test
    void anInterruptDuringThePauseIsNotSwallowed() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondData(200, payment("pending"));
            DominaiteClient client = server.builder().nanoTime(() -> 0L).sleeper(delay -> {
                throw new InterruptedException("stop");
            }).build();

            try {
                TransportException error = assertThrows(TransportException.class,
                    () -> client.waitForTerminalPayment(ID));
                assertTrue(error.getCause() instanceof InterruptedException);
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    void anInterruptDuringTheHttpCallRestoresTheFlagAndThrowsATransportException() throws Exception {
        try (MockServer server = new MockServer()) {
            DominaiteClient client = server.builder().maxRetries(0).build();

            // The blocking HTTP call sees the pending interrupt and stops at once.
            Thread.currentThread().interrupt();
            try {
                TransportException error = assertThrows(TransportException.class,
                    () -> client.waitForTerminalPayment(ID));
                assertTrue(error.getCause() instanceof InterruptedException);
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
    }

    // errors and retries

    @Test
    void aBusyTerminalSurfacesItsCodeAndIsSentOnce() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondError(409, "TERMINAL_BUSY", "Another request is on this terminal");

            TerminalPaymentException error = assertThrows(TerminalPaymentException.class,
                () -> server.client().createTerminalPayment(sale()));

            assertEquals(ErrorCodes.TERMINAL_BUSY, error.getCode());
            assertEquals(Integer.valueOf(409), error.getHttpStatus());
            assertTrue(error.isRetryable());
            assertEquals(SALE_KEY, error.getIdempotencyKey());
            assertEquals("req-123", error.getRequestId());
            assertEquals(1, server.requests().size());
        }
    }

    @Test
    void otherConflictsAreNotRetryable() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondError(409, "TERMINAL_PAYMENT_DEVICE_OFFLINE", "App offline");

            TerminalPaymentException error = assertThrows(TerminalPaymentException.class,
                () -> server.client().createTerminalPayment(sale()));

            assertFalse(error.isRetryable());
            assertEquals(1, server.requests().size());
        }
    }

    @Test
    void serviceUnavailableIsRetriedWithTheSameKeyAndBody() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondError(503, "SERVICE_UNAVAILABLE", "Try again").respondData(201, PENDING);

            TerminalPayment created = server.client().createTerminalPayment(sale());

            assertEquals(ID, created.getId());
            assertEquals(2, server.requests().size());
            assertEquals(server.requests().get(0).body, server.requests().get(1).body);
            assertEquals(SALE_KEY, server.requests().get(1).header("Idempotency-Key"));
            assertEquals(server.requests().get(1).expectedSignature(), server.requests().get(1).header("X-Signature"));
        }
    }

    @Test
    void identityUnavailableIsTheRoutesOwnAnswerAndIsNotRetried() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondError(503, "IDENTITY_UNAVAILABLE", "The terminal could not be reached");

            TerminalPaymentException error = assertThrows(TerminalPaymentException.class,
                () -> server.client().createTerminalPayment(sale()));

            assertEquals(ErrorCodes.IDENTITY_UNAVAILABLE, error.getCode());
            assertEquals(Integer.valueOf(503), error.getHttpStatus());
            assertFalse(error.isRetryable());
            assertEquals(1, server.requests().size());
        }
    }

    @Test
    void aSpecificCodeOfTheRouteOnA4xxIsATerminalPaymentException() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondError(422, "TERMINAL_PAYMENT_CURRENCY_MISMATCH", "The terminal takes HUF")
                .respondError(400, "INVALID_CURRENCY", "Unknown currency");
            DominaiteClient client = server.client();

            assertEquals(ErrorCodes.TERMINAL_PAYMENT_CURRENCY_MISMATCH,
                assertThrows(TerminalPaymentException.class, () -> client.createTerminalPayment(sale())).getCode());
            assertEquals(ErrorCodes.INVALID_CURRENCY,
                assertThrows(TerminalPaymentException.class, () -> client.createTerminalPayment(sale())).getCode());
        }
    }

    @Test
    void theTwo403CodesStayPermissionErrorsAndAPlain404StaysAnApiException() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondError(403, "TERMINAL_PAYMENTS_NOT_ENABLED", "off")
                .respondError(403, "INSUFFICIENT_SCOPE", "Needs terminal-payments")
                .respond(404, "{\"success\":false,\"error\":{\"message\":\"Not found\"}}");
            DominaiteClient client = server.client();

            PermissionException off = assertThrows(PermissionException.class, () -> client.createTerminalPayment(sale()));
            assertEquals(ErrorCodes.TERMINAL_PAYMENTS_NOT_ENABLED, off.getCode());
            assertTrue(off.getMessage().contains("Owner or Admin"), off.getMessage());

            assertTrue(assertThrows(PermissionException.class,
                () -> client.createTerminalPayment(sale())) instanceof InsufficientScopeException);

            ApiException off404 = assertThrows(ApiException.class, () -> client.createTerminalPayment(sale()));
            assertFalse(off404 instanceof TerminalPaymentException);
            assertNull(off404.getCode());
            assertEquals(Integer.valueOf(404), off404.getHttpStatus());
        }
    }

    // shapes

    @Test
    void anUnrecognisedStatusPassesThroughAndIsNotFinal() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondData(200, payment("teleported")).respondData(200, payment("teleported"));
            DominaiteClient client = server.client();

            TerminalPayment read = client.getTerminalPayment(ID);
            assertEquals("teleported", read.getStatus());
            assertFalse(read.isFinal());
            assertFalse(read.isApproved());
            assertFalse(TerminalPaymentStatuses.ALL.contains(read.getStatus()));

            // The wait helper stops at its limit with it, never raises.
            assertEquals("teleported", client.waitForTerminalPayment(ID, Duration.ZERO).getStatus());
        }
    }

    @Test
    void aMalformed2xxBodyIsAnApiExceptionLikeAMalformedRefund() throws Exception {
        try (MockServer server = new MockServer()) {
            server.respondData(201, "{\"id\":\"" + ID + "\"}")
                .respondData(201, "{\"status\":\"pending\"}")
                .respondData(201, "{\"id\":\"" + ID + "\",\"status\":7}")
                .respond(201, "{\"success\":true}")
                .respondData(201, "{\"id\":\"" + ID + "\",\"status\":\"pending\",\"amount\":\"ten\"}");
            DominaiteClient client = server.client();

            for (int i = 0; i < 5; i++) {
                ApiException error = assertThrows(ApiException.class, () -> client.createTerminalPayment(sale()));
                assertFalse(error instanceof TerminalPaymentException);
                assertEquals(Integer.valueOf(201), error.getHttpStatus());
            }
        }
    }

    @Test
    void theTerminalStatusesDoNotLeakIntoTheOnlinePaymentHelpers() {
        // cancelled is the one status of both vocabularies, with another meaning.
        assertTrue(TerminalPaymentStatuses.ALL.contains(TransactionStatuses.CANCELLED));
        for (String status : List.of("approved", "declined", "unknown", "expired", "claimed")) {
            assertFalse(TransactionStatuses.ALL.contains(status), status);
            assertFalse(ChargeStatuses.ALL.contains(status), status);
        }
    }

    // contract pins

    @Test
    void theConstantsMatchTheContractFixture() throws Exception {
        JsonNode contract = contract();
        List<String> statuses = new ArrayList<>();
        contract.get("statuses").forEach(entry -> statuses.add(entry.get("value").asText()));

        assertEquals(statuses, TerminalPaymentStatuses.ALL);
        assertEquals(ContractTest.strings(contract.get("finalStatuses")), TerminalPaymentStatuses.FINAL);
        assertEquals(ContractTest.codes(contract.get("outcomes")), ErrorCodes.TERMINAL_PAYMENT);
        assertEquals(contract.get("createPath").asText(), DominaiteClient.TERMINAL_PAYMENTS_PATH);
        assertEquals(contract.get("statusPathTemplate").asText(),
            DominaiteClient.TERMINAL_PAYMENTS_PATH + "/{id}");
        assertEquals(contract.get("maxWaitSeconds").asInt(), DominaiteClient.TERMINAL_PAYMENT_MAX_WAIT_SECONDS);
        assertEquals(201, contract.get("createSuccessHttpStatus").asInt());
        // 90 s for the app to take the request, 300 s for the result, and a margin.
        assertTrue(DominaiteClient.DEFAULT_TERMINAL_PAYMENT_WAIT.getSeconds()
            > contract.get("claimWindowSeconds").asInt() + contract.get("resultWindowSeconds").asInt());
    }

    @Test
    void everyOutcomeCodeIsAConstantOfTheSameName() throws Exception {
        for (String code : ContractTest.codes(contract().get("outcomes"))) {
            assertEquals(code, ErrorCodes.class.getField(code).get(null));
        }
    }
}

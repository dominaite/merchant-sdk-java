package com.dominaite.merchant;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * A terminal payment call was refused with a code from {@link ErrorCodes#TERMINAL_PAYMENT}.
 *
 * <p>Branch on {@link #getCode()}:
 * <ul>
 * <li>{@code TERMINAL_BUSY} (409, retryable): another request on this terminal is pending or
 * claimed. Nothing was created. Read your own earlier attempt instead of sending again, or retry
 * with the SAME key once the other request ended, for at most 390 seconds.</li>
 * <li>{@code TERMINAL_NOT_FOUND} (404), {@code TERMINAL_NOT_IN_POS_MODE} (409),
 * {@code TERMINAL_PAYMENT_CURRENCY_MISMATCH} (422), {@code INVALID_CURRENCY} (400): fix the
 * request. Nothing was created.</li>
 * <li>{@code TERMINAL_PAYMENT_NO_DEVICE}, {@code TERMINAL_PAYMENT_MULTIPLE_DEVICES},
 * {@code TERMINAL_PAYMENT_DEVICE_OFFLINE} (409) and {@code IDENTITY_UNAVAILABLE} (503): the
 * request was created and cancelled at once. The same key answers that cancelled request. Fix
 * the cause, then use a NEW key. The client does not retry these.
 * {@code TERMINAL_PAYMENT_DEVICE_OFFLINE} means the app showed no sign of life for 2 minutes:
 * if the terminal was only asleep, wake it and retry at once with a NEW key.
 * {@code IDENTITY_UNAVAILABLE} can also be retried at once with a NEW key.</li>
 * <li>{@code IDEMPOTENCY_KEY_REUSED} (422): the key was first used for another tid, amount,
 * currency or reference. {@code IDEMPOTENCY_KEY_REQUIRED} (400): the key was missing or too
 * long.</li>
 * <li>{@code TERMINAL_PAYMENT_NOT_FOUND} (404, read): no payment with this id under your
 * account.</li>
 * </ul>
 *
 * <p>Three codes of the route arrive as other types. {@code TERMINAL_PAYMENTS_NOT_ENABLED} and
 * {@code INSUFFICIENT_SCOPE} are HTTP 403: a {@link PermissionException} and an
 * {@link InsufficientScopeException}. {@code SERVICE_UNAVAILABLE} is a 503 that the client
 * retries with the same key: a {@link TransportException}.
 */
public final class TerminalPaymentException extends ApiException {

    private static final long serialVersionUID = 1L;

    public TerminalPaymentException(int httpStatus, String code, String message, JsonNode rawResult) {
        super(httpStatus, code, message, rawResult);
    }

    /** True for {@code TERMINAL_BUSY}: the same request can succeed later. */
    @Override
    public boolean isRetryable() {
        return ErrorCodes.TERMINAL_BUSY.equals(getCode());
    }
}

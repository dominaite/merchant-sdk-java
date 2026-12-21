package com.dominaite.merchant;

/**
 * What the terminal reported about a sale. Every member is null when the terminal did not send
 * it. The object itself can be empty, for an {@code unknown} the terminal never reported.
 */
public final class TerminalPaymentResult {

    private String resultCode;
    private String authorizationCode;
    private String maskedPan;
    private String cardScheme;
    private String terminalTransactionId;
    private String message;

    private TerminalPaymentResult() {
    }

    /** The terminal's result code of the sale. */
    public String getResultCode() {
        return resultCode;
    }

    /** The authorization code of an approved sale. */
    public String getAuthorizationCode() {
        return authorizationCode;
    }

    /** The card number, masked. Never the full number. */
    public String getMaskedPan() {
        return maskedPan;
    }

    /** For example VISA or MASTERCARD. */
    public String getCardScheme() {
        return cardScheme;
    }

    /** The terminal's own id of the sale. */
    public String getTerminalTransactionId() {
        return terminalTransactionId;
    }

    /** The terminal's message, for your staff. Do not branch on it. */
    public String getMessage() {
        return message;
    }
}

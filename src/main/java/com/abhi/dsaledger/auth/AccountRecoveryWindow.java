package com.abhi.dsaledger.auth;

import java.time.Duration;

/** How long the previous address can undo an email change, and keeps getting notices about the password. */
public final class AccountRecoveryWindow {

    public static final Duration REVERT = Duration.ofDays(7);

    private AccountRecoveryWindow() {
    }
}

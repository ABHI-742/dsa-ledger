package com.abhi.dsaledger.mail;

import java.util.Map;

import com.abhi.dsaledger.notify.NotificationType;
import com.abhi.dsaledger.notify.Notifications;
import org.springframework.stereotype.Service;

/**
 * Account emails, sent as notifications. Requests never send mail themselves, so a slow or failing mail server
 * cannot slow down a request, and a reset request takes the same time whether or not the address belongs to an
 * account. Links are created when the email is sent, so no usable token is ever stored. While one email of a kind
 * is pending for a user, asking again does not queue a second.
 */
@Service
public class AccountEmails {

    public enum Kind {
        VERIFY_EMAIL(NotificationType.VERIFY_EMAIL),
        PASSWORD_RESET(NotificationType.PASSWORD_RESET),
        PASSWORD_CHANGED_NOTICE(NotificationType.PASSWORD_CHANGED);

        final NotificationType type;

        Kind(NotificationType type) {
            this.type = type;
        }
    }

    private final Notifications notifications;

    public AccountEmails(Notifications notifications) {
        this.notifications = notifications;
    }

    public void sendVerification(long userId) {
        send(userId, Kind.VERIFY_EMAIL);
    }

    public void sendPasswordReset(long userId) {
        send(userId, Kind.PASSWORD_RESET);
    }

    public void sendPasswordChangedNotice(long userId) {
        send(userId, Kind.PASSWORD_CHANGED_NOTICE);
    }

    void send(long userId, Kind kind) {
        notifications.queue(userId, kind.type, Map.of(),
            Notifications.Key.collapsePending(kind.type.name() + ":" + userId));
    }
}

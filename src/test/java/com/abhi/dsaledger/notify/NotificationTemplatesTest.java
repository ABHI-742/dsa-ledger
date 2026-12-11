package com.abhi.dsaledger.notify;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class NotificationTemplatesTest {

    @Test
    void addressesAreMaskedInNotices() {
        assertThat(NotificationTemplates.mask("alice@example.com")).isEqualTo("a***@example.com");
        assertThat(NotificationTemplates.mask("@example.com")).isEqualTo("a new address");
        assertThat(NotificationTemplates.mask(null)).isEqualTo("a new address");
    }

    @Test
    void durationsReadNaturally() {
        assertThat(NotificationTemplates.lockFor(30)).isEqualTo("30 seconds");
        assertThat(NotificationTemplates.lockFor(60)).isEqualTo("1 minute");
        assertThat(NotificationTemplates.lockFor(61)).isEqualTo("2 minutes");
        assertThat(NotificationTemplates.human(Duration.ofMinutes(30))).isEqualTo("30 minutes");
        assertThat(NotificationTemplates.human(Duration.ofHours(1))).isEqualTo("1 hour");
    }

    @Test
    void onlyTheVerificationEmailGoesToAnUnverifiedAddressAndRemindersAreOptIn() {
        for (NotificationType t : NotificationType.values()) {
            assertThat(t.allowsUnverifiedAddress()).isEqualTo(t == NotificationType.VERIFY_EMAIL);
            if (t.required()) {
                assertThat(t.defaultEnabled()).as(t.name()).isTrue();
            }
        }
        assertThat(NotificationType.STREAK_REMINDER.defaultEnabled()).isFalse();
        assertThat(NotificationType.WEEKLY_DIGEST.defaultEnabled()).isFalse();
    }
}

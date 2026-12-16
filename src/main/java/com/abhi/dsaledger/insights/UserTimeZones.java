package com.abhi.dsaledger.insights;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Each user's time zone (app_user.time_zone, an IANA name such as Europe/Berlin; UTC by default). */
@Component
public class UserTimeZones {

    private final JdbcClient jdbc;

    public UserTimeZones(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** UTC for an unknown user or a name the JVM does not know (time zone data can change between versions). */
    public ZoneId of(long userId) {
        String name = jdbc.sql("SELECT time_zone FROM app_user WHERE id = ?").param(userId)
            .query((rs, i) -> rs.getString(1)).list()
            .stream().findFirst().orElse("UTC");
        return parse(name).orElse(ZoneOffset.UTC);
    }

    public void set(long userId, ZoneId zone) {
        jdbc.sql("UPDATE app_user SET time_zone = ? WHERE id = ?").param(zone.getId()).param(userId).update();
    }

    /** Accepts region names (Asia/Kolkata) and UTC; rejects bare offsets, which ignore daylight saving. */
    public static java.util.Optional<ZoneId> parse(String name) {
        if (name == null || name.isBlank() || name.length() > 64) {
            return java.util.Optional.empty();
        }
        try {
            ZoneId zone = ZoneId.of(name.trim());
            if (zone instanceof ZoneOffset && !zone.equals(ZoneOffset.UTC)) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(zone.equals(ZoneOffset.UTC) ? ZoneOffset.UTC : zone);
        } catch (DateTimeException e) {
            return java.util.Optional.empty();
        }
    }
}

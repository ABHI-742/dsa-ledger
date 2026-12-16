package com.abhi.dsaledger.review;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * SM-2 style scheduling. Ratings: 1 again (forgot), 2 hard, 3 good, 4 easy.
 * <ul>
 *   <li>Again: back to a one-day interval, one more lapse, ease down 0.20.</li>
 *   <li>Otherwise the first two good reviews give 1 and 3 days; after that the interval grows by the ease
 *       (times 0.8 when hard, 1.3 when easy). Hard lowers ease by 0.15, easy raises it by 0.15.</li>
 *   <li>Ease never drops below 1.3, so intervals always grow after a pass; intervals are capped at a year.</li>
 * </ul>
 */
public final class ReviewSchedule {

    public record Card(int intervalDays, BigDecimal ease, int reps, int lapses) {
        public static Card fresh() {
            return new Card(1, new BigDecimal("2.50"), 0, 0);
        }
    }

    static final BigDecimal MIN_EASE = new BigDecimal("1.30");
    static final int MAX_INTERVAL = 365;

    private ReviewSchedule() {
    }

    public static Card next(Card c, int rating) {
        if (rating < 1 || rating > 4) {
            throw new IllegalArgumentException("rating must be 1 to 4");
        }
        if (rating == 1) {
            return new Card(1, clamp(c.ease().subtract(new BigDecimal("0.20"))), 0, c.lapses() + 1);
        }
        int reps = c.reps() + 1;
        BigDecimal ease = clamp(switch (rating) {
            case 2 -> c.ease().subtract(new BigDecimal("0.15"));
            case 4 -> c.ease().add(new BigDecimal("0.15"));
            default -> c.ease();
        });
        int interval;
        if (reps == 1) {
            interval = 1;
        } else if (reps == 2) {
            interval = rating == 4 ? 4 : 3;
        } else {
            double factor = ease.doubleValue() * (rating == 2 ? 0.8 : rating == 4 ? 1.3 : 1.0);
            interval = (int) Math.round(c.intervalDays() * factor);
            interval = Math.max(interval, c.intervalDays() + 1);
        }
        return new Card(Math.min(interval, MAX_INTERVAL), ease, reps, c.lapses());
    }

    private static BigDecimal clamp(BigDecimal ease) {
        return ease.max(MIN_EASE).setScale(2, RoundingMode.HALF_UP);
    }
}

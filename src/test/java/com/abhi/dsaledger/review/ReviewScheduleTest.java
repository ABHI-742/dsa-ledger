package com.abhi.dsaledger.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

class ReviewScheduleTest {

    @Test
    void goodReviewsSpreadOutAndAForgottenProblemStartsOver() {
        ReviewSchedule.Card c = ReviewSchedule.Card.fresh();
        c = ReviewSchedule.next(c, 3);
        assertThat(c.intervalDays()).isEqualTo(1);
        c = ReviewSchedule.next(c, 3);
        assertThat(c.intervalDays()).isEqualTo(3);
        c = ReviewSchedule.next(c, 3);
        assertThat(c.intervalDays()).isEqualTo(8); // 3 x 2.5, rounded
        c = ReviewSchedule.next(c, 3);
        assertThat(c.intervalDays()).isEqualTo(20);

        ReviewSchedule.Card forgot = ReviewSchedule.next(c, 1);
        assertThat(forgot.intervalDays()).isEqualTo(1);
        assertThat(forgot.reps()).isZero();
        assertThat(forgot.lapses()).isEqualTo(1);
        assertThat(forgot.ease()).isEqualByComparingTo("2.30");
    }

    @Test
    void hardAndEasyMoveEaseWithinBoundsAndIntervalsAlwaysGrowOnAPass() {
        ReviewSchedule.Card c = new ReviewSchedule.Card(10, new BigDecimal("1.30"), 5, 3);
        ReviewSchedule.Card hard = ReviewSchedule.next(c, 2);
        assertThat(hard.ease()).isEqualByComparingTo("1.30");
        assertThat(hard.intervalDays()).isEqualTo(11); // 10 x 1.3 x 0.8 = 10.4, but never shorter than before
        ReviewSchedule.Card easy = ReviewSchedule.next(c, 4);
        assertThat(easy.ease()).isEqualByComparingTo("1.45");
        assertThat(ReviewSchedule.next(new ReviewSchedule.Card(300, new BigDecimal("3.00"), 9, 0), 4).intervalDays())
            .isEqualTo(365);
        assertThatThrownBy(() -> ReviewSchedule.next(c, 5)).isInstanceOf(IllegalArgumentException.class);
    }
}

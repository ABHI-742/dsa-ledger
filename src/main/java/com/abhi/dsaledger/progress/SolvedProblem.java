package com.abhi.dsaledger.progress;

import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;

import com.abhi.dsaledger.problem.Problem;
import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

@Entity
@Table(name = "solved_problem")
public class SolvedProblem {

    public enum Source { MANUAL, LEETCODE }

    /** Rows are written only by SolvedProblemRepository's native upsert; JPA reads them. */
    @Embeddable
    public static class Key implements Serializable {
        @Column(name = "user_id")
        private Long userId;
        @Column(name = "problem_id")
        private Long problemId;

        protected Key() {
        }

        public Long getUserId() { return userId; }
        public Long getProblemId() { return problemId; }

        @Override
        public boolean equals(Object o) {
            return o instanceof Key k && Objects.equals(userId, k.userId) && Objects.equals(problemId, k.problemId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(userId, problemId);
        }
    }

    @EmbeddedId
    private Key id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "problem_id", insertable = false, updatable = false)
    private Problem problem;

    @Column(name = "solved_at", nullable = false)
    private Instant solvedAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Source source;

    protected SolvedProblem() {
    }

    public Key getId() { return id; }
    public Problem getProblem() { return problem; }
    public Instant getSolvedAt() { return solvedAt; }
    public Source getSource() { return source; }
}

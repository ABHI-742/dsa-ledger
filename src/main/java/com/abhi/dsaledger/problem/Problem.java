package com.abhi.dsaledger.problem;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;

@Entity
@Table(name = "problem")
public class Problem {

    public enum Difficulty {
        EASY(1), MEDIUM(3), HARD(5);

        /** Leaderboard points for solving one problem of this difficulty. */
        public final int points;

        Difficulty(int points) {
            this.points = points;
        }
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true)
    private String slug;

    @Column(nullable = false)
    private String title;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Difficulty difficulty;

    private @Nullable String url;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "problem_topic", joinColumns = @JoinColumn(name = "problem_id"))
    @Column(name = "topic")
    private Set<String> topics = new HashSet<>();

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    protected Problem() {
    }

    public Problem(String slug, String title, Difficulty difficulty, @Nullable String url, Set<String> topics) {
        this.slug = slug;
        this.title = title;
        this.difficulty = difficulty;
        this.url = url;
        this.topics.addAll(topics);
    }

    public void update(String title, Difficulty difficulty, @Nullable String url, Set<String> topics) {
        this.title = title;
        this.difficulty = difficulty;
        this.url = url;
        this.topics.clear();
        this.topics.addAll(topics);
    }

    public Long getId() { return id; }
    public String getSlug() { return slug; }
    public String getTitle() { return title; }
    public Difficulty getDifficulty() { return difficulty; }
    public @Nullable String getUrl() { return url; }
    public Set<String> getTopics() { return topics; }
}

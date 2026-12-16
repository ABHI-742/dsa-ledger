package com.abhi.dsaledger.rag;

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
@Table(name = "lecture")
public class Lecture {

    public enum Status { PROCESSING, READY, FAILED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String title;

    @Column(name = "video_url")
    private String videoUrl;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "lecture_topic", joinColumns = @JoinColumn(name = "lecture_id"))
    @Column(name = "topic")
    private Set<String> topics = new HashSet<>();

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status = Status.PROCESSING;

    @Column(name = "embedding_model", nullable = false)
    private String embeddingModel = "none";

    private @Nullable String error;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    protected Lecture() {
    }

    public Lecture(String title, String videoUrl, Set<String> topics) {
        this.title = title;
        this.videoUrl = videoUrl;
        this.topics.addAll(topics);
    }

    public void markReady(String model) {
        this.status = Status.READY;
        this.embeddingModel = model;
        this.error = null;
    }

    public void markProcessing() {
        this.status = Status.PROCESSING;
    }

    public void markFailed(@Nullable String error) {
        this.status = Status.FAILED;
        this.error = truncate(error);
    }

    /** A re-index failed but the old chunks still answer questions: stay READY, show the error. */
    public void recordReindexError(@Nullable String error) {
        this.error = truncate(error);
    }

    private static @Nullable String truncate(@Nullable String s) {
        return s == null ? null : s.substring(0, Math.min(300, s.length()));
    }

    public Long getId() { return id; }
    public String getTitle() { return title; }
    public String getVideoUrl() { return videoUrl; }
    public Set<String> getTopics() { return topics; }
    public Status getStatus() { return status; }
    public String getEmbeddingModel() { return embeddingModel; }
    public @Nullable String getError() { return error; }
    public Instant getCreatedAt() { return createdAt; }
}

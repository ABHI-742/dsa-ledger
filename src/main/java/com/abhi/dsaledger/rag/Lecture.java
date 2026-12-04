package com.abhi.dsaledger.rag;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;

@Entity
@Table(name = "lecture")
public class Lecture {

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

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    protected Lecture() {
    }

    public Lecture(String title, String videoUrl, Set<String> topics) {
        this.title = title;
        this.videoUrl = videoUrl;
        this.topics.addAll(topics);
    }

    public Long getId() { return id; }
    public String getTitle() { return title; }
    public String getVideoUrl() { return videoUrl; }
    public Set<String> getTopics() { return topics; }
    public Instant getCreatedAt() { return createdAt; }
}

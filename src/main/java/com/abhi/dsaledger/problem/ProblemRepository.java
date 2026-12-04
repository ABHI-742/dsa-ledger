package com.abhi.dsaledger.problem;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;

public interface ProblemRepository extends JpaRepository<Problem, Long>, JpaSpecificationExecutor<Problem> {

    Optional<Problem> findBySlug(String slug);

    List<Problem> findBySlugIn(Collection<String> slugs);

    interface TopicCount {
        String getTopic();
        long getProblems();
    }

    @Query(value = "SELECT topic, count(*) AS problems FROM problem_topic GROUP BY topic ORDER BY topic", nativeQuery = true)
    List<TopicCount> topicCounts();
}

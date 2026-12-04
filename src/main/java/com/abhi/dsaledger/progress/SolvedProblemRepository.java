package com.abhi.dsaledger.progress;

import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SolvedProblemRepository extends JpaRepository<SolvedProblem, SolvedProblem.Key> {

    @Query("select s.id.problemId from SolvedProblem s where s.id.userId = :userId and s.id.problemId in :problemIds")
    List<Long> findSolvedProblemIds(@Param("userId") long userId, @Param("problemIds") Collection<Long> problemIds);

    default Set<Long> solvedProblemIds(long userId, Collection<Long> problemIds) {
        return problemIds.isEmpty() ? Set.of() : new HashSet<>(findSolvedProblemIds(userId, problemIds));
    }

    @Query("select count(s) from SolvedProblem s where s.id.userId = :userId")
    int countForUser(@Param("userId") long userId);

    @Query("select s from SolvedProblem s join fetch s.problem p where s.id.userId = :userId order by s.solvedAt desc")
    List<SolvedProblem> findAllForUser(@Param("userId") long userId);

    /**
     * Records a solve once. A later sync or re-mark of the same problem is a no-op and keeps the first
     * solved_at, so nothing is double counted. Returns 1 if a row was inserted.
     */
    @Modifying
    @Query(value = """
        INSERT INTO solved_problem (user_id, problem_id, solved_at, source)
        VALUES (:userId, :problemId, :solvedAt, :source)
        ON CONFLICT (user_id, problem_id) DO NOTHING
        """, nativeQuery = true)
    int insertIfAbsent(@Param("userId") long userId, @Param("problemId") long problemId,
                       @Param("solvedAt") Instant solvedAt, @Param("source") String source);

    @Modifying
    @Query("delete from SolvedProblem s where s.id.userId = :userId and s.id.problemId = :problemId")
    int deleteOne(@Param("userId") long userId, @Param("problemId") long problemId);
}

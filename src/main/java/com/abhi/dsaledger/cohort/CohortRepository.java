package com.abhi.dsaledger.cohort;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CohortRepository extends JpaRepository<Cohort, Long> {

    Optional<Cohort> findByJoinCode(String joinCode);

    boolean existsByJoinCode(String joinCode);

    @Query(value = """
        SELECT c.* FROM cohort c JOIN cohort_member m ON m.cohort_id = c.id
        WHERE m.user_id = :userId ORDER BY c.name
        """, nativeQuery = true)
    List<Cohort> findForMember(@Param("userId") long userId);

    @Query(value = "SELECT count(*) > 0 FROM cohort_member WHERE cohort_id = :cohortId AND user_id = :userId",
        nativeQuery = true)
    boolean isMember(@Param("cohortId") long cohortId, @Param("userId") long userId);

    @Query(value = "SELECT count(*) FROM cohort_member WHERE cohort_id = :cohortId", nativeQuery = true)
    long memberCount(@Param("cohortId") long cohortId);

    @Modifying
    @Query(value = """
        INSERT INTO cohort_member (cohort_id, user_id) VALUES (:cohortId, :userId)
        ON CONFLICT DO NOTHING
        """, nativeQuery = true)
    int addMember(@Param("cohortId") long cohortId, @Param("userId") long userId);

    @Modifying
    @Query(value = "DELETE FROM cohort_member WHERE cohort_id = :cohortId AND user_id = :userId", nativeQuery = true)
    int removeMember(@Param("cohortId") long cohortId, @Param("userId") long userId);
}

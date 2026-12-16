package com.abhi.dsaledger.cohort;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.NativeQuery;

public interface CohortRepository extends JpaRepository<Cohort, Long> {

    Optional<Cohort> findByJoinCode(String joinCode);

    boolean existsByJoinCode(String joinCode);

    @NativeQuery("""
        SELECT c.* FROM cohort c JOIN cohort_member m ON m.cohort_id = c.id
        WHERE m.user_id = :userId ORDER BY c.name
        """)
    List<Cohort> findForMember(long userId);

    @NativeQuery("SELECT count(*) > 0 FROM cohort_member WHERE cohort_id = :cohortId AND user_id = :userId")
    boolean isMember(long cohortId, long userId);

    @NativeQuery("SELECT count(*) FROM cohort_member WHERE cohort_id = :cohortId")
    long memberCount(long cohortId);

    /** Member counts of several cohorts in one query (cohort id, count). */
    @NativeQuery("""
        SELECT cohort_id AS "cohortId", count(*) AS members FROM cohort_member WHERE cohort_id IN (:ids)
        GROUP BY cohort_id
        """)
    List<MemberCount> memberCounts(java.util.Collection<Long> ids);

    /** One row of {@link #memberCounts}. */
    interface MemberCount {
        long getCohortId();

        long getMembers();
    }

    /** Locks the cohort row, so a leave and a join (or two leaves) decide on the same member list. */
    @NativeQuery("SELECT * FROM cohort WHERE id = :id FOR UPDATE")
    Optional<Cohort> lockById(long id);

    @Modifying
    @NativeQuery("""
        INSERT INTO cohort_member (cohort_id, user_id) VALUES (:cohortId, :userId)
        ON CONFLICT DO NOTHING
        """)
    int addMember(long cohortId, long userId);

    @Modifying
    @NativeQuery("DELETE FROM cohort_member WHERE cohort_id = :cohortId AND user_id = :userId")
    int removeMember(long cohortId, long userId);
}

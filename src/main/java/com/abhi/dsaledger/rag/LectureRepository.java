package com.abhi.dsaledger.rag;

import java.util.Collection;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface LectureRepository extends JpaRepository<Lecture, Long> {

    @Query("select distinct l from Lecture l join l.topics t where t in :topics order by l.id")
    List<Lecture> findByAnyTopic(@Param("topics") Collection<String> topics);
}

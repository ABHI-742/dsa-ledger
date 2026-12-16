package com.abhi.dsaledger.user;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AppUserRepository extends JpaRepository<AppUser, Long> {

    // lower(), not Spring Data's IgnoreCase (which compares upper()): the unique index is on lower(username),
    // so these are index lookups rather than a scan of every account on each login.
    @Query("SELECT u FROM AppUser u WHERE lower(u.username) = lower(:username)")
    Optional<AppUser> findByUsernameIgnoreCase(@Param("username") String username);

    @Query("SELECT count(u) > 0 FROM AppUser u WHERE lower(u.username) = lower(:username)")
    boolean existsByUsernameIgnoreCase(@Param("username") String username);

    List<AppUser> findByLeetcodeUsernameIsNotNull();

    @Query("SELECT u FROM AppUser u WHERE lower(u.email) = :email AND u.emailVerifiedAt IS NOT NULL")
    Optional<AppUser> findByVerifiedEmail(@Param("email") String lowerCaseEmail);

    /** Replaces the hash only if it is still the one that was verified, so a re-hash cannot undo a password change. */
    @Modifying(clearAutomatically = true)
    @Query("UPDATE AppUser u SET u.passwordHash = :next WHERE u.id = :id AND u.passwordHash = :expected")
    int replacePasswordHash(@Param("id") long id, @Param("expected") String expected, @Param("next") String next);
}

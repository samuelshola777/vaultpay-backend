package com.vaultpay.userauthmgt.user;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface UserRepository extends JpaRepository<User, UUID> {

    Optional<User> findByEmailIgnoreCase(String email);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.email = :email and u.browserOwnerHash is not null")
    Optional<User> findBrowserAccountForUpdate(String email);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :id and u.browserOwnerHash is not null")
    Optional<User> findBrowserAccountByIdForUpdate(UUID id);

    boolean existsByEmailIgnoreCase(String email);

    long countByStatus(UserStatus status);
}

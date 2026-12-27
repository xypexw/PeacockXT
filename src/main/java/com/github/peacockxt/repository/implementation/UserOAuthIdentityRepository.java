package com.github.peacockxt.repository.implementation;

import com.github.peacockxt.models.UserOAuthIdentity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface UserOAuthIdentityRepository extends JpaRepository<UserOAuthIdentity, Long> {
    Optional<UserOAuthIdentity> findByProviderAndProviderUserId(String provider, String providerUserId);
}

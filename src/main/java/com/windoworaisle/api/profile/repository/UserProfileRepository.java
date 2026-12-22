package com.windoworaisle.api.profile.repository;

import com.windoworaisle.api.profile.entity.UserProfile;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface UserProfileRepository extends JpaRepository<UserProfile, UUID> {
    @Query("SELECT DISTINCT p FROM UserProfile p LEFT JOIN FETCH p.interests WHERE p.id IN :ids")
    List<UserProfile> findAllWithInterestsByIdIn(Collection<UUID> ids);
}

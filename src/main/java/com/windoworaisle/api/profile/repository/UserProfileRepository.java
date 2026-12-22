package com.windoworaisle.api.profile.repository;

import com.windoworaisle.api.profile.entity.UserProfile;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UserProfileRepository extends JpaRepository<UserProfile, UUID> {
}

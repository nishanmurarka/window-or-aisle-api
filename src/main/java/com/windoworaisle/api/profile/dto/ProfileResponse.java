package com.windoworaisle.api.profile.dto;

import com.windoworaisle.api.profile.entity.UserProfile;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ProfileResponse(
        UUID id, String name, Integer age, String gender, String profession,
        List<String> interests, Instant createdAt
) {
    public static ProfileResponse from(UserProfile profile) {
        return new ProfileResponse(profile.getId(), profile.getName(), profile.getAge(),
                profile.getGender(), profile.getProfession(), List.copyOf(profile.getInterests()),
                profile.getCreatedAt());
    }
}

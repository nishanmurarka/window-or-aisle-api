package com.windoworaisle.api.profile.service;

import com.windoworaisle.api.profile.dto.CreateProfileRequest;
import com.windoworaisle.api.profile.dto.ProfileResponse;
import com.windoworaisle.api.profile.entity.UserProfile;
import com.windoworaisle.api.profile.repository.UserProfileRepository;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserProfileService {
    private final UserProfileRepository repository;

    public UserProfileService(UserProfileRepository repository) {
        this.repository = repository;
    }

    @Transactional
    public ProfileResponse create(CreateProfileRequest request) {
        List<String> interests = request.interests() == null ? List.of() : request.interests();
        UserProfile profile = new UserProfile(request.name(), request.age(), request.gender(),
                request.profession(), interests);
        return ProfileResponse.from(repository.save(profile));
    }
}

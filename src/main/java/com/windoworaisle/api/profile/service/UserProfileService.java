package com.windoworaisle.api.profile.service;

import com.windoworaisle.api.profile.dto.CreateProfileRequest;
import com.windoworaisle.api.profile.dto.ProfileResponse;
import com.windoworaisle.api.profile.entity.UserProfile;
import com.windoworaisle.api.profile.repository.UserProfileRepository;
import java.util.List;
import java.util.UUID;
import com.windoworaisle.api.profile.dto.CurrentUser;
import com.windoworaisle.api.exception.ApiFailure;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserProfileService {
    private final UserProfileRepository repository;
    private final ApplicationEventPublisher events;

    public UserProfileService(UserProfileRepository repository, ApplicationEventPublisher events) {
        this.repository = repository;
        this.events = events;
    }

    @Transactional
    public ProfileResponse update(UUID id, CreateProfileRequest request) {
        List<String> interests = request.interests() == null ? List.of() : request.interests();
        UserProfile profile = repository.findById(id).orElseThrow(ApiFailure::unauthorized);
        profile.updateProfile(request.name(), request.age(), request.gender(),
                request.profession(), interests);
        ProfileResponse saved = ProfileResponse.from(repository.save(profile));
        events.publishEvent(new ProfileUpdatedEvent(id));
        return saved;
    }

    @Transactional(readOnly = true)
    public CurrentUser current(UUID id) {
        return CurrentUser.from(repository.findById(id).orElseThrow(ApiFailure::unauthorized));
    }
}

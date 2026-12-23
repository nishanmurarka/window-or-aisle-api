package com.windoworaisle.api.profile.dto;

import com.windoworaisle.api.profile.entity.UserProfile;
import com.windoworaisle.api.profile.entity.UserRole;
import java.util.*;

public record CurrentUser(
        UUID id,
        String name,
        String email,
        Integer age,
        String gender,
        String profession,
        List<String> interests,
        UserRole role,
        boolean profileCompleted,
        List<String> missingFields) {
    public static CurrentUser from(UserProfile profile) {
        List<String> interests = List.copyOf(profile.getInterests());
        List<String> missing = new ArrayList<>();
        if (blank(profile.getName())) missing.add("name");
        if (profile.getAge() == null) missing.add("age");
        if (blank(profile.getGender())) missing.add("gender");
        if (blank(profile.getProfession())) missing.add("profession");
        if (interests.stream().noneMatch(i -> i != null && !i.isBlank())) missing.add("interests");
        return new CurrentUser(
                profile.getId(),
                profile.getName(),
                profile.getEmail(),
                profile.getAge(),
                profile.getGender(),
                profile.getProfession(),
                interests,
                profile.getRole(),
                missing.isEmpty(),
                List.copyOf(missing));
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }
}

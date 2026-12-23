package com.windoworaisle.api.profile.entity;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OrderColumn;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "user_profiles")
public class UserProfile {
    @Id
    private UUID id;

    @Column(length = 100)
    private String name;

    @Column
    private Integer age;

    private String email;
    public String getEmail() { return email; }

    @Column(name = "picture_url")
    private String pictureUrl;
    public String getPictureUrl() { return pictureUrl; }

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private UserRole role = UserRole.USER_FREE;
    public UserRole getRole() { return role; }

    public void updateProfile(String name, Integer age, String gender, String profession, List<String> interests) {
        this.name = name;
        this.age = age;
        this.gender = gender;
        this.profession = profession;
        this.interests.clear();
        this.interests.addAll(interests);
    }

    @Column(length = 50)
    private String gender;

    @Column(length = 100)
    private String profession;

    @ElementCollection(fetch = FetchType.LAZY)
    @CollectionTable(name = "user_profile_interests", joinColumns = @JoinColumn(name = "profile_id"))
    @OrderColumn(name = "interest_index")
    @Column(name = "interest", nullable = false, length = 50)
    private List<String> interests = new ArrayList<>();

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected UserProfile() {
    }

    public UserProfile(String name, Integer age, String gender, String profession, List<String> interests) {
        this.id = UUID.randomUUID();
        this.name = name;
        this.age = age;
        this.gender = gender;
        this.profession = profession;
        this.interests = new ArrayList<>(interests);
        this.role = UserRole.USER_FREE;
        this.createdAt = Instant.now();
    }

    public UUID getId() { return id; }
    public String getName() { return name; }
    public Integer getAge() { return age; }
    public String getGender() { return gender; }
    public String getProfession() { return profession; }
    public List<String> getInterests() { return interests; }
    public Instant getCreatedAt() { return createdAt; }
}

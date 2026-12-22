package com.windoworaisle.api.profile.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

public record CreateProfileRequest(
        @NotBlank @Size(max = 100) String name,
        @NotNull @Min(18) @Max(120) Integer age,
        @Size(max = 50) String gender,
        @Size(max = 100) String profession,
        @Size(max = 20) List<@NotBlank @Size(max = 50) String> interests
) {
}

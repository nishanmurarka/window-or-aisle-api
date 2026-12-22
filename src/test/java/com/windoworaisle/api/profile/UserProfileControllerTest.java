package com.windoworaisle.api.profile;

import com.windoworaisle.api.exception.ApiExceptionHandler;
import com.windoworaisle.api.profile.controller.UserProfileController;
import com.windoworaisle.api.profile.dto.ProfileResponse;
import com.windoworaisle.api.profile.service.UserProfileService;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = UserProfileController.class)
class UserProfileControllerTest {
    @Autowired MockMvc mvc;
    @MockitoBean UserProfileService service;

    @Test
    void createsProfile() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.create(any())).thenReturn(new ProfileResponse(id, "Alex", 25,
                null, null, List.of("Travel"), Instant.parse("2026-12-22T00:00:00Z")));
        mvc.perform(post("/api/v1/profiles").contentType("application/json")
                        .content("{\"name\":\"Alex\",\"age\":25,\"interests\":[\"Travel\"]}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/v1/profiles/" + id))
                .andExpect(jsonPath("$.interests[0]").value("Travel"));
    }

    @Test
    void rejectsInvalidFields() throws Exception {
        mvc.perform(post("/api/v1/profiles").contentType("application/json")
                        .content("{\"age\":17,\"interests\":[\"\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.name").exists())
                .andExpect(jsonPath("$.errors.age").exists())
                .andExpect(jsonPath("$.errors['interests[0]']").exists());
    }
}

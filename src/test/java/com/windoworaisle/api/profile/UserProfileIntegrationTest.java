package com.windoworaisle.api.profile;

import com.windoworaisle.api.profile.repository.UserProfileRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import jakarta.persistence.EntityManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Transactional
class UserProfileIntegrationTest extends com.windoworaisle.api.DatabaseTest {
    java.util.UUID id;
    String bearer;
    @org.junit.jupiter.api.BeforeEach void login() { id=account(); bearer="Bearer "+signer.issue(id); }
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserProfileRepository repository;
    @Autowired EntityManager entityManager;

    @Test
    void persistsProfileAndOrderedInterests() throws Exception {
        String response = mvc.perform(put("/api/v1/users/me/profile").header("Authorization",bearer).contentType("application/json")
                        .content("{\"name\":\"Alex\",\"age\":25,\"interests\":[\"Travel\",\"Music\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").isString())
                .andExpect(jsonPath("$.createdAt").isString())
                .andReturn().getResponse().getContentAsString();
        entityManager.flush();
        assertThat(response).contains("\"interests\":[\"Travel\",\"Music\"]");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM user_profiles WHERE id=? AND name = 'Alex'", Integer.class,id))
                .isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT interest FROM user_profile_interests WHERE profile_id=? ORDER BY interest_index", String.class,id))
                .containsExactly("Travel", "Music");
    }

    @Test
    void defaultsOptionalFieldsAndAllowsDuplicateNames() throws Exception {
        var second = account();
        String body = "{\"name\":\"Sam\",\"age\":120}";
        mvc.perform(put("/api/v1/users/me/profile").header("Authorization",bearer).contentType("application/json").content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.interests").isEmpty());
        bearer = "Bearer "+signer.issue(second);
        mvc.perform(put("/api/v1/users/me/profile").header("Authorization",bearer).contentType("application/json").content(body))
                .andExpect(status().isOk());
        entityManager.flush();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM user_profiles WHERE id IN (?,?) AND name = 'Sam'", Integer.class,id,second))
                .isEqualTo(2);
    }

    @Test
    void rejectsInvalidInputWithoutPersisting() throws Exception {
        String[] bodies = {
                "{\"age\":25}",
                "{\"name\":\"Alex\"}",
                "{\"name\":\"Alex\",\"age\":17}",
                "{\"name\":\"Alex\",\"age\":121}",
                "{\"name\":\"Alex\",\"age\":25,\"interests\":[\"\"]}"
        };
        for (String body : bodies) {
            mvc.perform(put("/api/v1/users/me/profile").header("Authorization",bearer).contentType("application/json").content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errors").isMap());
        }
        assertThat(repository.findById(id).orElseThrow().getAge()).isNull();
    }
}

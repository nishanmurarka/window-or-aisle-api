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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(useMainMethod = SpringBootTest.UseMainMethod.ALWAYS)
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=${TEST_DB_URL}",
        "spring.datasource.username=${TEST_DB_USERNAME}",
        "spring.datasource.password=${TEST_DB_PASSWORD}"
})
@Transactional
class UserProfileIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserProfileRepository repository;
    @Autowired EntityManager entityManager;

    @Test
    void persistsProfileAndOrderedInterests() throws Exception {
        String response = mvc.perform(post("/api/v1/profiles").contentType("application/json")
                        .content("{\"name\":\"Alex\",\"age\":25,\"interests\":[\"Travel\",\"Music\"]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isString())
                .andExpect(jsonPath("$.createdAt").isString())
                .andReturn().getResponse().getContentAsString();
        entityManager.flush();
        assertThat(response).contains("\"interests\":[\"Travel\",\"Music\"]");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM user_profiles WHERE name = 'Alex'", Integer.class))
                .isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT interest FROM user_profile_interests ORDER BY interest_index", String.class))
                .containsExactly("Travel", "Music");
    }

    @Test
    void defaultsOptionalFieldsAndAllowsDuplicateNames() throws Exception {
        String body = "{\"name\":\"Sam\",\"age\":120}";
        mvc.perform(post("/api/v1/profiles").contentType("application/json").content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.interests").isEmpty());
        mvc.perform(post("/api/v1/profiles").contentType("application/json").content(body))
                .andExpect(status().isCreated());
        entityManager.flush();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM user_profiles WHERE name = 'Sam'", Integer.class))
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
            mvc.perform(post("/api/v1/profiles").contentType("application/json").content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errors").isMap());
        }
        assertThat(repository.count()).isZero();
    }
}

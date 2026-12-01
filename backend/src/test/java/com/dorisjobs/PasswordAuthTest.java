package com.dorisjobs;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:auth;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "spring.profiles.active=demo", "platform.auth.username=developer", "platform.auth.password=test-password-only"})
@AutoConfigureMockMvc
class PasswordAuthTest {
    @Autowired MockMvc mvc;
    @Test void pageAndApiRequirePassword() throws Exception {
        mvc.perform(get("/")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/login.html"));
        for (String path : new String[]{"/api/session", "/api/jobs"}) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized()).andExpect(header().doesNotExist("WWW-Authenticate"));
        }
        mvc.perform(get("/api/session").with(httpBasic("developer", "wrong"))).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/session").with(httpBasic("developer", "test-password-only"))).andExpect(status().isOk());
        mvc.perform(get("/api/health")).andExpect(status().isOk());
        mvc.perform(get("/login.html")).andExpect(status().isOk());
        mvc.perform(get("/api/login-csrf")).andExpect(status().isOk()).andExpect(jsonPath("$.token").isNotEmpty());
    }
    @Test void formLoginRequiresCsrfAndCreatesAuthenticatedSession() throws Exception {
        mvc.perform(post("/login").param("username", "developer").param("password", "test-password-only"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/login").with(csrf()).param("username", "developer").param("password", "wrong"))
                .andExpect(redirectedUrl("/login.html?error"));
        var result = mvc.perform(post("/login").with(csrf()).param("username", "developer").param("password", "test-password-only"))
                .andExpect(redirectedUrl("/")).andReturn();
        mvc.perform(get("/api/session").session((org.springframework.mock.web.MockHttpSession)result.getRequest().getSession(false)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.user").value("developer"));
    }
}

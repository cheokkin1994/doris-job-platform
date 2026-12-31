package com.dorisjobs;

import com.dorisjobs.job.PlatformController;
import com.dorisjobs.job.PlatformService;

import static org.assertj.core.api.Assertions.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.web.csrf.DefaultCsrfToken;

class PlatformSessionTest {
    @ParameterizedTest @ValueSource(strings = { "demo", "prod" })
    void defaultQueryMatchesTheSelectedMode(String mode) {
        var config = new PlatformConfig(mode, 30, 1000, 366, null, null);
        var controller = new PlatformController(null, null, null, null, config, null, null, null, null);
        var session = controller.session(new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", "test-token"), () -> "developer");
        assertThat(session.get("sampleSql")).isEqualTo("demo".equals(mode)
            ? PlatformService.SAMPLE_SQL : "SELECT 1 AS connection_test;");
    }
}

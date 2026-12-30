package com.dorisjobs;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.*;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:sql_query_api;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "spring.profiles.active=demo", "platform.job-retry.enabled=false"
})
@AutoConfigureMockMvc
class SqlQueryApiTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @MockitoSpyBean DemoDorisGateway doris;

    @Test void returnsAccessibleDatabasesAndTableColumns() throws Exception {
        JsonNode databases = mapper.readTree(mvc.perform(get("/api/databases")).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray());
        assertThat(mapper.convertValue(databases, List.class)).containsExactly("dws", "dws_test");
        JsonNode tables = mapper.readTree(mvc.perform(get("/api/tables")).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray());
        assertThat(tables.get(0).get("name").asText()).isEqualTo("dws.daily_summary");
        assertThat(tables.get(0).get("columns").toString()).contains("biz_date", "business_code");
    }

    @Test void dorisQueryFailureReturnsItsOriginalErrorInsteadOfAnHttp500() throws Exception {
        String error = "errCode = 2, detailMessage = Table [orders_snapshot] does not exist";
        doThrow(new JdbcDorisGateway.RemoteError(new SQLException(error, "HY000", 1105)))
            .when(doris).query(anyString(), eq("SELECT * FROM ods.orders_snapshot"));
        JsonNode started = mapper.readTree(mvc.perform(post("/api/queries").with(csrf())
            .contentType(MediaType.APPLICATION_JSON).content("{\"sql\":\"SELECT * FROM ods.orders_snapshot\"}"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            JsonNode result = mapper.readTree(mvc.perform(get("/api/queries/" + started.get("id").asText()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
            assertThat(result.get("status").asText()).isEqualTo("FAILED");
            assertThat(result.get("error").asText()).isEqualTo(error);
        });
    }

    @Test void missingResourcesReturn404InsteadOfMisleadingServerErrors() throws Exception {
        mvc.perform(get("/favicon.ico")).andExpect(status().isNotFound());
        mvc.perform(get("/api/not-an-endpoint")).andExpect(status().isNotFound());
    }
}

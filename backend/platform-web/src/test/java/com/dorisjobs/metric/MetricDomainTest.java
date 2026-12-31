package com.dorisjobs.metric;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:domains;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
        "spring.profiles.active=demo","platform.auth.password=test-password"})
@AutoConfigureMockMvc
@Transactional
class MetricDomainTest {
    @Autowired MockMvc mvc;
    static final String URL="/api/metric-domains";
    static final String DATA="""
        {"code":" res ","name":"研究成果","dept":"科研处","owner":"陈老师","enabled":true,"revision":1}
        """;

    @Test void accessAndValidation() throws Exception {
        mvc.perform(get(URL)).andExpect(status().isUnauthorized());
        mvc.perform(post(URL).with(user("dev")).contentType("application/json").content(DATA))
                .andExpect(status().isForbidden());
        mvc.perform(post(URL).with(user("dev")).with(csrf()).contentType("application/json")
                .content(DATA.replace("陈老师"," "))).andExpect(status().isBadRequest());
    }

    @Test void lifecycle() throws Exception {
        var result=mvc.perform(post(URL).with(user("dev")).with(csrf()).contentType("application/json").content(DATA))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.code").value("RES")).andReturn();
        String id=com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(),"$.id");
        for(String duplicate:new String[]{DATA.replace("研究成果","论文"),DATA.replace(" res ","HR")})
            mvc.perform(post(URL).with(user("dev")).with(csrf()).contentType("application/json").content(duplicate))
                    .andExpect(status().isConflict());
        mvc.perform(put(URL+"/"+id).with(user("dev")).with(csrf()).contentType("application/json")
                .content(DATA.replace(" res "," hr ").replace("true","false")))
                .andExpect(jsonPath("$.id").value(id)).andExpect(jsonPath("$.code").value("HR")).andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(2));
        mvc.perform(put(URL+"/"+id).with(user("dev")).with(csrf()).contentType("application/json").content(DATA))
                .andExpect(status().isConflict());
        mvc.perform(get(URL).with(user("dev"))).andExpect(jsonPath("$[0].enabled").value(false));
    }
}

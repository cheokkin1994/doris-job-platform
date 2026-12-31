package com.dorisjobs;

import com.dorisjobs.job.PlatformService;

import static com.dorisjobs.model.Models.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:job_description;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "spring.profiles.active=demo"})
@AutoConfigureMockMvc
class JobDescriptionTest {
    @Autowired PlatformStore store;
    @Autowired PlatformService service;
    @Autowired ObjectMapper mapper;
    @Autowired MockMvc mvc;
    @MockitoSpyBean DemoDorisGateway doris;

    @Test void publishedJobKeepsScheduleAndVersionWhenOnlyDescriptionChanges(){
        Job before=store.jobs().stream().filter(j->j.version()>0).findFirst().orElseThrow();clearInvocations(doris);
        service.saveDescription(before.id(),new JobDescription(before.version(),"已发布任务的备注",UUID.randomUUID().toString()),"local-developer");
        Job after=store.job(before.id());assertThat(after.description()).isEqualTo("已发布任务的备注");
        assertThat(after.version()).isEqualTo(before.version());assertThat(after.nativeId()).isEqualTo(before.nativeId());
        assertThat(after.versions()).isEqualTo(before.versions());verifyNoInteractions(doris);
    }

    @Test void descriptionPersistsAndCanBeUpdatedOrClearedWithoutPublishing()throws Exception {
        Job job=store.jobs().getFirst();Draft source=job.versions().getFirst().definition();
        Draft draft=new Draft(null,0,"备注示例","dws_test.daily_summary",source.dateColumn(),source.mode(),source.computeSql(),source.nativeSql(),source.schedule(),List.of(),"发布说明",null,"任务用途\n数据口径");
        var result=mvc.perform(post("/api/jobs/validate").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(draft)))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        Validation validation=mapper.readValue(result,Validation.class);
        Job before=store.job(validation.jobId());
        assertThat(before.description()).isEqualTo(draft.description());
        assertThat(validation.definition().description()).isEqualTo(draft.description());
        assertThat(before.version()).isZero();
        clearInvocations(doris);
        var request=new JobDescription(before.version(),"修改后的用途",UUID.randomUUID().toString());
        var response=mvc.perform(put("/api/jobs/"+before.id()+"/description").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(request)))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        Operation op=mapper.readValue(response,Operation.class);Job after=store.job(before.id());
        assertThat(op.type()).isEqualTo("DESCRIPTION_UPDATE");assertThat(op.status()).isEqualTo("SUCCEEDED");
        assertThat(after.description()).isEqualTo(request.description());
        assertThat(after.version()).isEqualTo(before.version());assertThat(after.versions()).isEqualTo(before.versions());
        assertThat(after.nativeId()).isEqualTo(before.nativeId());
        assertThat(service.saveDescription(before.id(),request,"local-developer").id()).isEqualTo(op.id());
        mvc.perform(get("/api/browse/jobs").param("search","备注示例")).andExpect(status().isOk()).andExpect(jsonPath("$.items[0].description").value(request.description()));
        mvc.perform(get("/api/browse/job-config/"+before.id())).andExpect(status().isOk()).andExpect(jsonPath("$.description").value(request.description()));
        mvc.perform(get("/api/browse/records").param("section","audit")).andExpect(status().isOk()).andExpect(jsonPath("$.items[0].type").value("DESCRIPTION_UPDATE"));
        assertThatThrownBy(()->service.saveDescription(before.id(),new JobDescription(0,"x",request.requestKey()),"local-developer")).hasMessageContaining("请求标识");
        assertThatThrownBy(()->service.saveDescription(before.id(),new JobDescription(1,"x",UUID.randomUUID().toString()),"local-developer")).hasMessageContaining("生效版本");
        assertThatThrownBy(()->service.saveDescription(before.id(),new JobDescription(0,"x".repeat(2001),UUID.randomUUID().toString()),"local-developer")).hasMessageContaining("2000");
        service.saveDescription(before.id(),new JobDescription(0,"",UUID.randomUUID().toString()),"local-developer");
        assertThat(store.job(before.id()).description()).isEmpty();verifyNoInteractions(doris);
    }
}

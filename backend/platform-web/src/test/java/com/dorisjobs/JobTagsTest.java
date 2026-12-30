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

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:job_tags;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "spring.profiles.active=demo"})
@AutoConfigureMockMvc
class JobTagsTest {
    @Autowired PlatformStore store;
    @Autowired PlatformService service;
    @Autowired ObjectMapper mapper;
    @Autowired MockMvc mvc;
    @MockitoSpyBean DemoDorisGateway doris;

    @Test void tagsAreSavedWithoutPublishingOrTouchingDorisAndPreserveVersionHistory()throws Exception {
        Job before=store.jobs().getFirst();Tag tag=store.saveTag(null,"独立标签",true);
        var snapshots=before.versions().stream().map(Version::tags).toList();clearInvocations(doris);
        var body=new JobTags(before.version(),List.of(tag.id()),UUID.randomUUID().toString());
        String json=mvc.perform(put("/api/jobs/"+before.id()+"/tags").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(body)))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        Operation op=mapper.readValue(json,Operation.class);Job after=store.job(before.id());
        assertThat(op.type()).isEqualTo("TAG_UPDATE");assertThat(op.status()).isEqualTo("SUCCEEDED");
        assertThat(after.tags()).containsExactly(tag);assertThat(after.version()).isEqualTo(before.version());
        assertThat(after.nativeId()).isEqualTo(before.nativeId());assertThat(after.versions().stream().map(Version::tags).toList()).isEqualTo(snapshots);
        assertThat(service.saveTags(before.id(),body,"local-developer").id()).isEqualTo(op.id());
        assertThat(op.createdAt()).endsWith("Z");verifyNoInteractions(doris);
        assertThatThrownBy(()->service.saveTags(before.id(),new JobTags(before.version(),List.of(),body.requestKey()),"local-developer"))
            .hasMessageContaining("请求标识");
        store.saveTag(tag.id(),tag.name(),false);
        service.saveTags(before.id(),new JobTags(before.version(),List.of(tag.id()),UUID.randomUUID().toString()),"local-developer");
        service.saveTags(before.id(),new JobTags(before.version(),List.of(),UUID.randomUUID().toString()),"local-developer");
        int count=store.operations().size();
        assertThatThrownBy(()->service.saveTags(before.id(),new JobTags(before.version(),List.of(tag.id()),UUID.randomUUID().toString()),"local-developer"))
            .hasMessageContaining("停用标签");
        assertThatThrownBy(()->service.saveTags(before.id(),new JobTags(before.version()+1,List.of(),UUID.randomUUID().toString()),"local-developer"))
            .hasMessageContaining("生效版本");
        assertThat(store.operations()).hasSize(count);verifyNoInteractions(doris);
    }
}

package com.dorisjobs;

import com.dorisjobs.model.Models;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:flow;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","spring.profiles.active=demo"})
@AutoConfigureMockMvc
class PlatformFlowTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired PlatformStore store;
    JsonNode send(String path,Object payload)throws Exception{return mapper.readTree(mvc.perform(post(path).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(payload))).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());}
    JsonNode getJson(String path)throws Exception{return mapper.readTree(mvc.perform(get(path)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());}
    JsonNode waitFor(String path,String pointer)throws Exception{for(int i=0;i<100;i++){JsonNode value=getJson(path);String status=value.at(pointer).asText();if(!Set.of("QUEUED","RUNNING").contains(status))return value;Thread.sleep(30);}throw new AssertionError("操作未在时限内完成");}
    @Test void publishRequiresSuccessfulTrialThenSupportsBackfillRollbackAndHistory()throws Exception{
        String jobId=getJson("/api/jobs").get("jobs").get(0).get("id").asText();
        Models.Job job=store.job(jobId);Models.Draft old=job.versions().getFirst().definition();
        Models.Draft edit=new Models.Draft(jobId,job.version(),"已编辑的每日汇总",old.target(),old.dateColumn(),"TEMPLATE",old.computeSql(),"",old.schedule(),job.tags().stream().map(Models.Tag::id).toList(),"测试发布",null);
        JsonNode validation=send("/api/jobs/validate",edit);
        Map<String,Object> release=new LinkedHashMap<>();release.put("versionId",validation.get("versionId").asText());release.put("token",validation.get("token").asText());release.put("queryId","missing");release.put("confirmed",true);release.put("tagIds",edit.tagIds());release.put("publishNote","测试发布");release.put("requestKey",UUID.randomUUID().toString());
        mvc.perform(post("/api/jobs/publish").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(release))).andExpect(status().isBadRequest());
        JsonNode query=send("/api/queries",Map.of("versionId",validation.get("versionId").asText(),"token",validation.get("token").asText()));
        JsonNode result=waitFor("/api/queries/"+query.get("id").asText(),"/status");assertThat(result.get("status").asText()).isEqualTo("SUCCEEDED");assertThat(result.at("/result/rows").size()).isEqualTo(2);
        release.put("queryId",query.get("id").asText());JsonNode op=send("/api/jobs/publish",release);
        JsonNode published=waitFor("/api/operations/"+op.get("id").asText(),"/operation/status");assertThat(published.at("/operation/status").asText()).as(published.toString()).isEqualTo("SUCCEEDED");
        assertThat(send("/api/jobs/publish",release).get("id").asText()).isEqualTo(op.get("id").asText());
        job=store.job(jobId);assertThat(job.name()).isEqualTo(edit.name());assertThat(job.version()).isGreaterThan(1);
        int editedVersion=job.version();
        Models.Draft rollback=new Models.Draft(jobId,editedVersion,old.name(),old.target(),old.dateColumn(),"TEMPLATE",old.computeSql(),"",old.schedule(),edit.tagIds(),"恢复历史配置",1);
        JsonNode rollbackValidation=send("/api/jobs/validate",rollback);
        JsonNode rollbackQuery=send("/api/queries",Map.of("versionId",rollbackValidation.get("versionId").asText(),"token",rollbackValidation.get("token").asText()));
        assertThat(waitFor("/api/queries/"+rollbackQuery.get("id").asText(),"/status").get("status").asText()).isEqualTo("SUCCEEDED");
        Map<String,Object> rollbackRelease=new LinkedHashMap<>(release);rollbackRelease.put("versionId",rollbackValidation.get("versionId").asText());rollbackRelease.put("token",rollbackValidation.get("token").asText());rollbackRelease.put("queryId",rollbackQuery.get("id").asText());rollbackRelease.put("requestKey",UUID.randomUUID().toString());
        JsonNode rollbackOp=send("/api/jobs/publish",rollbackRelease);JsonNode rolledBack=waitFor("/api/operations/"+rollbackOp.get("id").asText(),"/operation/status");
        assertThat(rolledBack.at("/operation/status").asText()).as(rolledBack.toString()).isEqualTo("SUCCEEDED");assertThat(rolledBack.at("/operation/type").asText()).isEqualTo("ROLLBACK");
        job=store.job(jobId);assertThat(job.version()).isGreaterThan(editedVersion);assertThat(job.name()).isEqualTo(old.name());
        String yesterday=LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(1).toString();
        JsonNode preview=send("/api/backfills/preview",Map.of("jobId",jobId,"version",job.version(),"environment","TEST","mode","BATCH","templateMode","SINGLE_DAY","start",yesterday,"end",yesterday,"sql",old.computeSql().replace("DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY)","${dt}")));
        JsonNode backfill=send("/api/backfills",Map.of("token",preview.get("token").asText(),"confirmed",true,"requestKey",UUID.randomUUID().toString()));JsonNode done=waitFor("/api/operations/"+backfill.get("id").asText(),"/operation/status");assertThat(done.at("/operation/status").asText()).as(done.toString()).isEqualTo("SUCCEEDED");
        var tag=store.tags().getFirst();store.saveTag(tag.id(),"改名后标签",false);assertThat(store.job(jobId).tags().getFirst().name()).isEqualTo("改名后标签");assertThat(store.job(jobId).versions().stream().filter(v->v.publishedAt()!=null).findFirst().orElseThrow().tags().getFirst().name()).isNotEqualTo("改名后标签");
        store.deleteTag(tag.id());assertThat(store.job(jobId).tags()).isEmpty();assertThat(store.job(jobId).versions().stream().filter(v->v.publishedAt()!=null).findFirst().orElseThrow().tags()).isNotEmpty();
        JsonNode deletion=send("/api/jobs/"+jobId+"/actions",Map.of("action","DELETE","confirmName",job.name(),"requestKey",UUID.randomUUID().toString()));JsonNode deleted=waitFor("/api/operations/"+deletion.get("id").asText(),"/operation/status");assertThat(deleted.at("/operation/status").asText()).isEqualTo("SUCCEEDED");assertThat(store.job(jobId).status()).isEqualTo("DELETED");assertThat(store.job(jobId).versions().size()).isGreaterThan(1);
    }
    @Test void rejectsWritesWithoutCsrf()throws Exception{mvc.perform(post("/api/tags").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"x\",\"enabled\":true}")).andExpect(status().isForbidden());}
}

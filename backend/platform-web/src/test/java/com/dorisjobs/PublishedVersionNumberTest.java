package com.dorisjobs;

import com.dorisjobs.job.PlatformService;
import com.dorisjobs.job.QueryService;

import static com.dorisjobs.model.Models.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:published_numbers;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "spring.profiles.active=demo"})
class PublishedVersionNumberTest {
    @Autowired PlatformStore store;
    @Autowired PlatformService service;
    @Autowired QueryService queries;
    @Autowired JdbcTemplate db;
    @MockitoSpyBean DemoDorisGateway doris;
    Draft edit(Job job){
        Draft old=job.versions().stream().filter(v->v.number()==job.version()).findFirst().orElseThrow().definition();
        return new Draft(job.id(),job.version(),job.name(),old.target(),old.dateColumn(),old.mode(),old.computeSql(),old.nativeSql(),
            new Schedule("EVERY",1,"DAY",null,null,null),job.tags().stream().map(Tag::id).toList(),"version test",null);
    }
    Publish request(Validation validation){
        var q=queries.start(null,validation.versionId(),validation.token());
        await().atMost(Duration.ofSeconds(5)).until(()->queries.get(q.id).status.equals("SUCCEEDED"));
        return new Publish(validation.versionId(),validation.token(),q.id,true,"version test",List.of(),UUID.randomUUID().toString());
    }
    Operation done(Operation op,String status){
        await().atMost(Duration.ofSeconds(5)).untilAsserted(()->assertThat(store.operation(op.id()).status()).isEqualTo(status));return store.operation(op.id());
    }
    @Test void repeatedValidationAndTrialsDoNotConsumePublishedNumbers(){
        Job job=store.jobs().stream().filter(j->j.version()>0).findFirst().orElseThrow();int before=job.version();
        List<Validation> drafts=new ArrayList<>();
        for(int i=0;i<5;i++){
            var draft=service.validate(edit(job),"test");drafts.add(draft);request(draft);
            assertThat(store.version(draft.versionId()).number()).isZero();
            assertThat(store.job(job.id()).version()).isEqualTo(before);
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM job_version WHERE job_id=? AND published_at IS NULL AND version_no IS NOT NULL",Integer.class,job.id())).isZero();
        Publish release=request(drafts.getFirst());var published=done(service.publish(release,"test"),"SUCCEEDED");
        assertThat(published.version()).isEqualTo(before+1);assertThat(store.job(job.id()).version()).isEqualTo(before+1);
        assertThat(store.version(drafts.getFirst().versionId()).number()).isEqualTo(before+1);
        assertThat(service.publish(release,"test").id()).isEqualTo(published.id());
        assertThat(store.job(job.id()).version()).isEqualTo(before+1);
        assertThatThrownBy(()->service.publish(request(drafts.get(1)),"test")).hasMessageContaining("生效版本");
        var next=service.validate(edit(store.job(job.id())),"test");
        assertThat(done(service.publish(request(next),"test"),"SUCCEEDED").version()).isEqualTo(before+2);
    }
    @Test void failedFirstPublicationDoesNotConsumeV1(){
        Draft source=store.jobs().stream().filter(j->j.version()>0).findFirst().orElseThrow().versions().getFirst().definition();
        Draft create=new Draft(null,0,"first version after failure","dws_test.daily_summary",source.dateColumn(),"TEMPLATE",source.computeSql(),"",
            new Schedule("EVERY",1,"DAY",null,null,null),List.of(),"",null);
        var failedDraft=service.validate(create,"test");
        doThrow(new JdbcDorisGateway.RemoteError(new SQLException("permission denied","42000",1105))).when(doris).create(anyString(),anyString(),anyString());
        done(service.publish(request(failedDraft),"test"),"FAILED");
        assertThat(store.version(failedDraft.versionId()).number()).isZero();assertThat(store.job(failedDraft.jobId()).version()).isZero();
        doCallRealMethod().when(doris).create(anyString(),anyString(),anyString());
        Draft retry=new Draft(failedDraft.jobId(),0,create.name(),create.target(),create.dateColumn(),create.mode(),create.computeSql(),"",create.schedule(),List.of(),"",null);
        var next=service.validate(retry,"test");var success=done(service.publish(request(next),"test"),"SUCCEEDED");
        assertThat(success.version()).isEqualTo(1);assertThat(store.version(next.versionId()).number()).isEqualTo(1);
        assertThat(store.version(failedDraft.versionId()).number()).isZero();
    }
}

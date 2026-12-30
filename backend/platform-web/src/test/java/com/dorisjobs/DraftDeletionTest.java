package com.dorisjobs;

import com.dorisjobs.job.PlatformService;
import static com.dorisjobs.model.Models.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:draft_delete_${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","spring.profiles.active=demo"})
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class DraftDeletionTest {
    @Autowired PlatformService service;
    @Autowired PlatformStore store;
    @MockitoSpyBean DemoDorisGateway doris;
    Job draft(){
        var d=store.jobs().stream().filter(j->j.version()>0).findFirst().orElseThrow().versions().getFirst().definition();
        var validated=service.validate(new Draft(null,0,"待发布草稿","dws_test.daily_summary",d.dateColumn(),"TEMPLATE",d.computeSql(),"",d.schedule(),List.of(),"",null),"test");
        return store.job(validated.jobId());
    }
    @Test void deletingDraftOnlyChangesPlatformStateAndKeepsHistory(){
        Job job=draft();int count=store.operations().size();clearInvocations(doris);
        var request=new Action("DELETE",job.name(),UUID.randomUUID().toString());Operation op=service.action(job.id(),request,"test");
        assertThat(op.status()).isEqualTo("SUCCEEDED");assertThat(op.payload().get("draftOnly")).isEqualTo(true);
        var deleted=store.job(job.id());assertThat(deleted.status()).isEqualTo("DELETED");assertThat(deleted.version()).isZero();assertThat(deleted.versions()).isEqualTo(job.versions());
        assertThat(service.action(job.id(),request,"test").id()).isEqualTo(op.id());assertThat(store.operations()).hasSize(count+1);verifyNoInteractions(doris);
    }
    @Test void confirmationIsRequiredAndDraftCannotBePausedOrResumed(){
        Job job=draft();int count=store.operations().size();clearInvocations(doris);
        assertThatThrownBy(()->service.action(job.id(),new Action("DELETE","wrong",UUID.randomUUID().toString()),"test")).hasMessageContaining("完整 Job 名称");
        for(String action:List.of("PAUSE","RESUME"))assertThatThrownBy(()->service.action(job.id(),new Action(action,null,UUID.randomUUID().toString()),"test")).hasMessageContaining("草稿尚未发布");
        assertThat(store.operations()).hasSize(count);assertThat(store.job(job.id()).status()).isEqualTo("DRAFT");verifyNoInteractions(doris);
    }
    @Test void uncertainPublicationPreventsDeletingDraftUntilRemoteResultIsResolved(){
        Job job=draft();clearInvocations(doris);var pending=store.begin(UUID.randomUUID().toString(),"test","PUBLISH",Map.of("jobId",job.id(),"target",job.target()));
        int before=store.operations().size();
        try{assertThatThrownBy(()->service.action(job.id(),new Action("DELETE",job.name(),UUID.randomUUID().toString()),"test")).hasMessageContaining("未完成操作");assertThat(store.operations()).hasSize(before);assertThat(store.job(job.id()).status()).isEqualTo("DRAFT");verifyNoInteractions(doris);}
        finally{store.updateOperation(pending.id(),"FAILED","test cleanup",pending.payload());}
    }
}

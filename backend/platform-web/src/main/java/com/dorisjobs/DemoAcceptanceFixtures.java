package com.dorisjobs;

import com.dorisjobs.job.PlatformService;
import com.dorisjobs.sql.SqlPolicy;

import static com.dorisjobs.model.Models.*;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 显式开启的本地批量验收数据，不在 prod 加载。 */
@Component
@Profile("demo")
@ConditionalOnProperty(name="platform.demo.acceptance-fixtures",havingValue="true")
public class DemoAcceptanceFixtures {
    private final DemoDorisGateway doris;
    private final PlatformStore store;
    private final SqlPolicy policy;
    private boolean seeded;
    public DemoAcceptanceFixtures(DemoDorisGateway doris,PlatformStore store,SqlPolicy policy){this.doris=doris;this.store=store;this.policy=policy;}
    @EventListener(ApplicationReadyEvent.class)
    @Order(100)
    public synchronized void seed(){
        if(seeded)return;
        doris.prepareAcceptanceTables();
        Tag tag=store.tags().stream().filter(t->t.name().equals("批量回填验收")).findFirst().orElseGet(()->store.saveTag(null,"批量回填验收",true));
        Set<String> targets=new HashSet<>();for(Job job:store.jobs())targets.add(job.target());
        for(int i=1;i<=150;i++){
            String suffix=String.format("%03d",i),target="dws.acceptance_"+suffix;
            if(targets.contains(target))continue;
            Draft draft=new Draft(null,0,"批量回填验收-"+suffix,target,"biz_date","TEMPLATE",PlatformService.SAMPLE_SQL,"",new Schedule("EVERY",1,"DAY",null,null,null),List.of(tag.id()),"本地 demo 验收样例，非真实 Doris 发布",null);
            doris.validate(draft);
            String nativeName="demo_acceptance_"+UUID.randomUUID().toString().replace("-","");
            Validation validation=store.saveValidated(draft,nativeName,policy.ddl(draft,nativeName),"demo-fixture");
            Version version=store.version(validation.versionId());
            store.activate(version,doris.create(nativeName,version.ddl(),version.definition().target()),List.of(tag),draft.publishNote());
        }
        seeded=true;
    }
}

package com.dorisjobs;

import com.dorisjobs.job.PlatformService;
import static com.dorisjobs.model.Models.*;
import static org.assertj.core.api.Assertions.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

@SpringBootTest(properties={"spring.profiles.active=demo","spring.datasource.url=jdbc:h2:mem:fixtures_${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","platform.demo.acceptance-fixtures=true"})
@DirtiesContext
class DemoAcceptanceFixturesTest {
    @Autowired PlatformStore store;
    @Autowired DemoDorisGateway doris;
    @Autowired PlatformService platform;
    @Autowired DemoAcceptanceFixtures fixtures;
    @Test void fixturesArePublishedAndTodayOverwriteRemovesStaleData(){
        var jobs=store.jobs().stream().filter(j->j.name().startsWith("批量回填验收-")).toList();
        assertThat(jobs).hasSize(150);assertThat(jobs).allMatch(j->j.version()==1);
        fixtures.seed();assertThat(store.jobs().stream().filter(j->j.name().startsWith("批量回填验收-")).count()).isEqualTo(150);
        Job job=jobs.getFirst();LocalDate today=LocalDate.now(ZoneId.of("Asia/Shanghai"));
        String query="SELECT business_code,event_count,amount FROM "+job.target()+" WHERE biz_date=DATE '"+today+"' ORDER BY business_code";
        assertThat(doris.query("before",query).rows()).hasSize(1);
        var preview=platform.preview(new Backfill(job.id(),1,"PROD","DAILY","SINGLE_DAY",today,today,PlatformService.SAMPLE_SQL.replace("DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY)","${dt}"),1));
        doris.write(preview.steps().getFirst().sql());
        var result=doris.query("after",query);assertThat(result.rows()).hasSize(2);
        assertThat(result.rows().toString()).contains("orders","payments").doesNotContain("stale_demo");
        assertThat(doris.tables().stream().filter(t->t.name().startsWith("dws.acceptance_")).count()).isEqualTo(150);
    }
}

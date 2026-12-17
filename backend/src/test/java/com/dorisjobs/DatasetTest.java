package com.dorisjobs;

import static org.assertj.core.api.Assertions.*;
import static com.dorisjobs.DatasetModels.*;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:datasets;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.profiles.active=demo"})
@Transactional
class DatasetTest {
    @Autowired DatasetSource source;
    @Autowired DatasetService service;
    @Autowired DatasetSource.Reader reader;
    @Autowired JdbcTemplate db;

    private final String name="ods.business_events";
    private final Partition latest=new Partition("biz_date","LATEST",null,null);
    private final Request request=new Request(name,latest,List.of("business_code","amount"));
    private Draft draft(String code,Inspection inspection,Long revision) {
        return new Draft(code,code,name,"每事件","ITDO","每天","",latest,inspection.hash(),revision,
                inspection.columns().stream().map(c->new Field(c.name(),c.name(),true,false,true)).toList());
    }

    @Test void deletionReleasesKeysButKeepsHistory() {
        var input=draft("EVENTS",source.inspect(request,false),null);
        var saved=service.save(null,input,"dev");
        assertThatThrownBy(()->service.delete(saved.id(),2,"dev")).hasMessageContaining("变更");
        service.delete(saved.id(),1,"dev");
        assertThat(service.list()).isEmpty();
        assertThat(service.binding(name)).isEmpty();
        assertThatThrownBy(()->service.get(saved.id())).hasMessageContaining("不存在");
        assertThat(service.history(saved.id())).hasSize(1);
        assertThat(service.save(null,input,"dev").id()).isNotEqualTo(saved.id());
    }

    @Test void concurrentRegistration() throws Exception {
        var inspection = source.inspect(request, false);
        var gate = new java.util.concurrent.CyclicBarrier(2);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var attempts = List.of("FIRST", "SECOND").stream().map(code -> pool.submit(() -> {
                gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
                try {
                    return service.save(null, draft(code, inspection, null), "dev").id();
                } catch (DuplicateKeyException duplicate) {
                    return "";
                }
            })).toList();
            var ids = new ArrayList<String>();
            for (var attempt : attempts) ids.add(attempt.get());
            assertThat(ids).containsOnlyOnce("");
            assertThat(ids).filteredOn(id -> !id.isEmpty()).hasSize(1);
        } finally {
            // Worker transactions commit independently of the test transaction.
            try (var c = db.getDataSource().getConnection(); var s = c.createStatement()) {
                String where = " WHERE dataset_id IN (SELECT id FROM metric_dataset WHERE code IN ('FIRST','SECOND'))";
                s.executeUpdate("DELETE FROM metric_dataset_schema_history" + where);
                s.executeUpdate("DELETE FROM metric_dataset_field" + where);
                s.executeUpdate("DELETE FROM metric_dataset WHERE code IN ('FIRST','SECOND')");
            }
        }
    }

    @Test void previewAndRestrictions() {
        var result=source.inspect(request,true);
        assertThat(result.rows()).hasSize(4);
        assertThat(result.rows().getFirst()).hasSize(2);
        assertThat(result.first()).isNotNull();
        assertThat(source.inspect(new Request(name,new Partition(null,"ALL",null,null),List.of("amount")),true).rows()).hasSize(20);
        assertThat(source.inspect(new Request(name,new Partition("biz_date","DAY",LocalDate.of(1990,1,1),null),null),false).hasData()).isFalse();
        for(var r:List.of(new Request("information_schema.tables",latest,null),
                new Request(name,new Partition("amount","LATEST",null,null),null),
                new Request(name,latest,List.of("amount, business_code")),
                new Request(name,latest,List.of()),
                new Request("ods.business_events;select",latest,null)))
            assertThatThrownBy(()->source.inspect(r,true)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void identityRevisionAndHistory() {
        var inspection=source.inspect(request,false);
        var saved=service.save(null,draft("event",inspection,null),"dev");
        assertThat(saved.config().code()).isEqualTo("EVENT");
        assertThat(service.list()).hasSize(1);
        assertThatThrownBy(()->service.save(null,draft("OTHER",inspection,null),"dev")).isInstanceOf(DuplicateKeyException.class);
        var updated=service.save(saved.id(),draft("renamed",inspection,1L),"dev");
        assertThat(updated.id()).isEqualTo(saved.id());
        assertThat(updated.config().code()).isEqualTo("RENAMED");
        assertThat(service.binding(name)).contains(saved.id());
        assertThat(updated.config().revision()).isEqualTo(2);
        assertThat(service.history(saved.id())).hasSize(2);
        assertThatThrownBy(()->service.save(saved.id(),saved.config(),"dev")).hasMessageContaining("重新打开");
    }

    @Test void driftAndProtection() throws SQLException {
        var saved=service.save(null,draft("event",source.inspect(request,false),null),"dev");
        db.update("INSERT INTO metric_dataset_usage VALUES(?,?,?,?,?,?,?)",Long.parseLong(saved.id()),"M","金额","V1",true,"amount","CALC");
        try(var c=reader.openDatasetReader();var s=c.createStatement()){
            s.execute("ALTER TABLE ods.business_events ADD extra INT");
            try {
                assertThatThrownBy(()->service.save(saved.id(),saved.config(),"dev")).hasMessageContaining("重新同步");
                var diff=service.review(saved.id(),request);
                assertThat(diff.changes()).extracting(Change::column).containsExactly("extra");
                assertThat(diff.affected()).isEmpty();
                var changed=draft("event",diff.inspection(),1L);
                var fields=new ArrayList<>(changed.fields());
                fields.set(2,new Field("amount","金额",false,false,true));
                var denied=new Draft(changed.code(),changed.name(),name,changed.grain(),changed.owner(),"","",latest,
                        changed.hash(),1L,fields);
                assertThatThrownBy(()->service.save(saved.id(),denied,"dev")).hasMessageContaining("停用");
                assertThat(service.get(saved.id()).config().revision()).isEqualTo(1);
                db.update("UPDATE metric_dataset_usage SET live=FALSE");
                assertThat(service.save(saved.id(),denied,"dev").config().fields()).hasSize(4);
            } finally { s.execute("ALTER TABLE ods.business_events DROP COLUMN extra"); }
        }
    }
}

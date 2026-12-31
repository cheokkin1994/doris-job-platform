package com.dorisjobs.metric;

import com.dorisjobs.DatasetService;
import com.dorisjobs.DatasetSource;
import com.dorisjobs.model.Models;
import com.dorisjobs.PlatformStore;

import static com.dorisjobs.DatasetModels.*;
import static com.dorisjobs.metric.MetricRules.*;
import static org.assertj.core.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:metricdrafts;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.profiles.active=demo"})
@Transactional
class MetricDraftTest {
    @Test void rollingPartitionsIncludeToday() {
        var today=java.time.LocalDate.of(2024,3,31);
        Map.of("TODAY",0,"YESTERDAY",1,"LAST_7",6,"LAST_30",29,"LAST_MONTH",30).forEach((mode,days)->{
            var result=DatasetSource.resolve(new Partition("dt",mode,null,null),today);
            assertThat(result.start()).isEqualTo(today.minusDays(days));
            assertThat(result.end()).isEqualTo(days<2 ? null : today);
        });
    }

    @Autowired MetricTrialController trials;
    @Autowired PlatformStore store;
    @Autowired MetricDraftController metrics;
    @Autowired MetricDomainController domains;
    @Autowired DatasetService datasets;
    @Autowired DatasetSource source;
    private final Partition partition=new Partition("dt","LATEST",null,null);
    private Dataset setup() {
        var table="ads.research_output";
        var result=source.inspect(new Request(table,partition,null),false);
        return datasets.save(null,new Draft("PAPERS","科研成果",table,"学院","张老师","","",partition,result.hash(),null,
            result.columns().stream().map(c->new Field(c.name(),c.name(),c.name().equals("papers"),
                c.name().equals("faculty"),!c.name().equals("papers"))).toList()),"dev");
    }
    private Config config(String expression,String filter) {
        return new Config("论文篇数","科研处","陈","张","篇",0,
            new Calculation("CUSTOM",null,null,expression),partition,List.of("faculty"),List.of("dt"),
            new Filter(true,filter,"AND",List.of()));
    }
    @Test void codeFormatDoesNotRequireDomainPrefix() {
        for (String label : List.of("指标编码", "主题域编码")) {
            for (String invalid : List.of("1A", "_AB", "A B", "A-B", "A中", "ß", "A".repeat(65)))
                assertThatThrownBy(() -> MetricRules.code(invalid, label)).isInstanceOf(IllegalArgumentException.class);
            assertThat(MetricRules.code(" paper_cnt2 ", label)).isEqualTo("PAPER_CNT2");
            assertThat(MetricRules.code("a".repeat(64), label)).isEqualTo("A".repeat(64));
        }
    }

    @Test void expressionPermissions() {
        var ds=setup();
        var refs=new MetricRules().validate(config("ROUND(SUM(CASE WHEN faculty = 'A' THEN papers ELSE 0 END) / NULLIF(SUM(papers),0),2)",
                "YEAR(dt)=2026 AND faculty IN ('A','B')"),ds);
        assertThat(refs).contains(new Ref("papers","CALC"),new Ref("faculty","FILTER"),new Ref("dt","PARTITION"));
        for(String bad:List.of("SUM(faculty)","SUM(papers) OVER ()","SUM((SELECT papers))","SUM(AVG(papers))",
                "SUM(papers)+papers","SUM(papers); SELECT 1","SUM(papers) xyz","unknown(SUM(papers))"))
            assertThatThrownBy(()->new MetricRules().validate(config(bad,""),ds)).as(bad).isInstanceOf(IllegalArgumentException.class);
        for(String bad:List.of("papers>0","AVG(papers)>0","dt IN (SELECT dt)","YEAR(dt)=2026 --test"))
            assertThatThrownBy(()->new MetricRules().validate(config("SUM(papers)",bad),ds)).as(bad).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void tagScopesAndReferences() {
        var ds=setup();
        var domain=domains.create(new MetricDomainController.Domain(null,"R","科研","科研处","张","",true,null),null);
        var common=store.saveTag(null,"公共",true);
        var job=store.saveTag(null,"调度",true,Models.TagScope.JOB);
        var metric=store.saveTag(null,"校级",true,Models.TagScope.METRIC);
        assertThat(store.checkedTags(null,List.of(common.id(),job.id()))).hasSize(2);
        assertThatThrownBy(()->store.checkedTags(null,List.of(metric.id()))).hasMessageContaining("指标专属");
        var config=config("SUM(papers)","");
        var ids=List.of(common.id(),metric.id());
        var input=new MetricDraftController.Input("TEST","论文",domain.id(),ds.id(),1L,1L,config,ids);
        var draft=metrics.create(input,null);
        assertThat(draft.tagIds()).containsExactlyInAnyOrderElementsOf(ids);
        assertThat(store.tagInfo()).anyMatch(t->t.id().equals(metric.id()) && t.metricCount()==1);
        assertThatThrownBy(()->store.deleteTag(metric.id())).hasMessageContaining("指标引用");
        store.saveTag(common.id(),"公共",true,Models.TagScope.JOB);
        store.saveTag(metric.id(),"校级",false);
        assertThat(metrics.update(draft.id(),input,null).tagIds()).hasSize(2);
        metrics.discard(draft.id(),2);
        assertThatThrownBy(()->metrics.create(new MetricDraftController.Input("OTHER","论文",domain.id(),ds.id(),
                1L,null,config,List.of(job.id())),null)).hasMessageContaining("Job 专属");
    }

    @Test void trialUsesCurrentRangeAndNeverPersistsOverrides() {
        var ds=setup();
        var domain=domains.create(new MetricDomainController.Domain(null,"R","科研","科研处","张","",true,null),null);
        var saved=metrics.create(new MetricDraftController.Input("papers","论文",domain.id(),ds.id(),1L,null,
            config("SUM(papers)","YEAR(dt)=2026"),List.of()),null);
        var base=new MetricTrialController.Trial(1L,List.of(),null,null);
        assertThat(trials.explain(saved.id(),base).rows()).isEmpty();
        assertThat(trials.trial(saved.id(),base).rows()).containsExactly(List.of("34"));
        var override=new Partition("dt","DAY",java.time.LocalDate.of(2026,6,29),null);
        var altered=new MetricTrialController.Trial(1L,List.of("faculty"),override,null);
        assertThat(trials.trial(saved.id(),altered).rows()).containsExactly(List.of("商学院","12"));
        assertThat(trials.trial(saved.id(),base).rows()).containsExactly(List.of("34"));
        var forbidden=new Filter(true,"faculty='X'","AND",List.of());
        assertThatThrownBy(()->trials.trial(saved.id(),new MetricTrialController.Trial(1L,List.of(),null,forbidden)))
                .hasMessageContaining("未开放验算");
        var relative=new Filter(false,"","AND",List.of(new Rule("dt","BETWEEN",null,null,"上月")));
        for(String day: List.of("2024-03-01","2026-01-15")) {
            var today=java.time.LocalDate.parse(day);
            var compiler=new MetricRules(today);
            compiler.validate(config("SUM(papers)",""),ds);
            assertThat(compiler.extra(relative,saved.config())).contains(">= ?","< ?");
            assertThat(compiler.params()).containsExactly(today.withDayOfMonth(1).minusMonths(1),today.withDayOfMonth(1));
        }
    }

    @Test void lifecycle() {
        var ds=setup();
        var domain=domains.create(new MetricDomainController.Domain(null,"R","科研","科研处","张","",true,null),null);
        var config=config("SUM(papers)","YEAR(dt)=2026");
        var input=new MetricDraftController.Input(" paper ","论文",domain.id(),ds.id(),1L,1L,config,List.of());
        var saved=metrics.create(input,null);
        assertThat(saved.code()).isEqualTo("PAPER");
        assertThat(datasets.blockers(ds.id())).isEmpty();
        assertThat(datasets.references(ds.id())).isNotEmpty().allMatch(r->!r.live());
        var update=new MetricDraftController.Input("new","论文",domain.id(),ds.id(),1L,1L,config,List.of());
        assertThat(metrics.update(saved.id(),update,null).revision()).isEqualTo(2);
        assertThat(datasets.references(ds.id())).allMatch(r->r.code().equals("NEW"));
        assertThatThrownBy(()->metrics.update(saved.id(),input,null)).hasMessageContaining("草稿已变更");
        datasets.save(ds.id(),ds.config(),"dev");
        assertThat(metrics.get(saved.id()).stale()).isTrue();
        assertThatThrownBy(()->metrics.create(input,null)).hasMessageContaining("数据集已变更");
        metrics.discard(saved.id(),2);
        assertThat(metrics.list()).isEmpty();
        assertThat(datasets.references(ds.id())).isEmpty();
    }
    @Autowired MetricBrowse browse;

    @Test void listsPageBeforeJoiningTagsAndKeepLiveAndDraftSeparate() {
        var ds = setup();
        var domain = domains.create(new MetricDomainController.Domain(null,"RESEARCH","科研","科研处","张","",true,null),null);
        var first = store.saveTag(null,"校级",true);
        var second = store.saveTag(null,"学院级",true);
        for (int i=0; i<21; i++) {
            var item = metrics.create(new MetricDraftController.Input("PUB_"+i,"科研成果"+i,domain.id(),
                    ds.id(),1L,null,config("SUM(papers)",""),List.of(first.id(),second.id())),null);
            if (i==0) publish(item);
        }
        var page = browse.page(1,false,domain.id(),"校级");
        assertThat(page.total()).isEqualTo(21);
        assertThat(page.items()).hasSize(20).allSatisfy(row -> assertThat(row.tagIds()).hasSize(2));
        assertThat(browse.page(2,false,"","论文篇数").items()).hasSize(1);
        assertThat(browse.page(1,false,"","%").items()).isEmpty();
        var live = browse.page(1,true,domain.id(),"pub_").items();
        assertThat(live).hasSize(1);
        var row = live.getFirst();
        assertThat(row.datasetId()).isEqualTo(ds.id());
        assertThat(row.mode()).isEqualTo("CUSTOM");
        assertThat(browse.live(row.id()).code()).isEqualTo("PUB_0");
        assertThat(browse.versions(row.id(),1).items()).hasSize(1);
        assertThat(browse.version(row.id(),1).snapshot().id()).isEqualTo(row.id());
        assertThat(releases.eventPage(row.id(),1).items()).isNotEmpty();
        assertThat(browse.dependencies(new MetricBrowse.References(Set.of(),Set.of("PUB_0")))).hasSize(1);
        assertThat(datasets.page(1,"papers","","").items()).hasSize(1);
        assertThat(datasets.page(1,"","ads.research_output",ds.id()).items()).hasSize(1);
        assertThat(domains.page(1,"科研",true).items()).contains(domain);
        assertThat(store.tagPage(1,"校级",Models.TagScope.COMMON).items()).hasSize(1);
        assertThatThrownBy(() -> browse.page(0,false,"","")).isInstanceOf(IllegalArgumentException.class);
    }

    @Autowired MetricReleases releases;
    private MetricDraftController.Draft publish(MetricDraftController.Draft d) {
        var plan=releases.preview(d.id(),false);
        var input=new MetricReleases.Publish(d.revision(),plan.hash(),true,true,"确认",UUID.randomUUID().toString());
        var result=releases.publish(d.id(),input,null);
        assertThat(releases.publish(d.id(),input,null)).isEqualTo(result);
        return result;
    }
    private MetricDraftController.Draft derived(String code,String domain,String formula) {
        var c=new Config(code,"研究处","陈","李","项",2,new Calculation("DERIVED",null,null,formula),
                null,null,List.of(),null);
        return metrics.create(new MetricDraftController.Input(code,code,domain,null,null,null,c,List.of()),null);
    }
    private void stop(String key) {
        var impact=releases.preview(key,true);
        releases.disable(key,new MetricReleases.Disable(metrics.get(key).revision(),impact.hash(),true),null);
    }
    @Test void deletedDatasetRequiresExplicitRebindingForDraftAndRestore() {
        var ds=setup();
        var domain=domains.create(new MetricDomainController.Domain(null,"R","科研","科研处","张","",true,null),null).id();
        var cfg=config("SUM(papers)","");
        var draft=metrics.create(new MetricDraftController.Input("NEW","新稿",domain,ds.id(),1L,null,cfg,List.of()),null);
        var live=publish(metrics.create(new MetricDraftController.Input("OLD","旧稿",domain,ds.id(),1L,null,cfg,List.of()),null));
        stop(live.id());
        datasets.delete(ds.id(),1,"dev");
        var replacement=setup();
        for(var key:List.of(draft.id(),live.id())) {
            var stale=metrics.get(key);
            assertThat(stale.stale()).isTrue();
            assertThatThrownBy(()->releases.preview(key,false)).hasMessageContaining("原数据集已删除");
            var fixed=metrics.update(key,new MetricDraftController.Input(stale.code(),stale.name(),domain,
                    replacement.id(),1L,stale.revision(),cfg,List.of()),null);
            assertThat(publish(fixed).datasetId()).isEqualTo(replacement.id());
        }
    }

    @Test void releaseLifecycle(){
        var ds=setup();
        var domain=domains.create(new MetricDomainController.Domain(null,"R","科研","科研处","张","",true,null),null).id();
        var d=metrics.create(new MetricDraftController.Input("papers","论文",domain,ds.id(),1L,null,
                config("SUM(papers)",""),List.of()),null);
        var key=d.id();
        var first=releases.preview(key,false);
        assertThatThrownBy(()->releases.publish(key,new MetricReleases.Publish(1,first.hash(),false,true,"ok","test"),null))
                .hasMessageContaining("验算");
        var saved=publish(d);
        assertThat(releases.catalog()).containsExactly(saved);
        assertThat(datasets.references(ds.id())).allMatch(Usage::live);
        var a=publish(derived("DOUBLE_CNT",domain,"${PAPERS} * 2"));
        var b=publish(derived("TOTAL",domain,"${DOUBLE_CNT} + ${PAPERS}"));
        var q=new MetricTrialController.Trial(b.revision(),List.of(),null,null,null,true);
        assertThat(trials.trial(b.id(),q).rows().getFirst().getLast()).isEqualTo("102");
        var grouped=new MetricTrialController.Trial(a.revision(),List.of("faculty"),null,null,null,true);
        assertThat(trials.trial(a.id(),grouped).rows()).isNotEmpty();
        assertThatThrownBy(()->stop(key)).hasMessageContaining("DOUBLE_CNT");
        var change=new MetricDraftController.Input("papers","论文总量",domain,ds.id(),1L,2L,
                config("SUM(papers)*2",""),List.of());
        var next=metrics.update(key,change,null);
        assertThat(releases.catalog()).contains(saved);
        assertThat(trials.trial(b.id(),q).rows().getFirst().getLast()).isEqualTo("102");
        var impact=releases.preview(key,false);
        assertThat(impact.affected()).hasSize(3);
        assertThatThrownBy(()->releases.publish(key,new MetricReleases.Publish(next.revision(),first.hash(),true,true,"ok","test"),null))
                .hasMessageContaining("重新确认");
        publish(next);
        assertThat(trials.trial(b.id(),q).rows().getFirst().getLast()).isEqualTo("204");
        assertThat(releases.versions(key)).hasSize(2);
        stop(b.id());
        stop(a.id());
        stop(key);
        assertThat(releases.catalog()).isEmpty();
        assertThat(datasets.references(ds.id())).noneMatch(Usage::live);
        publish(metrics.get(key));
        assertThat(datasets.references(ds.id())).anyMatch(Usage::live);
    }
    @Test void rejectCyclesAndKeepPublishedNamesAndTagsOnDiscard(){
        var ds=setup();
        var domain=domains.create(new MetricDomainController.Domain(null,"R","科研","科研处","张","",true,null),null).id();
        var tag=store.saveTag(null,"科研",true);
        var base=publish(metrics.create(new MetricDraftController.Input("BASE","论文",domain,ds.id(),1L,null,
                config("SUM(papers)",""),List.of(tag.id())),null));
        var a=publish(derived("SECOND",domain,"${BASE} * 2"));
        var b=publish(derived("THIRD",domain,"${SECOND}+1"));
        var loop=new Config("循环","科研","陈","张","篇",2,new Calculation("DERIVED",null,null,"${THIRD} + 2"),
                null,null,List.of(),null);
        assertThatThrownBy(()->metrics.update(a.id(),new MetricDraftController.Input("SECOND","SECOND",domain,null,null,
                2L,loop,List.of()),null)).hasMessageContaining("循环引用");
        var next=metrics.update(base.id(),new MetricDraftController.Input("NEW","论文新口径",domain,ds.id(),1L,2L,
                config("COUNT(papers)",""),List.of()),null);
        assertThat(store.tagInfo()).anyMatch(t->t.id().equals(tag.id()) && t.metricCount()==1);
        assertThatThrownBy(()->metrics.create(new MetricDraftController.Input("OTHER","论文",domain,ds.id(),1L,null,
                config("SUM(papers)",""),List.of()),null)).hasMessageContaining("已发布指标");
        metrics.discard(base.id(),next.revision());
        var clean=metrics.get(base.id());
        assertThat(clean.dirty()).isFalse();
        assertThat(clean.name()).isEqualTo(base.name());
        assertThat(clean.tagIds()).containsExactly(tag.id());
        assertThat(releases.catalog()).containsExactlyInAnyOrder(base,a,b);
        assertThatThrownBy(()->derived("INVALID",domain,"${BASE} + (SELECT 1)")).hasMessageContaining("不支持");
    }

    @Test void draftOnlyDependencyDoesNotBlockDisableButPreventsPublication(){
        var ds=setup();
        var domain=domains.create(new MetricDomainController.Domain(null,"R","科研","科研处","张","",true,null),null).id();
        var direct=new Config("直接取值","科研","陈","张","篇",2,new Calculation("DIRECT",null,"papers",null),
                partition,List.of(),List.of(),new Filter(false,null,"AND",List.of()));
        var base=publish(metrics.create(new MetricDraftController.Input("DIRECT","论文",domain,ds.id(),1L,null,direct,List.of()),null));
        var child=derived("DER",domain,"${DIRECT}/2");
        assertThatThrownBy(()->trials.trial(child.id(),new MetricTrialController.Trial(1L,List.of(),null,null)))
                .hasMessageContaining("多行");
        assertThat(releases.preview(base.id(),true).affected()).allMatch(MetricReleases.Impact::draft);
        stop(base.id());
        assertThatThrownBy(()->releases.preview(child.id(),false)).hasMessageContaining("上游指标已停用");
    }
    @Test void sharedLeafAndUnevenBranchesUseOneCtePerDepth(){
        var ds=setup();
        var domain=domains.create(new MetricDomainController.Domain(null,"R","科研","科研处","张","",true,null),null).id();
        publish(metrics.create(new MetricDraftController.Input("BASE","论文",domain,ds.id(),1L,null,
                config("SUM(papers)","YEAR(dt)=2026"),List.of()),null));
        publish(derived("LEFT_A",domain,"${BASE} * 2"));
        publish(derived("LEFT_B",domain,"${LEFT_A} + 1"));
        publish(derived("RIGHT_A",domain,"${BASE} + 3"));
        var root=derived("TOTAL",domain,"${LEFT_B} + ${RIGHT_A}");
        var request=new MetricTrialController.Trial(root.revision(),List.of(),null,null);
        var result=trials.trial(root.id(),request);
        assertThat(result.sql()).startsWith("WITH metric_base AS")
                .containsOnlyOnce("metric_level_1 AS").containsOnlyOnce("metric_level_2 AS")
                .doesNotContain("metric_level_3");
        assertThat(result.sources()).hasSize(1);
        assertThat(result.columns()).containsExactly("BASE","LEFT_A","LEFT_B","RIGHT_A","TOTAL");
        assertThat(result.rows()).containsExactly(List.of("34","68","69","37","106"));
        assertThat(trials.explain(root.id(),request).sql()).isEqualTo(result.sql());
    }
    @Test void deletionProtectsReferencesAndPreservesOnlyReleasedHistory(){
        var ds=setup();
        var domain=domains.create(new MetricDomainController.Domain(null,"R","科研","科研处","张","",true,null),null).id();
        var tag=store.saveTag(null,"公开",true);
        var input=new MetricDraftController.Input("BASE","论文",domain,ds.id(),1L,null,
                config("SUM(papers)",""),List.of(tag.id()));
        var base=publish(metrics.create(input,null));
        String id=base.id();
        assertThatThrownBy(()->datasets.delete(ds.id(),1,"dev")).hasMessageContaining("BASE · 已发布");
        assertThatThrownBy(()->metrics.delete(id,2,null)).hasMessageContaining("先停用");
        var child=derived("OTHER",domain,"${BASE} * 2");
        stop(id);
        assertThatThrownBy(()->metrics.delete(id,2,null)).hasMessageContaining("变更");
        assertThatThrownBy(()->metrics.delete(id,3,null)).hasMessageContaining("OTHER");
        metrics.delete(child.id(),child.revision(),null);
        assertThat(metrics.list()).hasSize(1);
        var renamed=new MetricDraftController.Input("OLD_DRAFT","旧稿",domain,ds.id(),1L,3L,
                config("SUM(papers)",""),List.of(tag.id()));
        var changed=metrics.update(id,renamed,null);
        assertThat(datasets.blockers(ds.id())).isEmpty();
        metrics.delete(id,changed.revision(),()->"tester");
        assertThat(metrics.list()).isEmpty();
        assertThat(releases.catalog()).isEmpty();
        assertThat(datasets.references(ds.id())).isEmpty();
        assertThat(store.tagInfo()).anyMatch(t->t.id().equals(tag.id()) && t.metricCount()==0);
        assertThatThrownBy(()->metrics.update(id,renamed,null)).hasMessageContaining("删除");
        assertThat(releases.versions(id).getFirst().snapshot()).isEqualTo(base);
        assertThat(releases.events(id).getFirst()).containsEntry("action","删除").containsEntry("actor","tester");
        assertThat(publish(metrics.create(input,null)).id()).isNotEqualTo(id);
        assertThat(metrics.create(renamed,null).id()).isNotEqualTo(id);
    }
}

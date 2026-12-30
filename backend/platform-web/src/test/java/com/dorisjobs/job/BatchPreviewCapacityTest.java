package com.dorisjobs.job;

import com.dorisjobs.PlatformStore;


import static com.dorisjobs.model.Models.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import java.time.*;
import java.util.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class BatchPreviewCapacityTest {
    BatchBackfill request(int jobs,int days){
        LocalDate day=LocalDate.of(2026,12,1);
        return new BatchBackfill(IntStream.range(0,jobs).mapToObj(i->new Backfill("job-"+i,1,"PROD","DAILY","SINGLE_DAY",day,day.plusDays(days-1),"SELECT ${dt}",1)).toList());
    }
    @Test void moreThanTwoHundredJobsCanPreviewInBackgroundWithOwnerIsolation(){
        PlatformService platform=mock(PlatformService.class);
        when(platform.preview(any(),eq(false))).thenAnswer(call->{
            Backfill b=call.getArgument(0);
            return new BackfillPreview(UUID.randomUUID().toString(),b,"ads."+b.jobId(),List.of(new BackfillStep(b.start().toString(),"p1","label","INSERT ...","QUEUED",1,null,null,null,null)));
        });
        try(BatchCloser closer=new BatchCloser(new BatchBackfillService(platform,mock(PlatformStore.class)))){
            BatchBackfillService service=closer.service;
            String id=service.startPreview(request(201,1),"alice").get("id").toString();
            assertThatThrownBy(()->service.previewProgress(id,"bob")).hasMessageContaining("不属于");
            await().atMost(Duration.ofSeconds(5)).untilAsserted(()->assertThat(service.previewProgress(id,"alice").get("status")).isEqualTo("SUCCEEDED"));
            var progress=service.previewProgress(id,"alice");
            assertThat(progress.get("completed")).isEqualTo(201);
            assertThat((List<?>)((Map<?,?>)progress.get("preview")).get("jobs")).hasSize(201);
            verify(platform).retainBatchPreviews(argThat(list->list.size()==201));
        }
    }
    @Test void totalDateUnitsAreRejectedBeforeAnyDorisWork(){
        PlatformService platform=mock(PlatformService.class);
        try(BatchCloser closer=new BatchCloser(new BatchBackfillService(platform,mock(PlatformStore.class)))){
            assertThatThrownBy(()->closer.service.startPreview(request(101,100),"alice")).hasMessageContaining("10000");
            verifyNoInteractions(platform);
        }
    }
    record BatchCloser(BatchBackfillService service) implements AutoCloseable {public void close(){service.close();}}
}

package com.dorisjobs;

import java.time.LocalDate;
import java.util.*;

public final class DatasetModels {
    private DatasetModels() {}
    public record Column(String name,String type,String comment,String kind) {
        public boolean isDate(){ return "DATE".equalsIgnoreCase(type) || "DATEV2".equalsIgnoreCase(type); }
    }
    public record Field(String name,String label,boolean calc,boolean group,boolean filter) {}
    public record Partition(String column,String mode,LocalDate start,LocalDate end) {}
    public record Request(String source,Partition partition,List<String> previewFields) {}
    public record Inspection(String hash,List<Column> columns,LocalDate first,LocalDate last,
                             boolean hasData,List<String> selected,List<List<String>> rows) {}
    public record Draft(String code,String name,String source,String grain,String owner,String frequency,
                        String description,Partition partition,String hash,Long revision,List<Field> fields) {}
    public record Dataset(String id,Draft config,List<Column> columns,String verifiedAt) {}
    public record Change(String column,String kind,String before,String after) {}
    public record Usage(String code,String name,String version,boolean live,String column,String kind) {}
    public record Review(Inspection inspection,List<Change> changes,List<Usage> affected) {}
}

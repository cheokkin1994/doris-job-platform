package com.dorisjobs;

import static com.dorisjobs.DatasetModels.*;
import java.security.Principal;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/datasets")
public class DatasetController {
    private final DatasetService service;
    private final DatasetSource source;

    public DatasetController(DatasetService service, DatasetSource source) {
        this.service = service;
        this.source = source;
    }

    @GetMapping public List<Map<String,Object>> list(){return service.list();}
    @GetMapping("/page")
    public ListPage<Map<String,Object>> page(@RequestParam int page, @RequestParam(defaultValue="") String search,
            @RequestParam(defaultValue="") String source, @RequestParam(defaultValue="") String selected) {
        return service.page(page, search, source, selected);
    }
    @GetMapping("/sources") public List<String> sources(){return source.sources();}
    @GetMapping("/{id}") public Dataset get(@PathVariable String id){return service.get(id);}
    @GetMapping("/{id}/references") public List<Usage> refs(@PathVariable String id){return service.references(id);}
    @GetMapping("/{id}/history") public List<Map<String,Object>> history(@PathVariable String id){return service.history(id);}
    @PostMapping("/inspect") public Inspection inspect(@RequestBody Request r){return source.inspect(r,false);}
    @PostMapping("/preview") public Inspection preview(@RequestBody Request r){return source.inspect(r,true);}
    @PostMapping("/{id}/diff") public Review review(@PathVariable String id,@RequestBody Request r){return service.review(id,r);}

    @GetMapping("/{id}/blockers") public Set<String> blockers(@PathVariable String id){return service.blockers(id);}

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String id, @RequestParam long revision, Principal principal) {
        service.delete(id, revision, principal == null ? "demo" : principal.getName());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Dataset create(@RequestBody Draft d, Principal principal){
        return save(null,d,principal);
    }
    @PutMapping("/{id}") public Dataset update(@PathVariable String id,@RequestBody Draft d, Principal principal){
        return save(id,d,principal);
    }

    private Dataset save(String id, Draft d, Principal principal) {
        try {
            return service.save(id, d, principal == null ? "demo" : principal.getName());
        } catch (DuplicateKeyException e) {
            // Read after rollback so the winner of a concurrent registration is visible.
            var existing = service.binding(d.source()).filter(key -> !key.equals(id));
            if (existing.isPresent()) throw new SourceInUse(existing.get());
            throw e;
        }
    }

    static class SourceInUse extends RuntimeException {
        final String id;
        SourceInUse(String id) { this.id = id; }
    }

    @ExceptionHandler(SourceInUse.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String,String> sourceInUse(SourceInUse e) {
        return Map.of("code","DATASET_SOURCE_IN_USE","datasetId",e.id,
                "message","关联表已被其他数据集使用，请返回列表刷新");
    }

    @ExceptionHandler(DuplicateKeyException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String,String> duplicate(){return Map.of("message","数据集名称、编码或关联表已被使用，请刷新列表核对");}

    @ExceptionHandler(DatasetService.Conflict.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String,Object> conflict(DatasetService.Conflict e) {
        var names=e.affected.stream().filter(Usage::live).map(Usage::name).distinct().toList();
        return Map.of("message",e.getMessage()+(names.isEmpty()?"":"："+String.join("、",names)),"affected",e.affected);
    }
}

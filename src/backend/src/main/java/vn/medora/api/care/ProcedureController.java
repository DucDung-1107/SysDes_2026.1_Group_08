package vn.medora.api.care;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import static vn.medora.api.care.CareDtos.*;

@RestController @RequestMapping("/api/facilities/{facility}")
public class ProcedureController {
    private final ProcedureService service;
    public ProcedureController(ProcedureService service) { this.service=service; }
    @PostMapping("/orders/search") public vn.medora.api.identity.AccountDtos.PageView<Map<String,Object>> search(
        @PathVariable UUID facility,@Valid @RequestBody OrderSearch input) { return service.search(facility,input,false); }
    @PostMapping("/procedure-queue/search") public vn.medora.api.identity.AccountDtos.PageView<Map<String,Object>> queueSearch(
        @PathVariable UUID facility,@Valid @RequestBody OrderSearch input) { return service.search(facility,input,true); }
    @PostMapping("/order-contexts/search") public vn.medora.api.identity.AccountDtos.PageView<Map<String,Object>> contexts(
        @PathVariable UUID facility,@Valid @RequestBody OrderSearch input) { return service.contexts(facility,input); }
    @PutMapping("/services/{id}/requirements") public Map<String,Object> requirements(@PathVariable UUID facility,@PathVariable UUID id,@Valid @RequestBody RequirementsInput r) { return service.requirements(facility,id,r); }
    @PutMapping("/encounters/{encounter}/consultation-service") public Map<String,Object> consultation(@PathVariable UUID facility,@PathVariable UUID encounter,@Valid @RequestBody ServiceSelection r) { return service.consultation(facility,encounter,r); }
    @GetMapping("/encounters/{encounter}/orders") public List<Map<String,Object>> list(@PathVariable UUID facility,@PathVariable UUID encounter) { return service.list(facility,encounter); }
    @PostMapping("/encounters/{encounter}/orders") public Map<String,Object> create(@PathVariable UUID facility,@PathVariable UUID encounter,@RequestHeader(value="Idempotency-Key",required=false) String key,@Valid @RequestBody OrderInput r) { return service.create(facility,encounter,key,r); }
    @GetMapping("/procedure-queue") public List<Map<String,Object>> queue(@PathVariable UUID facility,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) { return service.queue(facility,page,size); }
    @GetMapping("/orders/{id}") public Map<String,Object> get(@PathVariable UUID facility,@PathVariable UUID id) { return service.get(facility,id); }
    @GetMapping("/orders/{id}/events") public vn.medora.api.identity.AccountDtos.PageView<Map<String,Object>> events(
        @PathVariable UUID facility,@PathVariable UUID id,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) { return service.events(facility,id,page,size); }
    @PutMapping("/orders/{id}/allocation") public Map<String,Object> allocate(@PathVariable UUID facility,@PathVariable UUID id,@RequestHeader(value="Idempotency-Key",required=false) String key,@Valid @RequestBody AllocationInput r) { return service.allocate(facility,id,key,r); }
    @PostMapping("/orders/{id}/actions") public Map<String,Object> action(@PathVariable UUID facility,@PathVariable UUID id,@RequestHeader(value="Idempotency-Key",required=false) String key,@Valid @RequestBody OrderAction r) { return service.action(facility,id,key,r); }
    @PostMapping("/orders/{id}/review") public Map<String,Object> review(@PathVariable UUID facility,@PathVariable UUID id,@RequestHeader(value="Idempotency-Key",required=false) String key,@Valid @RequestBody ReasonVersion r) { return service.review(facility,id,key,r); }
}

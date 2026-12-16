package vn.medora.api.finance;

import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import vn.medora.api.common.VersionRequest;
import vn.medora.api.identity.AccountDtos.PageView;
import java.util.*;
import java.nio.charset.StandardCharsets;
import static vn.medora.api.finance.FinanceDtos.*;

@RestController @RequestMapping("/api/facilities/{facility}")
public class BillingController {
    private final BillingService service;
    public BillingController(BillingService service) { this.service=service; }
    @GetMapping("/service-prices") public List<Map<String,Object>> prices(@PathVariable UUID facility,@RequestParam(required=false) UUID serviceId) { return service.prices(facility,serviceId); }
    @PostMapping("/service-prices/search") public PageView<Map<String,Object>> searchPrices(@PathVariable UUID facility,@Valid @RequestBody PriceSearch r) { return service.searchPrices(facility,r); }
    @GetMapping("/service-prices/{id}") public Map<String,Object> getPrice(@PathVariable UUID facility,@PathVariable UUID id) { return service.getPrice(facility,id); }
    @PostMapping("/service-prices") public Map<String,Object> price(@PathVariable UUID facility,@Valid @RequestBody PriceInput r) { return service.price(facility,r); }
    @PostMapping("/service-prices/{id}/end") public Map<String,Object> endPrice(@PathVariable UUID facility,@PathVariable UUID id,@Valid @RequestBody PriceEnd r) { return service.endPrice(facility,id,r); }
    @PostMapping("/encounters/{encounter}/invoice") public Map<String,Object> create(@PathVariable UUID facility,@PathVariable UUID encounter,@RequestHeader(value="Idempotency-Key",required=false) String key) { return service.create(facility,encounter,key); }
    @GetMapping("/invoices") public List<Map<String,Object>> list(@PathVariable UUID facility,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) { return service.list(facility,page,size); }
    @PostMapping("/invoices/search") public PageView<Map<String,Object>> searchInvoices(@PathVariable UUID facility,@Valid @RequestBody InvoiceSearch input) { return service.searchInvoices(facility,input); }
    @PostMapping("/payments/search") public PageView<Map<String,Object>> searchPayments(@PathVariable UUID facility,@Valid @RequestBody PaymentSearch input) { return service.searchPayments(facility,input); }
    @PostMapping("/refunds/search") public PageView<Map<String,Object>> searchRefunds(@PathVariable UUID facility,@Valid @RequestBody RefundSearch input) { return service.searchRefunds(facility,input); }
    @PostMapping("/invoice-contexts/search") public PageView<Map<String,Object>> invoiceContexts(@PathVariable UUID facility,@Valid @RequestBody InvoiceContextSearch input) { return service.invoiceContexts(facility,input); }
    @GetMapping("/invoice-contexts/{encounter}") public Map<String,Object> invoiceContext(@PathVariable UUID facility,@PathVariable UUID encounter) { return service.invoiceContext(facility,encounter); }
    @GetMapping("/invoices/{id}") public Map<String,Object> get(@PathVariable UUID facility,@PathVariable UUID id) { return service.get(facility,id); }
    @GetMapping("/invoices/{id}/items") public PageView<Map<String,Object>> items(@PathVariable UUID facility,@PathVariable UUID id,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) { return service.invoiceItems(facility,id,page,size); }
    @GetMapping("/invoices/{id}/payments") public PageView<Map<String,Object>> payments(@PathVariable UUID facility,@PathVariable UUID id,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) { return service.invoicePayments(facility,id,page,size); }
    @GetMapping("/invoices/{id}/refunds") public PageView<Map<String,Object>> refunds(@PathVariable UUID facility,@PathVariable UUID id,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) { return service.invoiceRefunds(facility,id,page,size); }
    @PostMapping("/invoices/{id}/discount") public Map<String,Object> discount(@PathVariable UUID facility,@PathVariable UUID id,@Valid @RequestBody DiscountInput r) { return service.discount(facility,id,r); }
    @PostMapping("/invoices/{id}/issue") public Map<String,Object> issue(@PathVariable UUID facility,@PathVariable UUID id,@Valid @RequestBody VersionRequest r) { return service.issue(facility,id,r.version()); }
    @PostMapping("/invoices/{id}/payments") public Map<String,Object> payment(@PathVariable UUID facility,@PathVariable UUID id,@RequestHeader(value="Idempotency-Key",required=false) String key,@Valid @RequestBody PaymentInput r) { return service.payment(facility,id,key,r); }
    @GetMapping("/payments/{id}/receipt")
    public ResponseEntity<Map<String,Object>> receipt(@PathVariable UUID facility,@PathVariable UUID id) {
        var receipt = service.receipt(facility,id);
        var disposition = ContentDisposition.attachment()
            .filename(Objects.toString(receipt.get("code"), "receipt") + ".json", StandardCharsets.UTF_8).build();
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
            .header("Content-Disposition", disposition.toString()).header("X-Content-Type-Options", "nosniff").body(receipt);
    }
    @GetMapping("/payments/{id}") public Map<String,Object> payment(@PathVariable UUID facility,@PathVariable UUID id) { return service.getPayment(facility,id); }
    @GetMapping("/invoices/{id}/payment-requests/{key}") public Map<String,Object> paymentStatus(@PathVariable UUID facility,@PathVariable UUID id,@PathVariable String key) { return service.paymentStatus(facility,id,key); }
    @GetMapping("/encounters/{encounter}/invoice-requests/{key}") public Map<String,Object> invoiceStatus(@PathVariable UUID facility,@PathVariable UUID encounter,@PathVariable String key) { return service.invoiceCreationStatus(facility,encounter,key); }
    @PostMapping("/refunds") public Map<String,Object> requestRefund(@PathVariable UUID facility,@RequestHeader(value="Idempotency-Key",required=false) String key,@Valid @RequestBody RefundInput r) { return service.requestRefund(facility,key,r); }
    @GetMapping("/payments/{id}/refund-requests/{key}") public Map<String,Object> refundRequestStatus(@PathVariable UUID facility,@PathVariable UUID id,@PathVariable String key) { return service.refundRequestStatus(facility,id,key); }
    @GetMapping("/refunds/{id}") public Map<String,Object> refund(@PathVariable UUID facility,@PathVariable UUID id) { return service.refund(facility,id); }
    @GetMapping("/refunds/{id}/events") public PageView<Map<String,Object>> refundEvents(@PathVariable UUID facility,@PathVariable UUID id,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) { return service.refundEvents(facility,id,page,size); }
    @GetMapping("/refunds/{id}/approval-requests/{key}") public Map<String,Object> refundApprovalStatus(@PathVariable UUID facility,@PathVariable UUID id,@PathVariable String key) { return service.refundDecisionStatus(facility,id,key,false); }
    @GetMapping("/refunds/{id}/execution-requests/{key}") public Map<String,Object> refundExecutionStatus(@PathVariable UUID facility,@PathVariable UUID id,@PathVariable String key) { return service.refundDecisionStatus(facility,id,key,true); }
    @PostMapping("/refunds/{id}/approval") public Map<String,Object> approve(@PathVariable UUID facility,@PathVariable UUID id,@RequestHeader(value="Idempotency-Key",required=false) String key,@Valid @RequestBody ApprovalInput r) { return service.approve(facility,id,key,r); }
    @PostMapping("/refunds/{id}/execute") public Map<String,Object> execute(@PathVariable UUID facility,@PathVariable UUID id,@RequestHeader(value="Idempotency-Key",required=false) String key,@Valid @RequestBody VersionRequest r) { return service.execute(facility,id,key,r.version()); }
}

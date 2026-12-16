package vn.medora.api.governance;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;
import java.util.*;

@RestController @RequestMapping("/api/facilities/{facility}")
public class ReportController {
    private final ReportService service;
    public ReportController(ReportService service) { this.service=service; }
    @GetMapping({"/dashboard","/reports/operations"}) public Map<String,Object> dashboard(@PathVariable UUID facility,@RequestParam Instant from,@RequestParam Instant to) { return service.operations(facility,from,to); }
    @GetMapping("/reports/revenue") public Map<String,Object> revenue(@PathVariable UUID facility,@RequestParam Instant from,@RequestParam Instant to) { return service.revenue(facility,from,to,false); }
    @GetMapping("/reports/revenue.csv") public ResponseEntity<String> revenueCsv(@PathVariable UUID facility,@RequestParam Instant from,@RequestParam Instant to) {
        return csv(service.exportRevenue(facility,from,to),"medora-revenue.csv");
    }
    @GetMapping("/reports/invoices.csv") public ResponseEntity<String> invoices(@PathVariable UUID facility,@RequestParam Instant from,@RequestParam Instant to,
        @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="100") int size) {
        return csv(service.exportInvoices(facility,from,to,page,size),"medora-invoices.csv");
    }
    private ResponseEntity<String> csv(ReportService.CsvReport report,String name) {
        byte[] bytes = report.body().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String digest;
        try {
            digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Required SHA-256 implementation unavailable", exception);
        }
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
            .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=\""+name+"\"")
            .header("X-Export-SHA256",digest).header("X-Export-Rows",Integer.toString(report.rows()))
            .header(HttpHeaders.CACHE_CONTROL,"no-store").body(report.body());
    }
}

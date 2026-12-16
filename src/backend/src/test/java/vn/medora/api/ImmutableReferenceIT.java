package vn.medora.api;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class ImmutableReferenceIT extends IntegrationSupport {
    @Autowired PlatformTransactionManager transactions;
    record Reference(String table,String key,String kind,String prefix,String time) { }
    static final List<Reference> REFERENCES = List.of(
        new Reference("encounter","encounter_id","ENCOUNTER","LK","created_at"),
        new Reference("prescription","prescription_id","PRESCRIPTION","DT","created_at"),
        new Reference("procedure_order","order_id","PROCEDURE","CD","created_at"),
        new Reference("invoice","invoice_id","INVOICE","HD","created_at"),
        new Reference("payment","payment_id","PAYMENT","TT","recorded_at"),
        new Reference("refund","refund_id","REFUND","HT","requested_at")
    );

    @Test void goldenV9FormattingAndNewYearUseTheSourceRowTime() throws Exception {
        UUID encounter=walkIn(patient("Synthetic reference calendar"));
        UUID first=UUID.randomUUID(),second=UUID.randomUUID(),third=UUID.randomUUID();
        jdbc.update("""
            insert into medora.prescription(id,facility_id,encounter_id,created_at) values
            (?,?,?,'2026-12-31 16:30:00+00'),(?,?,?,'2026-12-31 17:30:00+00'),(?,?,?,'2026-12-31 16:45:00+00')
            """,first,facility,encounter,second,facility,encounter,third,facility,encounter);
        String clinic=jdbc.queryForObject("select code from medora.facility where id=?",String.class,facility);
        assertThat(referenceCode("prescription","prescription_id",first)).isEqualTo("DT-"+clinic+"-2026-000001");
        assertThat(referenceCode("prescription","prescription_id",second)).isEqualTo("DT-"+clinic+"-2027-000001");
        assertThat(referenceCode("prescription","prescription_id",third)).isEqualTo("DT-"+clinic+"-2026-000002");
        jdbc.update("insert into medora.prescription(id,facility_id,encounter_id,created_at) values(?,?,?,'2026-12-31 16:30:00+00') on conflict(id) do nothing",
            first,facility,encounter);
        assertThat(jdbc.queryForObject("select last_value from medora.business_code_counter where kind='PRESCRIPTION' and facility_id=? and code_year=2026",
            Long.class,facility)).isEqualTo(2);
        for (String kind:List.of("PATIENT","APPOINTMENT")) {
            jdbc.update("insert into medora.business_code_counter(kind,facility_id,code_year,last_value) values(?,?,2000,42)",kind,facility);
            String next=jdbc.queryForObject("select medora.allocate_business_code(?,?,'2000-04-02 00:00:00+07')",String.class,kind,facility);
            assertThat(next).isEqualTo((kind.equals("PATIENT")?"BN":"LH")+"-"+clinic+"-2000-000043");
        }
        assertThatThrownBy(()->jdbc.update("update medora.facility set code='RENAMED' where id=?",facility)).hasMessageContaining("immutable");
    }

    @Test void rollbackLeavesNoRootReferenceOrCounterIncrement() throws Exception {
        UUID encounter=walkIn(patient("Synthetic rollback reference"));
        UUID prescription=UUID.randomUUID();
        var transaction=new TransactionTemplate(transactions);
        transaction.executeWithoutResult(status->{
            jdbc.update("insert into medora.prescription(id,facility_id,encounter_id) values(?,?,?)",prescription,facility,encounter);
            assertThat(referenceCode("prescription","prescription_id",prescription)).startsWith("DT-");
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("select count(*) from medora.prescription where id=?",Integer.class,prescription)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from medora.prescription_reference where prescription_id=?",Integer.class,prescription)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from medora.business_code_counter where facility_id=? and kind='PRESCRIPTION'",Integer.class,facility)).isZero();
    }

    @Test void oppositeKindOrdersSerializeAndConcurrentCreationsStayUnique() throws Exception {
        UUID encounter=walkIn(patient("Synthetic concurrent references"));
        UUID otherEncounter=walkIn(patient("Synthetic second concurrent reference"));
        UUID cashier=account("refcash","CASHIER");
        var gate=new CountDownLatch(1);
        try (var executor=Executors.newFixedThreadPool(2)) {
            List<Future<?>> work=new ArrayList<>();
            for (int index=0;index<2;index++) {
                final boolean reverse=index==1;
                work.add(executor.submit(()->{
                    gate.await();
                    new TransactionTemplate(transactions).executeWithoutResult(status->{
                        UUID visit=reverse ? otherEncounter : encounter;
                        if (reverse) insertInvoice(UUID.randomUUID(),visit,cashier);
                        jdbc.update("insert into medora.prescription(id,facility_id,encounter_id) values(?,?,?)",UUID.randomUUID(),facility,visit);
                        if (!reverse) insertInvoice(UUID.randomUUID(),visit,cashier);
                    });
                    return null;
                }));
            }
            gate.countDown();
            for (var result:work) result.get(30,TimeUnit.SECONDS);
        }
        assertThat(jdbc.queryForObject("select count(distinct code) from medora.prescription_reference where facility_id=?",Integer.class,facility)).isEqualTo(2);
        assertThat(jdbc.queryForObject("select last_value from medora.business_code_counter where kind='INVOICE' and facility_id=?",Long.class,facility)).isEqualTo(2);
    }

    @Test void restrictedRuntimeCanAllocateButCannotRewriteReferences() throws Exception {
        UUID encounter=walkIn(patient("Synthetic restricted role"));
        String role="reference_role_"+UUID.randomUUID().toString().replace("-","");
        jdbc.execute("create role "+role+" nologin");
        try {
            jdbc.execute("grant usage on schema medora to "+role);
            jdbc.execute("grant select on medora.facility,medora.business_code_counter,medora.encounter,medora.prescription,medora.prescription_reference to "+role);
            jdbc.execute("grant update(code) on medora.facility to "+role); // SELECT FOR NO KEY UPDATE requires update privilege.
            jdbc.execute("grant insert,update on medora.business_code_counter to "+role);
            jdbc.execute("grant insert on medora.prescription,medora.prescription_reference to "+role);
            new TransactionTemplate(transactions).executeWithoutResult(status->{
                jdbc.execute("set local role "+role);
                assertThat(jdbc.queryForObject("select current_user",String.class)).isEqualTo(role);
                UUID id=UUID.randomUUID();
                jdbc.update("insert into medora.prescription(id,facility_id,encounter_id) values(?,?,?)",id,facility,encounter);
                assertThat(referenceCode("prescription","prescription_id",id)).startsWith("DT-");
                assertThatThrownBy(()->jdbc.update("update medora.prescription_reference set code='FORBIDDEN' where prescription_id=?",id))
                    .satisfies(exception -> {
                        Throwable cause = exception;
                        while (cause.getCause() != null) { cause = cause.getCause(); }
                        assertThat(cause).isInstanceOf(java.sql.SQLException.class);
                        assertThat(((java.sql.SQLException) cause).getSQLState()).isEqualTo("42501");
                    });
                status.setRollbackOnly();
            });
        } finally {
            jdbc.execute("drop owned by "+role); // This NOLOGIN role has only fixture grants, never owns production data.
            jdbc.execute("drop role "+role);
        }
    }

    @Test void referenceGuardsRejectRewriteDeleteTruncateAndForeignRoots() throws Exception {
        UUID encounter=walkIn(patient("Synthetic immutable reference"));
        assertThatThrownBy(()->jdbc.update("update medora.encounter_reference set code='REASSIGNED' where encounter_id=?",encounter)).hasMessageContaining("immutable");
        assertThatThrownBy(()->jdbc.update("delete from medora.encounter_reference where encounter_id=?",encounter)).hasMessageContaining("immutable");
        assertThatThrownBy(()->jdbc.update("insert into medora.encounter_reference(encounter_id,facility_id,code) values(?,?,'FOREIGN')",UUID.randomUUID(),otherFacility))
            .hasMessageContaining("foreign key");
        for (var reference:REFERENCES) {
            assertThatThrownBy(()->jdbc.execute("truncate medora."+reference.table()+"_reference")).hasMessageContaining("immutable");
        }
        assertThatThrownBy(()->jdbc.update("delete from medora.encounter where id=?",encounter)).hasMessageContaining("foreign key");
    }

    @Test void migrationBackfillsSixImmutableRootsWithoutChangingEvidenceOrOldGuards() {
        String database="reference_upgrade_"+UUID.randomUUID().toString().replace("-","");
        jdbc.execute("create database "+database);
        String url=JDBC_URL.replaceFirst("/postgres(?=\\?|$)","/"+database);
        var legacy=new JdbcTemplate(new DriverManagerDataSource(url,"postgres",""));
        try {
            Flyway.configure().dataSource(url,"postgres","").target("10").load().migrate();
            Map<String,UUID> ids=seedLegacyEvidence(legacy);
            Map<String,String> before=new LinkedHashMap<>();
            for (var reference:REFERENCES) before.put(reference.table(),legacy.queryForObject(
                "select row_to_json(e)::text from medora."+reference.table()+" e where id=?",String.class,ids.get(reference.table())));
            // Isolate V11's reference-only backfill from later additive root columns.
            Flyway.configure().dataSource(url,"postgres","").target("11").load().migrate();
            for (var reference:REFERENCES) {
                assertThat(legacy.queryForObject("select row_to_json(e)::text from medora."+reference.table()+" e where id=?",
                    String.class,ids.get(reference.table()))).isEqualTo(before.get(reference.table()));
                assertThat(legacy.queryForObject("select code from medora."+reference.table()+"_reference where "+reference.key()+"=?",
                    String.class,ids.get(reference.table()))).isEqualTo(reference.prefix()+"-REFUP-2025-000001");
                assertThat(legacy.queryForObject("select count(*) from medora."+reference.table()+" e left join medora."
                    +reference.table()+"_reference r on r."+reference.key()+"=e.id where r."+reference.key()+" is null",Integer.class)).isZero();
                List<String> columns=legacy.queryForList("select column_name from information_schema.columns where table_schema='medora' and table_name=? order by ordinal_position",
                    String.class,reference.table());
                var expected=new ArrayList<>(columns); expected.add("code");
                assertThat(legacy.queryForList("select column_name from information_schema.columns where table_schema='medora' and table_name=? order by ordinal_position",
                    String.class,reference.table()+"_display")).isEqualTo(expected);
                assertThat(legacy.queryForObject("select last_value from medora.business_code_counter where facility_id=? and kind=? and code_year=2025",
                    Long.class,ids.get("facility"),reference.kind())).isEqualTo(1);
            }
            assertThatThrownBy(()->legacy.update("update medora.prescription set reason='rewritten' where id=?",ids.get("prescription"))).hasMessageContaining("immutable");
            assertThatThrownBy(()->legacy.update("update medora.invoice set subtotal=1 where id=?",ids.get("invoice"))).hasMessageContaining("immutable");
            assertThatThrownBy(()->legacy.update("update medora.payment set amount=1 where id=?",ids.get("payment"))).hasMessageContaining("append-only");
            UUID next=UUID.randomUUID();
            legacy.update("insert into medora.prescription(id,facility_id,encounter_id,created_at) values(?,?,?,'2025-04-02 00:00:00+07')",
                next,ids.get("facility"),ids.get("encounter"));
            assertThat(legacy.queryForObject("select code from medora.prescription_reference where prescription_id=?",String.class,next)).isEqualTo("DT-REFUP-2025-000002");
            Flyway.configure().dataSource(url,"postgres","").load().migrate();
            assertThat(legacy.queryForObject("select safety_evidence is null from medora.prescription where id=?",
                Boolean.class,ids.get("prescription"))).isTrue();
            for (var reference:REFERENCES) {
                String projection=reference.table().equals("prescription") ? "to_jsonb(e)-'safety_evidence'" : "to_jsonb(e)";
                String after=legacy.queryForObject("select ("+projection+")::text from medora."+reference.table()+" e where id=?",
                    String.class,ids.get(reference.table()));
                assertThat(json.readTree(after)).isEqualTo(json.readTree(before.get(reference.table())));
            }
            assertThat(legacy.queryForObject("select code from medora.prescription_reference where prescription_id=?",String.class,next)).isEqualTo("DT-REFUP-2025-000002");
        } finally {jdbc.execute("drop database "+database);}
    }

    private String referenceCode(String table,String key,UUID id) {
        return jdbc.queryForObject("select code from medora."+table+"_reference where "+key+"=?",String.class,id);
    }
    private void insertInvoice(UUID id,UUID encounter,UUID actor) {
        jdbc.update("insert into medora.invoice(id,facility_id,encounter_id,subtotal,created_by) values(?,?,?,10000,?)",id,facility,encounter,actor);
    }
    private Map<String,UUID> seedLegacyEvidence(JdbcTemplate legacy) {
        var ids=new LinkedHashMap<String,UUID>();
        for (String key:List.of("facility","patient","actor","service","encounter","prescription","procedure_order","invoice","payment","refund")) ids.put(key,UUID.randomUUID());
        UUID clinic=ids.get("facility"),actor=ids.get("actor"),encounter=ids.get("encounter");
        legacy.update("insert into medora.facility(id,code,name) values(?,'REFUP','Synthetic reference upgrade')",clinic);
        legacy.update("insert into medora.user_account(id,username,display_name,password_hash) values(?,'reference.upgrade','Synthetic actor','not-a-login-hash')",actor);
        legacy.update("insert into medora.patient(id,facility_id,code,full_name,normalized_name,date_of_birth,sex) values(?,?,'SYNTHETIC-REF','Synthetic upgrade','synthetic upgrade','2000-01-02','UNKNOWN')",ids.get("patient"),clinic);
        legacy.update("insert into medora.clinic_service(id,facility_id,code,name,duration_minutes,buffer_minutes) values(?,?,'REF','Synthetic service',20,0)",ids.get("service"),clinic);
        legacy.update("insert into medora.encounter(id,facility_id,patient_id,doctor_id,status,created_at,completed_at,completed_by) values(?,?,?,?,'COMPLETED','2025-04-02 00:00:00+07',current_timestamp,?)",encounter,clinic,ids.get("patient"),actor,actor);
        legacy.update("insert into medora.prescription(id,facility_id,encounter_id,status,issued_at,issued_by,created_at) values(?,?,?,'ISSUED',current_timestamp,?,'2025-04-02 00:00:00+07')",ids.get("prescription"),clinic,encounter,actor);
        legacy.update("""
            insert into medora.procedure_order(id,facility_id,encounter_id,service_id,service_name,reason,priority,preparation,required,kind,status,result,completed_at,completed_by,created_at)
            values(?,?,?,?,'Synthetic service','Synthetic reason','ROUTINE','',true,'PROCEDURE','COMPLETED','Synthetic result',current_timestamp,?,'2025-04-02 00:00:00+07')
            """,ids.get("procedure_order"),clinic,encounter,ids.get("service"),actor);
        legacy.update("insert into medora.invoice(id,facility_id,encounter_id,subtotal,status,created_by,issued_at,issued_by,created_at) values(?,?,?,10000,'PARTIALLY_PAID',?,current_timestamp,?,'2025-04-02 00:00:00+07')",ids.get("invoice"),clinic,encounter,actor,actor);
        legacy.update("insert into medora.payment(id,facility_id,invoice_id,amount,currency,method,receipt_number,recorded_by,recorded_at) values(?,?,?,10000,'VND','CASH','SYNTHETIC-RECEIPT',?,'2025-04-02 00:00:00+07')",ids.get("payment"),clinic,ids.get("invoice"),actor);
        legacy.update("insert into medora.refund(id,facility_id,payment_id,amount,reason,status,requested_by,requested_at,completed_at,completed_by) values(?,?,?,2000,'Synthetic refund','COMPLETED',?,'2025-04-02 00:00:00+07',current_timestamp,?)",ids.get("refund"),clinic,ids.get("payment"),actor,actor);
        return ids;
    }
}

package vn.medora.api;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

class BusinessReferenceMigrationIT extends IntegrationSupport {
    @Test void upgradeBackfillsCodesKeepsAliasesAndDoesNotRewriteCompletedEvidence() {
        String database = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.execute("create database " + database);
        String url = JDBC_URL.replaceFirst("/postgres(?=\\?|$)", "/" + database);
        var legacy = new JdbcTemplate(new DriverManagerDataSource(url, "postgres", ""));
        try {
            Flyway.configure().dataSource(url, "postgres", "").target("7").load().migrate();
            UUID clinic = UUID.randomUUID(), patient = UUID.randomUUID(), account = UUID.randomUUID(), encounter = UUID.randomUUID();
            String alias = "PT-" + UUID.randomUUID();
            legacy.update("insert into medora.facility(id,code,name) values(?,'UPGRADE','Synthetic upgrade clinic')", clinic);
            legacy.update("insert into medora.user_account(id,username,display_name,password_hash) values(?,'upgrade.doctor','Synthetic doctor','not-a-login-hash')", account);
            legacy.update("""
                insert into medora.patient(id,facility_id,code,full_name,normalized_name,date_of_birth,sex)
                values(?,?,?,'Synthetic upgrade patient','synthetic upgrade patient','2000-01-02','UNKNOWN')
                """, patient, clinic, alias);
            legacy.update("""
                insert into medora.encounter(id,facility_id,patient_id,doctor_id,status,completed_at,completed_by)
                values(?,?,?,?,'COMPLETED',current_timestamp,?)
                """, encounter, clinic, patient, account, account);
            String evidence = legacy.queryForObject("select row_to_json(e)::text from medora.encounter e where id=?", String.class, encounter);
            Flyway.configure().dataSource(url, "postgres", "").load().migrate();
            assertThat(legacy.queryForObject("select code from medora.patient where id=?", String.class, patient)).matches("BN-UPGRADE-\\d{4}-000001");
            assertThat(legacy.queryForObject("select legacy_code from medora.patient where id=?", String.class, patient)).isEqualTo(alias);
            assertThat(legacy.queryForObject("select last_value from medora.business_code_counter where facility_id=? and kind='PATIENT'", Long.class, clinic)).isEqualTo(1);
            assertThat(legacy.queryForObject("select row_to_json(e)::text from medora.encounter e where id=?", String.class, encounter)).isEqualTo(evidence);
            assertThatThrownBy(() -> legacy.update("update medora.encounter set summary='must not change' where id=?", encounter))
                .hasMessageContaining("immutable");
        } finally {
            jdbc.execute("drop database " + database);
        }
    }
}

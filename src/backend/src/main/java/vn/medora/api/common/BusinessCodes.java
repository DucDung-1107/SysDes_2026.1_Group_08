package vn.medora.api.common;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;

@Component
public class BusinessCodes {
    public enum Kind { PATIENT, APPOINTMENT }
    private final JdbcTemplate jdbc;

    public BusinessCodes(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Transactional(propagation = Propagation.MANDATORY)
    public String next(Kind kind, UUID facility) {
        return jdbc.queryForObject("select medora.allocate_business_code(?,?,current_timestamp)",
            String.class, kind.name(), facility);
    }
}

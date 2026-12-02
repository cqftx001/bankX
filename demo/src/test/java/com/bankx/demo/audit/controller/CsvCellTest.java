package com.bankx.demo.audit.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("CSV cell escaping")
class CsvCellTest {

    @Test
    @DisplayName("quotes commas, quotes and newlines (RFC 4180)")
    void rfc4180() {
        assertThat(AdminAuditLogController.cell("a,b")).isEqualTo("\"a,b\"");
        assertThat(AdminAuditLogController.cell("say \"hi\"")).isEqualTo("\"say \"\"hi\"\"\"");
        assertThat(AdminAuditLogController.cell("line1\nline2")).isEqualTo("\"line1\nline2\"");
        assertThat(AdminAuditLogController.cell(null)).isEmpty();
    }

    @Test
    @DisplayName("neutralizes spreadsheet formulas (CSV injection)")
    void formulaInjection() {
        assertThat(AdminAuditLogController.cell("=1+1")).isEqualTo("'=1+1");
        assertThat(AdminAuditLogController.cell("+cmd")).isEqualTo("'+cmd");
        assertThat(AdminAuditLogController.cell("-2")).isEqualTo("'-2");
        assertThat(AdminAuditLogController.cell("@SUM(A1)")).isEqualTo("'@SUM(A1)");
        assertThat(AdminAuditLogController.cell("normal")).isEqualTo("normal");
    }
}

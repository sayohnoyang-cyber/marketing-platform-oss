package com.sayohno.marketing.coupon.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GrantBatchCsvExportTest {

    @Test
    void escapeCsvCellPreventsFormulaInjectionAndQuotesCommas() {
        assertEquals("'=CMD|' /C calc'!A0", GrantBatchService.escapeCsvCell("=CMD|' /C calc'!A0"));
        assertEquals("'+1+1", GrantBatchService.escapeCsvCell("+1+1"));
        assertEquals("'-2+3", GrantBatchService.escapeCsvCell("-2+3"));
        assertEquals("'@SUM(A1:A2)", GrantBatchService.escapeCsvCell("@SUM(A1:A2)"));
        assertEquals("\"原因包含,逗号与\"\"引号\"\"\"", GrantBatchService.escapeCsvCell("原因包含,逗号与\"引号\""));
        assertEquals("正常失败原因", GrantBatchService.escapeCsvCell("正常失败原因"));
    }
}

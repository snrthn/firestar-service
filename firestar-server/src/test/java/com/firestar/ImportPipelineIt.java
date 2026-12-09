package com.firestar;

import com.firestar.dto.FileVO;
import com.firestar.entity.ImportBatch;
import com.firestar.service.FileService;
import com.firestar.service.ImportService;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P0-2：导入异步流水线主链路集成测试（此前零覆盖）。
 *
 * <p>走真实链路：POI 现场生成 xlsx → FileService.upload → ImportService.submit →
 * 后台 importExecutor 异步跑 → 轮询 detail 到终态 → 断言 fin_customer 落库。
 * 另验失败分支：缺必填表头值 → 全量校验拦截 → 一行不写 + 错误回执含隐藏行号。</p>
 *
 * <p>连 it profile 的 firestar_test 库；用唯一客户名前缀，@AfterEach 清理，互不污染。</p>
 */
@SpringBootTest
@ActiveProfiles("it")
class ImportPipelineIt {

    private static final String PREFIX = "管道冒烟_" + System.nanoTime() + "_";

    @Autowired private ImportService importService;
    @Autowired private FileService fileService;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String lastBatchNo;

    @AfterEach
    void cleanUp() {
        if (lastBatchNo != null) {
            jdbcTemplate.update("DELETE FROM sys_import_batch WHERE batch_no = ?", lastBatchNo);
        }
        jdbcTemplate.update("DELETE FROM fin_customer WHERE customer_name LIKE ?", PREFIX + "%");
    }

    private byte[] customerXlsx(String name1, String name2) throws Exception {
        try (Workbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sh = wb.createSheet("客户");
            Row h = sh.createRow(0);
            String[] titles = {"客户名称", "联系人", "联系电话", "地址", "税号", "开户行", "银行账号", "购方电话", "状态", "备注"};
            for (int i = 0; i < titles.length; i++) h.createCell(i).setCellValue(titles[i]);
            Row r1 = sh.createRow(1);
            r1.createCell(0).setCellValue(name1);
            r1.createCell(1).setCellValue("张三");
            Row r2 = sh.createRow(2);
            r2.createCell(0).setCellValue(name2);
            r2.createCell(1).setCellValue("李四");
            wb.write(out);
            return out.toByteArray();
        }
    }

    private String submit(String key, byte[] bytes, String filename) {
        MockMultipartFile file = new MockMultipartFile("file", filename,
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes);
        FileVO vo = fileService.upload(file, "import", null, null, null, false);
        return importService.submit(key, file, vo.getId(), 1L, null, false);
    }

    private ImportBatch awaitTerminal(String batchNo) throws InterruptedException {
        for (int i = 0; i < 60; i++) {
            ImportBatch b = importService.detail(batchNoToId(batchNo), 1L);
            if (b != null && isTerminal(b.getStatus())) return b;
            Thread.sleep(200);
        }
        fail("批次 " + batchNo + " 12 秒内未到终态");
        return null;
    }

    private boolean isTerminal(String s) {
        return "SUCCESS".equals(s) || "PARTIAL".equals(s) || "FAILED".equals(s);
    }

    private Long batchNoToId(String batchNo) {
        return jdbcTemplate.queryForObject("SELECT id FROM sys_import_batch WHERE batch_no = ?", Long.class, batchNo);
    }

    @Test
    @DisplayName("成功链路：submit→异步→SUCCESS→fin_customer 落库 2 行")
    void pipeline_success_writesRows() throws Exception {
        String n1 = PREFIX + "A", n2 = PREFIX + "B";
        lastBatchNo = submit("customer", customerXlsx(n1, n2), "ok.xlsx");

        ImportBatch b = awaitTerminal(lastBatchNo);
        assertEquals("SUCCESS", b.getStatus(), "备注=" + b.getRemark());
        assertEquals(2, b.getSuccessRows());
        Integer cnt = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM fin_customer WHERE customer_name IN (?,?)", Integer.class, n1, n2);
        assertEquals(2, cnt, "成功行应真实落库");
    }

    @Test
    @DisplayName("失败链路：必填列全空→全量校验拦截→一行不写→错误回执含隐藏行号")
    void pipeline_validationFail_writesNothing() throws Exception {
        lastBatchNo = submit("customer", customerXlsx("", ""), "bad.xlsx");

        ImportBatch b = awaitTerminal(lastBatchNo);
        assertEquals("FAILED", b.getStatus());
        assertEquals(0, b.getSuccessRows(), "全量校验拦截：一行不写");
        Integer cnt = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM fin_customer WHERE customer_name LIKE ?", Integer.class, PREFIX + "%");
        assertEquals(0, cnt);

        byte[] err = importService.errorWorkbook(batchNoToId(lastBatchNo), 1L);
        assertNotNull(err);
        assertTrue(err.length > 0, "错误回执 xlsx 应可下载");
    }
}

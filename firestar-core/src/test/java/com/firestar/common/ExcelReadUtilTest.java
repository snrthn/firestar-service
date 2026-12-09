package com.firestar.common;

import com.firestar.dto.ImportColumnDef;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Excel 读取回归：P0-2 行号映射（错误回执准确性命门）+ P2-2 行数统计顺序。
 */
class ExcelReadUtilTest {

    private static final List<ImportColumnDef> COLS = List.of(
            ImportColumnDef.required("客户名称 *", "name", "", ""),
            ImportColumnDef.of("联系人", "contact", "", ""));

    @Test
    @DisplayName("逻辑行号→物理行号：跳空行后错位映射正确")
    void physicalRowNo_skippedRows() {
        // 逻辑 1/2/3 分别对应物理 2/4/7（中间有空行被跳过）
        List<Integer> rowNos = List.of(2, 4, 7);
        assertEquals(2, ExcelReadUtil.physicalRowNo(1, rowNos));
        assertEquals(4, ExcelReadUtil.physicalRowNo(2, rowNos));
        assertEquals(7, ExcelReadUtil.physicalRowNo(3, rowNos));
    }

    @Test
    @DisplayName("逻辑行号越界时回退为 logical+1，不抛异常")
    void physicalRowNo_outOfRangeFallback() {
        List<Integer> rowNos = List.of(2, 4);
        assertEquals(1, ExcelReadUtil.physicalRowNo(0, rowNos), "0 越界回退 1");
        assertEquals(4, ExcelReadUtil.physicalRowNo(3, rowNos), "超长回退 4");
        assertEquals(10, ExcelReadUtil.physicalRowNo(9, rowNos));
    }

    private byte[] xlsx(int dataRows, int trailingBlankRows) throws Exception {
        try (Workbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sh = wb.createSheet("数据");
            Row h = sh.createRow(0);
            h.createCell(0).setCellValue("客户名称 *");
            h.createCell(1).setCellValue("联系人");
            for (int i = 0; i < dataRows; i++) {
                Row r = sh.createRow(1 + i);
                r.createCell(0).setCellValue("客户" + i);
                r.createCell(1).setCellValue("联系人" + i);
            }
            // 末尾格式化空行：只设样式不写值，getLastRowNum 会算进去，isBlank 应跳过
            for (int i = 0; i < trailingBlankRows; i++) {
                sh.createRow(1 + dataRows + i).createCell(0);
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    @Test
    @DisplayName("表头「客户名称 *」星号归一化后识别成功（冒烟真 bug 回归）")
    void parse_headerWithStar_ok() throws Exception {
        ExcelReadUtil.Parsed parsed = ExcelReadUtil.parse(xlsx(2, 0), COLS);
        assertEquals(2, parsed.getRows().size());
        assertEquals("客户0", parsed.getRows().get(0).get("name"));
        assertEquals(List.of(2, 3), parsed.getRowNumbers());
    }

    @Test
    @DisplayName("P2-2：末尾大量格式化空行不误拒合法文件，且不计入行数")
    void parse_trailingBlankRows_notCounted() throws Exception {
        ExcelReadUtil.Parsed parsed = ExcelReadUtil.parse(xlsx(3, 500), COLS);
        assertEquals(3, parsed.getRows().size(), "只数非空行");
    }

    @Test
    @DisplayName("超 2000 行非空数据被拦截并给出明确提示")
    void parse_overMaxRows_rejected() throws Exception {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> ExcelReadUtil.parse(xlsx(ExcelReadUtil.MAX_ROWS + 1, 0), COLS));
        assertTrue(ex.getMessage().contains("2000"), ex.getMessage());
    }
}

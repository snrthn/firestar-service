package com.firestar.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import com.firestar.common.ImportStatus;
import com.firestar.entity.ImportBatch;
import com.firestar.exception.BizException;
import com.firestar.mapper.FileStorageMapper;
import com.firestar.mapper.ImportBatchMapper;
import com.firestar.mapper.UserMapper;
import com.firestar.service.FileStorageService;
import com.firestar.service.ImportHandler;
import com.firestar.service.NotificationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * P1-1 归属校验 + P1-2 文件字节上限/哈希查重 回归。
 */
@ExtendWith(MockitoExtension.class)
class ImportServiceContractTest {

    @Mock private ImportBatchMapper batchMapper;
    @Mock private FileStorageMapper fileStorageMapper;
    @Mock private FileStorageService storage;
    @Mock private UserMapper userMapper;
    @Mock private NotificationService notificationService;
    @Mock private PlatformTransactionManager txManager;
    @Mock private ImportHandler customerHandler;

    private ImportServiceImpl service;

    @BeforeAll
    static void initMybatisPlusLambdaCache() {
        MybatisConfiguration cfg = new MybatisConfiguration();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(cfg, ""), ImportBatch.class);
    }

    @BeforeEach
    void setUp() {
        when(customerHandler.key()).thenReturn("customer");
        service = new ImportServiceImpl(batchMapper, fileStorageMapper, storage, userMapper,
                notificationService, List.of(customerHandler), r -> {}, txManager);
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private void login(String role) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("u", null,
                        List.of(new SimpleGrantedAuthority(role))));
    }

    private ImportBatch batch(long id, Long operatorId) {
        ImportBatch b = new ImportBatch();
        b.setId(id);
        b.setOperatorId(operatorId);
        b.setStatus(ImportStatus.STATUS_SUCCESS);
        return b;
    }

    @Test
    @DisplayName("P1-1：非本人非管理员按 ID 取详情 → 404，不泄露 rawData")
    void detail_otherUser_404() {
        login("ROLE_USER");
        when(batchMapper.selectById(1L)).thenReturn(batch(1L, 99L));

        BizException ex = assertThrows(BizException.class, () -> service.detail(1L, 1L));
        assertEquals(404, ex.getCode());
    }

    @Test
    @DisplayName("P1-1：本人可看自己批次详情")
    void detail_owner_ok() {
        login("ROLE_USER");
        when(batchMapper.selectById(1L)).thenReturn(batch(1L, 1L));
        assertEquals(1L, service.detail(1L, 1L).getId());
    }

    @Test
    @DisplayName("P1-1：管理员可看任意批次详情")
    void detail_admin_ok() {
        login("ROLE_ADMIN");
        when(batchMapper.selectById(1L)).thenReturn(batch(1L, 99L));
        assertEquals(1L, service.detail(1L, 1L).getId());
    }

    @Test
    @DisplayName("P1-1：非本人下载错误回执同样 404（走 detail 归属）")
    void errorWorkbook_otherUser_404() {
        login("ROLE_USER");
        when(batchMapper.selectById(1L)).thenReturn(batch(1L, 99L));
        BizException ex = assertThrows(BizException.class, () -> service.errorWorkbook(1L, 1L));
        assertEquals(404, ex.getCode());
    }

    @Test
    @DisplayName("通知跳转：9 类导入 key 均映射到真实模块路由 + importDrawer 参数")
    void importLinkUrl_allKeysMapped() {
        assertEquals("/system/user?importDrawer=user_opening", ImportServiceImpl.importLinkUrl("user_opening"));
        assertEquals("/system/org?importDrawer=org_opening", ImportServiceImpl.importLinkUrl("org_opening"));
        assertEquals("/invoice?importDrawer=invoice_opening", ImportServiceImpl.importLinkUrl("invoice_opening"));
        assertEquals("/receipt?importDrawer=receipt_opening", ImportServiceImpl.importLinkUrl("receipt_opening"));
        assertEquals("/receivable?importDrawer=receivable_opening", ImportServiceImpl.importLinkUrl("receivable_opening"));
        assertEquals("/shipment?importDrawer=shipment_opening", ImportServiceImpl.importLinkUrl("shipment_opening"));
        assertEquals("/project?importDrawer=project_opening", ImportServiceImpl.importLinkUrl("project_opening"));
        // 客户/货物挂项目页
        assertEquals("/project?importDrawer=customer", ImportServiceImpl.importLinkUrl("customer"));
        assertEquals("/project?importDrawer=goods", ImportServiceImpl.importLinkUrl("goods"));
        // 未知 key 兜底工作台，不再指向不存在的 /import-history
        assertTrue(ImportServiceImpl.importLinkUrl("unknown").startsWith("/dashboard?importDrawer="));
    }

    @Test
    @DisplayName("P1-2：文件超过 5MB 在落库前被拦截")
    void submit_over5mb_rejected() {
        byte[] big = new byte[5 * 1024 * 1024 + 1];
        MockMultipartFile file = new MockMultipartFile("file", "big.xlsx", "application/octet-stream", big);
        BizException ex = assertThrows(BizException.class,
                () -> service.submit("customer", file, 1L, 1L, null, false));
        assertTrue(ex.getMessage().contains("5MB"));
        verify(batchMapper, never()).insert(any(ImportBatch.class));
    }

    @Test
    @DisplayName("P1-2：同文件已成功导入过 → 409 提示原批次；force=true 放行")
    void submit_duplicateSha_requiresForce() throws Exception {
        byte[] content = "same-content".getBytes();
        MockMultipartFile file = new MockMultipartFile("file", "c.xlsx", "application/octet-stream", content);

        ImportBatch prev = batch(1L, 1L);
        prev.setBatchNo("IMP-prev");
        when(batchMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(prev));

        BizException ex = assertThrows(BizException.class,
                () -> service.submit("customer", file, 1L, 1L, null, false));
        assertEquals(409, ex.getCode());
        assertTrue(ex.getMessage().contains("IMP-prev"));

        // force=true：跳过查重 selectList，正常 insert
        when(batchMapper.update(any(), any())).thenReturn(1);
        String batchNo = service.submit("customer", file, 1L, 1L, null, true);
        assertNotNull(batchNo);
        verify(batchMapper, times(1)).insert(any(ImportBatch.class));
    }
}

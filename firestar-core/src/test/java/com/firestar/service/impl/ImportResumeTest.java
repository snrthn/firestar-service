package com.firestar.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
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
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * P0-1 回归：重启恢复占位冲突致同类型永久锁死。
 *
 * <p>红方推演：resumeUnfinished 扫 active_flag=1 → 交给要求 active_flag=0 的 dispatch → 恒 409。
 * 本类用「捕获入队但不执行流水线」的 Executor，只断言占位/入队分支，不跑 runPipeline。</p>
 */
@ExtendWith(MockitoExtension.class)
class ImportResumeTest {

    @Mock private ImportBatchMapper batchMapper;
    @Mock private FileStorageMapper fileStorageMapper;
    @Mock private FileStorageService storage;
    @Mock private UserMapper userMapper;
    @Mock private NotificationService notificationService;
    @Mock private PlatformTransactionManager txManager;
    @Mock private ImportHandler customerHandler;

    /** 记录入队次数但绝不执行 runnable（避免触发整条流水线依赖） */
    private final AtomicInteger enqueued = new AtomicInteger();
    private final Executor captureExecutor = runnable -> enqueued.incrementAndGet();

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
                notificationService, List.of(customerHandler), captureExecutor, txManager);
        enqueued.set(0);
    }

    private ImportBatch activeBatch(long id) {
        ImportBatch b = new ImportBatch();
        b.setId(id);
        b.setBatchNo("IMP-test-" + id);
        b.setImportKey("customer");
        b.setActiveFlag(1);
        b.setStatus(ImportStatus.STATUS_PROCESSING);
        return b;
    }

    @Test
    @DisplayName("active_flag=1 的批次能被重新入队，不抛 409（P0-1 核心）")
    void resume_activeBatch_redispatched() {
        // 第一次 selectList=resumeUnfinished 扫 active；第二次=releaseZombieBatches 扫僵尸（返回空避免干扰）
        when(batchMapper.selectList(any(LambdaQueryWrapper.class)))
                .thenReturn(List.of(activeBatch(1L))).thenReturn(List.of());
        // resume 路径的 UPDATE 必须命中 active_flag=1（不是 0）
        when(batchMapper.update(eq(null), any(LambdaUpdateWrapper.class))).thenReturn(1);

        assertDoesNotThrow(() -> service.resumeUnfinished());
        assertEquals(1, enqueued.get(), "active=1 批次应被重新入队");

        // 关键反证：resume 路径的 UPDATE 的 SET 不含 active_flag（占位已存在，不重复抢占）；
        // 若退化为 dispatch，SET 里会 set active_flag=1。
        ArgumentCaptor<LambdaUpdateWrapper> cap = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(batchMapper, atLeastOnce()).update(eq(null), cap.capture());
        String sqlSet = cap.getValue().getSqlSet();
        assertFalse(sqlSet.contains("active_flag"), "resume 不得重复 set active_flag（那是 dispatch 的抢占动作）");
    }

    @Test
    @DisplayName("并发下占位已释放（UPDATE 返回 0）时跳过，不抛异常也不入队")
    void resume_releasesNothing_whenAlreadyHandled() {
        when(batchMapper.selectList(any(LambdaQueryWrapper.class)))
                .thenReturn(List.of(activeBatch(2L))).thenReturn(List.of());
        when(batchMapper.update(eq(null), any(LambdaUpdateWrapper.class))).thenReturn(0);

        assertDoesNotThrow(() -> service.resumeUnfinished());
        assertEquals(0, enqueued.get(), "占位已释放时不得入队");
    }

    @Test
    @DisplayName("新建提交仍在 active_flag=0 占位失败时抛 409（P0-1 不得破坏新路径守卫）")
    void dispatch_newSubmit_stillRejectsActiveKey() {
        MockMultipartFile file = new MockMultipartFile("file", "c.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "x".getBytes());
        // 查重 selectList 返回空；insert 成功；dispatch 的占位 UPDATE 返回 0（同 key 已有任务）
        when(batchMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
        when(batchMapper.update(eq(null), any(LambdaUpdateWrapper.class))).thenReturn(0);

        BizException ex = assertThrows(BizException.class,
                () -> service.submit("customer", file, 10L, 1L, null, false));
        assertEquals(409, ex.getCode());
        assertTrue(ex.getMessage().contains("已有任务在处理中"));
        assertEquals(0, enqueued.get());
    }

    @Test
    @DisplayName("机会式巡检：占位撞唯一键时自动清僵尸并重试，无需重启或手动调用")
    void submit_opportunisticRelease_whenZombieBlocksKey() {
        MockMultipartFile file = new MockMultipartFile("file", "c.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "x".getBytes());

        ImportBatch zombie = activeBatch(6L);
        zombie.setStartedAt(LocalDateTime.now().minusHours(3));

        // 第 1 次 selectList=sha 查重(空)；第 2 次=机会式巡检(返回僵尸)
        when(batchMapper.selectList(any(LambdaQueryWrapper.class)))
                .thenReturn(List.of()).thenReturn(List.of(zombie));
        // 第 1 次占位 update=0（撞坑）；释放僵尸 update=1；重试占位 update=1
        when(batchMapper.update(eq(null), any(LambdaUpdateWrapper.class)))
                .thenReturn(0).thenReturn(1).thenReturn(1);

        assertDoesNotThrow(() -> service.submit("customer", file, 10L, 1L, null, false));
        assertEquals(1, enqueued.get(), "僵尸释放后新批次应成功入队");

        // 反证：确有一次 update 是释放僵尸（SET 含 finished_at），不是只有占位重试
        ArgumentCaptor<LambdaUpdateWrapper> cap = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(batchMapper, times(3)).update(eq(null), cap.capture());
        assertTrue(cap.getAllValues().stream()
                .map(LambdaUpdateWrapper::getSqlSet)
                .anyMatch(sql -> sql.contains("finished_at")), "应有释放僵尸的 UPDATE");
    }

    @Test
    @DisplayName("机会式巡检：无僵尸时占位失败仍 409（真实活动任务不被误放行）")
    void submit_still409_whenNoZombie() {
        MockMultipartFile file = new MockMultipartFile("file", "c.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "x".getBytes());
        // 查重(空) + 巡检(空)，占位恒 0
        when(batchMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
        when(batchMapper.update(eq(null), any(LambdaUpdateWrapper.class))).thenReturn(0);

        BizException ex = assertThrows(BizException.class,
                () -> service.submit("customer", file, 10L, 1L, null, false));
        assertEquals(409, ex.getCode());
        assertEquals(0, enqueued.get());
    }

    @Test
    @DisplayName("僵尸巡检：释放 active=1 且超时的批次，返回释放条数")
    void releaseZombieBatches_releasesStaleActive() {
        ImportBatch zombie = activeBatch(3L);
        zombie.setStartedAt(LocalDateTime.now().minusHours(3));
        when(batchMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(zombie));
        when(batchMapper.update(eq(null), any(LambdaUpdateWrapper.class))).thenReturn(1);

        int released = service.releaseZombieBatches();
        assertEquals(1, released);
        ArgumentCaptor<LambdaUpdateWrapper> cap = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(batchMapper).update(eq(null), cap.capture());
        String sql = cap.getValue().getSqlSet();
        assertTrue(sql.contains("active_flag"), "应释放占位");
        assertTrue(sql.contains("status"), "僵尸批次应改写状态（值参数化，SQL 片段只含列名）");
        assertTrue(sql.contains("finished_at"), "应写完成时间");
    }
}

package com.firestar.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.firestar.dto.AutoMatchResultVO;
import com.firestar.dto.DifferencePoolVO;
import com.firestar.dto.MatchedPairVO;
import com.firestar.dto.PoolItemVO;
import com.firestar.dto.ReverseRequest;
import com.firestar.dto.WriteOffLedgerVO;
import com.firestar.common.SecurityContextUtils;
import com.firestar.entity.Invoice;
import com.firestar.entity.InvoiceAllocation;
import com.firestar.entity.Project;
import com.firestar.entity.Receipt;
import com.firestar.entity.Receivable;
import com.firestar.entity.User;
import com.firestar.entity.WriteOff;
import com.firestar.mapper.InvoiceAllocationMapper;
import com.firestar.mapper.InvoiceMapper;
import com.firestar.mapper.ProjectMapper;
import com.firestar.mapper.ReceiptMapper;
import com.firestar.mapper.ReceivableMapper;
import com.firestar.mapper.UserMapper;
import com.firestar.mapper.WriteOffMapper;
import com.firestar.service.WriteOffService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 核销台账实现（2026-10-25 阶段一）。
 *
 * <p>纪律：本模块只做「查询编排 + 落核销行 + 滚数字」，滚数字全部复制
 * ReceiptServiceImpl / InvoiceServiceImpl 的同构私有方法（rollReceivable 等），
 * 不抽取公共类——与现有代码风格一致（两个ServiceImpl 本就各自持有一份）。</p>
 *
 * <p>金额纪律：一律 BigDecimal，null 当 0（nz()），用 add/subtract 不用 +/-。</p>
 */
@Slf4j
@Service
public class WriteOffServiceImpl implements WriteOffService {

    /** 台账类型：回款核销（fin_write_off） */
    public static final String LEDGER_RECEIPT = "RECEIPT";

    /** 台账类型：开票核销（fin_invoice_allocation） */
    public static final String LEDGER_INVOICE = "INVOICE";

    private static final DateTimeFormatter LEDGER_NO_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final WriteOffMapper writeOffMapper;
    private final InvoiceAllocationMapper invoiceAllocationMapper;
    private final ReceiptMapper receiptMapper;
    private final ReceivableMapper receivableMapper;
    private final InvoiceMapper invoiceMapper;
    private final ProjectMapper projectMapper;
    private final UserMapper userMapper;

    @Autowired
    public WriteOffServiceImpl(WriteOffMapper writeOffMapper,
                               InvoiceAllocationMapper invoiceAllocationMapper,
                               ReceiptMapper receiptMapper,
                               ReceivableMapper receivableMapper,
                               InvoiceMapper invoiceMapper,
                               ProjectMapper projectMapper,
                               UserMapper userMapper) {
        this.writeOffMapper = writeOffMapper;
        this.invoiceAllocationMapper = invoiceAllocationMapper;
        this.receiptMapper = receiptMapper;
        this.receivableMapper = receivableMapper;
        this.invoiceMapper = invoiceMapper;
        this.projectMapper = projectMapper;
        this.userMapper = userMapper;
    }

    // ===================== 台账查询 =====================

    @Override
    public IPage<WriteOffLedgerVO> pageLedger(Integer pageNum, Integer pageSize, Long projectId,
                                              String ledgerType, String status, String keyword,
                                              LocalDate dateFrom, LocalDate dateTo) {
        int pn = (pageNum == null || pageNum < 1) ? 1 : pageNum;
        int ps = (pageSize == null || pageSize < 1) ? 20 : pageSize;
        if (ledgerType != null && !LEDGER_RECEIPT.equals(ledgerType) && !LEDGER_INVOICE.equals(ledgerType)) {
            throw new IllegalArgumentException("ledgerType 仅支持 RECEIPT/INVOICE，当前：" + ledgerType);
        }
        // P0-2 修复：改用 XML UNION ALL + 数据库分页，杜绝原内存全量分页
        // （台账只增不减，数据量增长后原实现必然 OOM）。项目收窄直接下推到 SQL
        // （JOIN fin_receivable 按 project_id 过滤），不再先查应收 ID 集合进内存。
        long total = writeOffMapper.countLedger(projectId, ledgerType, status, keyword, dateFrom, dateTo);
        List<WriteOffLedgerVO> records = total == 0
                ? List.of()
                : writeOffMapper.listLedger(projectId, ledgerType, status, keyword, dateFrom, dateTo,
                        (long) (pn - 1) * ps, ps);
        // 批量翻译：创建人用户名等 SQL 未直接 JOIN 的列
        // （projectNo / receivableNo / bizNo / reverseReason 已由 XML 的 JOIN + JSON_UNQUOTE 查出）
        fillNames(records);
        Page<WriteOffLedgerVO> page = new Page<>(pn, ps, total);
        page.setRecords(records);
        return page;
    }

    // ===================== 差异池 =====================

    @Override
    public List<DifferencePoolVO> differencePool(Long projectId) {
        // 应收单侧：未回款余额 > 0（日期早优先，与 autoMatch 排序一致）
        LambdaQueryWrapper<Receivable> rq = new LambdaQueryWrapper<Receivable>()
                .gt(Receivable::getUnreceivedAmount, BigDecimal.ZERO)
                .orderByAsc(Receivable::getReceivableDate)
                .orderByAsc(Receivable::getId);
        if (projectId != null) {
            rq.eq(Receivable::getProjectId, projectId);
        }
        List<Receivable> receivables = receivableMapper.selectList(rq).stream()
                // ① 红字应收单（退货冲减生成的贷项备忘）必须排除：它是「负向凭证」，
                //    不是待回款项。unreceived_amount 恒为正（红字应收 received 恒 0），
                //    不排除会让退货后的红字应收挂在差异池里被当成「还欠客户一笔」，
                //    诱导人工去手工红冲退款，反而虚增未收款（2026-12-09 实锤）。
                //    与收款侧同为内存过滤：docDirection 老数据可能 NULL，.ne 会把 NULL 行也误排除。
                .filter(v -> !"RED".equals(v.getDocDirection()))
                // ② 已被红字应收全额冲抵的蓝字应收同样排除：退货时原蓝字应收「一动不动」
                //    （审计范式：冲减全走红字单），但货已退、客户不会再付这笔钱。
                //    若仍留在池里，就是一笔收不回的「待回款」，与项目详情「未收余额」直接打架
                //    （项目级净额已由红字单抵扣，本单级却仍挂着全额）。
                .filter(v -> !isFullyOffsetByRed(v))
                .collect(Collectors.toList());
        // 收款单侧：已收款 + 有未核销余额（红冲单内存过滤——docDirection 老数据可能 NULL，
        // .ne 会把 NULL 行也误排除，与 amountsOf 的 RED 判断保持内存过滤）
        LambdaQueryWrapper<Receipt> pq = new LambdaQueryWrapper<Receipt>()
                .eq(Receipt::getReceiptStatus, "RECEIVED")
                .gt(Receipt::getUnwrittenOffAmount, BigDecimal.ZERO)
                .orderByAsc(Receipt::getReceiptDate)
                .orderByAsc(Receipt::getId);
        if (projectId != null) {
            pq.eq(Receipt::getProjectId, projectId);
        }
        List<Receipt> receipts = receiptMapper.selectList(pq).stream()
                .filter(r -> !"RED".equals(r.getDocDirection()))
                .collect(Collectors.toList());
        // 项目号批量翻译
        Set<Long> projectIds = new java.util.HashSet<>();
        receivables.forEach(r -> {
            if (r.getProjectId() != null) {
                projectIds.add(r.getProjectId());
            }
        });
        receipts.forEach(r -> {
            if (r.getProjectId() != null) {
                projectIds.add(r.getProjectId());
            }
        });
        Map<Long, String> projectNos = projectNosOf(projectIds);
        // 按项目分组（项目 ID 升序，输出稳定）
        Map<Long, DifferencePoolVO> byProject = new LinkedHashMap<>();
        for (Receivable v : receivables) {
            if (v.getProjectId() == null) {
                continue;
            }
            DifferencePoolVO pool = byProject.computeIfAbsent(v.getProjectId(), k -> {
                DifferencePoolVO p = new DifferencePoolVO();
                p.setProjectId(k);
                p.setProjectNo(projectNos.get(k));
                p.setReceipts(new ArrayList<>());
                p.setReceivables(new ArrayList<>());
                return p;
            });
            pool.getReceivables().add(poolItem(v.getId(), v.getReceivableNo(),
                    v.getReceivableAmount(), v.getUnreceivedAmount(), v.getReceivableDate()));
        }
        for (Receipt r : receipts) {
            if (r.getProjectId() == null) {
                continue;
            }
            DifferencePoolVO pool = byProject.computeIfAbsent(r.getProjectId(), k -> {
                DifferencePoolVO p = new DifferencePoolVO();
                p.setProjectId(k);
                p.setProjectNo(projectNos.get(k));
                p.setReceipts(new ArrayList<>());
                p.setReceivables(new ArrayList<>());
                return p;
            });
            pool.getReceipts().add(poolItem(r.getId(), r.getReceiptNo(),
                    r.getReceiptAmount(), r.getUnwrittenOffAmount(), r.getReceiptDate()));
        }
        List<DifferencePoolVO> result = new ArrayList<>(byProject.values());
        result.sort(Comparator.comparing(DifferencePoolVO::getProjectId));
        return result;
    }

    // ===================== 自动核销 =====================

    @Override
    @Transactional(rollbackFor = Exception.class)
    public AutoMatchResultVO autoMatch(Long projectId) {
        if (projectId == null) {
            throw new IllegalArgumentException("自动核销必须指定项目（禁止跨项目错配）");
        }
        // 收款单：已收款 + 非红冲 + 有未核销余额，日期早优先
        List<Receipt> receipts = receiptMapper.selectList(new LambdaQueryWrapper<Receipt>()
                        .eq(Receipt::getProjectId, projectId)
                        .eq(Receipt::getReceiptStatus, "RECEIVED")
                        .gt(Receipt::getUnwrittenOffAmount, BigDecimal.ZERO)
                        .orderByAsc(Receipt::getReceiptDate)
                        .orderByAsc(Receipt::getId))
                .stream().filter(r -> !"RED".equals(r.getDocDirection()))
                .collect(Collectors.toList());
        // 应收单：有未回款余额，日期早优先
        // 红字应收单（docDirection=RED）必须排除——与差异池同口径：
        // 它是退货冲减生成的贷项备忘（负向凭证），不是待回款项；
        // 若参与配对，rollReceivableReceived 会把它的 received 从 0 冲成正数，
        // 破坏「红字应收 received 恒为 0」的约定（与 applyWriteOffs 的消耗语义冲突）。
        List<Receivable> receivables = receivableMapper.selectList(new LambdaQueryWrapper<Receivable>()
                        .eq(Receivable::getProjectId, projectId)
                        .gt(Receivable::getUnreceivedAmount, BigDecimal.ZERO)
                        .orderByAsc(Receivable::getReceivableDate)
                        .orderByAsc(Receivable::getId))
                .stream().filter(v -> !"RED".equals(v.getDocDirection()))
                // 已被红字应收全额冲抵的蓝字应收排除——与差异池同口径：
                // 货已退，钱收不回来，配对它只会把收款核销到一笔收不回的账上。
                .filter(v -> !isFullyOffsetByRed(v))
                .collect(Collectors.toList());
        AutoMatchResultVO result = new AutoMatchResultVO();
        result.setMatchCount(0);
        result.setTotalAmount(BigDecimal.ZERO);
        result.setPairs(new ArrayList<>());
        if (receipts.isEmpty() || receivables.isEmpty()) {
            throw new IllegalArgumentException("该项目没有可配对的未核销收款单或未回款应收单");
        }
        // 内存剩余余额（避免每对都回查库）
        Map<Long, BigDecimal> recvLeft = new HashMap<>();
        for (Receivable v : receivables) {
            recvLeft.put(v.getId(), nz(v.getUnreceivedAmount()));
        }
        Map<Long, String> receiptNos = new HashMap<>();
        Map<Long, String> receivableNos = new HashMap<>();
        // 贪心：逐收款单顺序吃应收单余额
        for (Receipt r : receipts) {
            BigDecimal left = nz(r.getUnwrittenOffAmount());
            for (Receivable v : receivables) {
                if (left.signum() <= 0) {
                    break;
                }
                BigDecimal vLeft = recvLeft.get(v.getId());
                if (vLeft == null || vLeft.signum() <= 0) {
                    continue;
                }
                BigDecimal m = left.min(vLeft);
                if (m.signum() <= 0) {
                    continue;
                }
                // 落行（method=AUTO，字典 writeoff_method 已种）
                WriteOff w = new WriteOff();
                w.setWriteOffNo(generateWriteOffNo());
                w.setReceiptId(r.getId());
                w.setReceivableId(v.getId());
                // V80：核销行带 project_id，支撑看板 F-08/F-09 随项目/客户筛选下推
                w.setProjectId(r.getProjectId());
                w.setAmount(m);
                w.setStatus("NORMAL");
                w.setWriteOffMethod("AUTO");
                w.setWriteOffDate(LocalDate.now());
                w.setOperatorId(currentUserId());
                writeOffMapper.insert(w);
                // 滚应收单 received/unreceived + 推进内存余额
                rollReceivableReceived(v.getId(), m, true);
                left = left.subtract(m);
                recvLeft.put(v.getId(), vLeft.subtract(m));
                MatchedPairVO pair = new MatchedPairVO();
                pair.setWriteOffNo(w.getWriteOffNo());
                pair.setReceiptId(r.getId());
                pair.setReceiptNo(receiptNos.computeIfAbsent(r.getId(), k -> r.getReceiptNo()));
                pair.setReceivableId(v.getId());
                pair.setReceivableNo(receivableNos.computeIfAbsent(v.getId(), k -> v.getReceivableNo()));
                pair.setAmount(m);
                result.getPairs().add(pair);
                result.setMatchCount(result.getMatchCount() + 1);
                result.setTotalAmount(result.getTotalAmount().add(m));
                log.info("[writeoff] 自动核销配对 writeOffNo={} receiptId={} receivableId={} amount={}",
                        w.getWriteOffNo(), r.getId(), v.getId(), m);
            }
            // 本单核销口径重算（written/unwritten）
            recalcReceiptWritten(r.getId());
        }
        if (result.getMatchCount() == 0) {
            throw new IllegalArgumentException("没有可自动配对的组合（检查余额与日期）");
        }
        return result;
    }

    // ===================== 反核销 =====================

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void reverse(ReverseRequest req) {
        if (req == null || req.getLedgerId() == null) {
            throw new IllegalArgumentException("ledgerId 不能为空");
        }
        if (req.getReason() == null || req.getReason().isBlank()) {
            throw new IllegalArgumentException("反核销原因不能为空");
        }
        if (LEDGER_RECEIPT.equals(req.getLedgerType())) {
            reverseReceiptLedger(req);
        } else if (LEDGER_INVOICE.equals(req.getLedgerType())) {
            reverseInvoiceLedger(req);
        } else {
            throw new IllegalArgumentException("ledgerType 仅支持 RECEIPT/INVOICE，当前：" + req.getLedgerType());
        }
    }

    private void reverseReceiptLedger(ReverseRequest req) {
        WriteOff w = writeOffMapper.selectById(req.getLedgerId());
        if (w == null) {
            throw new IllegalArgumentException("核销记录不存在：" + req.getLedgerId());
        }
        if (!"NORMAL".equals(w.getStatus())) {
            throw new IllegalArgumentException("仅 NORMAL 状态可反核销，当前状态：" + w.getStatus());
        }
        // 归属校验（P1 越权修复）：反核销是破坏性写操作，必须校验当前用户对台账所属应收单可见，
        // 否则任意 ledgerId 都能反核销他方账目。仅申请人 / 发货人 / 管理员可操作。
        Receivable rec = receivableMapper.selectById(w.getReceivableId());
        assertReceivableVisible(rec);
        // 原主单为红冲单时，核销生效做的是「减已回款」，反核销即加回（方向取反）
        Receipt r = receiptMapper.selectById(w.getReceiptId());
        boolean red = r != null && "RED".equals(r.getDocDirection());
        w.setStatus("REVERSED");
        w.setOriginalWriteOffId(w.getId());
        Map<String, Object> ext = w.getExt() == null ? new HashMap<>() : new HashMap<>(w.getExt());
        ext.put("reverseReason", req.getReason());
        ext.put("reversedBy", currentUsername());
        ext.put("reversedAt", LocalDateTime.now().toString());
        w.setExt(ext);
        w.setOperatorId(currentUserId());
        writeOffMapper.updateById(w);
        // 目标为红字应收单（退货生成的贷项备忘）时，正向核销走的是「消耗」语义
        // （applyWriteOffs 的 RED 分支）：只累加 writtenOff、结清贷项，
        // 不动 received/unreceived（红字应收 received 恒为 0）。
        // 反核销必须与之对称：回退 writtenOff/恢复 unwrittenOff，
        // 绝不能走 rollReceivableReceived——那会把 received 从 0 冲成正数、
        // unreceived 归零，等于凭空造出一笔「已回款 7 万」，直接破坏账实。
        if (rec != null && "RED".equals(rec.getDocDirection())) {
            BigDecimal receivableAmt = nz(rec.getReceivableAmount());
            BigDecimal writtenOff = nz(rec.getWrittenOffAmount()).subtract(w.getAmount());
            if (writtenOff.signum() < 0) {
                writtenOff = BigDecimal.ZERO;
            }
            rec.setWrittenOffAmount(writtenOff);
            rec.setUnwrittenOffAmount(receivableAmt.subtract(writtenOff));
            receivableMapper.updateById(rec);
            log.info("[writeoff] 反核销红字应收消耗口径 id={} receivableId={} amount={} writtenOff={}",
                    w.getId(), w.getReceivableId(), w.getAmount(), writtenOff);
        } else {
            rollReceivableReceived(w.getReceivableId(), w.getAmount(), red);
        }
        recalcReceiptWritten(w.getReceiptId());
        log.info("[writeoff] 反核销 receiptLedger id={} receiptId={} receivableId={} amount={} red={}",
                w.getId(), w.getReceiptId(), w.getReceivableId(), w.getAmount(), red);
    }

    private void reverseInvoiceLedger(ReverseRequest req) {
        InvoiceAllocation a = invoiceAllocationMapper.selectById(req.getLedgerId());
        if (a == null) {
            throw new IllegalArgumentException("核销记录不存在：" + req.getLedgerId());
        }
        if (!"NORMAL".equals(a.getStatus())) {
            throw new IllegalArgumentException("仅 NORMAL 状态可反核销，当前状态：" + a.getStatus());
        }
        Invoice iv = invoiceMapper.selectById(a.getInvoiceId());
        // 归属校验（P1 越权修复）：反核销破坏性写操作，仅发票申请人 / 管理员可操作。
        assertInvoiceVisible(iv);
        boolean red = iv != null && "RED".equals(iv.getDocDirection());
        a.setStatus("REVERSED");
        a.setOriginalAllocationId(a.getId());
        Map<String, Object> ext = a.getExt() == null ? new HashMap<>() : new HashMap<>(a.getExt());
        ext.put("reverseReason", req.getReason());
        ext.put("reversedBy", currentUsername());
        ext.put("reversedAt", LocalDateTime.now().toString());
        a.setExt(ext);
        invoiceAllocationMapper.updateById(a);
        // 只滚应收单已开票口径；fin_invoice 自身无 written_off 维护点
        // （completeTask 同口径不写，V1 列沿用），重算无意义故不做
        rollReceivableInvoiced(a.getReceivableId(), a.getAmount(), red);
        log.info("[writeoff] 反核销 invoiceLedger id={} invoiceId={} receivableId={} amount={} red={}",
                a.getId(), a.getInvoiceId(), a.getReceivableId(), a.getAmount(), red);
    }

    // ===================== 私有：装配 =====================

    /** 批量翻译：应收单号+项目 / 主单号 / 项目号 / 创建人名（四次批量查，禁 N+1） */
    private void fillNames(List<WriteOffLedgerVO> rows) {
        if (rows.isEmpty()) {
            return;
        }
        Map<Long, Receivable> recvMap = receivableMapper.selectList(new LambdaQueryWrapper<Receivable>()
                        .in(Receivable::getId, rows.stream()
                                .map(WriteOffLedgerVO::getReceivableId).collect(Collectors.toSet())))
                .stream().collect(Collectors.toMap(Receivable::getId, r -> r, (a, b) -> a));
        Set<Long> receiptIds = rows.stream()
                .filter(r -> LEDGER_RECEIPT.equals(r.getLedgerType()) && r.getBizId() != null)
                .map(WriteOffLedgerVO::getBizId).collect(Collectors.toSet());
        Set<Long> invoiceIds = rows.stream()
                .filter(r -> LEDGER_INVOICE.equals(r.getLedgerType()) && r.getBizId() != null)
                .map(WriteOffLedgerVO::getBizId).collect(Collectors.toSet());
        Map<Long, String> receiptNos = receiptIds.isEmpty() ? Map.of()
                : receiptMapper.selectList(new LambdaQueryWrapper<Receipt>()
                                .in(Receipt::getId, receiptIds))
                        .stream().collect(Collectors.toMap(Receipt::getId, Receipt::getReceiptNo, (a, b) -> a));
        // ⚠️ 这里不能用 Collectors.toMap：它的 value 不允许为 null，而 V95 之后
        // invoice_no 允许为空 —— 发票处于「申请 / 待开票」时尚未取得税务票号，
        // 用 toMap 会让核销台账分页接口直接 NPE（2026-11-01 实锤 WriteOffController.page）。
        // 改用 HashMap 逐条 put：容忍 null value，未开票的行在台账里显示为「—」即可。
        Map<Long, String> invoiceNos = new HashMap<>();
        if (!invoiceIds.isEmpty()) {
            for (Invoice iv : invoiceMapper.selectList(
                    new LambdaQueryWrapper<Invoice>().in(Invoice::getId, invoiceIds))) {
                invoiceNos.put(iv.getId(), iv.getInvoiceNo());
            }
        }
        Set<Long> projectIds = recvMap.values().stream()
                .map(Receivable::getProjectId).filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, String> projectNos = projectNosOf(projectIds);
        Set<Long> creatorIds = rows.stream()
                .map(WriteOffLedgerVO::getCreatedBy).filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, String> userNames = creatorIds.isEmpty() ? Map.of()
                : userMapper.selectList(new LambdaQueryWrapper<User>()
                                .in(User::getId, creatorIds))
                        .stream().collect(Collectors.toMap(User::getId, User::getUsername, (a, b) -> a));
        for (WriteOffLedgerVO vo : rows) {
            Receivable rv = recvMap.get(vo.getReceivableId());
            if (rv != null) {
                vo.setReceivableNo(rv.getReceivableNo());
                vo.setProjectId(rv.getProjectId());
                vo.setProjectNo(projectNos.get(rv.getProjectId()));
            }
            vo.setBizNo(LEDGER_RECEIPT.equals(vo.getLedgerType())
                    ? receiptNos.get(vo.getBizId()) : invoiceNos.get(vo.getBizId()));
            vo.setCreatedByName(vo.getCreatedBy() == null ? null : userNames.get(vo.getCreatedBy()));
        }
    }

    /**
     * 蓝字应收单是否已被红字应收全额冲抵（货已退完，该收的钱收不回来了）。
     *
     * <p>判据：存在指向本单的红字应收单（original_receivable_id = 本单 id），
     * 且这些红字单的金额之和 ≥ 本单的未回款余额。退货时原蓝字单「一动不动」
     * （审计范式：冲减全走红字单），但业务上货已退 → 这笔应收不该再进差异池，
     * 否则会挂出一笔永远收不回的「待回款」，与项目级净额口径打架。</p>
     *
     * <p>部分退货（红字额 &lt; 未回款余额）不算全额冲抵，剩下的部分仍可回收，照常进池。</p>
     */
    private boolean isFullyOffsetByRed(Receivable v) {
        if (v.getId() == null) {
            return false;
        }
        List<Receivable> reds = receivableMapper.selectList(new LambdaQueryWrapper<Receivable>()
                .eq(Receivable::getOriginalReceivableId, v.getId())
                .eq(Receivable::getDocDirection, "RED"));
        if (reds.isEmpty()) {
            return false;
        }
        BigDecimal redTotal = reds.stream()
                .map(Receivable::getReceivableAmount)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return redTotal.compareTo(nz(v.getUnreceivedAmount())) >= 0;
    }

    private PoolItemVO poolItem(Long id, String no, BigDecimal amount,
                                BigDecimal unmatched, LocalDate docDate) {
        PoolItemVO item = new PoolItemVO();
        item.setId(id);
        item.setNo(no);
        item.setAmount(amount);
        item.setUnmatchedAmount(unmatched);
        item.setDocDate(docDate);
        return item;
    }

    private Map<Long, String> projectNosOf(Set<Long> projectIds) {
        if (projectIds.isEmpty()) {
            return Map.of();
        }
        return projectMapper.selectList(new LambdaQueryWrapper<Project>()
                        .in(Project::getId, projectIds))
                .stream().collect(Collectors.toMap(Project::getId, Project::getProjectNo, (a, b) -> a));
    }

    // ===================== 私有：账务（同构复制 Receipt/InvoiceServiceImpl） =====================

    /** 滚（add）或回滚（!add）应收单回款口径：received/unreceived 成对增减 */
    private void rollReceivableReceived(Long receivableId, BigDecimal amount, boolean add) {
        Receivable rv = receivableMapper.selectById(receivableId);
        if (rv == null) {
            return;
        }
        BigDecimal received = nz(rv.getReceivedAmount());
        BigDecimal unreceived = nz(rv.getUnreceivedAmount());
        rv.setReceivedAmount(add ? received.add(amount) : received.subtract(amount));
        rv.setUnreceivedAmount(add ? unreceived.subtract(amount) : unreceived.add(amount));
        receivableMapper.updateById(rv);
    }

    /** 滚（add）或回滚（!add）应收单开票口径：invoiced/uninvoiced 成对增减 */
    private void rollReceivableInvoiced(Long receivableId, BigDecimal amount, boolean add) {
        Receivable rv = receivableMapper.selectById(receivableId);
        if (rv == null) {
            return;
        }
        BigDecimal invoiced = nz(rv.getInvoicedAmount());
        BigDecimal uninvoiced = nz(rv.getUninvoicedAmount());
        rv.setInvoicedAmount(add ? invoiced.add(amount) : invoiced.subtract(amount));
        rv.setUninvoicedAmount(add ? uninvoiced.subtract(amount) : uninvoiced.add(amount));
        receivableMapper.updateById(rv);
    }

    /** 重算收款单已核销口径：written = Σ NORMAL 行，unwritten = 收款金额 - written */
    private void recalcReceiptWritten(Long receiptId) {
        Receipt r = receiptMapper.selectById(receiptId);
        if (r == null) {
            return;
        }
        List<WriteOff> rows = writeOffMapper.selectList(new LambdaQueryWrapper<WriteOff>()
                .eq(WriteOff::getReceiptId, receiptId)
                .eq(WriteOff::getStatus, "NORMAL"));
        BigDecimal written = rows.stream()
                .map(WriteOff::getAmount)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        r.setWrittenOffAmount(written);
        r.setUnwrittenOffAmount(nz(r.getReceiptAmount()).subtract(written));
        receiptMapper.updateById(r);
    }

    /** 核销单号：WO-yyyyMMdd-NNN（同 ReceiptServiceImpl.generateWriteOffNo 范式） */
    private String generateWriteOffNo() {
        String date = LocalDateTime.now().format(LEDGER_NO_DATE_FMT);
        Long count = writeOffMapper.selectCount(new LambdaQueryWrapper<WriteOff>()
                .likeRight(WriteOff::getWriteOffNo, "WO-" + date + "-"));
        return String.format("WO-%s-%03d", date, (count == null ? 0 : count) + 1);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private Long currentUserId() {
        User u = userMapper.selectOne(new LambdaQueryWrapper<User>()
                .eq(User::getUsername, currentUsername()).select(User::getId));
        return u == null ? null : u.getId();
    }

    /** 反核销归属校验：仅管理员 / 应收单申请人 / 应收单发货人可操作；其余按 404 处理（安全失败）。 */
    private void assertReceivableVisible(Receivable rec) {
        if (SecurityContextUtils.isAdmin()) {
            return;
        }
        Long me = currentUserId();
        if (rec == null || (!Objects.equals(rec.getApplicantId(), me)
                && !Objects.equals(rec.getShipperId(), me))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "核销记录不存在或无权访问");
        }
    }

    /** 反核销归属校验：仅管理员 / 发票申请人可操作；其余按 404 处理（安全失败）。 */
    private void assertInvoiceVisible(Invoice iv) {
        if (SecurityContextUtils.isAdmin()) {
            return;
        }
        Long me = currentUserId();
        if (iv == null || !Objects.equals(iv.getApplicantId(), me)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "核销记录不存在或无权访问");
        }
    }

    private String currentUsername() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }
}

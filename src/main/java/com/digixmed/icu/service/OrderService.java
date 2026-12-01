package com.digixmed.icu.service;

import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.date.DateUtil;
import com.digixmed.icu.dao.IcuRecordRepository;
import com.digixmed.icu.dao.MongoDao;
import com.digixmed.icu.viform.IcuRecordView;
import com.digixmed.icu.viform.Patient;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

@Service
@Slf4j
public class OrderService  {

    /** 视图中需要排除的状态关键字（包含即排除）：结束（执行结束/结束）、巡视（巡视记录），不再同步 */
    private static final Set<String> EXCLUDE_STATUS_KEYWORDS = new HashSet<>(Arrays.asList("结束", "巡视"));

    /** 视图中需要排除的给药途径名称（supply_name）：检验（非医嘱执行数据，不同步到 VI 表） */
    private static final Set<String> EXCLUDE_SUPPLY_NAMES = new HashSet<>(Arrays.asList("检验"));

    /** 准备类状态：同步时映射为"未执行"（一个 barcode 只有一条数据，无执行行时的状态） */
    private static final Set<String> NOT_EXECUTED_STATUSES = new HashSet<>(Arrays.asList("拆分", "摆药", "配药"));

    /** "未执行"状态名。注意：该词本身含"执行"二字，判定执行状态时需排除 */
    private static final String STATUS_NOT_EXECUTED = "未执行";

    /** 写入 VI_ICU_HSZ_YYZXJL 时的 _class，需与对端系统实体一致 */
    private static final String ORDER_EXECUTE_CLASS = "com.digixmed.web.internal.data.entity.OrderExecute";

    @Autowired
    MongoDao mongoDao;

    @Autowired
    private IcuRecordRepository repository;

    /** 增量同步回看窗口（小时），兜住窗口内的护士补录 */
    @Value("${digixmed.order-execute-lookback-hours:24}")
    private int orderExecuteLookbackHours;

    public void syPDA(){
        List<Patient> admittedPatient = this.mongoDao.findAdmittedPatient(List.of("admitted", "wait_admitted", "wait_discharged"));
        if(CollectionUtil.isEmpty(admittedPatient))return;
        Date date = new Date();

        for (Patient patient : admittedPatient) {

        }

    }

    /**
     * 同步医嘱执行记录：只取 record_time 在最近 N 小时（order-execute-lookback-hours，默认24）内的记录
     * 按 barcode 归并：一个 barcode 只生成一条文档，按 exeId（=barcode）upsert，可重复执行
     */
    public Map<String, Integer> synOrderExecute() {
        Date start = DateUtil.offsetHour(new Date(), -this.orderExecuteLookbackHours);
        // 视图是事件流水（同一 barcode 有拆分/摆药/配药/执行/结束等多行），取窗口内全部状态行，
        // 由 doSynOrderExecute 过滤后按 barcode 归并成一条
        List<IcuRecordView> records = repository.findByRecordTimeGreaterThanEqual(start);
        log.info("医嘱执行记录同步：回看 {} 小时，窗口 {} 至今", this.orderExecuteLookbackHours, start);
        return doSynOrderExecute(records);
    }

    /**
     * 全量同步医嘱执行记录：不限时间窗口，取视图全部状态行
     * 过滤/归并/按 exeId upsert 与增量同步一致，幂等可重复执行
     */
    public Map<String, Integer> synOrderExecuteAll() {
        log.info("医嘱执行记录全量同步：视图全量（全部状态）");
        return doSynOrderExecute(repository.findAll());
    }

    /**
     * 把金仓视图 vi_icu_hsz_yzzxjl 的执行记录同步到 DataCenter.VI_ICU_HSZ_YYZXJL
     * 视图是按状态的事件流水（同一 barcode 有拆分/摆药/配药/执行/结束等多行，各自有 record_time/plan_time）
     *
     * 同步规则：
     * 1. 过滤：排除状态含"结束"（执行结束/结束）、含"巡视"的行，以及 supplyName=检验 的行
     * 2. 归并：一个 barcode 只生成一条文档，exeId=barcode（barcode 为空的行按原样逐条同步，
     *    exeId 取视图 exeid）
     * 3. 状态：组内最早一行的状态为基准；拆分/摆药/配药 映射为"未执行"；组内有状态含"执行"
     *    的行（未执行除外）时，status 取该行状态、exeTime=该行 record_time（多条取最早）
     * 4. exeTime：只有 status 为执行类状态时才写入，"未执行"及其它状态不写
     * 5. planTime=视图 plan_time；speed、nurseTrueName/nurseUserName 只取执行行的数据
     *    （执行时才有），无执行行则不同步这三个字段
     * 6. orderID/barCode/supplyCode/supplyName 取组内第一个非空值
     * 幂等：按 exeId upsert，视图里已同步过的老数据只会被更新，不会重复插入
     *
     * @return scan=视图扫描条数, filtered=状态过滤后条数, insert=新增条数, update=更新条数
     */
    private Map<String, Integer> doSynOrderExecute(List<IcuRecordView> records) {
        Map<String, Integer> result = new HashMap<>();
        result.put("insert", 0);
        result.put("update", 0);
        result.put("scan", records == null ? 0 : records.size());
        result.put("filtered", 0);
        if (CollectionUtil.isEmpty(records)) {
            log.info("医嘱执行记录同步：视图无数据");
            return result;
        }
        // 步骤1：过滤（排除状态含 结束/巡视 的行 及 supplyName=检验，并统计状态分布核对数据构成）
        List<IcuRecordView> postFilter = filterSyncRows(records, result);
        if (CollectionUtil.isEmpty(postFilter)) {
            log.info("医嘱执行记录同步：过滤后无数据，视图共 {} 条", records.size());
            return result;
        }
        // 步骤2：按 barcode 归并构建文档（一个 barcode 一条）
        List<Document> docList = buildBarcodeDocs(postFilter);
        if (CollectionUtil.isEmpty(docList)) {
            log.info("医嘱执行记录同步：归并后无可写文档，状态过滤后 {} 条", postFilter.size());
            return result;
        }
        // 步骤3：按 exeId upsert
        Map<String, Integer> count = this.mongoDao.updateOrSaveOrderExecDocs(docList);
        result.putAll(count);
        log.info("医嘱执行记录同步完成：视图 {} 条，状态过滤后 {} 条，按 barcode 归并为 {} 条文档，新增 {} 条，更新 {} 条",
                records.size(), postFilter.size(), docList.size(), count.get("insert"), count.get("update"));
        return result;
    }

    /**
     * 步骤1：过滤同步范围内的行
     * - 状态含"结束"（执行结束/结束）或含"巡视"的行不再同步
     * - supplyName=检验 的行不同步（非医嘱执行数据）
     * - 拆分/摆药/配药 不再排除，保留参与归并（无执行行时映射为"未执行"）
     * 同时统计状态分布便于核对数据构成
     *
     * @param result 出参：filtered=过滤后条数
     */
    List<IcuRecordView> filterSyncRows(List<IcuRecordView> records, Map<String, Integer> result) {
        List<IcuRecordView> postFilter = new ArrayList<>();
        Map<String, Integer> statusCount = new HashMap<>();
        int excludeStatus = 0;
        int excludeLab = 0;
        for (IcuRecordView record : records) {
            String status = record.getStatus() == null ? "" : record.getStatus().trim();
            statusCount.merge(status.isEmpty() ? "(空)" : status, 1, Integer::sum);
            if (!status.isEmpty() && containsAny(status, EXCLUDE_STATUS_KEYWORDS)) {
                excludeStatus++;
                continue;
            }
            String supplyName = record.getSupplyName() == null ? null : record.getSupplyName().trim();
            if (supplyName != null && EXCLUDE_SUPPLY_NAMES.contains(supplyName)) {
                excludeLab++;
                continue;
            }
            postFilter.add(record);
        }
        log.info("医嘱执行记录同步：视图共 {} 条，排除状态含 结束/巡视 {} 条、supplyName=检验 {} 条，状态过滤后 {} 条；状态分布：{}",
                records.size(), excludeStatus, excludeLab, postFilter.size(), statusCount);
        result.put("filtered", postFilter.size());
        return postFilter;
    }

    /**
     * 步骤2：按 barcode 归并构建待写入文档，一个 barcode 一条文档
     * - 组内行按 record_time 升序排列（"最开始"的行做基准行）
     * - barcode 为空的行不参与分组（避免并进同一个空组），按原样逐条生成，exeId 取视图 exeid；
     *   barcode 和 exeid 都为空的行跳过并告警
     */
    List<Document> buildBarcodeDocs(List<IcuRecordView> rows) {
        List<Document> docList = new ArrayList<>();
        Map<String, List<IcuRecordView>> groups = new LinkedHashMap<>();
        List<IcuRecordView> noBarcode = new ArrayList<>();
        for (IcuRecordView record : rows) {
            String barcode = record.getBarcode() == null ? null : record.getBarcode().trim();
            if (barcode == null || barcode.isEmpty()) {
                noBarcode.add(record);
            } else {
                groups.computeIfAbsent(barcode, k -> new ArrayList<>()).add(record);
            }
        }
        for (Map.Entry<String, List<IcuRecordView>> entry : groups.entrySet()) {
            docList.add(buildGroupDoc(entry.getKey(), sortByRecordTime(entry.getValue())));
        }
        if (!noBarcode.isEmpty()) {
            log.warn("医嘱执行归并：{} 条 barcode 为空的记录按原样逐条同步（exeId 取视图 exeid）", noBarcode.size());
            for (IcuRecordView record : noBarcode) {
                String exeId = record.getExeid() == null ? null : record.getExeid().trim();
                if (exeId == null || exeId.isEmpty()) {
                    log.warn("医嘱执行归并跳过：barcode 和 exeid 都为空，zyh={}, status={}",
                            record.getZyh(), record.getStatus());
                    continue;
                }
                docList.add(buildGroupDoc(exeId, sortByRecordTime(Collections.singletonList(record))));
            }
        }
        return docList;
    }

    /**
     * 构建单个 barcode 组的唯一文档（入参组内行已按 record_time 升序）
     * - exeId=barcode（调用方传入，空 barcode 行传视图 exeid）
     * - status/exeTime：组内最早一条状态含"执行"（"未执行"除外）的行优先——status 取该行状态、
     *   exeTime=该行 record_time；整组无执行行时 status=基准行状态（拆分/摆药/配药 映射为"未执行"），
     *   不写 exeTime
     * - planTime=基准行 plan_time（视图各事件行一致，取不到时顺延取第一个非空）
     * - speed=执行行第一条非空（# 前数值）；无执行行或执行行都没有 speed 则不同步该字段
     * - nurseTrueName/nurseUserName=执行行的护士用户名，无执行行则不同步这两个字段
     * - 其余字段（orderID/supplyCode/supplyName）取组内第一个非空值
     */
    private Document buildGroupDoc(String exeId, List<IcuRecordView> sorted) {
        IcuRecordView base = sorted.get(0);
        // 组内最早一条执行行（行已按 record_time 升序，遍历取首个命中即最早）
        IcuRecordView execRow = null;
        for (IcuRecordView record : sorted) {
            if (isExecStatus(record.getStatus())) {
                execRow = record;
                break;
            }
        }
        String status;
        Date exeTime = null;
        if (execRow != null) {
            status = execRow.getStatus().trim();
            exeTime = execRow.getRecordTime();
        } else {
            status = mapStatus(base.getStatus());
        }
        Document doc = new Document();
        doc.put("_class", ORDER_EXECUTE_CLASS);
        doc.put("exeId", exeId);
        // orderID 对应视图的 groupid
        doc.put("orderID", firstNonEmpty(sorted, IcuRecordView::getGroupId));
        doc.put("barCode", firstNonEmpty(sorted, IcuRecordView::getBarcode));
        // 计划时间取视图的 plan_time
        Date planTime = base.getPlanTime() != null
                ? base.getPlanTime()
                : firstNonNull(sorted, IcuRecordView::getPlanTime);
        doc.put("planTime", planTime);
        // exeTime 只有执行类状态才写
        if (exeTime != null) {
            doc.put("exeTime", exeTime);
        }
        doc.put("status", status);
        // speed 与护士姓名一样只取执行行的数据（执行时才有）：无执行行则不同步这两个字段
        if (execRow != null) {
            // speed=执行行第一条非空（# 前数值），执行行都没有则不同步该字段
            String speed = null;
            for (IcuRecordView record : sorted) {
                if (isExecStatus(record.getStatus())) {
                    speed = parseSpeed(record.getSpeed());
                    if (speed != null) {
                        break;
                    }
                }
            }
            if (speed != null) {
                doc.put("speed", speed);
            }
            // 护士姓名取执行行的 nurseusername
            String nurseName = null;
            for (IcuRecordView record : sorted) {
                if (isExecStatus(record.getStatus())) {
                    nurseName = trimToNull(record.getNurseUsername());
                    if (nurseName != null) {
                        break;
                    }
                }
            }
            if (nurseName != null) {
                doc.put("nurseTrueName", nurseName);
                doc.put("nurseUserName", nurseName);
            }
        }
        doc.put("supplyCode", firstNonEmpty(sorted, IcuRecordView::getSupplyCode));
        doc.put("supplyName", firstNonEmpty(sorted, IcuRecordView::getSupplyName));
        return doc;
    }

    /**
     * 组内行按 record_time 升序（null 排最后），"最开始"的行做基准。
     * record_time 为空的行（如拆分行可能没有时间）排在末尾不影响结果：
     * 准备类状态都映射为同一个"未执行"，planTime 有组内第一个非空兜底，
     * 执行行的选取只看状态含"执行"的行
     */
    private static List<IcuRecordView> sortByRecordTime(List<IcuRecordView> group) {
        List<IcuRecordView> sorted = new ArrayList<>(group);
        sorted.sort(Comparator.comparing(IcuRecordView::getRecordTime,
                Comparator.nullsLast(Comparator.naturalOrder())));
        return sorted;
    }

    /**
     * 准备类状态（拆分/摆药/配药）映射为"未执行"，其余状态原样返回（去空白）
     */
    static String mapStatus(String status) {
        if (status == null) {
            return null;
        }
        String trimmed = status.trim();
        return NOT_EXECUTED_STATUSES.contains(trimmed) ? STATUS_NOT_EXECUTED : trimmed;
    }

    /**
     * 是否执行类状态：含"执行"二字且不是"未执行"（"未执行"本身含"执行"需排除；
     * 含"结束"的行已在过滤阶段排除，不会走到这里）
     */
    static boolean isExecStatus(String status) {
        if (status == null) {
            return false;
        }
        String trimmed = status.trim();
        return trimmed.contains("执行") && !STATUS_NOT_EXECUTED.equals(trimmed);
    }

    /**
     * 是否包含集合中任一关键字
     */
    private static boolean containsAny(String value, Set<String> keywords) {
        for (String keyword : keywords) {
            if (value.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 去空白，空串返回 null
     */
    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 组内第一个非空字符串字段（去空白），全空返回 null
     */
    private static String firstNonEmpty(List<IcuRecordView> rows, Function<IcuRecordView, String> getter) {
        for (IcuRecordView row : rows) {
            String value = getter.apply(row);
            if (value != null && !value.trim().isEmpty()) {
                return value.trim();
            }
        }
        return null;
    }

    /**
     * 组内第一个非 null 的时间字段，全空返回 null
     */
    private static Date firstNonNull(List<IcuRecordView> rows, Function<IcuRecordView, Date> getter) {
        for (IcuRecordView row : rows) {
            Date value = getter.apply(row);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    /**
     * speed 形如 "16#滴/分"，按 # 切割取第一段，得到 "16"
     */
    private String parseSpeed(String speed) {
        if (speed == null) {
            return null;
        }
        String value = speed.split("#")[0].trim();
        return StringUtils.isEmpty(value) ? null : value;
    }

    public List<IcuRecordView> getRecordsByTimeRange(String zyh, Date start, Date end) {
        // 直接调用，无需写 SQL
        return repository.findByZyhAndRecordTimeBetween(zyh, start, end);
    }

    public List<IcuRecordView> getRecordsAll() {
        // 直接调用，无需写 SQL
        return repository.findAll();
    }

    /**
     * 按小时窗口查询视图：record_time >= 当前时间 - N 小时
     */
    public List<IcuRecordView> getRecordsRecentHours(int hours) {
        Date start = DateUtil.offsetHour(new Date(), -hours);
        return repository.findByRecordTimeGreaterThanEqual(start);
    }

}

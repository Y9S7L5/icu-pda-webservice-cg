package com.digixmed.icu.service;

import com.digixmed.icu.viform.IcuRecordView;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * barcode 归并同步逻辑的单元测试
 * 覆盖：状态过滤（结束/巡视/检验）、拆分摆药配药→未执行、执行行决定 status/exeTime、
 *       planTime 取 plan_time、speed 有就同步没有就不同步、空 barcode 兜底、一个 barcode 一条文档
 */
class OrderServiceBarcodeDocTest {

    private final OrderService orderService = new OrderService();

    private IcuRecordView row(String exeid, String barcode, String status, Date recordTime) {
        IcuRecordView r = new IcuRecordView();
        r.setExeid(exeid);
        r.setBarcode(barcode);
        r.setStatus(status);
        r.setRecordTime(recordTime);
        r.setGroupId("g-" + exeid);
        return r;
    }

    /** 同一时刻不同秒的时间点，仅用于比较先后 */
    private Date t(int second) {
        Calendar c = Calendar.getInstance();
        c.set(2026, Calendar.OCTOBER, 23, 14, 29, second);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTime();
    }

    /** 视图 plan_time（与 record_time 刻意不同，验证 planTime 取的是 plan_time） */
    private Date plan() {
        Calendar c = Calendar.getInstance();
        c.set(2026, Calendar.OCTOBER, 23, 8, 0, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTime();
    }

    /** 过滤 + 归并一步到位，模拟 doSynOrderExecute 的前两个步骤 */
    private List<Document> pipeline(List<IcuRecordView> records, Map<String, Integer> result) {
        List<IcuRecordView> postFilter = orderService.filterSyncRows(records, result);
        return orderService.buildBarcodeDocs(postFilter);
    }

    /* ==== mapStatus / isExecStatus ==== */

    @Test
    void mapStatus_prepStatusesBecomeNotExecuted() {
        assertEquals("未执行", OrderService.mapStatus("拆分"));
        assertEquals("未执行", OrderService.mapStatus(" 摆药 "));
        assertEquals("未执行", OrderService.mapStatus("配药"));
        assertEquals("执行", OrderService.mapStatus("执行"));
        assertEquals("复核", OrderService.mapStatus("复核"));
        assertNull(OrderService.mapStatus(null));
    }

    @Test
    void isExecStatus_matchesExecButNotNotExecuted() {
        assertTrue(OrderService.isExecStatus("执行"));
        assertTrue(OrderService.isExecStatus(" 执行中 "));
        // "未执行"本身含"执行"二字，必须排除
        assertFalse(OrderService.isExecStatus("未执行"));
        assertFalse(OrderService.isExecStatus("摆药"));
        assertFalse(OrderService.isExecStatus(null));
    }

    /* ==== filterSyncRows ==== */

    @Test
    void filterSyncRows_excludesEndPatrolAndLabKeepsPrep() {
        IcuRecordView exec = row("e1", "BC1", "执行", t(30));
        IcuRecordView execEnd = row("e2", "BC2", "执行结束", t(30));
        IcuRecordView end = row("e3", "BC3", "结束", t(40));
        IcuRecordView patrol = row("e4", "BC4", "巡视", t(10));
        IcuRecordView lab = row("e5", "BC5", "执行", t(10));
        lab.setSupplyName("检验");
        IcuRecordView split = row("e6", "BC1", "拆分", t(10));

        Map<String, Integer> result = new HashMap<>();
        List<IcuRecordView> kept = orderService.filterSyncRows(
                Arrays.asList(exec, execEnd, end, patrol, lab, split), result);

        assertEquals(2, kept.size());
        assertTrue(kept.get(0) == exec);
        assertTrue(kept.get(1) == split);
        assertEquals(2, result.get("filtered"));
    }

    /* ==== buildBarcodeDocs（含过滤的完整流水） ==== */

    @Test
    void groupWithExecRow_oneDoc_statusAndExeTimeFromExecRow() {
        IcuRecordView split = row("x1", "BC1", "拆分", t(10));
        split.setPlanTime(plan());
        split.setNurseUsername("准备护士"); // 拆分行的护士不同步，只取执行行的
        IcuRecordView dispense = row("x2", "BC1", "配药", t(20));
        IcuRecordView exec = row("x3", "BC1", "执行", t(30));
        exec.setSpeed("3#ml/h");
        exec.setNurseUsername("李艳");
        exec.setSupplyCode("104");
        exec.setSupplyName("微量泵注入");
        IcuRecordView end = row("x4", "BC1", "结束", t(40));

        Map<String, Integer> result = new HashMap<>();
        List<Document> docs = pipeline(Arrays.asList(split, dispense, exec, end), result);

        assertEquals(1, docs.size());
        Document doc = docs.get(0);
        assertEquals("BC1", doc.getString("exeId"));
        assertEquals("BC1", doc.getString("barCode"));
        assertEquals("执行", doc.getString("status"));
        assertEquals(t(30), doc.getDate("exeTime"));
        assertEquals(plan(), doc.getDate("planTime"));
        assertEquals("3", doc.getString("speed"));
        assertEquals("李艳", doc.getString("nurseTrueName"));
        assertEquals("李艳", doc.getString("nurseUserName"));
        assertEquals("104", doc.getString("supplyCode"));
        assertEquals("微量泵注入", doc.getString("supplyName"));
        assertEquals("g-x1", doc.getString("orderID"));
        assertEquals("com.digixmed.web.internal.data.entity.OrderExecute", doc.getString("_class"));
    }

    @Test
    void groupWithoutExecRow_statusNotExecuted_noExeTimeNoSpeed() {
        IcuRecordView split = row("y1", "BC2", "拆分", t(10));
        split.setPlanTime(plan());
        split.setNurseUsername("准备护士"); // 无执行行时护士姓名不同步
        split.setSpeed("9#ml/h"); // 无执行行时 speed 也不同步（执行时才有）
        IcuRecordView dispense = row("y2", "BC2", "摆药", t(20));

        Map<String, Integer> result = new HashMap<>();
        List<Document> docs = pipeline(Arrays.asList(split, dispense), result);

        assertEquals(1, docs.size());
        Document doc = docs.get(0);
        assertEquals("BC2", doc.getString("exeId"));
        // 拆分/摆药/配药 → 未执行
        assertEquals("未执行", doc.getString("status"));
        // 未执行不写 exeTime；speed/护士姓名只在执行时才有，都不同步
        assertFalse(doc.containsKey("exeTime"));
        assertFalse(doc.containsKey("speed"));
        assertFalse(doc.containsKey("nurseTrueName"));
        assertFalse(doc.containsKey("nurseUserName"));
        // planTime 取视图 plan_time
        assertEquals(plan(), doc.getDate("planTime"));
    }

    @Test
    void multipleBarcodes_oneDocEach() {
        IcuRecordView a = row("a1", "BC1", "执行", t(10));
        a.setSpeed("3#ml/h");
        IcuRecordView b1 = row("b1", "BC2", "拆分", t(20));
        IcuRecordView b2 = row("b2", "BC2", "配药", t(30));
        IcuRecordView c = row("c1", "BC3", "配药", t(40));

        Map<String, Integer> result = new HashMap<>();
        List<Document> docs = pipeline(Arrays.asList(a, b1, b2, c), result);

        assertEquals(3, docs.size());
        assertEquals("BC1", docs.get(0).getString("exeId"));
        assertEquals("BC2", docs.get(1).getString("exeId"));
        assertEquals("BC3", docs.get(2).getString("exeId"));
        assertEquals("执行", docs.get(0).getString("status"));
        assertEquals("未执行", docs.get(1).getString("status"));
        assertEquals("未执行", docs.get(2).getString("status"));
    }

    @Test
    void multipleExecRows_exeTimeFromEarliestExec() {
        IcuRecordView exec1 = row("z1", "BC7", "执行", t(30));
        IcuRecordView exec2 = row("z2", "BC7", "执行", t(15));

        Map<String, Integer> result = new HashMap<>();
        List<Document> docs = pipeline(Arrays.asList(exec1, exec2), result);

        assertEquals(1, docs.size());
        assertEquals(t(15), docs.get(0).getDate("exeTime"));
    }

    @Test
    void speedOnlyTakenFromExecRow() {
        // 拆分行有 speed、执行行没有 → 执行行没速度就不同步 speed
        IcuRecordView split = row("s1", "BC8", "拆分", t(10));
        split.setSpeed("9#ml/h");
        IcuRecordView exec = row("s2", "BC8", "执行", t(20));

        Map<String, Integer> result = new HashMap<>();
        List<Document> docs = pipeline(Arrays.asList(split, exec), result);
        assertEquals(1, docs.size());
        assertFalse(docs.get(0).containsKey("speed"));

        // 执行行有 speed → 取执行行的（# 前数值）
        exec.setSpeed("5#ml/h");
        docs = pipeline(Arrays.asList(split, exec), new HashMap<>());
        assertEquals(1, docs.size());
        assertEquals("5", docs.get(0).getString("speed"));
    }

    @Test
    void emptyBarcodeRow_fallsBackToViewExeId() {
        IcuRecordView r = row("EX-9", null, "摆药", t(10));

        Map<String, Integer> result = new HashMap<>();
        List<Document> docs = pipeline(Collections.singletonList(r), result);

        assertEquals(1, docs.size());
        assertEquals("EX-9", docs.get(0).getString("exeId"));
        assertEquals("未执行", docs.get(0).getString("status"));
    }

    @Test
    void bothBarcodeAndExeIdEmpty_rowSkipped() {
        IcuRecordView r = row("", "", "执行", t(10));

        Map<String, Integer> result = new HashMap<>();
        List<Document> docs = pipeline(Collections.singletonList(r), result);

        assertTrue(docs.isEmpty());
    }

    @Test
    void onlySplitRowWithAllNullFields_noNpeAndNotExecuted() {
        // 只有拆分一条，且 record_time/plan_time/speed/nurse 全为空：排序与归并不抛空指针
        IcuRecordView split = row("n1", "BC9", "拆分", null);
        split.setPlanTime(null);
        split.setSpeed(null);
        split.setNurseUsername(null);

        Map<String, Integer> result = new HashMap<>();
        List<Document> docs = pipeline(Collections.singletonList(split), result);

        assertEquals(1, docs.size());
        Document doc = docs.get(0);
        assertEquals("BC9", doc.getString("exeId"));
        assertEquals("未执行", doc.getString("status"));
        assertFalse(doc.containsKey("exeTime"));
        assertFalse(doc.containsKey("speed"));
        assertFalse(doc.containsKey("nurseTrueName"));
        assertFalse(doc.containsKey("nurseUserName"));
        assertNull(doc.getDate("planTime"));
    }
}

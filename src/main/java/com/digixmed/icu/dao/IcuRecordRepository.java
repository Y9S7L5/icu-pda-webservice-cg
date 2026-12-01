package com.digixmed.icu.dao;

import com.digixmed.icu.viform.IcuRecordView;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Date;
import java.util.List;
@Repository
public interface IcuRecordRepository extends JpaRepository<IcuRecordView, String> {
    /**
     * 根据 MRN 和记录时间范围查询
     * 解析逻辑: Where mrn = ?1 And recordTime Between ?2 And ?3
     */
    List<IcuRecordView> findByZyhAndRecordTimeBetween(String zyh, Date startTime, Date endTime);

    /**
     * 增量同步用：取时间窗口内的记录（全部状态行）。
     *
     * 拆分行 record_time 恒为 NULL（视图源头不给执行时间），原生 {@code record_time >= ?}
     * 按 SQL 三值逻辑永远查不到拆分行，导致纯拆分组无法生成"未执行"。
     * 因此补一个分支：record_time 为空且 plan_time 在窗口内、且该 barcode
     * 尚无任何带时间的行（摆药/配药/执行等）时，把拆分行也纳入窗口。
     *
     * 限定"该 barcode 无时间行"的原因：一旦带时间的行出现，就由它们驱动文档更新
     * （未执行→执行等），拆分行若继续单独进窗口，会在"提前执行导致执行行先退出
     * 窗口"的间隙把已执行文档覆盖回未执行（约 25% 数据为提前执行）。
     *
     * @param start 窗口起点（now - order-execute-lookback-hours）
     */
    @Query("select v from IcuRecordView v " +
           "where v.recordTime >= :start " +
           "   or (v.recordTime is null and v.planTime >= :start " +
           "       and not exists (select 1 from IcuRecordView v2 " +
           "                       where v2.barcode = v.barcode and v2.recordTime is not null))")
    List<IcuRecordView> findByRecordTimeGreaterThanEqual(@Param("start") Date startTime);
}

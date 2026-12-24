package com.shimeta.service;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.model.UserRole;
import com.shimeta.rag.cache.SemanticCacheService;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import com.shimeta.security.CurrentActor;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FaqImportServiceTest {

    private final KnowledgeBaseService kbService = mock(KnowledgeBaseService.class);
    private final KnowledgeBaseRepository kbRepository = mock(KnowledgeBaseRepository.class);
    private final KnowledgeFaqRepository faqRepository = mock(KnowledgeFaqRepository.class);
    private final KnowledgeDocumentChunkRepository chunkRepository = mock(KnowledgeDocumentChunkRepository.class);
    private final AuditRecorder audit = mock(AuditRecorder.class);
    private final FaqIndexWorker worker = mock(FaqIndexWorker.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<SemanticCacheService> cache = mock(ObjectProvider.class);
    private final CurrentActor dev = new CurrentActor("u1", "dev", UserRole.DEVELOPER);
    private final List<KnowledgeFaq> stored = new ArrayList<>();
    private FaqImportService service;
    private KnowledgeBase kb;

    @BeforeEach
    void setUp() {
        kb = new KnowledgeBase();
        kb.setId("kb1");
        kb.setProvider("SPRING_AI");
        when(kbService.requireManageable(eq("kb1"), any())).thenReturn(kb);
        when(faqRepository.findByKnowledgeBaseId("kb1")).thenAnswer(inv -> List.copyOf(stored));
        when(faqRepository.save(any())).thenAnswer(inv -> {
            KnowledgeFaq f = inv.getArgument(0);
            if (!stored.contains(f)) {
                stored.add(f);
            }
            return f;
        });
        when(faqRepository.countByKnowledgeBaseId("kb1")).thenAnswer(inv -> (long) stored.size());
        service = new FaqImportService(kbService, kbRepository, faqRepository, chunkRepository, audit, worker, cache);
    }

    private static KnowledgeFaq faq(String id, String question, String answer) {
        KnowledgeFaq f = new KnowledgeFaq();
        f.setId(id);
        f.setKnowledgeBaseId("kb1");
        f.setQuestion(question);
        f.setAnswer(answer);
        f.setCategory("通用问答");
        return f;
    }

    private static MockMultipartFile csv(String content) {
        byte[] body = content.getBytes(StandardCharsets.UTF_8);
        byte[] withBom = new byte[body.length + 3];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(body, 0, withBom, 3, body.length);
        return new MockMultipartFile("file", "faq.csv", "text/csv", withBom);
    }

    @SuppressWarnings("unchecked")
    private static List<FaqImportService.RowResult> rows(Map<String, Object> view) {
        return (List<FaqImportService.RowResult>) view.get("rows");
    }

    @Test
    void previewClassifiesNewDuplicateAndErrorRowsWithoutWriting() {
        stored.add(faq("f-old", "会员积分多久过期?", "24 个月"));
        String content = String.join("\n",
                "问题*,标准答案,分类,图片地址,启用,备注",
                "会员积分多久过期？,24 个月有效,会员,,是,x",            // 和已有的只差全角问号 → 重复
                "停车怎么收费,\"首小时 15 元，\n之后每小时 10 元\",停车,,,",   // 新增，答案带换行
                "停车怎么收费,重复一行,停车,,,",                          // 文件内重复
                ",没有问题,,,,",                                          // 问题为空
                "看图,答案,,http://example.com/a.png,,",                  // 外网必须 https
                "内网图,答案,,https://192.168.1.5/a.png,,",               // 内网地址
                "开关,答案,,,也许,");                                     // 启用填错
        Map<String, Object> view = service.preview("kb1", csv(content), dev);

        assertThat(view).containsEntry("newCount", 1L).containsEntry("duplicateCount", 1L)
                .containsEntry("duplicateInFileCount", 1L).containsEntry("errorCount", 4L);
        assertThat((List<String>) view.get("warnings")).anyMatch(w -> w.contains("备注"));
        List<FaqImportService.RowResult> rows = rows(view);
        assertThat(rows.get(0).status()).isEqualTo(FaqImportService.ROW_DUPLICATE);
        assertThat(rows.get(0).duplicateFaqId()).isEqualTo("f-old");
        assertThat(rows.get(1).status()).isEqualTo(FaqImportService.ROW_NEW);
        assertThat(rows.get(2).message()).contains("第 3 行");
        assertThat(rows.get(3).message()).isEqualTo("问题为空");
        assertThat(rows.get(4).message()).contains("https");
        assertThat(rows.get(5).message()).contains("内网");
        assertThat(rows.get(6).message()).contains("是 / 否");
        verify(faqRepository, never()).save(any());
    }

    @Test
    void commitHandlesDuplicatesBySelectedModeAndQueuesIndexing() {
        KnowledgeFaq old = faq("f-old", "退货期限", "7 天");
        old.setExternalDocId("faq_doc");
        stored.add(old);
        String content = "问题,答案,分类\n退货期限,15 天无理由,售后\n新问题,新答案,\n";

        Map<String, Object> skip = service.commit("kb1", (String) service.preview("kb1", csv(content), dev).get("previewId"), "SKIP", dev);
        assertThat(skip).containsEntry("added", 1).containsEntry("skipped", 1).containsEntry("overwritten", 0);
        assertThat(old.getAnswer()).isEqualTo("7 天");
        KnowledgeFaq added = stored.get(1);
        assertThat(added.getIndexStatus()).isEqualTo(KnowledgeFaq.INDEX_PENDING);
        assertThat(added.getCategory()).isEqualTo("通用问答");
        verify(worker).schedule("kb1");
        verify(audit).record(eq("faq.import"), eq("KNOWLEDGE_BASE"), eq("kb1"), eq("SUCCESS"), any(), any(), anyString());

        verify(worker, never()).clearCacheLater(anyString());
        Map<String, Object> overwrite = service.commit("kb1", (String) service.preview("kb1", csv(content), dev).get("previewId"), "OVERWRITE", dev);
        assertThat(overwrite).containsEntry("overwritten", 2).containsEntry("added", 0);
        // 覆盖时旧切片（旧答案）立即停用，缓存交给后台线程清；只有建过索引的那条有切片
        verify(chunkRepository).updateEnabledByFaqId("faq_doc", false);
        verify(worker).clearCacheLater("kb1");
        verify(kbRepository, org.mockito.Mockito.atLeastOnce()).findForUpdate("kb1");
        assertThat(old.getAnswer()).isEqualTo("15 天无理由");
        assertThat(old.getCategory()).isEqualTo("售后");
        assertThat(old.getExternalDocId()).isEqualTo("faq_doc");
        assertThat(old.getIndexStatus()).isEqualTo(KnowledgeFaq.INDEX_PENDING);

        Map<String, Object> add = service.commit("kb1", (String) service.preview("kb1", csv(content), dev).get("previewId"), "ADD", dev);
        assertThat(add).containsEntry("added", 2);
        assertThat(stored).hasSize(4);
    }

    @Test
    void downloadedErrorRowsKeepOriginalCellsSoTheyCanBeFixedAndReimported() throws Exception {
        String content = "问题,答案,分类,图片地址,视频地址,启用\n"
                + "积分怎么用,\"积分可兑换礼品，\n在服务台领取\",会员,/uploads/knowledge/a.png,,也许\n"
                + "正常一行,答案,,,,是\n";
        String id = (String) service.preview("kb1", csv(content), dev).get("previewId");
        byte[] errors = service.previewErrors("kb1", id, dev);

        FaqImportService.Table back = FaqImportService.readTable("errors.xlsx", errors);
        assertThat(back.header()).endsWith(FaqImportService.COL_ERROR);
        assertThat(back.rows()).hasSize(1);
        List<String> cells = back.rows().get(0).cells();
        assertThat(cells.subList(0, 6)).containsExactly("积分怎么用", "积分可兑换礼品，\n在服务台领取", "会员", "/uploads/knowledge/a.png", "", "也许");
        assertThat(cells.get(7)).contains("第 2 行").contains("是 / 否");

        // 只改「启用」这一列就能再导入；「失败原因」列被忽略
        org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(errors));
        wb.getSheetAt(0).getRow(1).getCell(5).setCellValue("否");
        ByteArrayOutputStream fixed = new ByteArrayOutputStream();
        wb.write(fixed);
        wb.close();
        Map<String, Object> again = service.preview("kb1", new MockMultipartFile("file", "fixed.xlsx", "application/octet-stream", fixed.toByteArray()), dev);
        assertThat(again).containsEntry("newCount", 1L).containsEntry("errorCount", 0L);
        assertThat((List<String>) again.get("warnings")).isEmpty();
    }

    @Test
    void errorReportStillDownloadsWhenACellExceedsTheExcelLimit() {
        String huge = "长".repeat(40000);
        String content = "问题,答案\n超长答案," + huge + "\n空答案,\n";
        String id = (String) service.preview("kb1", csv(content), dev).get("previewId");
        FaqImportService.Table back = FaqImportService.readTable("errors.xlsx", service.previewErrors("kb1", id, dev));
        assertThat(back.rows()).hasSize(2);
        String answer = back.rows().get(0).cells().get(1);
        assertThat(answer.length()).isLessThanOrEqualTo(FaqImportService.EXCEL_CELL_MAX);
        assertThat(answer).endsWith("原文共 40000 字]");
        assertThat(back.rows().get(0).cells().get(7)).contains("答案超过");
        assertThat(back.rows().get(1).cells().get(7)).contains("答案为空");
    }

    @Test
    void transactionCallbacksRestorePreviewOnRollbackAndScheduleAfterCommit() {
        KnowledgeFaq old = faq("f-old", "退货期限", "7 天");
        old.setExternalDocId("faq_doc");
        stored.add(old);
        String id = (String) service.preview("kb1", csv("问题,答案\n退货期限,15 天\n"), dev).get("previewId");

        // 第一次：写库时出错，事务回滚 → 预览放回去，不安排索引
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            org.mockito.Mockito.doThrow(new RuntimeException("db down")).when(faqRepository).save(any());
            assertThatThrownBy(() -> service.commit("kb1", id, "OVERWRITE", dev)).hasMessageContaining("db down");
            completeTransaction(org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK);
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }
        verify(worker, never()).schedule(anyString());
        assertThat(service.previewCount()).isEqualTo(1);

        // 第二次：用原预览重试成功 → 提交后才安排索引和清缓存，预览被消费
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            org.mockito.Mockito.doAnswer(inv -> inv.getArgument(0)).when(faqRepository).save(any());
            service.commit("kb1", id, "OVERWRITE", dev);
            verify(worker, never()).schedule(anyString());
            completeTransaction(org.springframework.transaction.support.TransactionSynchronization.STATUS_COMMITTED);
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }
        verify(worker).schedule("kb1");
        verify(worker).clearCacheLater("kb1");
        assertThat(service.previewCount()).isZero();
    }

    private static void completeTransaction(int status) {
        List<org.springframework.transaction.support.TransactionSynchronization> syncs =
                org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations();
        if (status == org.springframework.transaction.support.TransactionSynchronization.STATUS_COMMITTED) {
            syncs.forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);
        }
        syncs.forEach(s -> s.afterCompletion(status));
    }

    @Test
    void similarQuestionsColumnIsParsedCheckedAndSavedOnCommit() {
        FaqAliasService aliasService = mock(FaqAliasService.class);
        when(aliasService.maxAliases()).thenReturn(3);
        Map<String, List<String>> existingAliases = new java.util.HashMap<>();
        existingAliases.put("f-park", List.of("停车费多少"));
        when(aliasService.activeAliasesOf("kb1")).thenReturn(existingAliases);
        service.setFaqAliasService(aliasService);
        stored.add(faq("f-park", "停车怎么收费", "首小时免费"));
        String content = String.join("\n",
                "问题,答案,相似问法",
                "消费1元积几分,积1分,\"消费一元积几分\n 一块钱积几分 \n消费1元，积几分\"",  // 和标准问相同的去掉
                "积分多久过期,24 个月,",                                                  // 空单元格：不改
                "会员怎么注册,扫码,一块钱积几分",                                          // 和第 2 行重复
                "怎么开发票,服务台,停车费多少",                                            // 已属于别的 FAQ
                "几点开门,10 点,\"a\nb\nc\nd\"");                                           // 超过 3 个
        Map<String, Object> view = service.preview("kb1", csv(content), dev);
        List<FaqImportService.RowResult> rs = rows(view);
        assertThat(view).containsEntry("hasAliasColumn", true).containsEntry("aliasTotal", 2);
        assertThat(rs.get(0).status()).isEqualTo("NEW");
        assertThat(rs.get(1).status()).isEqualTo("NEW");
        assertThat(rs.get(2).message()).contains("和第 2 行重复");
        assertThat(rs.get(3).message()).contains("已属于").contains("停车怎么收费");
        assertThat(rs.get(4).message()).contains("最多 3 个");

        service.commit("kb1", (String) view.get("previewId"), "SKIP", dev);
        KnowledgeFaq points = stored.stream().filter(f -> f.getQuestion().equals("消费1元积几分")).findFirst().orElseThrow();
        verify(aliasService).replace(eq(points), eq(List.of("消费一元积几分", "一块钱积几分")), eq("u1"), eq("IMPORT"));
        verify(aliasService, org.mockito.Mockito.times(1)).replace(any(), any(), any(), any());
    }

    @Test
    void overwriteMergesSimilarQuestionsUnlessReplaceChosen() {
        FaqAliasService aliasService = mock(FaqAliasService.class);
        when(aliasService.maxAliases()).thenReturn(5);
        when(aliasService.activeAliasesOf("kb1")).thenReturn(Map.of("f1", List.of("老问法")));
        service.setFaqAliasService(aliasService);
        KnowledgeFaq old = faq("f1", "退货期限", "7 天");
        stored.add(old);
        when(kbService.activeFaqAliases("f1")).thenReturn(List.of("老问法"));

        String id = (String) service.preview("kb1", csv("问题,答案,相似问法\n退货期限,15 天,几天能退\n"), dev).get("previewId");
        service.commit("kb1", id, "OVERWRITE", null, dev);
        verify(aliasService).replace(eq(old), eq(List.of("老问法", "几天能退")), any(), any());

        id = (String) service.preview("kb1", csv("问题,答案,相似问法\n退货期限,15 天,多久能退\n"), dev).get("previewId");
        service.commit("kb1", id, "OVERWRITE", "REPLACE", dev);
        verify(aliasService).replace(eq(old), eq(List.of("多久能退")), any(), any());

        assertThatThrownBy(() -> service.commit("kb1", "x", "SKIP", "KEEP", dev)).hasMessageContaining("MERGE 或 REPLACE");
    }

    @Test
    void previewCanOnlyBeCommittedOnceByItsOwner() {
        String id = (String) service.preview("kb1", csv("问题,答案\nQ,A\n"), dev).get("previewId");
        CurrentActor other = new CurrentActor("u2", "other", UserRole.DEVELOPER);
        assertThatThrownBy(() -> service.commit("kb1", id, "SKIP", other)).isInstanceOf(IllegalStateException.class);
        service.commit("kb1", id, "SKIP", dev);
        assertThatThrownBy(() -> service.commit("kb1", id, "SKIP", dev)).hasMessageContaining("过期");
        assertThatThrownBy(() -> service.commit("kb1", "nope", "SKIP", dev)).hasMessageContaining("过期");
    }

    @Test
    void rejectsUnsupportedFilesAndDifyKnowledgeBases() {
        assertThatThrownBy(() -> FaqImportService.readTable("a.xls", new byte[]{1, 2, 3, 4})).hasMessageContaining(".xls");
        assertThatThrownBy(() -> FaqImportService.readTable("a.xlsm", new byte[]{'P', 'K', 3, 4})).hasMessageContaining("宏");
        assertThatThrownBy(() -> FaqImportService.readTable("a.xlsx", "问题,答案".getBytes(StandardCharsets.UTF_8))).hasMessageContaining("不是有效");
        assertThatThrownBy(() -> FaqImportService.readTable("a.csv", new byte[]{'P', 'K', 3, 4, 0, 0})).hasMessageContaining("不是 CSV");
        assertThatThrownBy(() -> FaqImportService.readTable("a.docx", new byte[]{1})).hasMessageContaining(".xlsx");
        assertThatThrownBy(() -> service.preview("kb1", csv("名称,说明\nx,y\n"), dev)).hasMessageContaining("「问题」和「答案」");

        kb.setProvider("DIFY");
        assertThatThrownBy(() -> service.preview("kb1", csv("问题,答案\nQ,A\n"), dev)).hasMessageContaining("Dify");
    }

    @Test
    void xlsxTemplateAndExportRoundTripWithFormulaGuard() throws Exception {
        FaqImportService.Table template = FaqImportService.readTable("t.xlsx", service.template("kb1", dev));
        assertThat(template.header()).containsExactlyElementsOf(FaqImportService.COLUMNS);
        assertThat(template.rows()).isEmpty();

        KnowledgeFaq risky = faq("f1", "=HYPERLINK(\"x\")", "答案\n第二行");
        risky.setImageUrls("[\"/uploads/knowledge/a.png\",\"https://cdn.example.com/b.png\"]");
        risky.setEnabled(false);
        when(faqRepository.searchForExport(eq("kb1"), any(), any(), any(), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(risky)));
        byte[] exported = service.export("kb1", null, null, null, dev);
        try (XSSFWorkbook wb = new XSSFWorkbook(new java.io.ByteArrayInputStream(exported))) {
            assertThat(wb.getSheetAt(0).getRow(1).getCell(0).getStringCellValue()).startsWith("'=");
        }
        FaqImportService.Table back = FaqImportService.readTable("e.xlsx", exported);
        List<String> cells = back.rows().get(0).cells();
        assertThat(cells.get(0)).isEqualTo("=HYPERLINK(\"x\")");
        assertThat(cells.get(1)).isEqualTo("答案\n第二行");
        assertThat(FaqImportService.mediaUrls(cells.get(3), 9, "图片")).hasSize(2);
        assertThat(FaqImportService.parseEnabled(cells.get(5))).isFalse();
    }

    @Test
    void xlsxRowsKeepTheirSheetRowNumbers() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet s = wb.createSheet("FAQ");
            Row h = s.createRow(0);
            h.createCell(0).setCellValue("问题");
            h.createCell(1).setCellValue("答案");
            Row r = s.createRow(4);
            r.createCell(0).setCellValue("编号 0123 是什么");
            r.createCell(1).setCellValue(123.0);
            wb.write(out);
            FaqImportService.Table t = FaqImportService.readTable("x.xlsx", out.toByteArray());
            assertThat(t.rows()).hasSize(1);
            assertThat(t.rows().get(0).rowNo()).isEqualTo(5);
            assertThat(t.rows().get(0).cells().get(1)).isEqualTo("123");
        }
    }

    @Test
    void batchOperationsUpdateIndexAndAudit() {
        KnowledgeFaq a = faq("a", "Q1", "A1");
        a.setExternalDocId("doc-a");
        KnowledgeFaq b = faq("b", "Q2", "A2");
        stored.add(a);
        stored.add(b);
        when(faqRepository.findByKnowledgeBaseIdAndIdIn(eq("kb1"), anyCollection())).thenReturn(List.of(a, b));

        Map<String, Object> disabled = service.batch("kb1", "disable", List.of("a", "b", "zzz"), null, dev);
        assertThat(disabled).containsEntry("affected", 2).containsEntry("notFound", 1);
        assertThat(a.getEnabled()).isFalse();
        verify(chunkRepository).updateEnabledByFaqId("doc-a", false);

        service.batch("kb1", "set-category", List.of("a", "b"), "售后", dev);
        assertThat(a.getCategory()).isEqualTo("售后");
        assertThat(a.getIndexStatus()).isEqualTo(KnowledgeFaq.INDEX_PENDING);

        service.batch("kb1", "delete", List.of("a", "b"), null, dev);
        verify(kbService).deleteFaq("kb1", "a", dev);
        verify(kbService).deleteFaq("kb1", "b", dev);
        verify(audit).record(eq("faq.batch.delete"), any(), eq("kb1"), any(), any(), eq("HIGH"), anyString());

        assertThatThrownBy(() -> service.batch("kb1", "drop", List.of("a"), null, dev)).hasMessageContaining("不支持");
        assertThatThrownBy(() -> service.batch("kb1", "delete", List.of(), null, dev)).hasMessageContaining("请先选择");
    }

    @Test
    void reindexRequeuesFailedFaqs() {
        KnowledgeFaq failed = faq("f", "Q", "A");
        failed.markIndexFailed("HTTP 429");
        stored.add(failed);
        stored.add(faq("ok", "Q2", "A2"));
        assertThat(service.reindex("kb1", null, dev)).isEqualTo(1);
        assertThat(failed.getIndexStatus()).isEqualTo(KnowledgeFaq.INDEX_PENDING);
        assertThat(failed.getIndexError()).isNull();
        verify(worker).schedule("kb1");
    }

    @Test
    void questionKeyIgnoresWidthCaseAndSpaces() {
        assertThat(FaqImportService.questionKey("  ＷiFi   密码？ ")).isEqualTo(FaqImportService.questionKey("wifi 密码?"));
        assertThat(FaqImportService.mediaUrls("/uploads/a.png;\n/uploads/a.png", 9, "图片")).containsExactly("/uploads/a.png");
        assertThatThrownBy(() -> FaqImportService.mediaUrls("/uploads/../etc/passwd", 9, "图片")).hasMessageContaining("不合规");
        assertThatThrownBy(() -> FaqImportService.mediaUrls("https://localhost/a.png", 9, "图片")).hasMessageContaining("内网");
        assertThatThrownBy(() -> FaqImportService.mediaUrls("/uploads/1;/uploads/2;/uploads/3;/uploads/4", 3, "视频"))
                .hasMessageContaining("最多 3 个");
    }
}

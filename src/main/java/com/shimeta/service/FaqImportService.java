package com.shimeta.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.rag.cache.SemanticCacheService;
import com.shimeta.rag.dto.CreateFaqRequest;
import com.shimeta.rag.dto.UpdateFaqRequest;
import com.shimeta.rag.parser.DocumentParsingService;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import com.shimeta.security.CurrentActor;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackagePart;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * FAQ 批量导入、导出与批量操作（3.10，只支持通用知识库）。
 * 导入分两步：预览只解析、校验、查重，不写库；确认后一个事务写入，状态为「等待建索引」，由 {@link FaqIndexWorker} 在后台分批建索引。
 */
@Service
public class FaqImportService {

    static final long MAX_FILE_BYTES = 5L * 1024 * 1024;
    static final int MAX_ROWS = 1000;
    static final int MAX_QUESTION = 500;
    static final int MAX_ANSWER = 10000;
    static final int MAX_CATEGORY = 64;
    static final int MAX_EXPORT = 10000;
    static final int MAX_BATCH = 1000;
    static final long PREVIEW_TTL_MILLIS = 30L * 60 * 1000;
    static final int MAX_PREVIEW_CACHE = 200;

    static final String COL_QUESTION = "问题";
    static final String COL_ANSWER = "答案";
    static final String COL_CATEGORY = "分类";
    static final String COL_IMAGES = "图片地址";
    static final String COL_VIDEOS = "视频地址";
    static final String COL_ENABLED = "启用";
    /** v2.1.0 多问一答：可选，一行一个问法；没有这一列或单元格为空时不改已有问法 */
    static final String COL_ALIASES = "相似问法";
    static final String COL_ERROR = "失败原因";
    static final List<String> COLUMNS = List.of(COL_QUESTION, COL_ANSWER, COL_CATEGORY, COL_IMAGES, COL_VIDEOS, COL_ENABLED,
            COL_ALIASES);
    /** 相似问法的处理方式：MERGE 并入已有问法（默认）；REPLACE 用文件里的替换（需要明确选择） */
    public static final String ALIAS_MERGE = "MERGE";
    public static final String ALIAS_REPLACE = "REPLACE";
    /** 表头别名：AI 生成或别处导出的表常用这些叫法 */
    private static final Map<String, String> HEADER_ALIASES = Map.ofEntries(
            Map.entry("问题", COL_QUESTION), Map.entry("标准问题", COL_QUESTION), Map.entry("问", COL_QUESTION), Map.entry("question", COL_QUESTION),
            Map.entry("答案", COL_ANSWER), Map.entry("标准答案", COL_ANSWER), Map.entry("回答", COL_ANSWER), Map.entry("答", COL_ANSWER), Map.entry("answer", COL_ANSWER),
            Map.entry("分类", COL_CATEGORY), Map.entry("category", COL_CATEGORY),
            Map.entry("图片地址", COL_IMAGES), Map.entry("图片", COL_IMAGES), Map.entry("images", COL_IMAGES),
            Map.entry("视频地址", COL_VIDEOS), Map.entry("视频", COL_VIDEOS), Map.entry("videos", COL_VIDEOS),
            Map.entry("启用", COL_ENABLED), Map.entry("是否启用", COL_ENABLED), Map.entry("enabled", COL_ENABLED),
            Map.entry("相似问法", COL_ALIASES), Map.entry("相似问题", COL_ALIASES), Map.entry("别名", COL_ALIASES),
            Map.entry("similar_questions", COL_ALIASES), Map.entry("aliases", COL_ALIASES),
            Map.entry("失败原因", COL_ERROR));

    public static final String MODE_SKIP = "SKIP";
    public static final String MODE_OVERWRITE = "OVERWRITE";
    public static final String MODE_ADD = "ADD";

    public static final String ROW_NEW = "NEW";
    public static final String ROW_DUPLICATE = "DUPLICATE";
    public static final String ROW_DUPLICATE_IN_FILE = "DUPLICATE_IN_FILE";
    public static final String ROW_ERROR = "ERROR";

    private static final Pattern MEDIA_SPLIT = Pattern.compile("[\\r\\n;；]+");
    private static final Pattern IPV4 = Pattern.compile("^(\\d{1,3})\\.(\\d{1,3})\\.\\d{1,3}\\.\\d{1,3}$");

    private final KnowledgeBaseService knowledgeBaseService;
    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final KnowledgeFaqRepository faqRepository;
    private final KnowledgeDocumentChunkRepository chunkRepository;
    private final AuditRecorder auditRecorder;
    private final FaqIndexWorker indexWorker;
    private final ObjectProvider<SemanticCacheService> semanticCache;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<String, Preview> previews = new ConcurrentHashMap<>();
    private FaqAliasService faqAliasService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFaqAliasService(FaqAliasService faqAliasService) {
        this.faqAliasService = faqAliasService;
    }

    private FaqDirectPrewarmer faqDirectPrewarmer;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFaqDirectPrewarmer(FaqDirectPrewarmer faqDirectPrewarmer) {
        this.faqDirectPrewarmer = faqDirectPrewarmer;
    }

    public FaqImportService(KnowledgeBaseService knowledgeBaseService,
                            KnowledgeBaseRepository knowledgeBaseRepository,
                            KnowledgeFaqRepository faqRepository,
                            KnowledgeDocumentChunkRepository chunkRepository,
                            AuditRecorder auditRecorder,
                            FaqIndexWorker indexWorker,
                            ObjectProvider<SemanticCacheService> semanticCache) {
        this.knowledgeBaseService = knowledgeBaseService;
        this.knowledgeBaseRepository = knowledgeBaseRepository;
        this.faqRepository = faqRepository;
        this.chunkRepository = chunkRepository;
        this.auditRecorder = auditRecorder;
        this.indexWorker = indexWorker;
        this.semanticCache = semanticCache;
    }

    // ==================== 数据结构 ====================

    /** 解析出的一行（已校验通过） */
    record ImportRow(int rowNo, String question, String answer, String category,
                     List<String> imageUrls, List<String> videoUrls, boolean enabled, List<String> aliases) {
        ImportRow(int rowNo, String question, String answer, String category,
                  List<String> imageUrls, List<String> videoUrls, boolean enabled) {
            this(rowNo, question, answer, category, imageUrls, videoUrls, enabled, null);
        }
    }

    /** 预览里每一行的结果，返回给页面 */
    public record RowResult(int rowNo, String status, String message, String question, String answerPreview,
                            String category, int imageCount, int videoCount,
                            String duplicateFaqId, String duplicateQuestion, String duplicateAnswerPreview) {
    }

    /** rejectedCells：没有导入的行（错误、文件内重复）按模板六列保存的原始内容，用于下载失败行后修改再导入 */
    private record Preview(String id, String kbId, String userId, long createdAt, String fileName,
                           List<ImportRow> rows, Map<Integer, String> duplicateOf, List<RowResult> results,
                           List<String> warnings, Map<Integer, List<String>> rejectedCells,
                           Map<Integer, Integer> aliasCounts) {
        boolean expired(long now) {
            return now - createdAt > PREVIEW_TTL_MILLIS;
        }
    }

    // ==================== 模板 ====================

    public byte[] template(String kbId, CurrentActor actor) {
        requireSpringAi(knowledgeBaseService.requireManageable(kbId, actor));
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet data = wb.createSheet("FAQ");
            writeHeader(wb, data, COLUMNS);
            data.setColumnWidth(0, 40 * 256);
            data.setColumnWidth(1, 70 * 256);
            data.setColumnWidth(2, 16 * 256);
            data.setColumnWidth(3, 40 * 256);
            data.setColumnWidth(4, 40 * 256);
            data.setColumnWidth(5, 8 * 256);
            data.setColumnWidth(6, 40 * 256);
            Sheet help = wb.createSheet("填写说明");
            String[][] lines = {
                    {"列", "必填", "说明"},
                    {COL_QUESTION, "是", "用户常用的问法，最长 " + MAX_QUESTION + " 字。同一知识库里问题相同（忽略空白、大小写、全角半角）视为重复"},
                    {COL_ANSWER, "是", "直接给结论，保留数字、单位和条件，最长 " + MAX_ANSWER + " 字，可以换行"},
                    {COL_CATEGORY, "否", "为空时为「通用问答」，最长 " + MAX_CATEGORY + " 字"},
                    {COL_IMAGES, "否", "图片地址，多个用换行或分号隔开，最多 " + KnowledgeBaseService.MAX_FAQ_IMAGES + " 个；只接受本平台上传地址（/uploads/…）或 https 外网地址"},
                    {COL_VIDEOS, "否", "视频地址，规则同上，最多 " + KnowledgeBaseService.MAX_FAQ_VIDEOS + " 个"},
                    {COL_ENABLED, "否", "是 / 否，为空时为启用"},
                    {COL_ALIASES, "否", "同一答案的其他问法，单元格里一行一个，每条最多 " + maxAliases() + " 个；"
                            + "为空时不改已有问法。同一个问法不能挂在两条 FAQ 上；数字、型号要和标准问一致"},
                    {"", "", ""},
                    {"限制", "", "只读第一个工作表；第一行是表头，从第二行起每行一条；单次最多 " + MAX_ROWS + " 行，文件不超过 5 MB；也可以用 UTF-8 编码的 CSV"},
                    {"示例", "", "问题：会员积分多久过期？ 答案：会员积分自获得之日起 24 个月有效，到期次日自动清零。 分类：会员体系"},
            };
            for (int i = 0; i < lines.length; i++) {
                Row row = help.createRow(i);
                for (int c = 0; c < lines[i].length; c++) {
                    row.createCell(c).setCellValue(lines[i][c]);
                }
            }
            help.setColumnWidth(0, 12 * 256);
            help.setColumnWidth(1, 8 * 256);
            help.setColumnWidth(2, 110 * 256);
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("生成模板失败：" + e.getMessage(), e);
        }
    }

    // ==================== 预览 ====================

    public Map<String, Object> preview(String kbId, MultipartFile file, CurrentActor actor) {
        KnowledgeBase kb = requireSpringAi(knowledgeBaseService.requireManageable(kbId, actor));
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("请上传文件");
        }
        if (file.getSize() > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("文件不能超过 5 MB，请拆分后分批导入");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new IllegalArgumentException("读取文件失败：" + e.getMessage());
        }
        List<String> warnings = new ArrayList<>();
        Table table = readTable(file.getOriginalFilename(), bytes);
        Map<String, Integer> columns = mapColumns(table.header(), warnings);
        if (!columns.containsKey(COL_QUESTION) || !columns.containsKey(COL_ANSWER)) {
            throw new IllegalArgumentException("表头里没有找到「问题」和「答案」两列，请使用导入模板");
        }
        if (table.rows().size() > MAX_ROWS) {
            throw new IllegalArgumentException("单次最多导入 " + MAX_ROWS + " 行，这个文件有 " + table.rows().size() + " 行，请拆分后分批导入");
        }
        if (table.rows().isEmpty()) {
            throw new IllegalArgumentException("文件里没有数据行");
        }

        Map<String, KnowledgeFaq> existing = existingByQuestion(kb.getId());
        Map<String, Integer> seenInFile = new HashMap<>();
        List<ImportRow> rows = new ArrayList<>();
        Map<Integer, String> duplicateOf = new HashMap<>();
        List<RowResult> results = new ArrayList<>();
        Map<Integer, List<String>> rejectedCells = new HashMap<>();
        Map<Integer, Integer> aliasCounts = new HashMap<>();
        boolean hasAliasColumn = columns.containsKey(COL_ALIASES);
        AliasIndex aliasIndex = hasAliasColumn ? aliasIndex(kb.getId()) : null;
        // 文件内：严格键 → 第几行用了它（标准问或相似问法）
        Map<String, Integer> keysInFile = new HashMap<>();
        if (hasAliasColumn) {
            for (Table.DataRow raw : table.rows()) {
                String q = cell(raw.cells(), columns.get(COL_QUESTION)).strip();
                if (!q.isEmpty()) {
                    keysInFile.putIfAbsent(FaqDirectAnswerService.strictKey(q), raw.rowNo());
                }
            }
        }
        for (Table.DataRow raw : table.rows()) {
            List<String> original = COLUMNS.stream().map(c -> cell(raw.cells(), columns.get(c))).toList();
            String question = cell(raw.cells(), columns.get(COL_QUESTION)).strip();
            String answer = cell(raw.cells(), columns.get(COL_ANSWER)).strip();
            String category = cell(raw.cells(), columns.get(COL_CATEGORY)).strip();
            String error = null;
            List<String> images = List.of();
            List<String> videos = List.of();
            Boolean enabled = Boolean.TRUE;
            if (question.isEmpty()) {
                error = "问题为空";
            } else if (question.length() > MAX_QUESTION) {
                error = "问题超过 " + MAX_QUESTION + " 字";
            } else if (answer.isEmpty()) {
                error = "答案为空";
            } else if (answer.length() > MAX_ANSWER) {
                error = "答案超过 " + MAX_ANSWER + " 字";
            } else if (category.length() > MAX_CATEGORY) {
                error = "分类超过 " + MAX_CATEGORY + " 字";
            }
            if (error == null) {
                try {
                    images = mediaUrls(cell(raw.cells(), columns.get(COL_IMAGES)), KnowledgeBaseService.MAX_FAQ_IMAGES, "图片");
                    videos = mediaUrls(cell(raw.cells(), columns.get(COL_VIDEOS)), KnowledgeBaseService.MAX_FAQ_VIDEOS, "视频");
                    enabled = parseEnabled(cell(raw.cells(), columns.get(COL_ENABLED)));
                } catch (IllegalArgumentException e) {
                    error = e.getMessage();
                }
            }
            List<String> aliases = null;
            if (error == null && hasAliasColumn) {
                try {
                    aliases = parseAliases(cell(raw.cells(), columns.get(COL_ALIASES)), question);
                    if (aliases != null) {
                        error = aliasConflict(aliases, question, raw.rowNo(), keysInFile, aliasIndex,
                                existing.get(questionKey(question)), warnings);
                    }
                } catch (IllegalArgumentException e) {
                    error = e.getMessage();
                }
            }
            String cat = category.isEmpty() ? "通用问答" : category;
            if (error != null) {
                rejectedCells.put(raw.rowNo(), original);
                results.add(new RowResult(raw.rowNo(), ROW_ERROR, error, limit(question, 120), limit(answer, 60),
                        cat, images.size(), videos.size(), null, null, null));
                continue;
            }
            String key = questionKey(question);
            Integer firstRow = seenInFile.putIfAbsent(key, raw.rowNo());
            if (firstRow != null) {
                rejectedCells.put(raw.rowNo(), original);
                results.add(new RowResult(raw.rowNo(), ROW_DUPLICATE_IN_FILE, "和第 " + firstRow + " 行的问题相同，只导入第一行",
                        limit(question, 120), limit(answer, 60), cat, images.size(), videos.size(), null, null, null));
                continue;
            }
            ImportRow row = new ImportRow(raw.rowNo(), question, answer, cat, images, videos, enabled, aliases);
            rows.add(row);
            if (aliases != null) {
                aliasCounts.put(raw.rowNo(), aliases.size());
            }
            KnowledgeFaq dup = existing.get(key);
            if (dup != null) {
                duplicateOf.put(raw.rowNo(), dup.getId());
                results.add(new RowResult(raw.rowNo(), ROW_DUPLICATE, "知识库里已有相同问题", limit(question, 120), limit(answer, 60),
                        cat, images.size(), videos.size(), dup.getId(), limit(dup.getQuestion(), 120), limit(dup.getAnswer(), 50)));
            } else {
                results.add(new RowResult(raw.rowNo(), ROW_NEW, null, limit(question, 120), limit(answer, 60),
                        cat, images.size(), videos.size(), null, null, null));
            }
        }

        purgeExpired();
        String id = UUID.randomUUID().toString().replace("-", "");
        previews.put(id, new Preview(id, kb.getId(), actor.getUserId(), System.currentTimeMillis(),
                file.getOriginalFilename(), rows, duplicateOf, results, warnings, rejectedCells, aliasCounts));

        Map<String, Object> view = new LinkedHashMap<>();
        view.put("previewId", id);
        view.put("fileName", file.getOriginalFilename());
        view.put("total", results.size());
        view.put("newCount", count(results, ROW_NEW));
        view.put("duplicateCount", count(results, ROW_DUPLICATE));
        view.put("duplicateInFileCount", count(results, ROW_DUPLICATE_IN_FILE));
        view.put("errorCount", count(results, ROW_ERROR));
        view.put("warnings", warnings);
        view.put("rows", results);
        view.put("hasAliasColumn", hasAliasColumn);
        view.put("aliasCounts", aliasCounts);
        view.put("aliasTotal", aliasCounts.values().stream().mapToInt(Integer::intValue).sum());
        view.put("expiresInMinutes", PREVIEW_TTL_MILLIS / 60000);
        return view;
    }

    /** 预览里错误和文件内重复的行，下载成 Excel，带「失败原因」列 */
    public byte[] previewErrors(String kbId, String previewId, CurrentActor actor) {
        knowledgeBaseService.requireManageable(kbId, actor);
        Preview p = requirePreview(kbId, previewId, actor);
        List<List<String>> lines = new ArrayList<>();
        for (RowResult r : p.results()) {
            if (ROW_ERROR.equals(r.status()) || ROW_DUPLICATE_IN_FILE.equals(r.status())) {
                // 原样写回六列，只追加失败原因：改完这一处就能直接再导入
                List<String> line = new ArrayList<>(p.rejectedCells().getOrDefault(r.rowNo(),
                        java.util.Collections.nCopies(COLUMNS.size(), "")));
                line.add("第 " + r.rowNo() + " 行：" + r.message());
                lines.add(line);
            }
        }
        List<String> header = new ArrayList<>(COLUMNS);
        header.add(COL_ERROR);
        return workbook(header, lines);
    }

    // ==================== 确认导入 ====================

    @Transactional
    public Map<String, Object> commit(String kbId, String previewId, String mode, CurrentActor actor) {
        return commit(kbId, previewId, mode, null, actor);
    }

    @Transactional
    public Map<String, Object> commit(String kbId, String previewId, String mode, String aliasMode, CurrentActor actor) {
        KnowledgeBase kb = requireSpringAi(knowledgeBaseService.requireManageable(kbId, actor));
        String m = mode == null || mode.isBlank() ? MODE_SKIP : mode.trim().toUpperCase(Locale.ROOT);
        if (!Set.of(MODE_SKIP, MODE_OVERWRITE, MODE_ADD).contains(m)) {
            throw new IllegalArgumentException("重复处理方式只能是 SKIP、OVERWRITE 或 ADD");
        }
        String am = aliasMode == null || aliasMode.isBlank() ? ALIAS_MERGE : aliasMode.trim().toUpperCase(Locale.ROOT);
        if (!Set.of(ALIAS_MERGE, ALIAS_REPLACE).contains(am)) {
            throw new IllegalArgumentException("相似问法处理方式只能是 MERGE 或 REPLACE");
        }
        Preview p = requirePreview(kbId, previewId, actor);
        // 原子认领：同一份预览只能被一个请求确认；事务回滚时放回去，可以用原预览重试
        if (!previews.remove(previewId, p)) {
            throw new IllegalArgumentException("这份预览正在导入或已经导入，请刷新列表查看");
        }
        restorePreviewOnRollback(p);
        // 锁住知识库这一行，同一知识库的导入串行执行，下面的查重才可靠（多实例部署同样有效）
        kb = knowledgeBaseRepository.findForUpdate(kb.getId()).orElse(kb);
        // 预览之后知识库可能又有变化：按当前数据重新查重
        Map<String, KnowledgeFaq> existing = existingByQuestion(kb.getId());
        int added = 0;
        int overwritten = 0;
        int skipped = 0;
        int aliasesSaved = 0;
        boolean staleChunksDisabled = false;
        for (ImportRow row : p.rows()) {
            KnowledgeFaq dup = existing.get(questionKey(row.question()));
            if (dup != null && MODE_SKIP.equals(m)) {
                skipped++;
                continue;
            }
            KnowledgeFaq faq;
            if (dup != null && MODE_OVERWRITE.equals(m)) {
                faq = dup;
                overwritten++;
                // 旧切片里是旧答案：立即停用，等后台用新内容重建；建索引失败时也不会再答出旧内容
                if (faq.getExternalDocId() != null) {
                    chunkRepository.updateEnabledByFaqId(faq.getExternalDocId(), false);
                    staleChunksDisabled = true;
                }
            } else {
                faq = new KnowledgeFaq();
                faq.setKnowledgeBaseId(kb.getId());
                faq.setQuestion(row.question());
                added++;
            }
            faq.setAnswer(row.answer());
            faq.setCategory(row.category());
            faq.setImageUrls(row.imageUrls().isEmpty() ? null : json(row.imageUrls()));
            faq.setVideoUrls(row.videoUrls().isEmpty() ? null : json(row.videoUrls()));
            faq.setContentType(row.imageUrls().isEmpty() && row.videoUrls().isEmpty() ? "TEXT" : "MIXED");
            faq.setEnabled(row.enabled());
            faq.setIndexStatus(KnowledgeFaq.INDEX_PENDING);
            faq.setIndexError(null);
            faqRepository.save(faq);
            if (row.aliases() != null && faqAliasService != null) {
                List<String> wanted = row.aliases();
                if (ALIAS_MERGE.equals(am) && dup != null && faq == dup) {
                    List<String> merged = new ArrayList<>(knowledgeBaseService.activeFaqAliases(faq.getId()));
                    merged.addAll(wanted);
                    wanted = merged;
                }
                try {
                    faqAliasService.replace(faq, wanted, actor == null ? null : actor.getUserId(),
                            com.shimeta.model.KnowledgeFaqAlias.SOURCE_IMPORT);
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("第 " + row.rowNo() + " 行的相似问法：" + e.getMessage());
                }
                aliasesSaved += wanted.size();
            }
            // 本次新增的问题也参与后面行的查重（文件内重复已在预览时去掉，这里防御 ADD 以外的情况）
            existing.putIfAbsent(questionKey(row.question()), faq);
        }
        kb.setFaqCount((int) faqRepository.countByKnowledgeBaseId(kb.getId()));
        knowledgeBaseRepository.save(kb);
        int errors = (int) (count(p.results(), ROW_ERROR) + count(p.results(), ROW_DUPLICATE_IN_FILE));
        auditRecorder.record("faq.import", "KNOWLEDGE_BASE", kb.getId(), "SUCCESS", null, "MEDIUM",
                "file=" + limit(p.fileName(), 80) + " mode=" + m + " added=" + added + " overwritten=" + overwritten
                        + " skipped=" + skipped + " rejected=" + errors + " aliases=" + aliasesSaved + " aliasMode=" + am);
        scheduleAfterCommit(kb.getId(), staleChunksDisabled);
        if (faqDirectPrewarmer != null && (added > 0 || aliasesSaved > 0)) {
            String kbIdForWarm = kb.getId();
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        faqDirectPrewarmer.prewarmIfUsed(kbIdForWarm);
                    }
                });
            }
        }

        Map<String, Object> view = new LinkedHashMap<>();
        view.put("added", added);
        view.put("overwritten", overwritten);
        view.put("skipped", skipped);
        view.put("rejected", errors);
        view.put("pending", added + overwritten);
        view.put("aliasMode", am);
        view.put("aliases", aliasesSaved);
        return view;
    }

    // ==================== 开放接口批量录入（逐条查重） ====================

    public static final String ACTION_CREATED = "created";
    public static final String ACTION_UPDATED = "updated";
    public static final String ACTION_SKIPPED = "skipped";

    /** 开放接口批量录入单条的结果：action 为 created / updated / skipped。 */
    public record ApiUpsertResult(String action, String faqId, String indexStatus) {
    }

    /** 校验并规范化重复处理方式，默认 SKIP。 */
    public static String normalizeDuplicateMode(String mode) {
        String m = mode == null || mode.isBlank() ? MODE_SKIP : mode.trim().toUpperCase(Locale.ROOT);
        if (!Set.of(MODE_SKIP, MODE_OVERWRITE, MODE_ADD).contains(m)) {
            throw new IllegalArgumentException("on_duplicate 只能是 SKIP、OVERWRITE 或 ADD");
        }
        return m;
    }

    /**
     * 录入一条 FAQ，按问题查重（与页面导入相同：忽略首尾和连续空白、大小写、全角半角）。
     * SKIP：已有相同问题时不写入；OVERWRITE：用本条替换已有 FAQ 的答案、分类、图片和视频；ADD：不查重直接新增。
     * 每条单独一个事务，并锁住知识库这一行：并发的批量请求（包括客户端超时后重试）逐条串行，查重才可靠，多实例部署同样有效。
     * 通用知识库和 Dify 知识库都支持。权限由调用方先行校验，这里的 createFaq / updateFaq 还会再校验一次。
     */
    @Transactional
    public ApiUpsertResult upsertForApi(String kbId, CreateFaqRequest req, String mode) {
        knowledgeBaseRepository.findForUpdate(kbId)
                .orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + kbId));
        String key = questionKey(req.getQuestion());
        String existingId = key.isEmpty() || MODE_ADD.equals(mode) ? null : findIdByQuestionKey(kbId, key);
        if (existingId != null && MODE_SKIP.equals(mode)) {
            return new ApiUpsertResult(ACTION_SKIPPED, existingId, null);
        }
        if (existingId != null && MODE_OVERWRITE.equals(mode)) {
            if (req.getAnswer() == null || req.getAnswer().isBlank()) {
                throw new IllegalArgumentException("FAQ 答案不能为空");
            }
            UpdateFaqRequest update = new UpdateFaqRequest();
            update.setAnswer(req.getAnswer());
            update.setCategory(req.getCategory());
            // 覆盖即整条替换：没传图片 / 视频视为清空，与页面导入的「覆盖」一致
            update.setImageUrls(req.getImageUrls() != null ? req.getImageUrls() : List.of());
            update.setVideoUrls(req.getVideoUrls() != null ? req.getVideoUrls() : List.of());
            // 相似问法：没传时保留已有的，传了（包括空列表）就替换
            update.setAliases(req.getAliases());
            update.setDirectStrict(req.getDirectStrict());
            KnowledgeFaq updated = knowledgeBaseService.updateFaq(kbId, existingId, update);
            // 答案变了：清掉语义缓存，避免继续答出旧内容
            scheduleAfterCommit(kbId, true);
            return new ApiUpsertResult(ACTION_UPDATED, updated.getId(), updated.getIndexStatus());
        }
        KnowledgeFaq created = knowledgeBaseService.createFaq(kbId, req);
        return new ApiUpsertResult(ACTION_CREATED, created.getId(), created.getIndexStatus());
    }

    private String findIdByQuestionKey(String kbId, String key) {
        for (Object[] row : faqRepository.findIdAndQuestionByKnowledgeBaseId(kbId)) {
            if (key.equals(questionKey((String) row[1]))) {
                return (String) row[0];
            }
        }
        return null;
    }

    // ==================== 索引状态与重试 ====================

    public Map<String, Object> indexStatus(String kbId, CurrentActor actor) {
        KnowledgeBase kb = knowledgeBaseRepository.findById(kbId)
                .orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + kbId));
        knowledgeBaseService.requireViewable(kb, actor);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("total", faqRepository.countByKnowledgeBaseId(kbId));
        view.put("pending", faqRepository.countByKnowledgeBaseIdAndIndexStatus(kbId, KnowledgeFaq.INDEX_PENDING));
        view.put("failed", faqRepository.countByKnowledgeBaseIdAndIndexStatus(kbId, KnowledgeFaq.INDEX_FAILED));
        view.put("indexed", faqRepository.countByKnowledgeBaseIdAndIndexStatus(kbId, KnowledgeFaq.INDEX_INDEXED));
        return view;
    }

    /** 重试：ids 为空时重试全部失败的；否则重试指定的（不论当前状态） */
    @Transactional
    public int reindex(String kbId, Collection<String> ids, CurrentActor actor) {
        KnowledgeBase kb = requireSpringAi(knowledgeBaseService.requireManageable(kbId, actor));
        List<KnowledgeFaq> targets;
        if (ids == null || ids.isEmpty()) {
            targets = faqRepository.findByKnowledgeBaseId(kb.getId()).stream()
                    .filter(f -> KnowledgeFaq.INDEX_FAILED.equals(f.getIndexStatus())).toList();
        } else {
            targets = findOwned(kb.getId(), ids);
        }
        for (KnowledgeFaq faq : targets) {
            faq.setIndexStatus(KnowledgeFaq.INDEX_PENDING);
            faq.setIndexError(null);
            faqRepository.save(faq);
        }
        if (!targets.isEmpty()) {
            scheduleAfterCommit(kb.getId());
        }
        return targets.size();
    }

    // ==================== 导出 ====================

    public byte[] export(String kbId, String keyword, String category, String indexStatus, CurrentActor actor) {
        return export(kbId, keyword, category, indexStatus, FaqSearch.Scope.ALL, actor);
    }

    /** 导出与列表搜索一致：有关键词时按 {@link FaqSearch} 的规则（范围、多词、全角半角）筛选，导出顺序仍按创建时间 */
    public byte[] export(String kbId, String keyword, String category, String indexStatus, FaqSearch.Scope scope,
                         CurrentActor actor) {
        KnowledgeBase kb = requireSpringAi(knowledgeBaseService.requireManageable(kbId, actor));
        String status = indexStatus == null || indexStatus.isBlank() ? null : indexStatus.trim().toUpperCase(Locale.ROOT);
        List<KnowledgeFaq> faqs;
        if (FaqSearch.terms(keyword).isEmpty()) {
            faqs = faqRepository.searchForExport(kb.getId(), null, category == null ? null : category.trim(), status,
                    PageRequest.of(0, MAX_EXPORT, Sort.by(Sort.Direction.ASC, "createdAt"))).getContent();
        } else {
            String cat = category == null || category.isBlank() || "全部".equals(category.trim()) ? null : category.trim();
            List<KnowledgeFaq> scoped = faqRepository.findByKnowledgeBaseId(kb.getId()).stream()
                    .filter(f -> cat == null || cat.equals(f.getCategory()))
                    .filter(f -> status == null || status.equals(f.getIndexStatus()))
                    .toList();
            faqs = FaqSearch.filter(scoped, keyword, scope == null ? FaqSearch.Scope.ALL : scope).stream()
                    .sorted(java.util.Comparator.comparing(KnowledgeFaq::getCreatedAt,
                            java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())))
                    .limit(MAX_EXPORT)
                    .toList();
        }
        boolean withError = KnowledgeFaq.INDEX_FAILED.equals(status);
        List<String> header = new ArrayList<>(COLUMNS);
        if (withError) {
            header.add(COL_ERROR);
        }
        List<List<String>> lines = new ArrayList<>();
        Map<String, List<String>> aliasMap = faqAliasService == null ? Map.of() : faqAliasService.activeAliasesOf(kb.getId());
        for (KnowledgeFaq f : faqs) {
            List<String> line = new ArrayList<>(List.of(
                    nz(f.getQuestion()), nz(f.getAnswer()), nz(f.getCategory()),
                    String.join("\n", parseJsonList(f.getImageUrls())), String.join("\n", parseJsonList(f.getVideoUrls())),
                    Boolean.FALSE.equals(f.getEnabled()) ? "否" : "是",
                    String.join("\n", aliasMap.getOrDefault(f.getId(), List.of()))));
            if (withError) {
                line.add(nz(f.getIndexError()));
            }
            lines.add(line);
        }
        auditRecorder.record("faq.export", "KNOWLEDGE_BASE", kb.getId(), "SUCCESS", null, "LOW",
                "count=" + faqs.size() + (status != null ? " status=" + status : ""));
        return workbook(header, lines);
    }

    // ==================== 批量操作 ====================

    @Transactional
    public Map<String, Object> batch(String kbId, String action, Collection<String> ids, String category, CurrentActor actor) {
        KnowledgeBase kb = requireSpringAi(knowledgeBaseService.requireManageable(kbId, actor));
        if (ids == null || ids.isEmpty()) {
            throw new IllegalArgumentException("请先选择要操作的 FAQ");
        }
        if (ids.size() > MAX_BATCH) {
            throw new IllegalArgumentException("一次最多操作 " + MAX_BATCH + " 条");
        }
        String a = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        List<KnowledgeFaq> faqs = findOwned(kb.getId(), ids);
        int affected = 0;
        switch (a) {
            case "enable", "disable" -> {
                boolean enabled = "enable".equals(a);
                for (KnowledgeFaq faq : faqs) {
                    faq.setEnabled(enabled);
                    faqRepository.save(faq);
                    if (faq.getExternalDocId() != null) {
                        chunkRepository.updateEnabledByFaqId(faq.getExternalDocId(), enabled);
                    }
                    affected++;
                }
                SemanticCacheService cache = semanticCache.getIfAvailable();
                if (cache != null && affected > 0) {
                    cache.clearCache(kb.getId());
                }
            }
            case "delete" -> {
                for (KnowledgeFaq faq : faqs) {
                    knowledgeBaseService.deleteFaq(kb.getId(), faq.getId(), actor);
                    affected++;
                }
            }
            case "set-category" -> {
                String cat = category == null ? "" : category.strip();
                if (cat.isEmpty() || cat.length() > MAX_CATEGORY) {
                    throw new IllegalArgumentException("分类不能为空，最长 " + MAX_CATEGORY + " 字");
                }
                for (KnowledgeFaq faq : faqs) {
                    faq.setCategory(cat);
                    // 分类写在索引的元数据里，改了要重建这条的索引
                    faq.setIndexStatus(KnowledgeFaq.INDEX_PENDING);
                    faq.setIndexError(null);
                    faqRepository.save(faq);
                    affected++;
                }
                scheduleAfterCommit(kb.getId());
            }
            default -> throw new IllegalArgumentException("不支持的批量操作：" + action);
        }
        auditRecorder.record("faq.batch." + a, "KNOWLEDGE_BASE", kb.getId(), "SUCCESS", null,
                "delete".equals(a) ? "HIGH" : "LOW", "count=" + affected + ("set-category".equals(a) ? " category=" + limit(category, 64) : ""));
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("action", a);
        view.put("affected", affected);
        view.put("notFound", ids.size() - faqs.size());
        return view;
    }

    // ==================== 文件解析 ====================

    record Table(List<String> header, List<DataRow> rows) {
        record DataRow(int rowNo, List<String> cells) {
        }
    }

    /** 按文件内容判断类型：.xlsx（zip 包，不能带宏）或 CSV 文本；.xls、.xlsm 和其他二进制文件拒绝 */
    static Table readTable(String fileName, byte[] bytes) {
        String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        boolean zip = bytes.length >= 4 && bytes[0] == 'P' && bytes[1] == 'K' && bytes[2] == 3 && bytes[3] == 4;
        boolean ole = bytes.length >= 4 && (bytes[0] & 0xFF) == 0xD0 && (bytes[1] & 0xFF) == 0xCF
                && (bytes[2] & 0xFF) == 0x11 && (bytes[3] & 0xFF) == 0xE0;
        if (name.endsWith(".xls") || ole) {
            throw new IllegalArgumentException("不支持 .xls（Excel 97-2003），请另存为 .xlsx 或 CSV");
        }
        if (name.endsWith(".xlsm")) {
            throw new IllegalArgumentException("不支持带宏的 .xlsm 文件，请另存为 .xlsx");
        }
        if (name.endsWith(".xlsx")) {
            if (!zip) {
                throw new IllegalArgumentException("文件内容不是有效的 .xlsx");
            }
            return readXlsx(bytes);
        }
        if (name.endsWith(".csv")) {
            if (zip || ole || looksBinary(bytes)) {
                throw new IllegalArgumentException("文件内容不是 CSV 文本，请确认文件格式");
            }
            return readCsv(bytes);
        }
        throw new IllegalArgumentException("只支持 .xlsx 和 .csv 文件");
    }

    private static Table readXlsx(byte[] bytes) {
        // POI 默认的压缩比检查（ZipSecureFile）会拒绝压缩炸弹
        try (OPCPackage pkg = OPCPackage.open(new ByteArrayInputStream(bytes))) {
            for (PackagePart part : pkg.getParts()) {
                String type = part.getContentType() == null ? "" : part.getContentType().toLowerCase(Locale.ROOT);
                if (type.contains("macroenabled") || part.getPartName().getName().toLowerCase(Locale.ROOT).contains("vbaproject")) {
                    throw new IllegalArgumentException("文件里带有宏，请另存为不含宏的 .xlsx");
                }
            }
            try (XSSFWorkbook wb = new XSSFWorkbook(pkg)) {
                if (wb.getNumberOfSheets() == 0) {
                    throw new IllegalArgumentException("文件里没有工作表");
                }
                Sheet sheet = wb.getSheetAt(0);
                if (sheet.getLastRowNum() > MAX_ROWS + 50) {
                    throw new IllegalArgumentException("单次最多导入 " + MAX_ROWS + " 行，请拆分后分批导入");
                }
                DataFormatter fmt = new DataFormatter();
                fmt.setUseCachedValuesForFormulaCells(true);
                List<String> header = null;
                List<Table.DataRow> rows = new ArrayList<>();
                for (Row row : sheet) {
                    List<String> cells = new ArrayList<>();
                    int last = Math.min(Math.max(row.getLastCellNum(), 0), 30);
                    for (int c = 0; c < last; c++) {
                        Cell cell = row.getCell(c);
                        cells.add(cell == null ? "" : unguard(fmt.formatCellValue(cell)));
                    }
                    if (cells.stream().allMatch(String::isBlank)) {
                        continue;
                    }
                    if (header == null) {
                        header = cells;
                    } else {
                        rows.add(new Table.DataRow(row.getRowNum() + 1, cells));
                    }
                }
                if (header == null) {
                    throw new IllegalArgumentException("文件是空的");
                }
                return new Table(header, rows);
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("无法读取 .xlsx：" + (e.getMessage() == null ? e.getClass().getSimpleName() : limit(e.getMessage(), 120)));
        }
    }

    private static Table readCsv(byte[] bytes) {
        String text = DocumentParsingService.decodeBestEffort(bytes);
        List<List<String>> all = DocumentParsingService.splitDelimited(text, ',');
        if (all.isEmpty()) {
            throw new IllegalArgumentException("文件是空的");
        }
        List<Table.DataRow> rows = new ArrayList<>();
        for (int i = 1; i < all.size(); i++) {
            List<String> cells = all.get(i).stream().map(FaqImportService::unguard).toList();
            rows.add(new Table.DataRow(i + 1, cells));
        }
        return new Table(all.get(0), rows);
    }

    private static boolean looksBinary(byte[] bytes) {
        int n = Math.min(bytes.length, 4096);
        for (int i = 0; i < n; i++) {
            if (bytes[i] == 0) {
                // UTF-16 带 BOM 的文本里会有 0 字节
                return !(bytes.length >= 2 && ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE
                        || (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF));
            }
        }
        return false;
    }

    /** 表头 → 列号；按名称识别，忽略「*」、空格和大小写；不认识的列记下来提示 */
    static Map<String, Integer> mapColumns(List<String> header, List<String> warnings) {
        Map<String, Integer> columns = new LinkedHashMap<>();
        List<String> unknown = new ArrayList<>();
        for (int i = 0; i < header.size(); i++) {
            String raw = header.get(i) == null ? "" : header.get(i);
            String key = raw.replace("*", "").replace("＊", "").replaceAll("[\\s\\u3000]", "")
                    .replaceAll("[（(].*[）)]$", "").toLowerCase(Locale.ROOT);
            if (key.isEmpty()) {
                continue;
            }
            String col = HEADER_ALIASES.get(key);
            if (col == null) {
                unknown.add(raw.strip());
            } else if (!COL_ERROR.equals(col)) {
                columns.putIfAbsent(col, i);
            }
        }
        if (!unknown.isEmpty()) {
            warnings.add("忽略了不认识的列：" + String.join("、", unknown));
        }
        return columns;
    }

    // ==================== 校验与查重 ====================

    /** 查重用的问题：全角半角统一、合并空白、忽略大小写 */
    public static String questionKey(String question) {
        if (question == null) {
            return "";
        }
        String n = Normalizer.normalize(question, Normalizer.Form.NFKC);
        return n.replaceAll("\\s+", " ").strip().toLowerCase(Locale.ROOT);
    }

    /** 图片 / 视频地址：本平台上传地址，或 https 外网地址（不能是本机、内网 IP）；导入时不访问这些地址 */
    static List<String> mediaUrls(String raw, int max, String label) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        Set<String> urls = new LinkedHashSet<>();
        for (String part : MEDIA_SPLIT.split(raw)) {
            String url = part.strip();
            if (url.isEmpty()) {
                continue;
            }
            if (url.length() > 2048) {
                throw new IllegalArgumentException(label + "地址太长");
            }
            if (url.startsWith("/uploads/")) {
                if (url.contains("..") || url.contains("\\")) {
                    throw new IllegalArgumentException(label + "地址不合规：" + limit(url, 80));
                }
            } else {
                checkExternalUrl(url, label);
            }
            urls.add(url);
        }
        if (urls.size() > max) {
            throw new IllegalArgumentException(label + "最多 " + max + " 个，这一行有 " + urls.size() + " 个");
        }
        return List.copyOf(urls);
    }

    private static void checkExternalUrl(String url, String label) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(label + "地址格式不对：" + limit(url, 80));
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException(label + "外网地址只支持 https：" + limit(url, 80));
        }
        String host = uri.getHost();
        if (host == null || host.isBlank() || uri.getUserInfo() != null) {
            throw new IllegalArgumentException(label + "地址格式不对：" + limit(url, 80));
        }
        String h = host.toLowerCase(Locale.ROOT);
        if (h.equals("localhost") || h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".internal")
                || h.startsWith("[") || isPrivateIpv4(h)) {
            throw new IllegalArgumentException(label + "地址不能指向本机或内网：" + limit(url, 80));
        }
    }

    private static boolean isPrivateIpv4(String host) {
        var m = IPV4.matcher(host);
        if (!m.matches()) {
            return false;
        }
        int a = Integer.parseInt(m.group(1));
        int b = Integer.parseInt(m.group(2));
        return a == 0 || a == 10 || a == 127 || a >= 224 || (a == 169 && b == 254) || (a == 172 && b >= 16 && b <= 31)
                || (a == 192 && b == 168) || (a == 100 && b >= 64 && b <= 127);
    }

    static Boolean parseEnabled(String raw) {
        String v = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        if (v.isEmpty() || Set.of("是", "启用", "true", "1", "yes", "y").contains(v)) {
            return Boolean.TRUE;
        }
        if (Set.of("否", "停用", "false", "0", "no", "n").contains(v)) {
            return Boolean.FALSE;
        }
        throw new IllegalArgumentException("「启用」只能填 是 / 否：" + limit(raw, 20));
    }

    // ==================== 相似问法 ====================

    int maxAliases() {
        return faqAliasService == null ? 5 : faqAliasService.maxAliases();
    }

    /**
     * 单元格里的相似问法：一行一个，去空白和重复，与本行标准问相同的去掉。
     * 单元格为空返回 null（不改已有问法）。
     */
    List<String> parseAliases(String raw, String question) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String own = FaqDirectAnswerService.strictKey(question);
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : raw.split("\\r?\\n")) {
            String q = FaqAliasService.clean(unguard(line));
            if (q.isEmpty()) {
                continue;
            }
            if (q.length() > FaqAliasService.MAX_ALIAS_LENGTH) {
                throw new IllegalArgumentException("相似问法超过 " + FaqAliasService.MAX_ALIAS_LENGTH + " 字");
            }
            String key = FaqDirectAnswerService.strictKey(q);
            if (!key.isEmpty() && !key.equals(own)) {
                out.putIfAbsent(key, q);
            }
        }
        if (out.size() > maxAliases()) {
            throw new IllegalArgumentException("相似问法有 " + out.size() + " 个，每条最多 " + maxAliases() + " 个");
        }
        return out.isEmpty() ? null : List.copyOf(out.values());
    }

    /** 知识库里已有的问法：严格键 → 所属 FAQ 的标准问 / ID，以及每条 FAQ 已有的别名数 */
    private record AliasIndex(Map<String, String[]> owners, Map<String, Integer> aliasCount) {
    }

    private AliasIndex aliasIndex(String kbId) {
        Map<String, String[]> owners = new HashMap<>();
        Map<String, String> standard = new HashMap<>();
        for (KnowledgeFaq f : faqRepository.findByKnowledgeBaseId(kbId)) {
            standard.put(f.getId(), f.getQuestion());
            owners.putIfAbsent(FaqDirectAnswerService.strictKey(f.getQuestion()), new String[]{f.getId(), f.getQuestion()});
        }
        Map<String, Integer> counts = new HashMap<>();
        if (faqAliasService != null) {
            for (Map.Entry<String, List<String>> e : faqAliasService.activeAliasesOf(kbId).entrySet()) {
                counts.put(e.getKey(), e.getValue().size());
                for (String a : e.getValue()) {
                    owners.putIfAbsent(FaqDirectAnswerService.strictKey(a),
                            new String[]{e.getKey(), standard.getOrDefault(e.getKey(), e.getKey())});
                }
            }
        }
        return new AliasIndex(owners, counts);
    }

    /** 本行相似问法的冲突：文件里别的行、知识库里别的 FAQ；合并后超过上限。没有问题返回 null */
    private String aliasConflict(List<String> aliases, String question, int rowNo, Map<String, Integer> keysInFile,
                                 AliasIndex index, KnowledgeFaq dup, List<String> warnings) {
        for (String a : aliases) {
            String key = FaqDirectAnswerService.strictKey(a);
            Integer other = keysInFile.putIfAbsent(key, rowNo);
            if (other != null && other != rowNo) {
                return "相似问法「" + limit(a, 40) + "」和第 " + other + " 行重复，同一个问法不能对应两条 FAQ";
            }
            String[] owner = index.owners().get(key);
            if (owner != null && (dup == null || !owner[0].equals(dup.getId()))) {
                return "相似问法「" + limit(a, 40) + "」已属于知识库里的「" + limit(owner[1], 40) + "」";
            }
        }
        if (dup != null) {
            int existingCount = index.aliasCount().getOrDefault(dup.getId(), 0);
            if (existingCount > 0 && existingCount + aliases.size() > maxAliases()) {
                // 合并时可能超；去重后的真实数量在确认时再算一次
                Set<String> keys = new java.util.HashSet<>();
                for (String a : aliases) {
                    keys.add(FaqDirectAnswerService.strictKey(a));
                }
                if (faqAliasService != null) {
                    for (String a : faqAliasService.activeAliasesOf(dup.getKnowledgeBaseId()).getOrDefault(dup.getId(), List.of())) {
                        keys.add(FaqDirectAnswerService.strictKey(a));
                    }
                }
                if (keys.size() > maxAliases()) {
                    warnings.add("第 " + rowNo + " 行：已有 " + existingCount + " 个相似问法，合并后有 " + keys.size()
                            + " 个，超过每条 " + maxAliases() + " 个；覆盖导入时请选择「替换相似问法」，否则确认导入会失败");
                }
            }
        }
        return null;
    }

    // ==================== 工具 ====================

    private Map<String, KnowledgeFaq> existingByQuestion(String kbId) {
        Map<String, KnowledgeFaq> map = new HashMap<>();
        for (KnowledgeFaq f : faqRepository.findByKnowledgeBaseId(kbId)) {
            map.putIfAbsent(questionKey(f.getQuestion()), f);
        }
        return map;
    }

    private List<KnowledgeFaq> findOwned(String kbId, Collection<String> ids) {
        return faqRepository.findByKnowledgeBaseIdAndIdIn(kbId, new LinkedHashSet<>(ids));
    }

    private Preview requirePreview(String kbId, String previewId, CurrentActor actor) {
        Preview p = previewId == null ? null : previews.get(previewId);
        if (p == null || p.expired(System.currentTimeMillis())) {
            if (p != null) {
                previews.remove(previewId);
            }
            throw new IllegalArgumentException("预览已过期或不存在，请重新上传文件");
        }
        if (!p.kbId().equals(kbId) || actor == null || !p.userId().equals(actor.getUserId())) {
            throw new IllegalStateException("只能确认自己上传的预览");
        }
        return p;
    }

    private void purgeExpired() {
        long now = System.currentTimeMillis();
        previews.values().removeIf(p -> p.expired(now));
        if (previews.size() >= MAX_PREVIEW_CACHE) {
            previews.values().stream().min((x, y) -> Long.compare(x.createdAt(), y.createdAt()))
                    .ifPresent(oldest -> previews.remove(oldest.id()));
        }
    }

    private void restorePreviewOnRollback(Preview p) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status != STATUS_COMMITTED) {
                        previews.putIfAbsent(p.id(), p);
                    }
                }
            });
        }
    }

    private void scheduleAfterCommit(String kbId) {
        scheduleAfterCommit(kbId, false);
    }

    /**
     * 事务提交后安排后台建索引，需要时再清空语义缓存。两件事都只是把任务交给后台线程，不会抛异常；
     * 清缓存在后台线程里单独开事务执行，不放在提交回调里直接做（见 {@link FaqIndexWorker#clearCacheLater}）
     */
    private void scheduleAfterCommit(String kbId, boolean clearCache) {
        Runnable after = () -> {
            indexWorker.schedule(kbId);
            if (clearCache) {
                indexWorker.clearCacheLater(kbId);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    after.run();
                }
            });
        } else {
            after.run();
        }
    }

    private static void writeHeader(XSSFWorkbook wb, Sheet sheet, List<String> header) {
        CellStyle bold = wb.createCellStyle();
        Font font = wb.createFont();
        font.setBold(true);
        bold.setFont(font);
        Row row = sheet.createRow(0);
        for (int i = 0; i < header.size(); i++) {
            Cell cell = row.createCell(i);
            cell.setCellValue(header.get(i));
            cell.setCellStyle(bold);
        }
    }

    private static byte[] workbook(List<String> header, List<List<String>> lines) {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("FAQ");
            writeHeader(wb, sheet, header);
            CellStyle wrap = wb.createCellStyle();
            wrap.setWrapText(true);
            for (int r = 0; r < lines.size(); r++) {
                Row row = sheet.createRow(r + 1);
                List<String> line = lines.get(r);
                for (int c = 0; c < line.size(); c++) {
                    Cell cell = row.createCell(c);
                    cell.setCellValue(fitCell(guard(line.get(c))));
                    if (c == 1) {
                        cell.setCellStyle(wrap);
                    }
                }
            }
            sheet.setColumnWidth(0, 40 * 256);
            sheet.setColumnWidth(1, 70 * 256);
            sheet.setColumnWidth(2, 16 * 256);
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("生成 Excel 失败：" + e.getMessage(), e);
        }
    }

    /** 导出时防公式注入：以 = + - @ 制表符开头的内容前面加单引号；导入时去掉这个单引号 */
    static String guard(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        char c = value.charAt(0);
        return c == '=' || c == '+' || c == '-' || c == '@' || c == '\t' ? "'" + value : value;
    }

    /** Excel 单元格最多 32767 个字符 */
    static final int EXCEL_CELL_MAX = 32767;

    /**
     * 超出 Excel 单元格上限的内容截断并写明原长度，否则整个文件都生成不了。
     * 只会出现在超长被拒的行（导入上限远小于这个值）或单条录入的超长答案上，这些内容本来就需要缩短
     */
    static String fitCell(String value) {
        if (value == null || value.length() <= EXCEL_CELL_MAX) {
            return value;
        }
        String note = "…[超出 Excel 单元格上限已截断，原文共 " + value.length() + " 字]";
        return value.substring(0, EXCEL_CELL_MAX - note.length()) + note;
    }

    static String unguard(String value) {
        if (value != null && value.length() > 1 && value.charAt(0) == '\'') {
            char c = value.charAt(1);
            if (c == '=' || c == '+' || c == '-' || c == '@' || c == '\t') {
                return value.substring(1);
            }
        }
        return value == null ? "" : value;
    }

    private static String cell(List<String> cells, Integer index) {
        return index == null || index >= cells.size() || cells.get(index) == null ? "" : cells.get(index);
    }

    private static long count(List<RowResult> results, String status) {
        return results.stream().filter(r -> status.equals(r.status())).count();
    }

    private String json(List<String> list) {
        try {
            return objectMapper.writeValueAsString(list);
        } catch (Exception e) {
            return null;
        }
    }

    private List<String> parseJsonList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String limit(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    private static KnowledgeBase requireSpringAi(KnowledgeBase kb) {
        if (!"SPRING_AI".equalsIgnoreCase(kb.getProvider())) {
            throw new IllegalArgumentException("Dify 知识库不支持批量导入、导出和批量操作");
        }
        return kb;
    }

    /** 测试用：当前缓存的预览数 */
    int previewCount() {
        return previews.size();
    }
}

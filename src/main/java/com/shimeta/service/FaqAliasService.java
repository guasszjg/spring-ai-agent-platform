package com.shimeta.service;

import com.shimeta.model.KnowledgeFaq;
import com.shimeta.model.KnowledgeFaqAlias;
import com.shimeta.repository.KnowledgeFaqAliasRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * FAQ 相似问法（多问一答，v2.1.0 A）：校验、冲突检查和保存。权限由调用方（{@link KnowledgeBaseService}）检查。
 * <ul>
 *   <li>先按导入查重规则规范化（全半角、大小写、空白），再算严格键（保留小数点、正负号、百分号和型号连接符）。</li>
 *   <li>同一知识库里标准问和已生效别名共用冲突检查：严格键和别的 FAQ 相同就拒绝保存，并说明是哪一条。</li>
 *   <li>只是旧的兼容键相同（比如「B1-L105」和「B1L105」）时不拦，但返回提示。</li>
 *   <li>每条最多 {@code app.faq-direct.max-aliases} 个（默认 5），超了明确报错，不悄悄截断。</li>
 * </ul>
 */
@Service
public class FaqAliasService {

    public static final int MAX_ALIAS_LENGTH = 200;

    private final KnowledgeFaqAliasRepository aliasRepository;
    private final KnowledgeFaqRepository faqRepository;

    @Value("${app.faq-direct.max-aliases:5}")
    private int maxAliases = 5;

    public FaqAliasService(KnowledgeFaqAliasRepository aliasRepository, KnowledgeFaqRepository faqRepository) {
        this.aliasRepository = aliasRepository;
        this.faqRepository = faqRepository;
    }

    void setMaxAliases(int maxAliases) {
        this.maxAliases = maxAliases;
    }

    public int maxAliases() {
        return maxAliases;
    }

    /** 保存结果：生效的问法和不拦截的风险提示 */
    public record Result(List<String> aliases, List<String> warnings) {
    }

    /** 问法冲突：严格键和同库另一条 FAQ 的标准问或别名相同 */
    public static class AliasConflictException extends IllegalArgumentException {
        private final String otherFaqId;

        public AliasConflictException(String message, String otherFaqId) {
            super(message);
            this.otherFaqId = otherFaqId;
        }

        public String getOtherFaqId() {
            return otherFaqId;
        }
    }

    /** 知识库里每条 FAQ 已生效的相似问法：FAQ ID → 问法（按创建顺序） */
    public Map<String, List<String>> activeAliasesOf(String kbId) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        aliasRepository.findByKnowledgeBaseId(kbId).stream()
                .filter(KnowledgeFaqAlias::active)
                .sorted(java.util.Comparator.comparing(KnowledgeFaqAlias::getCreatedAt,
                        java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())))
                .forEach(a -> out.computeIfAbsent(a.getFaqId(), k -> new ArrayList<>()).add(a.getQuestion()));
        return out;
    }

    /** 规范化后的展示文本：去首尾空白、连续空白合成一个；不改写数字和符号 */
    static String clean(String raw) {
        return raw == null ? "" : raw.strip().replaceAll("\\s+", " ");
    }

    /**
     * 用新列表替换这条 FAQ 的全部相似问法（手工保存视作已确认）。空列表 = 清空。
     * 与标准问相同、彼此重复的问法自动去掉；与同库别的 FAQ 冲突时抛 {@link AliasConflictException}。
     */
    public Result replace(KnowledgeFaq faq, List<String> questions, String actorId, String source) {
        Result checked = validate(faq, questions);
        List<String> wanted = checked.aliases();

        List<KnowledgeFaqAlias> existing = aliasRepository.findByFaqIdOrderByCreatedAtAscIdAsc(faq.getId());
        Map<String, KnowledgeFaqAlias> byKey = new HashMap<>();
        for (KnowledgeFaqAlias a : existing) {
            byKey.put(a.getStrictKey(), a);
        }
        List<KnowledgeFaqAlias> keep = new ArrayList<>();
        List<KnowledgeFaqAlias> add = new ArrayList<>();
        for (String q : wanted) {
            String key = FaqDirectAnswerService.strictKey(q);
            KnowledgeFaqAlias a = byKey.remove(key);
            if (a != null) {
                if (!q.equals(a.getQuestion())) {
                    a.setQuestion(q);
                }
                a.setStatus(KnowledgeFaqAlias.STATUS_ACTIVE);
                keep.add(a);
            } else {
                KnowledgeFaqAlias n = new KnowledgeFaqAlias();
                n.setFaqId(faq.getId());
                n.setKnowledgeBaseId(faq.getKnowledgeBaseId());
                n.setQuestion(q);
                n.setStrictKey(key);
                n.setSource(source == null ? KnowledgeFaqAlias.SOURCE_MANUAL : source);
                n.setCreatedBy(actorId);
                add.add(n);
            }
        }
        if (!byKey.isEmpty()) {
            aliasRepository.deleteAll(byKey.values());
            aliasRepository.flush();
        }
        aliasRepository.saveAll(keep);
        aliasRepository.saveAll(add);
        return checked;
    }

    /**
     * 只校验不保存：规范化、去重、数量和长度检查、与同库别的 FAQ 的冲突检查。冲突时抛
     * {@link AliasConflictException}；只差符号的情况放进 warnings。faq 需要有知识库 ID 和标准问，ID 可以为空（新建）。
     */
    public Result validate(KnowledgeFaq faq, List<String> questions) {
        List<String> wanted = normalizeList(faq, questions);
        if (wanted.isEmpty()) {
            return new Result(List.of(), List.of());
        }
        Map<String, Owner> owners = owners(faq.getKnowledgeBaseId(), faq.getId());
        List<String> warnings = new ArrayList<>();
        for (String q : wanted) {
            Owner o = owners.get(FaqDirectAnswerService.strictKey(q));
            if (o != null) {
                throw new AliasConflictException("问法「" + q + "」已是另一条 FAQ「" + o.standardQuestion() + "」的"
                        + (o.alias() ? "相似问法" : "标准问") + "，同一个问法不能对应两条 FAQ", o.faqId());
            }
            String loose = FaqDirectAnswerService.directKey(q);
            for (Map.Entry<String, Owner> e : owners.entrySet()) {
                if (FaqDirectAnswerService.directKey(e.getValue().text()).equals(loose)) {
                    warnings.add("问法「" + q + "」与「" + e.getValue().text() + "」只差符号（如型号连接符），"
                            + "严格匹配能区分，但请确认它们确实是不同问题");
                    break;
                }
            }
        }
        return new Result(wanted, warnings);
    }

    /**
     * 改标准问之前检查：新标准问不能和同库别的 FAQ 的标准问或别名严格键相同（标准问之间沿用原有查重规则，
     * 这里只拦别名）。和自己的某个别名相同时，那个别名会被去掉（变成标准问了）。
     */
    public void checkStandardQuestion(KnowledgeFaq faq, String newQuestion) {
        String key = FaqDirectAnswerService.strictKey(newQuestion);
        for (KnowledgeFaqAlias a : aliasRepository.findByKnowledgeBaseId(faq.getKnowledgeBaseId())) {
            if (!a.active() || !key.equals(a.getStrictKey())) {
                continue;
            }
            if (a.getFaqId().equals(faq.getId())) {
                aliasRepository.delete(a);
            } else {
                String other = faqRepository.findById(a.getFaqId()).map(KnowledgeFaq::getQuestion).orElse(a.getFaqId());
                throw new AliasConflictException("标准问「" + newQuestion + "」已是另一条 FAQ「" + other
                        + "」的相似问法，请先在那条 FAQ 里去掉它", a.getFaqId());
            }
        }
    }

    private List<String> normalizeList(KnowledgeFaq faq, List<String> questions) {
        String own = FaqDirectAnswerService.strictKey(faq.getQuestion());
        Map<String, String> out = new LinkedHashMap<>();
        if (questions != null) {
            for (String raw : questions) {
                String q = clean(raw);
                if (q.isEmpty()) {
                    continue;
                }
                if (q.length() > MAX_ALIAS_LENGTH) {
                    throw new IllegalArgumentException("相似问法不能超过 " + MAX_ALIAS_LENGTH + " 字：「"
                            + q.substring(0, 20) + "…」");
                }
                String key = FaqDirectAnswerService.strictKey(q);
                if (key.isEmpty() || key.equals(own)) {
                    continue;
                }
                out.putIfAbsent(key, q);
            }
        }
        if (out.size() > maxAliases) {
            throw new IllegalArgumentException("每条 FAQ 最多 " + maxAliases + " 个相似问法，这次有 " + out.size()
                    + " 个，请删掉一些再保存");
        }
        return List.copyOf(out.values());
    }

    private record Owner(String faqId, String standardQuestion, String text, boolean alias) {
    }

    /** 同库其他 FAQ 的标准问和已生效别名：严格键 → 所属 FAQ */
    private Map<String, Owner> owners(String kbId, String selfId) {
        Map<String, Owner> out = new HashMap<>();
        Map<String, String> standard = new HashMap<>();
        for (Object[] row : faqRepository.findIdAndQuestionByKnowledgeBaseId(kbId)) {
            String id = (String) row[0];
            String q = (String) row[1];
            standard.put(id, q);
            if (q != null && !Objects.equals(id, selfId)) {
                out.putIfAbsent(FaqDirectAnswerService.strictKey(q), new Owner(id, q, q, false));
            }
        }
        for (KnowledgeFaqAlias a : aliasRepository.findByKnowledgeBaseId(kbId)) {
            if (a.active() && !Objects.equals(a.getFaqId(), selfId)) {
                out.putIfAbsent(a.getStrictKey(), new Owner(a.getFaqId(),
                        standard.getOrDefault(a.getFaqId(), a.getFaqId()), a.getQuestion(), true));
            }
        }
        return out;
    }
}

package com.shimeta.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.model.UserRole;
import com.shimeta.repository.*;
import com.shimeta.security.CurrentActor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 上传附件直接关联 FAQ：名额检查在存盘之前，满了的文件不落盘。 */
class FaqMediaAttachTest {

    private final KnowledgeBaseRepository kbRepository = mock(KnowledgeBaseRepository.class);
    private final KnowledgeFaqRepository faqRepository = mock(KnowledgeFaqRepository.class);
    private final ResourceAuthorizationService auth = mock(ResourceAuthorizationService.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final CurrentActor dev = new CurrentActor("u1", "dev", UserRole.DEVELOPER);
    private final List<String> createdUrls = new ArrayList<>();
    private KnowledgeBaseService service;
    private KnowledgeFaq faq;

    @BeforeEach
    void setUp() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb1");
        when(kbRepository.findById("kb1")).thenReturn(Optional.of(kb));
        when(auth.canManageKnowledgeBase(any(), any())).thenReturn(true);
        faq = new KnowledgeFaq();
        faq.setId("faq1");
        faq.setKnowledgeBaseId("kb1");
        faq.setQuestion("三丽鸥在哪");
        faq.setAnswer("D区B1 DB135");
        when(faqRepository.findForUpdate("faq1")).thenReturn(Optional.of(faq));
        when(faqRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        service = new KnowledgeBaseService(kbRepository, mock(KnowledgeDocumentRepository.class), faqRepository, auth,
                mock(ResourceGrantRepository.class), List.of(), mapper, new OwnerNameResolver(mock(UserRepository.class)));
    }

    @AfterEach
    void cleanUp() throws Exception {
        for (String url : createdUrls) {
            Files.deleteIfExists(Paths.get("uploads", "knowledge", url.substring(url.lastIndexOf('/') + 1)));
        }
    }

    private static MultipartFile file(String name) {
        return new MockMultipartFile("file", name, "application/octet-stream", new byte[]{1, 2, 3});
    }

    private void track(KnowledgeBaseService.FaqMediaAttachOutcome outcome) {
        outcome.results().stream().filter(KnowledgeBaseService.FaqMediaAttachResult::success)
                .forEach(r -> createdUrls.add(r.url()));
    }

    private List<String> images() throws Exception {
        return faq.getImageUrls() == null ? List.of() : List.of(mapper.readValue(faq.getImageUrls(), String[].class));
    }

    @Test
    @DisplayName("已有 8 张图：再传 3 张图 + 1 个视频 + 1 个 exe，只关联 1 张图和 1 个视频，其余逐个报原因")
    void partialWhenNearlyFull() throws Exception {
        List<String> eight = IntStream.range(0, 8).mapToObj(i -> "https://cdn.example.com/" + i + ".png").toList();
        faq.setImageUrls(mapper.writeValueAsString(eight));

        KnowledgeBaseService.FaqMediaAttachOutcome out = service.attachFaqMedia("kb1", "faq1",
                List.of(file("a.png"), file("b.jpg"), file("c.webp"), file("intro.mp4"), file("x.exe")), dev);
        track(out);

        List<KnowledgeBaseService.FaqMediaAttachResult> r = out.results();
        assertThat(r.get(0).success()).isTrue();
        assertThat(r.get(1).code()).isEqualTo("media_limit_reached");
        assertThat(r.get(1).error()).contains("关联失败").contains("图片").contains("9");
        assertThat(r.get(2).code()).isEqualTo("media_limit_reached");
        assertThat(r.get(3).success()).isTrue();
        assertThat(r.get(3).type()).isEqualTo("video");
        assertThat(r.get(4).code()).isEqualTo("unsupported_media_type");

        assertThat(out.imageCount()).isEqualTo(9);
        assertThat(out.videoCount()).isEqualTo(1);
        assertThat(images()).hasSize(9).startsWith(eight.toArray(new String[0])).contains(r.get(0).url());
        assertThat(faq.getContentType()).isEqualTo("MIXED");
        // 只有成功的 2 个文件落盘
        assertThat(createdUrls).hasSize(2);
        for (String url : createdUrls) {
            Path p = Paths.get("uploads", "knowledge", url.substring(url.lastIndexOf('/') + 1));
            assertThat(Files.exists(p)).isTrue();
        }
    }

    @Test
    @DisplayName("图片已满 9 张：再传图片全部关联失败，不落盘、不改 FAQ")
    void fullRejectsWithoutSaving() throws Exception {
        faq.setImageUrls(mapper.writeValueAsString(
                IntStream.range(0, 9).mapToObj(i -> "https://cdn.example.com/" + i + ".png").toList()));
        String before = faq.getImageUrls();

        KnowledgeBaseService.FaqMediaAttachOutcome out = service.attachFaqMedia("kb1", "faq1",
                List.of(file("a.png"), file("b.png")), dev);
        track(out);

        assertThat(out.results()).allMatch(x -> "media_limit_reached".equals(x.code()));
        assertThat(createdUrls).isEmpty();
        assertThat(faq.getImageUrls()).isEqualTo(before);
        verify(faqRepository, never()).save(any());
    }

    @Test
    @DisplayName("视频名额与图片分开计算：图片满了仍可传视频，视频满 3 个后报错")
    void videoQuotaSeparate() throws Exception {
        faq.setImageUrls(mapper.writeValueAsString(
                IntStream.range(0, 9).mapToObj(i -> "https://cdn.example.com/" + i + ".png").toList()));
        faq.setVideoUrls(mapper.writeValueAsString(List.of("https://cdn.example.com/1.mp4", "https://cdn.example.com/2.mp4")));

        KnowledgeBaseService.FaqMediaAttachOutcome out = service.attachFaqMedia("kb1", "faq1",
                List.of(file("v3.mov"), file("v4.webm")), dev);
        track(out);

        assertThat(out.results().get(0).success()).isTrue();
        assertThat(out.results().get(1).code()).isEqualTo("media_limit_reached");
        assertThat(out.results().get(1).error()).contains("视频").contains("3");
        assertThat(out.videoCount()).isEqualTo(3);
    }

    private com.shimeta.rag.dto.CreateFaqRequest newFaq(List<String> imageLinks) {
        com.shimeta.rag.dto.CreateFaqRequest r = new com.shimeta.rag.dto.CreateFaqRequest();
        r.setQuestion("三丽鸥在哪");
        r.setAnswer("D区B1 DB135");
        r.setImageUrls(imageLinks);
        return r;
    }

    private long uploadedFileCount() throws Exception {
        Path dir = Paths.get("uploads", "knowledge");
        if (!Files.exists(dir)) {
            return 0;
        }
        try (var s = Files.list(dir)) {
            return s.count();
        }
    }

    @Test
    @DisplayName("录入时带文件：链接 + 文件合计在上限内，全部存盘并写进新 FAQ")
    void createWithMediaOk() throws Exception {
        KnowledgeBaseService spy = spy(service);
        doAnswer(inv -> {
            KnowledgeFaq f = new KnowledgeFaq();
            f.setId("faq-new");
            com.shimeta.rag.dto.CreateFaqRequest r = inv.getArgument(1);
            f.setImageUrls(mapper.writeValueAsString(r.getImageUrls()));
            f.setVideoUrls(mapper.writeValueAsString(r.getVideoUrls()));
            return f;
        }).when(spy).createFaq(eq("kb1"), any(com.shimeta.rag.dto.CreateFaqRequest.class), any());

        KnowledgeFaq created = spy.createFaqWithMedia("kb1", newFaq(List.of("https://cdn.example.com/1.png")),
                List.of(file("a.png"), file("b.mp4")), dev);

        List<String> imgs = List.of(mapper.readValue(created.getImageUrls(), String[].class));
        List<String> vids = List.of(mapper.readValue(created.getVideoUrls(), String[].class));
        createdUrls.addAll(imgs.subList(1, imgs.size()));
        createdUrls.addAll(vids);
        assertThat(imgs).hasSize(2).first().isEqualTo("https://cdn.example.com/1.png");
        assertThat(imgs.get(1)).startsWith("/uploads/knowledge/img_");
        assertThat(vids).hasSize(1);
        assertThat(vids.get(0)).startsWith("/uploads/knowledge/vid_");
    }

    @Test
    @DisplayName("录入时带文件：链接 8 张 + 文件 2 张超上限，整条不创建、文件不落盘")
    void createWithMediaOverLimit() throws Exception {
        long before = uploadedFileCount();
        List<String> eight = IntStream.range(0, 8).mapToObj(i -> "https://cdn.example.com/" + i + ".png").toList();
        assertThatThrownBy(() -> service.createFaqWithMedia("kb1", newFaq(eight),
                List.of(file("a.png"), file("b.png")), dev))
                .isInstanceOf(KnowledgeBaseService.FaqMediaException.class)
                .hasMessageContaining("关联失败").hasMessageContaining("10")
                .satisfies(e -> assertThat(((KnowledgeBaseService.FaqMediaException) e).getCode()).isEqualTo("media_limit_reached"));
        assertThat(uploadedFileCount()).isEqualTo(before);
        verify(faqRepository, never()).save(any());
    }

    @Test
    @DisplayName("录入时带文件：任一文件格式不支持，整条不创建、其他文件也不落盘")
    void createWithMediaBadFormat() throws Exception {
        long before = uploadedFileCount();
        assertThatThrownBy(() -> service.createFaqWithMedia("kb1", newFaq(null),
                List.of(file("a.png"), file("x.exe")), dev))
                .isInstanceOf(KnowledgeBaseService.FaqMediaException.class)
                .satisfies(e -> assertThat(((KnowledgeBaseService.FaqMediaException) e).getCode()).isEqualTo("unsupported_media_type"));
        assertThat(uploadedFileCount()).isEqualTo(before);
        verify(faqRepository, never()).save(any());
    }

    @Test
    @DisplayName("FAQ 不属于该知识库：报不存在，不处理文件")
    void faqOfOtherKb() {
        faq.setKnowledgeBaseId("kb-other");
        assertThatThrownBy(() -> service.attachFaqMedia("kb1", "faq1", List.of(file("a.png")), dev))
                .isInstanceOf(NoSuchElementException.class);
        verify(faqRepository, never()).save(any());
    }

    @Test
    @DisplayName("只读用户：无管理权限时拒绝")
    void viewerRejected() {
        when(auth.canManageKnowledgeBase(any(), any())).thenReturn(false);
        assertThatThrownBy(() -> service.attachFaqMedia("kb1", "faq1", List.of(file("a.png")),
                new CurrentActor("v", "viewer", UserRole.VIEWER)))
                .isInstanceOf(IllegalStateException.class);
    }
}

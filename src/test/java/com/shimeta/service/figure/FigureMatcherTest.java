package com.shimeta.service.figure;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FigureMatcherTest {

    private static FigureMatcher.ChunkText chunk(String id, int index, String text) {
        return new FigureMatcher.ChunkText(id, null, index, text);
    }

    @Test
    void figureNumberNormalizesSeparators() {
        assertEquals("3-2", FigureMatcher.figureNumber("图 3-2 电源接线示意图").orElseThrow());
        assertEquals("3-1", FigureMatcher.figureNumber("图3.1：接口说明").orElseThrow());
        assertEquals("2", FigureMatcher.figureNumber("Figure 2. Board").orElseThrow());
        assertTrue(FigureMatcher.figureNumber("如下图所示").isEmpty());
    }

    @Test
    void captionMatchesSentenceOrFigureReference() {
        List<FigureMatcher.ChunkText> chunks = List.of(
                chunk("a", 0, "接线前先断电。接线方式见图 3-2。"),
                chunk("b", 5, "图 3-20 是另一张图"),
                chunk("c", 9, "附录：图 3-2 电源接线示意图"));
        assertEquals(List.of("a", "c"), FigureMatcher.captionMatches("图 3-2 电源接线示意图", chunks));
    }

    @Test
    void recognizedTextLinksOnlyWhenClearlyBest() {
        List<FigureMatcher.ChunkText> chunks = List.of(
                chunk("a", 0, "网络设置：打开设置页面，选择以太网，填写静态 IP 地址和子网掩码"),
                chunk("b", 5, "音量调节：在播放页面拖动音量滑块"),
                chunk("c", 10, "节目发布：选择节目后点击发布按钮，等待终端下载完成"));
        FigureMatcher.MatchResult m = FigureMatcher.matchRecognized("以太网 静态IP 子网掩码 网关 DNS", null, chunks, 0.35, 1.3);
        assertTrue(m.matched());
        assertEquals("a", m.linked().get(0).chunkId());
    }

    @Test
    void ambiguousTextDoesNotLink() {
        List<FigureMatcher.ChunkText> chunks = List.of(
                chunk("a", 0, "HDMI IN 接口和 DCIN 电源接口位于背面"),
                chunk("b", 6, "HDMI IN 接口支持 4K 输入，DCIN 接口输入 12V"),
                chunk("c", 12, "系统升级：插入 U 盘后选择升级包"));
        FigureMatcher.MatchResult m = FigureMatcher.matchRecognized("HDMI IN DCIN 接口", null, chunks, 0.35, 1.3);
        assertFalse(m.matched());
        assertEquals("NO_MATCH", m.reason());
    }

    @Test
    void tooLittleTextIsNoText() {
        List<FigureMatcher.ChunkText> chunks = List.of(chunk("a", 0, "设备安装说明"), chunk("b", 3, "系统设置"));
        FigureMatcher.MatchResult m = FigureMatcher.matchRecognized("A 1 2", null, chunks, 0.35, 1.3);
        assertFalse(m.matched());
        assertEquals("NO_TEXT", m.reason());
    }

    @Test
    void shortButtonTextDoesNotLink() {
        List<FigureMatcher.ChunkText> chunks = List.of(chunk("a", 0, "点击保存按钮保存节目"), chunk("b", 4, "上传文件到素材库"), chunk("c", 9, "系统设置"));
        assertEquals("NO_TEXT", FigureMatcher.matchRecognized("保存", "一个灰色的保存按钮", chunks, 0.25, 1.3).reason());
        assertEquals("NO_TEXT", FigureMatcher.matchRecognized("", "商场门头照片", chunks, 0.25, 1.3).reason());
    }

    @Test
    void nearPageLowersTheFloorButStillNeedsAClearWinner() {
        List<FigureMatcher.ChunkText> chunks = new java.util.ArrayList<>();
        chunks.add(new FigureMatcher.ChunkText("login", null, 0, "系统登录：打开浏览器输入服务器地址，填写用户名和密码后点击登录", 3));
        for (int i = 1; i <= 8; i++) {
            chunks.add(new FigureMatcher.ChunkText("x" + i, null, i * 3, "节目列表 第 " + i + " 部分 播放 设备 素材 欢迎 使用 数字 标牌 功能说明", 10 + i));
        }
        String text = "ShiMeta 数字标牌 欢迎登录 登录名 密码 请输入登录密码 登录 版权所有 技术支持 帮助中心 关于我们";
        FigureMatcher.MatchResult far = FigureMatcher.matchRecognized(text, null, chunks, 0.9, 1.2, java.util.Set.of(), 30);
        FigureMatcher.MatchResult near = FigureMatcher.matchRecognized(text, null, chunks, 0.9, 1.2, java.util.Set.of(), 3);
        assertFalse(far.matched());
        assertTrue(near.matched());
        assertEquals("login", near.bestChunkId());
    }

    @Test
    void positionUsesTextRightBeforeTheFigure() {
        List<FigureMatcher.ChunkText> chunks = List.of(
                new FigureMatcher.ChunkText("login", null, 2, "手册 › 系统登录\n1）打开浏览器，输入服务器地址；2）输入用户名和密码，点击登录。", 3),
                new FigureMatcher.ChunkText("logout", null, 3, "手册 › 系统退出\n用户登录系统之后，可以在右上方点击退出登录。", 3),
                new FigureMatcher.ChunkText("far", null, 40, "手册 › 系统管理\n系统设置里可以修改登录方式。输入用户名和密码，点击登录。", 41));
        // 紧前正文在 login 分块里（远处也有同样的句子，按页码取近的）
        assertEquals("login", FigureMatcher.positionChunk("输入用户名和密码，点击登录。", null, chunks, 3).orElseThrow());
        // 紧前正文找不到时用紧后正文
        assertEquals("logout", FigureMatcher.positionChunk("页眉文字", "用户登录系统之后，可以在右上方点击退出登录。", chunks, 3).orElseThrow());
        assertTrue(FigureMatcher.positionChunk(null, null, chunks, 3).isEmpty());
    }

    @Test
    void textNearAnchorRefinesPosition() {
        List<FigureMatcher.ChunkText> chunks = List.of(
                new FigureMatcher.ChunkText("a", null, 10, "手册 › 节目列表\n在节目列表中选择节目，点击发布按钮。", 5),
                new FigureMatcher.ChunkText("b", null, 11, "手册 › 发布记录\n发布记录页面显示每次发布的终端和结果。", 5),
                new FigureMatcher.ChunkText("far", null, 40, "手册 › 系统日志\n日志页面显示操作记录。", 30));
        String before = "在节目列表中选择节目，点击发布按钮。";
        // 文字命中的分块紧挨着紧前正文所在分块：取文字命中
        assertEquals("b", FigureMatcher.refineByText(before, null, "b", chunks, 5).orElseThrow());
        // 离可能位置很远的文字命中不采用
        assertTrue(FigureMatcher.refineByText(before, null, "far", chunks, 5).isEmpty());
        // 没有文字命中
        assertTrue(FigureMatcher.refineByText(before, null, null, chunks, 5).isEmpty());
        // 只有紧后正文时也可以
        assertEquals("a", FigureMatcher.refineByText(null, "发布记录页面显示每次发布的终端和结果。", "a", chunks, 5).orElseThrow());
    }

    @Test
    void decidePositionMarksUncertainFiguresForReview() {
        List<FigureMatcher.ChunkText> chunks = List.of(
                new FigureMatcher.ChunkText("a", null, 10, "手册 › 节目列表\n在节目列表中选择节目，点击发布按钮。", 5),
                new FigureMatcher.ChunkText("b", null, 11, "手册 › 发布记录\n发布记录页面显示每次发布的终端和结果。", 5),
                new FigureMatcher.ChunkText("far", null, 40, "手册 › 系统日志\n日志页面显示操作记录。", 30));
        String before = "在节目列表中选择节目，点击发布按钮。";
        String after = "发布记录页面显示每次发布的终端和结果。";
        FigureMatcher.MatchResult none = new FigureMatcher.MatchResult(List.of(), "NO_MATCH", 0.1, 0.1, "a");
        FigureMatcher.MatchResult toB = new FigureMatcher.MatchResult(List.of(new FigureMatcher.Scored("b", 0.3)), null, 0.3, 0.1, "b");
        FigureMatcher.MatchResult toFar = new FigureMatcher.MatchResult(List.of(new FigureMatcher.Scored("far", 0.3)), null, 0.3, 0.1, "far");

        // 紧前紧后落在两段、文字分不出来：先挂紧前，列入待确认，两段都是候选
        FigureMatcher.PositionDecision split = FigureMatcher.decidePosition(before, after, none, chunks, 5);
        assertEquals("a", split.chunkId());
        assertEquals(FigureMatcher.REVIEW_SPLIT, split.review());
        assertEquals(List.of("a", "b"), split.candidates().stream().map(FigureMatcher.Candidate::chunkId).toList());

        // 文字命中在旁边：取文字，不用确认
        FigureMatcher.PositionDecision byText = FigureMatcher.decidePosition(before, after, toB, chunks, 5);
        assertEquals("b", byText.chunkId());
        assertEquals("TEXT_NEAR", byText.rule());
        assertNull(byText.review());

        // 文字命中离得远：不采用，记下原因，仍待确认
        FigureMatcher.PositionDecision far = FigureMatcher.decidePosition(before, after, toFar, chunks, 5);
        assertEquals("a", far.chunkId());
        assertEquals(FigureMatcher.REVIEW_SPLIT, far.review());
        assertFalse(far.notes().isEmpty());

        // 紧前紧后在同一段：不用确认
        assertNull(FigureMatcher.decidePosition(before, "在节目列表中选择节目，点击", none, chunks, 5).review());
        // 只找到紧后正文：待确认
        assertEquals(FigureMatcher.REVIEW_NO_BEFORE, FigureMatcher.decidePosition(null, after, null, chunks, 5).review());
        // 都找不到：没有位置
        assertNull(FigureMatcher.decidePosition(null, null, null, chunks, 5).chunkId());
    }

    @Test
    void chunkPageRangesSkipTableOfContentsAndSpanPages() {
        List<String> pages = List.of(
                "目录系统登录说明1设备连接说明在主菜单点击登录管理输入服务器IP地址5",
                "系统登录说明打开浏览器输入服务器地址点击登录进入首页",
                "设备连接说明在主菜单点击登录管理输入服务器IP地址",
                "然后点击保存即可在后台设备列表看到设备");
        Integer[][] r = FigureMatcher.chunkPageRanges(pages, List.of(
                "系统登录说明打开浏览器输入服务器地址点击登录进入首页",
                "设备连接说明在主菜单点击登录管理输入服务器IP地址然后点击保存即可在后台设备列表看到设备",
                "短"));
        // 开头在目录页也出现过，但按顺序取正文页
        assertEquals(1, r[0][0]);
        assertEquals(1, r[0][1]);
        // 跨两页的分块
        assertEquals(2, r[1][0]);
        assertEquals(3, r[1][1]);
        assertNull(r[2][0]);

        FigureMatcher.ChunkText c = new FigureMatcher.ChunkText("x", null, 0, "t", 2, 3);
        assertEquals(0, c.pageDistance(3));
        assertEquals(1, c.pageDistance(1));
        assertEquals(2, c.pageDistance(5));
        assertEquals(1000, c.pageDistance(null));
    }

    @Test
    void ambiguousTextGivesSuggestions() {
        List<FigureMatcher.ChunkText> chunks = List.of(
                chunk("a", 0, "节目发布 选择终端设备 设置播放日程 点击下发"),
                chunk("b", 10, "节目发布 选择终端设备 设置播放日程 点击下发"),
                chunk("c", 20, "系统日志 查看操作记录"),
                chunk("d", 30, "账号管理 新增用户 分配角色"));
        FigureMatcher.MatchResult m = FigureMatcher.matchRecognized("节目发布 终端设备 播放日程 下发", null, chunks, 0.2, 1.2);
        // 两处一样像：不自动关联，但给出这两处作为建议
        assertFalse(m.matched());
        assertEquals(List.of("a", "b"), m.top().stream().map(FigureMatcher.Scored::chunkId).sorted().toList());
    }

    @Test
    void figureNumberChecksSkipFigureListAndRestartedNumbers() {
        List<FigureMatcher.ChunkText> chunks = List.of(
                new FigureMatcher.ChunkText("list", null, 0, "插图清单 图1 设备外观 图2 接线 图3 菜单 图4 登录", 1),
                new FigureMatcher.ChunkText("ch1", null, 3, "设备外观如图1所示。", 4),
                new FigureMatcher.ChunkText("ch5", null, 40, "U盘导入节目后如图1所示。", 40));
        // 图目录里的图号不算；本文档只有一张「图1」时，所有引用都认
        assertEquals(List.of("ch1", "ch5"), FigureMatcher.captionMatches("图1 设备外观", chunks, 4, true));
        // 每章都从图1编号：只认离图片 2 页以内的引用
        assertEquals(List.of("ch1"), FigureMatcher.captionMatches("图1 设备外观", chunks, 4, false));
        assertEquals(List.of("ch5"), FigureMatcher.captionMatches("图1 U盘本地节目导入", chunks, 41, false));
        // 不知道页码又不唯一：不认图号引用
        assertTrue(FigureMatcher.captionMatches("图1 设备外观", chunks, null, false).isEmpty());
        assertEquals(java.util.Map.of("1", 2, "2", 1), FigureMatcher.figureNumberCounts(java.util.Arrays.asList("图1 设备外观", "图 1 U盘", "图2 接线", null, "无图号")));
    }

    @Test
    void remapFindsManualChunkAfterRebuild() {
        String oldContent = "在主菜单页面点击登录管理输入后台服务器IP地址点击登录即可在后台设备列表看到该设备";
        com.shimeta.model.KnowledgeChunkFigure snap = new com.shimeta.model.KnowledgeChunkFigure("old", "f", "MANUAL", 1.0)
                .decided(oldContent, "admin", null);
        List<FigureMatcher.ChunkText> rebuilt = List.of(
                chunk("n1", 0, "手册 › 系统登录\n打开浏览器输入服务器地址"),
                chunk("n2", 1, "手册 › 设备连接\n在主菜单页面点击登录管理输入后台服务器IP地址点击登录即可在后台设备列表看到该设备。注意IP为服务器地址"),
                chunk("n3", 2, "手册 › 节目列表\n选择节目点击发布"));
        // 分块变大了，开头还在：找回唯一的那段
        assertEquals("n2", FigureMatcher.remap(snap.getChunkHead(), snap.getChunkTail(), rebuilt).chunkId());
        // 开头变了（分块边界前移），只靠结尾
        List<FigureMatcher.ChunkText> shifted = List.of(
                chunk("m1", 0, "手册 › 设备连接\n设备安装并启动客户端APP，在主菜单页面点击"),
                chunk("m2", 1, "手册 › 设备连接\n登录管理输入后台服务器IP地址点击登录即可在后台设备列表看到该设备"));
        assertEquals("m2", FigureMatcher.remap(snap.getChunkHead(), snap.getChunkTail(), shifted).chunkId());
        // 两段一模一样：不自动改挂，给出两段让人选
        List<FigureMatcher.ChunkText> twins = List.of(chunk("t1", 0, oldContent), chunk("t2", 5, oldContent));
        FigureMatcher.Remap r = FigureMatcher.remap(snap.getChunkHead(), snap.getChunkTail(), twins);
        assertNull(r.chunkId());
        assertEquals(List.of("t1", "t2"), r.options());
        // 找不到
        assertNull(FigureMatcher.remap(snap.getChunkHead(), snap.getChunkTail(), List.of(chunk("x", 0, "无关内容很长很长的一段文字"))).chunkId());
    }

    @Test
    void wordSameSentenceUsesSection() {
        List<FigureMatcher.ChunkText> chunks = List.of(
                chunk("a", 1, "手册 › 单屏设备\n插入U盘后客户端自动导入节目包。"),
                chunk("b", 9, "手册 › 双屏设备\n插入U盘后客户端自动导入节目包。"));
        String before = "插入U盘后客户端自动导入节目包。";
        // Word 没有页码：同一句在两段都有，取和图片同一章节的
        assertEquals("a", FigureMatcher.decidePosition(before, null, null, chunks, null, "U盘导入 › 单屏设备").chunkId());
        assertEquals("b", FigureMatcher.decidePosition(before, null, null, chunks, null, "U盘导入 › 双屏设备").chunkId());
        // 不知道章节时照旧取靠后的
        assertEquals("b", FigureMatcher.decidePosition(before, null, null, chunks, null, null).chunkId());
    }

    @Test
    void headingBeforeFigureMovesToNextSection() {
        List<FigureMatcher.ChunkText> chunks = List.of(
                new FigureMatcher.ChunkText("a", null, 33, "手册 › 信息发布 › 节目预览与保存\n保存后可以发布。2.3.3.1 精准标签设置 可在节目列表点击标签进行设置。", 18),
                new FigureMatcher.ChunkText("b", null, 34, "手册 › AI 精准推广 › 精准标签设置\n注意：性别、年龄属性可任意勾选。", 18));
        assertEquals("b", FigureMatcher.positionChunk("2.3.3.1精准标签设置可在节目列表点击标签进行设置。", null, chunks, 18).orElseThrow());
    }

    @Test
    void shortToastTextDoesNotLink() {
        List<FigureMatcher.ChunkText> chunks = List.of(chunk("a", 0, "其他 pc 登录后台进行导入节目操作时，出现导入不成功"),
                chunk("b", 4, "U 盘导入节目使用说明"), chunk("c", 9, "系统设置"));
        assertEquals("NO_TEXT", FigureMatcher.matchRecognized("节目导入成功", "黑底白字的提示", chunks, 0.2, 1.2).reason());
        assertEquals("NO_TEXT", FigureMatcher.matchRecognized("resource", "一个文件夹图标", chunks, 0.2, 1.2).reason());
    }

    @Test
    void figureMustShareAWordWithTheQuestion() {
        com.shimeta.model.KnowledgeFigure toast = new com.shimeta.model.KnowledgeFigure();
        toast.setRecognizedText("节目导入成功");
        com.shimeta.model.KnowledgeFigure login = new com.shimeta.model.KnowledgeFigure();
        login.setRecognizedText("ShiMeta 数字标牌 欢迎登录 登录名 密码 请输入登录密码 登录");
        var q = KnowledgeFigureService.queryTokens("如何登录后台?");
        assertTrue(q.contains("登录"));
        assertFalse(q.contains("如何"));
        assertFalse(KnowledgeFigureService.relevantToQuery(toast, q));
        assertTrue(KnowledgeFigureService.relevantToQuery(login, q));
        // 导航栏里的「授权管理」不算：设备预警截图和「如何授权服务器」不相关
        com.shimeta.model.KnowledgeFigure alarm = new com.shimeta.model.KnowledgeFigure();
        alarm.setRecognizedText("控制台 素材管理 授权管理 运维管理 设备预警 CPU占用率 内存使用率 检测间隔");
        com.shimeta.model.KnowledgeFigure server = new com.shimeta.model.KnowledgeFigure();
        server.setRecognizedText("控制台 素材管理 授权管理 服务器授权管理 授权申请 授权导入");
        var q2 = KnowledgeFigureService.queryTokens("如何授权服务器？");
        var chrome = java.util.Set.of("控制台", "素材", "管理", "授权");
        assertFalse(KnowledgeFigureService.relevantToQuery(alarm, q2, chrome));
        assertTrue(KnowledgeFigureService.relevantToQuery(server, q2, chrome));
        // 问题里没有实词（「请问如何？」）时不过滤
        assertTrue(KnowledgeFigureService.relevantToQuery(toast, KnowledgeFigureService.queryTokens("请问如何？")));
    }

    @Test
    void chromeTokensAreIgnored() {
        List<String> texts = List.of(
                "控制台 素材管理 信息发布 设备管理 新增公司 公司名称 登录名",
                "控制台 素材管理 信息发布 设备管理 用户名 所属分组 角色类型",
                "控制台 素材管理 信息发布 设备管理 下载设置 带宽配置",
                "节目编辑 场景 图层");
        var chrome = FigureMatcher.chromeTokens(texts);
        assertTrue(chrome.contains("控制台"));
        assertTrue(chrome.contains("素材"));
        assertFalse(chrome.contains("公司名称"));
        List<FigureMatcher.ChunkText> chunks = List.of(
                chunk("menu", 0, "左侧菜单：控制台、素材管理、信息发布、设备管理"),
                chunk("company", 6, "企业管理：新增公司时填写公司名称、登录名和密码"),
                chunk("x", 12, "播放统计：按设备名称查询"));
        FigureMatcher.MatchResult m = FigureMatcher.matchRecognized(texts.get(0), null, chunks, 0.25, 1.3, chrome);
        assertTrue(m.matched());
        assertEquals("company", m.bestChunkId());
    }

    @Test
    void adjacentChunksCountAsSamePlace() {
        List<FigureMatcher.ChunkText> chunks = List.of(
                chunk("a", 0, "以太网设置 静态 IP 子网掩码"),
                chunk("b", 1, "以太网设置 静态 IP 网关"),
                chunk("c", 8, "音量调节 播放页面"));
        FigureMatcher.MatchResult m = FigureMatcher.matchRecognized("以太网 静态 IP 子网掩码 网关", null, chunks, 0.35, 1.3);
        assertTrue(m.matched());
    }
}

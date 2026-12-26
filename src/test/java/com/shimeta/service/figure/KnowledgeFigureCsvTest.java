package com.shimeta.service.figure;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class KnowledgeFigureCsvTest {

    @Test
    void csvQuotesAndBlocksFormulas() {
        assertEquals("", KnowledgeFigureService.csv(null));
        assertEquals("登录截图", KnowledgeFigureService.csv("登录截图"));
        assertEquals("\"a,b\"", KnowledgeFigureService.csv("a,b"));
        assertEquals("\"说\"\"明\"\"\"", KnowledgeFigureService.csv("说\"明\""));
        assertEquals("\"第一行\n第二行\"", KnowledgeFigureService.csv("第一行\n第二行"));
        // 以 = 开头的识别文字不能被 Excel 当公式
        assertEquals("'=1+1", KnowledgeFigureService.csv("=1+1"));
    }
}

package com.shimeta.service.figure;

import com.shimeta.model.KnowledgeFigure;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FigureVersionCheckTest {

    @Test
    void rejectsChangeWhenSomeoneElseChangedFirst() {
        KnowledgeFigure f = new KnowledgeFigure();
        LocalDateTime t = LocalDateTime.of(2026, 12, 26, 10, 0, 0, 123456000);
        f.setUpdatedAt(t);
        f.setDecidedBy("alice");
        // 没带版本、版本一致：放行
        assertDoesNotThrow(() -> KnowledgeFigureService.checkVersion(f, null));
        assertDoesNotThrow(() -> KnowledgeFigureService.checkVersion(f, t.toString()));
        // 打开之后别人改过：拒绝，提示刷新
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> KnowledgeFigureService.checkVersion(f, t.minusSeconds(5).toString()));
        assertTrue(e.getMessage().contains("刷新") && e.getMessage().contains("alice"), e.getMessage());
    }
}

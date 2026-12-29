package com.shimeta.service.tool;

import java.util.List;

/** 测试辅助：给其它包的测试用的假向量 */
public final class ToolRoutingServiceTestAccess {
    private ToolRoutingServiceTestAccess() {
    }

    public static final class Fake implements ToolRoutingService.Vectors {
        private final ToolRoutingServiceTest.FakeVectors inner = new ToolRoutingServiceTest.FakeVectors();

        public int calls() {
            return inner.calls.get();
        }

        public void fail(RuntimeException e) {
            inner.fail = e;
        }

        @Override
        public String modelKey() {
            return inner.modelKey();
        }

        @Override
        public List<float[]> embed(List<String> texts, int timeoutMs) {
            return inner.embed(texts, timeoutMs);
        }
    }
}
-- V89：动态工具加载
-- agents.tool_loading：工具加载设置（版本化 JSON）。为空表示全量加载（ALL），老智能体行为不变。
-- 例：{"version":1,"mode":"AUTO","pinned":["time_get_current_time"],"maxDynamic":2,
--      "examples":{"mall_navigate":["怎么走"]},"noTool":["积分怎么算"],"requires":{},"after":{},
--      "minScore":0.5,"margin":0.03,"onError":"NONE"}
ALTER TABLE agents ADD COLUMN IF NOT EXISTS tool_loading TEXT;
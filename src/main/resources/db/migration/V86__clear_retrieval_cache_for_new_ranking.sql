-- V86：检索排序改了（长词拆子词、关键词覆盖度过滤、混合检索门槛真正生效），旧的语义缓存是按旧规则排的，清掉重新检索
DELETE FROM knowledge_retrieval_cache;

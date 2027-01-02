package com.shimeta.config;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.rag.deep.VerifiedPolicy;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

@Converter
public class VerifiedPolicyJsonConverter implements AttributeConverter<VerifiedPolicy, String> {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Override
    public String convertToDatabaseColumn(VerifiedPolicy policy) {
        try {
            return policy == null ? null : MAPPER.writeValueAsString(policy);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("保存深度检索设置失败", e);
        }
    }

    @Override
    public VerifiedPolicy convertToEntityAttribute(String json) {
        try {
            return json == null || json.isBlank() ? null : MAPPER.readValue(json, VerifiedPolicy.class);
        } catch (JsonProcessingException e) {
            return null;
        }
    }
}
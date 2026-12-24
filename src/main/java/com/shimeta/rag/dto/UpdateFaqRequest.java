package com.shimeta.rag.dto;

import com.fasterxml.jackson.annotation.JsonAlias;

import java.util.List;

public class UpdateFaqRequest {
    private String question;
    private String answer;
    private String category;
    @JsonAlias("content_type")
    private String contentType;
    @JsonAlias("image_urls")
    private List<String> imageUrls;
    @JsonAlias("video_urls")
    private List<String> videoUrls;
    private Boolean enabled;
    /** 相似问法（多问一答）：null 表示不改，空列表表示清空 */
    @JsonAlias({"similar_questions", "similarQuestions"})
    private List<String> aliases;
    /** 仅按审核问法直答：null 表示不改 */
    @JsonAlias("direct_strict")
    private Boolean directStrict;

    public List<String> getAliases() {
        return aliases;
    }

    public void setAliases(List<String> aliases) {
        this.aliases = aliases;
    }

    public Boolean getDirectStrict() {
        return directStrict;
    }

    public void setDirectStrict(Boolean directStrict) {
        this.directStrict = directStrict;
    }

    public String getQuestion() {
        return question;
    }

    public void setQuestion(String question) {
        this.question = question;
    }

    public String getAnswer() {
        return answer;
    }

    public void setAnswer(String answer) {
        this.answer = answer;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public String getContentType() {
        return contentType;
    }

    public void setContentType(String contentType) {
        this.contentType = contentType;
    }

    public List<String> getImageUrls() {
        return imageUrls;
    }

    public void setImageUrls(List<String> imageUrls) {
        this.imageUrls = imageUrls;
    }

    public List<String> getVideoUrls() {
        return videoUrls;
    }

    public void setVideoUrls(List<String> videoUrls) {
        this.videoUrls = videoUrls;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }
}

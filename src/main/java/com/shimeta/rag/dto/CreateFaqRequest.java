package com.shimeta.rag.dto;

import com.fasterxml.jackson.annotation.JsonAlias;

import java.util.List;

public class CreateFaqRequest {
    private String question;
    private String answer;
    private String category = "通用问答";
    @JsonAlias("content_type")
    private String contentType = "TEXT";
    @JsonAlias("image_urls")
    private List<String> imageUrls;
    @JsonAlias("video_urls")
    private List<String> videoUrls;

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
}

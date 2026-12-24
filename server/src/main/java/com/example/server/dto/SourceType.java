package com.example.server.dto;

public enum SourceType {
    ASR("视频语音"), OCR("画面文字"), TITLE("作者标题"), DESCRIPTION("作者简介"), COMMENT("观众观点");

    public final String label;
    SourceType(String label) { this.label = label; }
    public boolean timed() { return this == ASR || this == OCR; }
}

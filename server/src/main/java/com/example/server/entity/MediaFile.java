package com.example.server.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;
import java.time.LocalDateTime;

@Data
@TableName("media_files")
public class MediaFile {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;
    @JsonIgnore
    private String uploadId;

    private String filename;
    private String status;
    private String filePath;
    private String contentHash;

    @TableField(exist = false)
    private String sourcePlatform;

    private String aiSummary;
    private String transcriptText;
    private String coverUrl;

    private LocalDateTime uploadTime;
}

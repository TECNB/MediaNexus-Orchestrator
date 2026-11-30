package com.medianexus.orchestrator.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDate;
import java.time.LocalDateTime;

@TableName("telegram_forward_scores")
public class TelegramForwardScore {
    @TableId(type = IdType.INPUT)
    private String id;
    private LocalDate runDay;
    private Double score;
    private Boolean badge;
    private String fileKey;
    private String mainLibraryPath;
    private String folderName;
    private Integer fileCount;
    private String movieId;
    private String boxsetId;
    private String originalSha;
    private String badgedSha;
    private String boxsetBadgedSha;
    private Boolean posterFrozen;
    private LocalDateTime scoreWrittenAt;
    private LocalDateTime badgeWrittenAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public LocalDate getRunDay() { return runDay; }
    public void setRunDay(LocalDate runDay) { this.runDay = runDay; }
    public Double getScore() { return score; }
    public void setScore(Double score) { this.score = score; }
    public Boolean getBadge() { return badge; }
    public void setBadge(Boolean badge) { this.badge = badge; }
    public String getFileKey() { return fileKey; }
    public void setFileKey(String fileKey) { this.fileKey = fileKey; }
    public String getMainLibraryPath() { return mainLibraryPath; }
    public void setMainLibraryPath(String mainLibraryPath) { this.mainLibraryPath = mainLibraryPath; }
    public String getFolderName() { return folderName; }
    public void setFolderName(String folderName) { this.folderName = folderName; }
    public Integer getFileCount() { return fileCount; }
    public void setFileCount(Integer fileCount) { this.fileCount = fileCount; }
    public String getMovieId() { return movieId; }
    public void setMovieId(String movieId) { this.movieId = movieId; }
    public String getBoxsetId() { return boxsetId; }
    public void setBoxsetId(String boxsetId) { this.boxsetId = boxsetId; }
    public String getOriginalSha() { return originalSha; }
    public void setOriginalSha(String originalSha) { this.originalSha = originalSha; }
    public String getBadgedSha() { return badgedSha; }
    public void setBadgedSha(String badgedSha) { this.badgedSha = badgedSha; }
    public String getBoxsetBadgedSha() { return boxsetBadgedSha; }
    public void setBoxsetBadgedSha(String boxsetBadgedSha) { this.boxsetBadgedSha = boxsetBadgedSha; }
    public Boolean getPosterFrozen() { return posterFrozen; }
    public void setPosterFrozen(Boolean posterFrozen) { this.posterFrozen = posterFrozen; }
    public LocalDateTime getScoreWrittenAt() { return scoreWrittenAt; }
    public void setScoreWrittenAt(LocalDateTime scoreWrittenAt) { this.scoreWrittenAt = scoreWrittenAt; }
    public LocalDateTime getBadgeWrittenAt() { return badgeWrittenAt; }
    public void setBadgeWrittenAt(LocalDateTime badgeWrittenAt) { this.badgeWrittenAt = badgeWrittenAt; }
}
